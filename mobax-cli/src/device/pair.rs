// `mobax pair`: a phone over Wi-Fi with no cable (Android 11+ wireless
// debugging). adb does the pairing and, from then on, connects to the phone
// by itself whenever it announces itself on the network; this wraps the one
// time a person is needed: a QR code to scan, or the six digits to copy.

use std::io::{self, IsTerminal, Read, Write};
use std::process::{Command, Stdio};
use std::thread;
use std::time::{Duration, Instant};

use mobax_core::adb_server::{self, Service, TLS_CONNECT};

use super::daemon::{adb, adb_program};

const TLS_PAIRING: &str = "_adb-tls-pairing._tcp";
/// How long a paired phone gets to connect.
const CONNECT_WAIT: Duration = Duration::from_secs(10);
/// When to stop leaving that to adb and ask for the phone by name.
const CONNECT_NUDGE: Duration = Duration::from_secs(3);

const BY_CODE: &str = "on the phone, Developer options > Wireless debugging > \
    \"Pair device with pairing code\", then `mobax pair CODE` while the code shows";

/// `mobax pair [CODE [IP:PORT]]`
pub(crate) fn parse(rest: &[&str]) -> Result<(Option<String>, Option<String>), String> {
    let (code, addr) = match rest {
        [] => return Ok((None, None)),
        [code] => (*code, None),
        [code, addr] => (*code, Some(*addr)),
        _ => return Err("usage: mobax pair [CODE [IP:PORT]]".into()),
    };
    if code.len() != 6 || !code.bytes().all(|b| b.is_ascii_digit()) {
        return Err(format!("pair: {code:?} is not the 6-digit code the phone shows (usage: mobax pair [CODE [IP:PORT]])"));
    }
    if let Some(a) = addr {
        let ok = a.rsplit_once(':').is_some_and(|(h, p)| !h.is_empty() && !h.starts_with('-') && p.parse::<u16>().is_ok());
        if !ok {
            return Err(format!("pair: {a:?} is not the IP:PORT shown with the code"));
        }
    }
    Ok((Some(code.to_string()), addr.map(str::to_string)))
}

pub(crate) fn run(code: Option<&str>, addr: Option<&str>) -> io::Result<()> {
    if code.is_none() && !io::stdout().is_terminal() {
        return Err(io::Error::other(format!(
            "pair: the QR code needs a terminal. Ask the person with the phone to run `mobax pair` in one, or: {BY_CODE}")));
    }
    // Discovery lives in the adb server.
    adb(None, &["start-server"])?;
    let mut tried = addr.map(str::to_string);
    let before = adb_server::attached_serials().unwrap_or_default();
    let said = match code {
        Some(code) => {
            let addr = match addr {
                Some(a) => a.to_string(),
                None => find_pairing()?,
            };
            let r = adb(None, &["pair", &addr, code])?;
            tried = Some(addr);
            format!("{}\n{}", r.stdout, r.stderr)
        }
        None => scan_qr()?,
    };
    // adb can exit 0 on a wrong code: only its words tell.
    let Some(guid) = paired(&said) else {
        // The phone shows its pairing screen until it is done.
        let at = tried.or_else(|| pick_pairing(&adb_server::mdns_services()).ok());
        if let Some(why) = at.and_then(|a| unreachable(&a)) {
            return Err(io::Error::other(why));
        }
        if code.is_none() {
            // adb's own reason went to the terminal (its stderr).
            return Err(io::Error::other(format!("pair: not paired. Run it again, or: {BY_CODE}")));
        }
        let why = said.lines().map(str::trim).rfind(|l| !l.is_empty()).unwrap_or("adb said nothing");
        return Err(io::Error::other(format!("pair: {why}")));
    };
    let serial = wait_connected(guid.as_deref(), &before)?;
    crate::errln!("paired, connected: {serial}\nNext: `mobax use`. From now on the phone connects by itself while \
        wireless debugging is on and both are on the same Wi-Fi.");
    Ok(())
}

/// `adb pair --qr`, shown as it prints and kept to read the result from.
fn scan_qr() -> io::Result<String> {
    let help = adb(None, &["help"])?;
    if !(help.stdout.contains("--qr") || help.stderr.contains("--qr")) {
        return Err(io::Error::other(format!("pair: this adb can't show a QR code (update platform-tools). Or: {BY_CODE}")));
    }
    let mut child = Command::new(adb_program()).args(["pair", "--qr"])
        .stdin(Stdio::null()).stdout(Stdio::piped()).spawn()?;
    let mut from = child.stdout.take().ok_or_else(|| io::Error::other("pair: no output from adb"))?;
    let (mut said, mut buf) = (Vec::new(), [0u8; 4096]);
    loop {
        let n = from.read(&mut buf)?;
        if n == 0 { break; }
        let mut out = io::stdout();
        out.write_all(&buf[..n])?;
        out.flush()?;
        said.extend_from_slice(&buf[..n]);
    }
    child.wait()?;
    Ok(String::from_utf8_lossy(&said).into_owned())
}

/// Where the phone showing a code listens; it announces it while it does.
fn find_pairing() -> io::Result<String> {
    let deadline = Instant::now() + Duration::from_secs(3);
    loop {
        match pick_pairing(&adb_server::mdns_services()) {
            Err(_) if Instant::now() < deadline => thread::sleep(Duration::from_millis(200)),
            r => return r.map_err(io::Error::other),
        }
    }
}

fn pick_pairing(services: &[Service]) -> Result<String, String> {
    let mut at: Vec<&str> = services.iter().filter(|s| s.kind == TLS_PAIRING).map(|s| s.addr.as_str()).collect();
    at.sort_unstable();
    at.dedup();
    match at[..] {
        [one] => Ok(one.to_string()),
        [] => Err("pair: no phone here is showing a pairing code. Keep the code on its screen, on the same Wi-Fi, \
            or add the IP:PORT shown with it: `mobax pair CODE IP:PORT`".into()),
        _ => Err(format!("pair: {} phones are showing a pairing code; add the IP:PORT shown with yours: \
            `mobax pair CODE IP:PORT`", at.len())),
    }
}

/// Why pairing failed when the phone's address doesn't answer, which adb
/// reports as a "protocol fault". Discovery can work where connecting
/// doesn't. A refused connection did reach the phone.
fn unreachable(addr: &str) -> Option<String> {
    let at: std::net::SocketAddr = addr.parse().ok()?;
    match std::net::TcpStream::connect_timeout(&at, Duration::from_secs(2)) {
        Err(e) if e.kind() != io::ErrorKind::ConnectionRefused => Some(format!(
            "pair: this computer can't reach the phone at {addr} ({e}). If it is on a cable and Wi-Fi at once, \
             it may be using the cable: unplug that, or put Wi-Fi first. Otherwise the Wi-Fi may keep its \
             devices apart (guest networks do).")),
        _ => None,
    }
}

/// Whether adb says it paired, and the phone's name if it gives one:
/// `Successfully paired to 192.168.0.7:41235 [guid=adb-R3CY-QwErTy]`.
fn paired(said: &str) -> Option<Option<String>> {
    let line = said.lines().find(|l| l.trim_start().starts_with("Successfully paired"))?;
    let guid = line.split_once("guid=").map(|(_, g)| g.trim().trim_end_matches(']').to_string());
    Some(guid.filter(|g| adb_server::is_phone_name(g)))
}

/// The serial of the phone just paired once it is attached.
fn connected<'a>(guid: Option<&str>, before: &[String], now: &'a [String]) -> Option<&'a String> {
    now.iter().find(|s| match guid {
        Some(g) => s.starts_with(g) && s.ends_with(TLS_CONNECT),
        None => s.ends_with(TLS_CONNECT) && !before.contains(s),
    })
}

fn wait_connected(guid: Option<&str>, before: &[String]) -> io::Result<String> {
    let start = Instant::now();
    let mut nudged = false;
    while start.elapsed() < CONNECT_WAIT {
        let now = adb_server::attached_serials().unwrap_or_default();
        if let Some(s) = connected(guid, before, &now) {
            return Ok(s.clone());
        }
        if let (false, Some(g), true) = (nudged, guid, start.elapsed() > CONNECT_NUDGE) {
            nudged = true;
            let _ = adb(None, &["connect", &format!("{g}.{TLS_CONNECT}")]);
        }
        thread::sleep(Duration::from_millis(200));
    }
    Err(io::Error::other("pair: paired, but the phone has not connected. Check that wireless debugging is still on \
        and that both are on the same Wi-Fi, then `mobax use`; or `adb connect IP:PORT` with the address on the \
        phone's Wireless debugging screen"))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn a_code_is_six_digits_and_an_address_has_a_port() {
        assert_eq!(parse(&[]), Ok((None, None)));
        assert_eq!(parse(&["012345"]), Ok((Some("012345".into()), None)));
        assert_eq!(parse(&["012345", "192.168.0.7:41235"]), Ok((Some("012345".into()), Some("192.168.0.7:41235".into()))));
        for bad in [&["12345"][..], &["12345a"], &["--qr"], &["192.168.0.7:41235"], &["012345", "192.168.0.7"],
                    &["012345", "-x:1"], &["012345", "a:1", "b"]] {
            assert!(parse(bad).is_err(), "{bad:?}");
        }
    }

    fn service(kind: &str, addr: &str) -> Service {
        Service { name: "adb-A-b".into(), kind: kind.into(), addr: addr.into() }
    }

    #[test]
    fn the_one_phone_showing_a_code_is_found_and_two_are_not_guessed() {
        let a = service(TLS_PAIRING, "192.168.0.7:41235");
        let b = service(TLS_PAIRING, "192.168.0.8:40001");
        let on = service(TLS_CONNECT, "192.168.0.7:40787");
        assert_eq!(pick_pairing(&[on, a]).as_deref(), Ok("192.168.0.7:41235"));
        let a = service(TLS_PAIRING, "192.168.0.7:41235");
        assert!(pick_pairing(&[a, b]).unwrap_err().contains("IP:PORT"));
        assert!(pick_pairing(&[]).unwrap_err().contains("same Wi-Fi"));
    }

    #[test]
    fn a_refusal_is_not_an_unreachable_phone() {
        // Bound, then closed: nothing listens there.
        let at = std::net::TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap();
        assert_eq!(unreachable(&at.to_string()), None);
        // 240.0.0.0/4 is reserved: no route, or no answer.
        assert!(unreachable("240.0.0.1:9").unwrap().contains("240.0.0.1:9"));
    }

    #[test]
    fn only_adbs_words_mean_paired() {
        assert_eq!(paired("Successfully paired to 192.168.0.7:41235 [guid=adb-R3CY-QwErTy]\n"), Some(Some("adb-R3CY-QwErTy".into())));
        assert_eq!(paired("Successfully paired\n"), Some(None));
        assert_eq!(paired("Failed: Successfully paired but server returned unknown response=x\n"), None);
        assert_eq!(paired("Successfully paired to 1.2.3.4:5 [guid=adb-SN_1-QwErTy]\n"), Some(Some("adb-SN_1-QwErTy".into())));
        assert_eq!(paired("Failed: Wrong password or connection was dropped.\n"), None);
    }

    #[test]
    fn the_paired_phone_is_told_from_the_others() {
        let v = |a: &[&str]| a.iter().map(|s| s.to_string()).collect::<Vec<_>>();
        let (old, new) = ("adb-OLD-x._adb-tls-connect._tcp", "adb-NEW-y._adb-tls-connect._tcp");
        let now = v(&["emulator-5554", old, new]);
        assert_eq!(connected(Some("adb-NEW-y"), &[], &now).unwrap(), new);
        // Paired again while already connected.
        assert_eq!(connected(Some("adb-OLD-x"), &v(&[old]), &now).unwrap(), old);
        assert_eq!(connected(None, &v(&[old]), &now).unwrap(), new);
        assert_eq!(connected(Some("adb-GONE-z"), &[], &now), None);
    }
}
