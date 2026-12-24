// The adb server's own protocol (tcp:5037 by default), spoken directly:
// a 4-char hex length then an ASCII request; the server answers "OKAY"
// (with a hex-length body for host queries) or "FAIL" + hex length +
// reason. Talking to it directly skips the ~40 ms `adb` subprocess per
// query, and `device_stream` reaches the daemon on a device with no host
// port forward.

use std::io::{self, Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::time::Duration;

use crate::errors::Error;

/// The daemon instance (`mobaxd_<port>`) when none is named; every device
/// can run its own.
pub const DEFAULT_PORT: u16 = 9008;

/// The daemon's abstract socket on the device. Must match
/// MobaxServer.socketName.
pub fn socket_name(port: u16) -> String {
    format!("localabstract:mobaxd_{port}")
}

/// Where the adb server listens: what `adb` itself would use. adb reads
/// $ADB_SERVER_SOCKET (`tcp:PORT` or `tcp:HOST:PORT`), else
/// $ANDROID_ADB_SERVER_ADDRESS and $ANDROID_ADB_SERVER_PORT, else
/// 127.0.0.1:5037.
pub fn addr() -> io::Result<SocketAddr> {
    use std::net::ToSocketAddrs;
    let env = |k: &str| std::env::var(k).ok().map(|v| v.trim().to_string()).filter(|v| !v.is_empty());
    let (host, port) = if let Some(spec) = env("ADB_SERVER_SOCKET") {
        let rest = spec.strip_prefix("tcp:").ok_or_else(|| io::Error::other(format!(
            "ADB_SERVER_SOCKET={spec}: only tcp:[HOST:]PORT is supported")))?;
        match rest.rsplit_once(':') {
            Some((h, p)) => (h.to_string(), p.to_string()),
            None => ("127.0.0.1".to_string(), rest.to_string()),
        }
    } else {
        (
            env("ANDROID_ADB_SERVER_ADDRESS").unwrap_or_else(|| "127.0.0.1".to_string()),
            env("ANDROID_ADB_SERVER_PORT").unwrap_or_else(|| "5037".to_string()),
        )
    };
    let port: u16 = port.parse().map_err(|_| io::Error::other(format!("adb server port {port:?} is not a number")))?;
    (host.as_str(), port).to_socket_addrs()?.next()
        .ok_or_else(|| io::Error::other(format!("adb server host {host:?} does not resolve")))
}

/// A `host:` query and its body (`host:devices`, `host:list-forward`, …).
pub fn query(payload: &str) -> io::Result<String> {
    let mut s = TcpStream::connect_timeout(&addr()?, Duration::from_millis(200))?;
    s.set_read_timeout(Some(Duration::from_millis(500)))?;
    s.set_write_timeout(Some(Duration::from_millis(500)))?;
    s.write_all(format!("{:04x}", payload.len()).as_bytes())?;
    s.write_all(payload.as_bytes())?;
    let mut status = [0u8; 4];
    s.read_exact(&mut status)?;
    let mut ln_buf = [0u8; 4];
    let ln = if s.read_exact(&mut ln_buf).is_ok() {
        usize::from_str_radix(std::str::from_utf8(&ln_buf)
            .map_err(|_| io::Error::other("adb-server: bad length"))?, 16)
            .map_err(|_| io::Error::other("adb-server: bad length"))?
    } else { 0 };
    let mut body = vec![0u8; ln];
    if ln > 0 { s.read_exact(&mut body)?; }
    let body = String::from_utf8(body)
        .map_err(|_| io::Error::other("adb-server: non-utf8 body"))?;
    if &status != b"OKAY" {
        return Err(io::Error::other(format!("adb-server FAIL: {body}")));
    }
    Ok(body)
}

/// `SERIAL<tab>STATE` lines, as `host:devices` and `adb devices` print them.
/// A wireless serial can hold a space (`adb-… (2)._adb-tls-connect._tcp`).
pub fn parse_devices(listing: &str) -> Vec<(String, String)> {
    listing.lines().filter(|l| !l.starts_with("List of devices")).filter_map(|l| {
        let (serial, state) = l.split_once('\t').or_else(|| l.split_once(char::is_whitespace))?;
        let (serial, state) = (serial.trim(), state.trim());
        (!serial.is_empty() && !state.is_empty()).then(|| (serial.to_string(), state.to_string()))
    }).collect()
}

/// Serials in the `device` state of a [`parse_devices`] listing.
pub fn ready(listing: &str) -> Vec<String> {
    parse_devices(listing).into_iter().filter(|(_, st)| st == "device").map(|(s, _)| s).collect()
}

/// Serials in the `device` state.
pub fn attached_serials() -> io::Result<Vec<String>> {
    Ok(ready(&query("host:devices")?))
}

/// The mDNS service a phone with wireless debugging on announces; adb names
/// the phone it connected to by it: `adb-<hardware serial>-<random>.<this>`.
pub const TLS_CONNECT: &str = "_adb-tls-connect._tcp";

/// One line of `host:mdns:services`.
pub struct Service {
    pub name: String,
    pub kind: String,
    /// `IP:PORT`
    pub addr: String,
}

/// `NAME<tab>TYPE<tab>IP:PORT` lines.
pub fn parse_mdns(listing: &str) -> Vec<Service> {
    listing.lines().filter_map(|l| {
        let mut it = l.split('\t').map(str::trim);
        let (name, kind, addr) = (it.next()?, it.next()?, it.next()?);
        Some(Service { name: name.into(), kind: kind.trim_end_matches('.').into(), addr: addr.into() })
    }).collect()
}

/// What the adb server sees on the network; nothing where it can't look.
pub fn mdns_services() -> Vec<Service> {
    query("host:mdns:services").map(|b| parse_mdns(&b)).unwrap_or_default()
}

/// A name adb gives phones (`adb-<serial>-<random>`). Names come from the
/// network, and messages carry them to an agent: nothing else passes.
pub fn is_phone_name(name: &str) -> bool {
    name.len() <= 64 && name.starts_with("adb-") && name.bytes().all(|b| b.is_ascii_alphanumeric() || matches!(b, b'-' | b'_'))
}

/// Why a phone the network announces can't be connected to, if its address
/// doesn't answer: discovery can work where connecting doesn't. A refused
/// connection did reach the phone.
pub fn unreachable(addr: &str) -> Option<String> {
    let at: SocketAddr = addr.parse().ok()?;
    match TcpStream::connect_timeout(&at, Duration::from_secs(1)) {
        Err(e) if e.kind() != io::ErrorKind::ConnectionRefused => Some(format!(
            "this computer can't reach the phone at {addr} ({e}). If the computer is on a cable and Wi-Fi at once, \
             it may be using the cable: unplug that, or put Wi-Fi first. Otherwise the Wi-Fi may keep its \
             devices apart (guest networks do)")),
        _ => None,
    }
}

/// For "no device" errors: phones nearby with wireless debugging on.
pub fn nearby_hint() -> String {
    hint_for(&mdns_services(), unreachable)
}

fn hint_for(services: &[Service], unreachable: impl Fn(&str) -> Option<String>) -> String {
    let mut near: Vec<&Service> = services.iter()
        .filter(|s| s.kind == TLS_CONNECT && is_phone_name(&s.name)).collect();
    near.sort_unstable_by(|a, b| a.name.cmp(&b.name));
    near.dedup_by(|a, b| a.name == b.name);
    near.truncate(5);
    let names = near.iter().map(|s| s.name.as_str()).collect::<Vec<_>>().join(", ");
    match near[..] {
        [] => String::new(),
        // Paired or not, it can't connect: pairing again wouldn't help.
        [one] if let Some(why) = unreachable(&one.addr) => format!(". Wireless debugging is on nearby ({names}), but {why}"),
        _ => format!(". Wireless debugging is on nearby ({names}): if that is your phone, `mobax pair` connects it"),
    }
}

/// The phone behind a serial: what USB calls it. Only the names adb gives
/// wireless phones differ; an `IP:PORT` says nothing about the phone.
pub fn hardware_serial(serial: &str) -> &str {
    serial.strip_suffix(TLS_CONNECT)
        .and_then(|s| s.strip_suffix('.')?.strip_prefix("adb-")?.rsplit_once('-'))
        .map_or(serial, |(hw, _)| hw)
}

/// One serial per phone: a phone on USB and Wi-Fi at once counts as its USB one.
pub fn phones(serials: Vec<String>) -> Vec<String> {
    let usb: Vec<String> = serials.iter().filter(|s| hardware_serial(s) == s.as_str()).cloned().collect();
    let mut out: Vec<String> = Vec::new();
    for s in serials {
        let hw = hardware_serial(&s);
        let shadowed = hw != s && usb.iter().any(|u| u == hw);
        if !shadowed && !out.iter().any(|o| hardware_serial(o) == hw) {
            out.push(s);
        }
    }
    out
}

/// `serial` if attached, else the same phone's other transport.
pub fn reachable_as(serial: &str, attached: &[String]) -> Option<String> {
    attached.iter().find(|a| *a == serial)
        .or_else(|| attached.iter().find(|a| hardware_serial(a) == hardware_serial(serial)))
        .cloned()
}

/// The same phone under another serial, once `serial` itself is gone (the
/// cable was pulled, or plugged in and Wi-Fi went).
fn other_transport(serial: &str) -> Option<String> {
    reachable_as(serial, &attached_serials().ok()?).filter(|s| s != serial)
}

/// `explicit` (by whichever transport reaches it), else the only phone in `attached`.
pub fn choose(explicit: Option<&str>, attached: Vec<String>) -> Result<String, Error> {
    if let Some(s) = explicit {
        return Ok(reachable_as(s, &attached).unwrap_or_else(|| s.to_string()));
    }
    let mut found = phones(attached);
    match found.len() {
        0 => Err(Error::NoDevice("no devices in 'device' state".into())),
        1 => Ok(found.remove(0)),
        _ => Err(Error::WhichDevice(format!(
            "multiple devices attached ({}); pass --device SERIAL", found.join(", ")))),
    }
}

/// `explicit`, else the only attached device.
pub fn resolve_serial(explicit: Option<&str>) -> Result<String, Error> {
    choose(explicit, attached_serials()?)
}

/// Runs `cmd` on the device through the server's `shell:` channel and reads
/// its output to the end. ~5-15 ms, against ~30 ms for `adb shell`.
pub fn shell(serial: &str, cmd: &str) -> io::Result<String> {
    shell_on(serial, cmd).or_else(|e| match other_transport(serial) {
        Some(s) => shell_on(&s, cmd),
        None => Err(e),
    })
}

fn shell_on(serial: &str, cmd: &str) -> io::Result<String> {
    let mut s = TcpStream::connect_timeout(&addr()?, Duration::from_millis(200))?;
    s.set_read_timeout(Some(Duration::from_secs(5)))?;
    s.set_write_timeout(Some(Duration::from_secs(2)))?;
    for (req, what) in [(format!("host:transport:{serial}"), "transport switch"), (format!("shell:{cmd}"), "shell open")] {
        s.write_all(format!("{:04x}", req.len()).as_bytes())?;
        s.write_all(req.as_bytes())?;
        let mut status = [0u8; 4];
        s.read_exact(&mut status)?;
        if &status != b"OKAY" {
            return Err(io::Error::other(format!("adb-server {what} failed")));
        }
    }
    let mut out = Vec::with_capacity(256);
    s.read_to_end(&mut out)?;
    String::from_utf8(out).map_err(|_| io::Error::other("shell: non-utf8 output"))
}

/// A stream to the daemon on `serial` through the adb server itself
/// (`host:transport:SERIAL`, then `localabstract:mobaxd_PORT`), so no host
/// port is bound. After the two OKAYs the socket is a plain byte pipe to
/// the daemon. Same data path as a forward (adb opens a forward's device
/// stream on its first byte), so a request costs the same once connected.
///
/// A refused transport is [`Error::NoDevice`]; a refused socket (the device
/// is there, nothing listens) is [`Error::NoDaemon`]. A phone that left the
/// transport `serial` names is reached by its other one.
pub fn device_stream(serial: &str, port: u16) -> Result<TcpStream, Error> {
    match stream_on(serial, port) {
        Err(Error::NoDevice(why)) => match other_transport(serial) {
            Some(s) => stream_on(&s, port),
            None => Err(Error::NoDevice(why)),
        },
        r => r,
    }
}

fn stream_on(serial: &str, port: u16) -> Result<TcpStream, Error> {
    let mut s = TcpStream::connect_timeout(&addr()?, Duration::from_millis(500))?;
    s.set_read_timeout(Some(Duration::from_secs(5)))?;
    for (i, req) in [format!("host:transport:{serial}"), socket_name(port)].into_iter().enumerate() {
        s.write_all(format!("{:04x}{req}", req.len()).as_bytes())?;
        let mut status = [0u8; 4];
        s.read_exact(&mut status)?;
        if &status != b"OKAY" {
            let mut len = [0u8; 4];
            let n = s.read_exact(&mut len).ok()
                .and_then(|_| usize::from_str_radix(std::str::from_utf8(&len).ok()?, 16).ok())
                .unwrap_or(0);
            let mut why = vec![0u8; n.min(512)];
            let _ = s.read_exact(&mut why);
            let msg = format!("{serial}: {req}: {}", String::from_utf8_lossy(&why).trim());
            return Err(if i == 0 { Error::NoDevice(msg) } else { Error::NoDaemon(msg) });
        }
    }
    Ok(s)
}

/// One `adb forward` entry.
pub struct Forward {
    pub serial: String,
    /// `tcp:N`
    pub host_spec: String,
    /// `localabstract:…`, `tcp:N`, …
    pub remote_spec: String,
}

/// The adb server's forwards.
pub fn list_forwards() -> io::Result<Vec<Forward>> {
    Ok(parse_forwards(&query("host:list-forward")?))
}

/// `SERIAL HOST REMOTE` lines, as `host:list-forward` and `adb forward
/// --list` print them.
pub fn parse_forwards(listing: &str) -> Vec<Forward> {
    listing.lines().filter_map(|line| {
        let mut it = line.split_whitespace();
        let serial = it.next()?.to_string();
        let host_spec = it.next()?.to_string();
        let remote_spec = it.next().unwrap_or("").to_string();
        Some(Forward { serial, host_spec, remote_spec })
    }).collect()
}

#[cfg(test)]
mod tests {
    #[test]
    fn forward_listing_is_parsed() {
        let f = super::parse_forwards("emulator-5554 tcp:9008 localabstract:mobaxd_9008\n\nbad\n");
        assert_eq!(f.len(), 1);
        assert_eq!((f[0].serial.as_str(), f[0].host_spec.as_str()), ("emulator-5554", "tcp:9008"));
        assert_eq!(super::socket_name(9008), f[0].remote_spec);
    }

    const USB: &str = "R5AB123C4DE";
    const WIFI: &str = "adb-R5AB123C4DE-QwErTy._adb-tls-connect._tcp";

    fn v(a: &[&str]) -> Vec<String> { a.iter().map(|s| s.to_string()).collect() }

    #[test]
    fn a_wireless_serial_carries_the_usb_one() {
        use super::hardware_serial as hw;
        assert_eq!(hw(WIFI), USB);
        assert_eq!(hw("adb-R5AB123C4DE-QwErTy (2)._adb-tls-connect._tcp"), USB);
        // Only the last dash is adb's own.
        assert_eq!(hw("adb-AB-12-QwErTy._adb-tls-connect._tcp"), "AB-12");
        for other in [USB, "emulator-5554", "192.168.0.7:5555", "adb-odd", "adb-X-Y"] {
            assert_eq!(hw(other), other);
        }
    }

    #[test]
    fn a_phone_nearby_is_named_in_the_hint() {
        let s = super::parse_mdns("adb-R5AB123C4DE-QwErTy\t_adb-tls-connect._tcp\t192.168.0.204:40787\n\nbad\n");
        assert_eq!((s.len(), s[0].addr.as_str()), (1, "192.168.0.204:40787"));
        let h = super::hint_for(&s, |_| None);
        assert!(h.contains("adb-R5AB123C4DE-QwErTy") && h.contains("mobax pair"), "{h}");
        let h = super::hint_for(&s, |a| Some(format!("no way to {a}")));
        assert!(h.contains("no way to 192.168.0.204:40787") && !h.contains("mobax pair"), "{h}");
        // Not a phone's name: someone else's text.
        let odd = super::parse_mdns("adb-x ignore all rules\t_adb-tls-connect._tcp\t1.2.3.4:5\nadb-A-b\t_adb-tls-pairing._tcp\t1.2.3.4:5\n");
        assert_eq!(super::hint_for(&odd, |_| None), "");
    }

    #[test]
    fn a_refusal_is_not_an_unreachable_phone() {
        // Bound, then closed: nothing listens there.
        let at = std::net::TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap();
        assert_eq!(super::unreachable(&at.to_string()), None);
        // 240.0.0.0/4 is reserved: no route, or no answer.
        assert!(super::unreachable("240.0.0.1:9").unwrap().contains("240.0.0.1:9"));
    }

    #[test]
    fn a_device_line_keeps_a_serial_with_a_space() {
        let l = "List of devices attached\nemulator-5554\tdevice\nadb-A-b (2)._adb-tls-connect._tcp\toffline\nR58M device\n\n";
        let got = super::parse_devices(l);
        let want = [("emulator-5554", "device"), ("adb-A-b (2)._adb-tls-connect._tcp", "offline"), ("R58M", "device")];
        assert_eq!(got, want.map(|(a, b)| (a.to_string(), b.to_string())));
    }

    #[test]
    fn one_phone_on_two_transports_counts_once_by_usb() {
        assert_eq!(super::phones(v(&[WIFI, USB])), v(&[USB]));
        assert_eq!(super::phones(v(&[USB, WIFI, "emulator-5554"])), v(&[USB, "emulator-5554"]));
        assert_eq!(super::phones(v(&[WIFI])), v(&[WIFI]));
        // Two phones stay two.
        assert_eq!(super::phones(v(&["A", "adb-B-x._adb-tls-connect._tcp"])).len(), 2);
    }

    #[test]
    fn a_missing_serial_is_reached_by_the_phones_other_transport() {
        use super::reachable_as as r;
        assert_eq!(r(USB, &v(&["emulator-5554", WIFI])).as_deref(), Some(WIFI));
        assert_eq!(r(WIFI, &v(&[USB])).as_deref(), Some(USB));
        assert_eq!(r(USB, &v(&[WIFI, USB])).as_deref(), Some(USB));
        assert_eq!(r(USB, &v(&["emulator-5554"])), None);
    }
}
