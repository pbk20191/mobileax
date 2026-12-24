//! When WDA's signature ends: the provisioning profile on the iPhone that
//! covers the runner. Without a valid one iOS does not start it: 7 days for a
//! free Apple ID, a year for a paid team. (The certificate in it can end
//! sooner; that is not read.)

use std::time::{SystemTime, UNIX_EPOCH};

use idevice::{provider::IdeviceProvider, services::misagent::MisagentClient, IdeviceService};
use serde_json::Value;

const SOON_DAYS: i64 = 14;

/// A profile: the bundle ids it covers (`*`, `com.a.*`, `com.a.b`), and its
/// last moment as devicectl and plists write it, `2027-12-17T01:19:55Z`.
#[derive(Debug, Clone, PartialEq)]
pub struct Profile {
    covers: String,
    until: String,
}

impl Profile {
    fn is_for(&self, bundle: &str) -> bool {
        match self.covers.strip_suffix('*') {
            Some(prefix) => bundle.starts_with(prefix),
            None => self.covers == bundle,
        }
    }
}

/// A `.mobileprovision`: a plist inside a signature.
fn parse_raw(raw: &[u8]) -> Option<Profile> {
    let at = |what: &[u8]| raw.windows(what.len()).position(|w| w == what);
    let end = at(b"</plist>")? + b"</plist>".len();
    let v = plist::Value::from_reader_xml(raw.get(at(b"<?xml")?..end)?).ok()?;
    let d = v.as_dictionary()?;
    let id = d
        .get("Entitlements")?
        .as_dictionary()?
        .get("application-identifier")?
        .as_string()?;
    Some(Profile {
        // After the team's id.
        covers: id.split_once('.')?.1.to_string(),
        until: d.get("ExpirationDate")?.as_date()?.to_xml_format(),
    })
}

/// The profiles in `devicectl device profile list -j`. It does not say what
/// one covers; the names Xcode gives its own do.
pub fn parse_devicectl(v: &Value) -> Vec<Profile> {
    v["result"]["provisioningProfiles"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|p| {
            let (_, covers) = p["name"].as_str()?.split_once("Provisioning Profile: ")?;
            Some(Profile {
                covers: covers.to_string(),
                until: p["expirationDate"].as_str()?.to_string(),
            })
        })
        .collect()
}

/// The iPhone's profiles, over USB.
pub async fn over_usb(provider: &dyn IdeviceProvider) -> Vec<Profile> {
    let Ok(mut agent) = MisagentClient::connect(provider).await else {
        return Vec::new();
    };
    let raw = agent.copy_all().await.unwrap_or_default();
    raw.iter().filter_map(|p| parse_raw(p)).collect()
}

/// Seconds since 1970 of `2027-12-17T01:19:55…Z`.
fn seconds(iso: &str) -> Option<i64> {
    let n = |r: std::ops::Range<usize>| iso.get(r)?.parse::<i64>().ok();
    let (y, m, d) = (n(0..4)?, n(5..7)?, n(8..10)?);
    // Days from the civil date, with the year starting in March.
    let (y, m) = if m > 2 { (y, m - 3) } else { (y - 1, m + 9) };
    let days = 365 * y + y / 4 - y / 100 + y / 400 + (153 * m + 2) / 5 + d - 1 - 719_468;
    Some(days * 86_400 + n(11..13)? * 3600 + n(14..16)? * 60 + n(17..19)?)
}

/// What to say about `runner`'s signature; None when no profile is known to
/// be its own.
pub fn say(profiles: &[Profile], runner: &str) -> Option<String> {
    let now = SystemTime::now().duration_since(UNIX_EPOCH).ok()?;
    say_at(profiles, runner, now.as_secs() as i64)
}

fn say_at(profiles: &[Profile], runner: &str, now: i64) -> Option<String> {
    // iOS takes any that is still good, so the last one to end counts.
    let (until, end) = profiles
        .iter()
        .filter(|p| p.is_for(runner))
        .filter_map(|p| Some((&p.until, seconds(&p.until)?)))
        .max_by_key(|(_, end)| *end)?;
    let date = &until[..10];
    let again = "sign it again (scripts/ios-wda-sign.sh) and install it over USB";
    let days = (end - now).div_euclid(86_400);
    Some(match days {
        _ if end <= now => format!("WDA's signature ended on {date}: {again}"),
        0 => format!("WDA's signature ends within a day: {again}"),
        1..=SOON_DAYS => format!("WDA's signature ends in {days} days ({date}): {again}"),
        _ => format!("WDA is signed until {date} ({days} days)"),
    })
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    const RUNNER: &str = "com.a.WebDriverAgentRunner.xctrunner";

    fn profile(covers: &str, until: &str) -> Profile {
        Profile {
            covers: covers.into(),
            until: until.into(),
        }
    }

    #[test]
    fn dates_are_read() {
        assert_eq!(seconds("1970-01-01T00:00:00Z"), Some(0));
        assert_eq!(seconds("2024-02-29T12:00:01.000Z"), Some(1_709_208_001));
        assert_eq!(seconds("2027-12-17T01:19:55Z"), Some(1_829_006_395));
        assert_eq!(seconds("soon"), None);
    }

    #[test]
    fn a_profile_covers_its_own_ids() {
        for (covers, yes) in [
            ("*", true),
            ("com.a.*", true),
            (RUNNER, true),
            ("com.b.*", false),
            ("com.a.WebDriverAgentRunner", false),
        ] {
            assert_eq!(profile(covers, "").is_for(RUNNER), yes, "{covers}");
        }
    }

    #[test]
    fn it_warns_two_weeks_ahead_and_says_when_it_is_over() {
        let end = "2027-12-17T01:19:55Z";
        let at = |before: i64| {
            say_at(&[profile("*", end)], RUNNER, seconds(end).unwrap() - before).unwrap()
        };
        let day = 86_400;
        assert_eq!(at(20 * day), "WDA is signed until 2027-12-17 (20 days)");
        assert!(at(15 * day - 1).contains("ends in 14 days (2027-12-17): sign it again"));
        assert!(at(day - 1).contains("within a day"));
        assert!(at(0).contains("ended on 2027-12-17"));
    }

    /// Another app's profile says nothing about WDA; of two, the later counts.
    #[test]
    fn the_right_profile_is_used() {
        let other = profile("com.b", "2026-01-01T00:00:00Z");
        assert_eq!(say_at(std::slice::from_ref(&other), RUNNER, 0), None);
        let two = [
            profile("*", "2026-02-01T00:00:00Z"),
            other,
            profile(RUNNER, "2026-03-01T00:00:00Z"),
        ];
        assert!(say_at(&two, RUNNER, 0).unwrap().contains("2026-03-01"));
    }

    #[test]
    fn both_sources_are_read() {
        let v = json!({"result": {"provisioningProfiles": [
            {"name": "App Store CI", "expirationDate": "2027-03-02T10:55:57.000Z"},
            {"name": "iOS Team Provisioning Profile: *",
             "expirationDate": "2027-12-17T01:19:55.000Z"}]}});
        assert_eq!(
            parse_devicectl(&v),
            [profile("*", "2027-12-17T01:19:55.000Z")]
        );
        assert!(parse_devicectl(&json!({})).is_empty());

        let raw = br#"signed..<?xml version="1.0" encoding="UTF-8"?><plist version="1.0"><dict>
            <key>ExpirationDate</key><date>2027-12-17T01:19:55Z</date>
            <key>Entitlements</key><dict>
            <key>application-identifier</key><string>TEAM.com.a.*</string></dict>
            </dict></plist>..signature"#;
        assert_eq!(
            parse_raw(raw),
            Some(profile("com.a.*", "2027-12-17T01:19:55Z"))
        );
        assert_eq!(parse_raw(b"nothing"), None);
        assert_eq!(parse_raw(b"</plist><?xml"), None);
    }
}
