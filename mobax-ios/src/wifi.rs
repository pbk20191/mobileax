//! An iPhone with no cable: Xcode's tools start WDA, the Mac's own tunnel to
//! the phone carries it.
//!
//! usbmuxd does not list an iPhone that is on Wi-Fi alone, and lockdown does
//! not answer over the network. macOS does keep a tunnel to a paired phone
//! (`devicectl` tells its address), and `xcodebuild` starts the WDA already
//! installed on it. WDA is bound to the tunnel's address, so nobody else on
//! the Wi-Fi reaches it. [Wda::start] notes the address in `~/.mobileax`; the
//! other verbs find it there without asking devicectl (0.65 s) each time.

use std::{
    future::Future,
    net::{Ipv6Addr, SocketAddr},
    path::{Path, PathBuf},
    pin::Pin,
    process::Stdio,
    sync::{Arc, Mutex},
    time::Duration,
};

use idevice::{
    pairing_file::PairingFile,
    provider::{IdeviceProvider, UsbmuxdProvider},
    wda::{WdaClient, DEFAULT_WDA_PORT},
    Idevice, IdeviceError,
};
use serde_json::Value;

use crate::{device, expiry, wda};

const LABEL: &str = "mobax-ios-wifi";
const CONNECT_TIMEOUT: Duration = Duration::from_secs(3);
/// Enough for a round trip to a phone that is there (median 35 ms).
const PROBE_TIMEOUT: Duration = Duration::from_secs(1);
/// How much of xcodebuild's output is searched for a reason.
const LOG_TAIL: u64 = 64 * 1024;
const READY_TIMEOUT: Duration = Duration::from_secs(90);
const STOP_TIMEOUT: Duration = Duration::from_secs(8);

/// A paired iPhone as devicectl lists it.
#[derive(Debug, Clone, PartialEq)]
pub struct Phone {
    pub udid: String,
    /// The phone's end of the tunnel, while there is one.
    pub addr: Option<Ipv6Addr>,
    /// On Wi-Fi, not on a cable.
    pub wireless: bool,
}

/// `s` as a tunnel address: a unique local one (fc00::/7), nothing that could
/// lead off this Mac.
fn tunnel_addr(s: &str) -> Option<Ipv6Addr> {
    let a: Ipv6Addr = s.parse().ok()?;
    (a.octets()[0] & 0xfe == 0xfc).then_some(a)
}

/// The paired iPhones in `devicectl list devices -j`. Xcode 27 has them under
/// `properties`; before that they were in three top-level objects.
fn parse_phones(v: &Value) -> Vec<Phone> {
    let one = |d: &Value| {
        let new = &d["properties"];
        let (conn, hw) = if new.is_object() {
            (&new["connection"], &new["hardware"])
        } else {
            (&d["connectionProperties"], &d["hardwareProperties"])
        };
        let str = |v: &Value, keys: &[&str]| {
            keys.iter()
                .find_map(|k| v[*k].as_str())
                .unwrap_or("")
                .to_string()
        };
        let physical = str(hw, &["fidelity", "reality"]) == "physical";
        let ios = str(hw, &["osPlatform", "platform"]) == "iOS";
        if !physical || !ios || str(conn, &["pairingState"]) != "paired" {
            return None;
        }
        let up = str(conn, &["tunnelState", "state"]) == "connected";
        let addr = str(conn, &["tunnelIPAddressString", "tunnelIPAddress"]);
        Some(Phone {
            udid: Some(str(hw, &["udid"])).filter(|u| !u.is_empty())?,
            addr: tunnel_addr(&addr).filter(|_| up),
            wireless: str(conn, &["transportType"]) == "localNetwork",
        })
    };
    v["result"]["devices"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(one)
        .collect()
}

/// The phone with `udid`, or the only one: on Wi-Fi if any is, since a
/// paired phone stays listed when it is away.
fn choose(phones: Vec<Phone>, udid: Option<&str>) -> Result<Phone, String> {
    if let Some(u) = udid {
        return phones.into_iter().find(|p| p.udid == u).ok_or_else(|| {
            format!("{u}: not paired with this Mac (plug it in once and trust it)")
        });
    }
    let (near, away): (Vec<_>, Vec<_>) = phones
        .into_iter()
        .partition(|p| p.wireless || p.addr.is_some());
    let mut from = if near.is_empty() { away } else { near };
    match from.len() {
        0 => Err("no paired iPhone (plug it in once and trust this Mac)".into()),
        1 => Ok(from.remove(0)),
        _ => Err("more than one paired iPhone; pass --udid".into()),
    }
}

/// A directory of our own, removed when dropped.
struct TempDir(PathBuf);

impl TempDir {
    fn new() -> Result<Self, String> {
        let nanos = std::time::SystemTime::now()
            .duration_since(std::time::UNIX_EPOCH)
            .map_or(0, |d| d.as_nanos());
        // The clock ticks in µs on a Mac: two calls can read the same time.
        static NTH: std::sync::atomic::AtomicU32 = std::sync::atomic::AtomicU32::new(0);
        let nth = NTH.fetch_add(1, std::sync::atomic::Ordering::Relaxed);
        let name = format!("mobax-ios-{}-{nanos}-{nth}", std::process::id());
        let dir = std::env::temp_dir().join(name);
        // Fails if it exists: nobody else's directory is taken over.
        #[allow(unused_mut)]
        let mut b = std::fs::DirBuilder::new();
        #[cfg(unix)]
        std::os::unix::fs::DirBuilderExt::mode(&mut b, 0o700);
        b.create(&dir)
            .map_err(|e| format!("{}: {e}", dir.display()))?;
        Ok(Self(dir))
    }
}

impl Drop for TempDir {
    fn drop(&mut self) {
        let _ = std::fs::remove_dir_all(&self.0);
    }
}

/// Runs `xcrun devicectl ARGS` and returns its JSON.
async fn devicectl(args: &[&str]) -> Result<Value, String> {
    if !cfg!(target_os = "macos") {
        return Err("an iPhone over Wi-Fi needs a Mac with Xcode".into());
    }
    let dir = TempDir::new()?;
    let json = dir.0.join("out.json");
    let out = tokio::process::Command::new("xcrun")
        .arg("devicectl")
        .args(args)
        .args(["--timeout", "20", "--quiet", "--json-output"])
        .arg(&json)
        .stdin(Stdio::null())
        .kill_on_drop(true)
        .output()
        .await
        .map_err(|e| format!("xcrun devicectl: {e} (it comes with Xcode)"))?;
    if !out.status.success() {
        let err = String::from_utf8_lossy(&out.stderr);
        let line = err.lines().find(|l| !l.trim().is_empty()).unwrap_or("");
        return Err(format!(
            "devicectl {}: {}",
            args[..2].join(" "),
            line.trim()
        ));
    }
    let bytes = std::fs::read(&json).map_err(|e| format!("devicectl: {e}"))?;
    serde_json::from_slice(&bytes).map_err(|e| format!("devicectl: {e}"))
}

pub async fn phones() -> Result<Vec<Phone>, String> {
    Ok(parse_phones(&devicectl(&["list", "devices"]).await?))
}

/// What to add to "no iPhone attached" when one is on Wi-Fi. `cable`: the
/// verb works over USB alone.
pub async fn hint(cable: bool) -> &'static str {
    match phones().await {
        Ok(all) if all.iter().any(|p| p.wireless) => hint_text(cable),
        _ => "",
    }
}

fn hint_text(cable: bool) -> &'static str {
    if cable {
        "; one is on Wi-Fi, but this needs the cable (`wda --wifi`, `ui`, `tap` … do not)"
    } else {
        "; one is on Wi-Fi: start WDA on it with `mobax-ios wda --wifi`"
    }
}

/// The bundle ids installed on the phone. Asking also brings the tunnel up.
async fn installed(udid: &str) -> Result<Vec<String>, String> {
    let v = devicectl(&["device", "info", "apps", "--device", udid]).await?;
    Ok(v["result"]["apps"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(|a| a["bundleIdentifier"].as_str())
        .map(str::to_string)
        .collect())
}

/// `want` if it is installed, or the only WDA runner.
fn pick_runner(ids: &[String], want: Option<&str>) -> Result<String, String> {
    match want {
        Some(w) if ids.iter().any(|id| id == w) => Ok(w.to_string()),
        Some(w) => Err(format!("{w} is not installed on the iPhone")),
        None => wda::only_runner(&ids.iter().map(String::as_str).collect::<Vec<_>>()),
    }
}

/// What xcodebuild runs: the runner on the phone, bound to `addr`.
fn xctestrun(runner: &str, addr: Ipv6Addr) -> plist::Value {
    let mut t = plist::Dictionary::new();
    t.insert("UseDestinationArtifacts".into(), true.into());
    t.insert("TestHostBundleIdentifier".into(), runner.into());
    t.insert(
        "TestBundleDestinationRelativePath".into(),
        "PlugIns/WebDriverAgentRunner.xctest".into(),
    );
    t.insert("ProductModuleName".into(), "WebDriverAgentRunner".into());
    t.insert("IsUITestBundle".into(), true.into());
    t.insert("IsXCTRunnerHostedTestBundle".into(), true.into());
    // Required, though WDA picks its app itself; Settings is always there.
    t.insert(
        "UITargetAppBundleIdentifier".into(),
        "com.apple.Preferences".into(),
    );
    t.insert(
        "EnvironmentVariables".into(),
        plist::Value::Dictionary(wda::bind_to(&addr.to_string())),
    );
    let mut meta = plist::Dictionary::new();
    meta.insert("FormatVersion".into(), 1.into());
    let mut root = plist::Dictionary::new();
    root.insert("WebDriverAgentRunner".into(), plist::Value::Dictionary(t));
    root.insert(
        "__xctestrun_metadata__".into(),
        plist::Value::Dictionary(meta),
    );
    plist::Value::Dictionary(root)
}

/// Why xcodebuild ended, from its output: its last error line.
fn why(log: &str) -> String {
    log.lines()
        .rev()
        .map(str::trim)
        .find(|l| l.contains("error:") || l.contains("Error Domain"))
        .or_else(|| log.lines().rev().map(str::trim).find(|l| !l.is_empty()))
        .unwrap_or("no output")
        .to_string()
}

pub const ALREADY_UP: &str =
    "WDA is already up on the iPhone; stop it first (Ctrl-C where it runs)";

/// WDA running over Wi-Fi, as long as this lives.
pub struct Wda {
    child: tokio::process::Child,
    dir: TempDir,
    note: Option<(PathBuf, String)>,
    udid: String,
    pub runner: String,
    pub status: Value,
}

impl Wda {
    pub async fn start(udid: Option<&str>, runner: Option<&str>) -> Result<Self, String> {
        let phone = choose(phones().await?, udid)?;
        Self::start_on(&phone.udid, runner).await
    }

    async fn start_on(udid: &str, runner: Option<&str>) -> Result<Self, String> {
        // Also with `runner` given: this is what brings the tunnel up.
        let runner = pick_runner(&installed(udid).await?, runner)?;
        let addr = choose(phones().await?, Some(udid))?.addr.ok_or(
            "the iPhone does not answer over Wi-Fi (is it unlocked, and on this Mac's network?)",
        )?;
        let tunnel = Tunnel { addr };
        let on_usb = match device::provider(Some(udid)).await {
            Ok(usb) => usb.connect(DEFAULT_WDA_PORT).await.is_ok(),
            Err(_) => false,
        };
        if on_usb || tunnel.answers().await {
            return Err(ALREADY_UP.into());
        }
        let dir = TempDir::new()?;
        let run = dir.0.join("wda.xctestrun");
        plist::to_file_xml(&run, &xctestrun(&runner, addr))
            .map_err(|e| format!("xctestrun: {e}"))?;
        let log = std::fs::File::create(dir.0.join("log")).map_err(|e| format!("log: {e}"))?;
        let log2 = log.try_clone().map_err(|e| format!("log: {e}"))?;
        let child = tokio::process::Command::new("xcrun")
            .args(["xcodebuild", "test-without-building", "-xctestrun"])
            .arg(&run)
            .args(["-destination", &format!("id={udid}")])
            .arg("-resultBundlePath")
            .arg(dir.0.join("wda.xcresult"))
            .stdin(Stdio::null())
            .stdout(log)
            .stderr(log2)
            .kill_on_drop(true)
            .spawn()
            .map_err(|e| format!("xcodebuild: {e}"))?;
        let mut up = Self {
            child,
            dir,
            note: None,
            udid: udid.to_string(),
            runner,
            status: Value::Null,
        };
        let client = WdaClient::new(&tunnel);
        tokio::select! {
            r = client.wait_until_ready(READY_TIMEOUT) => match r {
                Ok(s) => up.status = s,
                Err(e) => {
                    let why = up.why();
                    let signed = up.signed().await.map(|s| format!("; {s}"));
                    up.stop().await;
                    return Err(format!(
                        "WDA did not come up over Wi-Fi: {e}; xcodebuild: {why}{}",
                        signed.unwrap_or_default()
                    ));
                }
            },
            _ = up.child.wait() => {
                let signed = up.signed().await.map(|s| format!("; {s}"));
                return Err(format!("xcodebuild: {}{}", up.why(), signed.unwrap_or_default()));
            }
        }
        up.note = note(udid, addr)
            .map_err(|e| eprintln!("other commands will not find this iPhone: {e}"))
            .ok();
        Ok(up)
    }

    /// How long the runner stays signed, if the phone's profiles tell.
    pub async fn signed(&self) -> Option<String> {
        let list = ["device", "profile", "list", "--device", &self.udid];
        let v = devicectl(&list).await.ok()?;
        expiry::say(&expiry::parse_devicectl(&v), &self.runner)
    }

    fn why(&self) -> String {
        use std::io::{Read, Seek, SeekFrom};
        let mut tail = Vec::new();
        if let Ok(mut f) = std::fs::File::open(self.dir.0.join("log")) {
            let len = f.metadata().map_or(0, |m| m.len());
            let _ = f.seek(SeekFrom::Start(len.saturating_sub(LOG_TAIL)));
            let _ = f.read_to_end(&mut tail);
        }
        why(&String::from_utf8_lossy(&tail))
    }

    /// Returns when WDA ends by itself, with the reason.
    pub async fn ended(&mut self) -> String {
        let _ = self.child.wait().await;
        self.why()
    }

    /// Interrupts xcodebuild, which ends the runner, and waits for it.
    pub async fn stop(mut self) {
        if let Some(pid) = self.child.id() {
            let _ = std::process::Command::new("kill")
                .args(["-INT", &pid.to_string()])
                .status();
            if tokio::time::timeout(STOP_TIMEOUT, self.child.wait())
                .await
                .is_err()
            {
                let _ = self.child.kill().await;
            }
        }
    }
}

impl Drop for Wda {
    fn drop(&mut self) {
        // Unless another `wda --wifi` has written its own since.
        if let Some((path, ours)) = &self.note {
            if std::fs::read_to_string(path).is_ok_and(|now| now == *ours) {
                let _ = std::fs::remove_file(path);
            }
        }
    }
}

const NOTE: &str = "ios-wifi-";

fn notes_dir() -> Option<PathBuf> {
    mobax_core::device::home_dir().map(|h| h.join(".mobileax"))
}

/// Writes down where WDA for `udid` is, and our pid.
fn note(udid: &str, addr: Ipv6Addr) -> Result<(PathBuf, String), String> {
    let dir = notes_dir().ok_or("no home directory")?;
    let path = dir.join(format!("{NOTE}{udid}"));
    let text = format!("{addr}\n{}\n", std::process::id());
    std::fs::create_dir_all(&dir)
        .and_then(|()| std::fs::write(&path, &text))
        .map_err(|e| format!("{}: {e}", path.display()))?;
    Ok((path, text))
}

#[derive(Debug, Clone, PartialEq)]
struct Noted {
    udid: String,
    addr: Ipv6Addr,
    pid: u32,
    path: PathBuf,
}

/// The phones noted in `dir`: `udid`'s, or all.
fn noted(dir: &Path, udid: Option<&str>) -> Vec<Noted> {
    let mut all: Vec<_> = std::fs::read_dir(dir)
        .into_iter()
        .flatten()
        .flatten()
        .filter_map(|f| {
            let path = f.path();
            let text = std::fs::read_to_string(&path).ok()?;
            let mut lines = text.lines();
            Some(Noted {
                udid: f.file_name().to_str()?.strip_prefix(NOTE)?.to_string(),
                addr: tunnel_addr(lines.next()?.trim())?,
                pid: lines.next()?.trim().parse().ok()?,
                path,
            })
        })
        .filter(|n| udid.is_none_or(|want| want == n.udid))
        .collect();
    all.sort_by(|a, b| a.udid.cmp(&b.udid));
    all
}

fn alive(pid: u32) -> bool {
    std::process::Command::new("kill")
        .args(["-0", &pid.to_string()])
        .stderr(Stdio::null())
        .status()
        .is_ok_and(|s| s.success())
}

/// Where WDA answers over Wi-Fi: for `udid`, or the only phone. A note left
/// behind by a killed process is removed, so it costs one probe, once.
pub async fn running(udid: Option<&str>) -> Result<Option<(String, Tunnel)>, String> {
    match notes_dir() {
        Some(dir) => running_in(&dir, udid).await,
        None => Ok(None),
    }
}

async fn running_in(dir: &Path, udid: Option<&str>) -> Result<Option<(String, Tunnel)>, String> {
    let mut up = Vec::new();
    for n in noted(dir, udid) {
        let t = Tunnel { addr: n.addr };
        if t.answers().await {
            up.push((n.udid, t));
        } else if !alive(n.pid) {
            let _ = std::fs::remove_file(&n.path);
        }
    }
    match up.len() {
        0 | 1 => Ok(up.pop()),
        _ => Err("WDA runs on more than one iPhone over Wi-Fi; pass --udid".into()),
    }
}

/// Reaches ports on the phone through the Mac's tunnel to it.
#[derive(Debug, Clone)]
pub struct Tunnel {
    addr: Ipv6Addr,
}

impl Tunnel {
    /// Whether something listens on WDA's port, which is bound for WDA alone.
    async fn answers(&self) -> bool {
        let probe = self.connect(DEFAULT_WDA_PORT);
        matches!(tokio::time::timeout(PROBE_TIMEOUT, probe).await, Ok(Ok(_)))
    }
}

type Connecting = Pin<Box<dyn Future<Output = Result<Idevice, IdeviceError>> + Send>>;
type Pairing = Pin<Box<dyn Future<Output = Result<PairingFile, IdeviceError>> + Send>>;

impl IdeviceProvider for Tunnel {
    fn connect(&self, port: u16) -> Connecting {
        let to = SocketAddr::from((self.addr, port));
        Box::pin(async move {
            let s = tokio::time::timeout(CONNECT_TIMEOUT, tokio::net::TcpStream::connect(to))
                .await
                .map_err(|_| std::io::Error::from(std::io::ErrorKind::TimedOut))??;
            Ok(Idevice::new(Box::new(s), LABEL))
        })
    }

    fn label(&self) -> &str {
        LABEL
    }

    fn get_pairing_file(&self) -> Pairing {
        // Lockdown does not answer over the network.
        Box::pin(async { Err(IdeviceError::NotFound) })
    }
}

#[derive(Debug, Clone)]
enum Route {
    Usb(UsbmuxdProvider),
    Wifi(Tunnel),
}

impl Route {
    fn connect(&self, port: u16) -> Connecting {
        match self {
            Route::Usb(p) => p.connect(port),
            Route::Wifi(p) => p.connect(port),
        }
    }
}

/// WDA on one iPhone by whichever way answers: the last one that did, else
/// USB, else Wi-Fi. The phone is settled at the start: when it goes away, no
/// other takes its place. Only opening the connection is tried again, never
/// a request: a tap that went out may have landed.
#[derive(Debug)]
pub struct Either {
    udid: String,
    route: Arc<Mutex<Option<Route>>>,
}

impl Either {
    /// The iPhone on USB, or one with WDA up over Wi-Fi.
    pub async fn find(udid: Option<&str>) -> Result<Self, String> {
        let (udid, route) = match device::provider(udid).await {
            Ok(p) => (p.udid.clone(), Route::Usb(p)),
            Err(e) => {
                let (u, t) = running(udid).await?.ok_or(e)?;
                (u, Route::Wifi(t))
            }
        };
        Ok(Self {
            udid,
            route: Arc::new(Mutex::new(Some(route))),
        })
    }

    /// `udid`, looked for when it is first needed.
    pub fn later(udid: &str) -> Self {
        Self {
            udid: udid.to_string(),
            route: Arc::default(),
        }
    }

    fn usb(&self) -> Option<UsbmuxdProvider> {
        match &*self.route.lock().unwrap() {
            Some(Route::Usb(p)) => Some(p.clone()),
            _ => None,
        }
    }
}

impl IdeviceProvider for Either {
    fn connect(&self, port: u16) -> Connecting {
        let (udid, route) = (self.udid.clone(), self.route.clone());
        Box::pin(async move {
            let last = route.lock().unwrap().clone();
            let first = match last {
                Some(r) => match r.connect(port).await {
                    Ok(c) => return Ok(c),
                    Err(e) => e,
                },
                None => IdeviceError::NotFound,
            };
            let usb = device::provider(Some(&udid)).await.ok().map(Route::Usb);
            let wifi = running(Some(&udid)).await.ok().flatten();
            for r in usb.into_iter().chain(wifi.map(|(_, t)| Route::Wifi(t))) {
                if let Ok(c) = r.connect(port).await {
                    *route.lock().unwrap() = Some(r);
                    return Ok(c);
                }
            }
            Err(first)
        })
    }

    fn label(&self) -> &str {
        "mobax-ios"
    }

    fn get_pairing_file(&self) -> Pairing {
        match self.usb() {
            Some(p) => p.get_pairing_file(),
            None => Box::pin(async { Err(IdeviceError::NotFound) }),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    fn device(udid: &str, conn: Value) -> Value {
        json!({"properties": {"connection": conn,
            "hardware": {"udid": udid, "fidelity": "physical", "osPlatform": "iOS"}}})
    }

    fn list(devices: Vec<Value>) -> Vec<Phone> {
        parse_phones(&json!({"result": {"devices": devices}}))
    }

    fn wifi(addr: &str) -> Value {
        json!({"pairingState": "paired", "state": "connected",
            "transportType": "localNetwork", "tunnelIPAddressString": addr})
    }

    #[test]
    fn a_phone_on_wifi_has_its_tunnel_address() {
        let p = list(vec![device("A", wifi("fd36:9c32:4c2d::1"))]);
        assert_eq!(p[0].udid, "A");
        assert_eq!(p[0].addr, "fd36:9c32:4c2d::1".parse().ok());
        assert!(p[0].wireless);
    }

    /// Xcode before 27.
    #[test]
    fn the_older_json_reads_the_same() {
        let old = json!({"connectionProperties": {"pairingState": "paired",
                "tunnelState": "connected", "transportType": "localNetwork",
                "tunnelIPAddress": "fd00::1"},
            "hardwareProperties": {"udid": "A", "reality": "physical", "platform": "iOS"}});
        assert_eq!(list(vec![old])[0].addr, "fd00::1".parse().ok());
    }

    /// The address is where taps go and WDA listens: only the tunnel's range.
    #[test]
    fn only_a_unique_local_address_is_a_tunnel() {
        for bad in [
            "218.38.137.27",
            "2001:db8::1",
            "fe80::1",
            "::1",
            "::",
            "x",
            "",
        ] {
            assert_eq!(list(vec![device("A", wifi(bad))])[0].addr, None, "{bad}");
        }
        assert!(tunnel_addr("fc00::1").is_some());
    }

    #[test]
    fn a_tunnel_that_is_down_has_no_address() {
        let mut c = wifi("fd00::1");
        c["state"] = "disconnected".into();
        assert_eq!(list(vec![device("A", c)])[0].addr, None);
    }

    #[test]
    fn simulators_watches_and_strangers_are_not_phones() {
        let mut sim = device("S", wifi("fd00::1"));
        sim["properties"]["hardware"]["fidelity"] = "simulated".into();
        let mut watch = device("W", wifi("fd00::1"));
        watch["properties"]["hardware"]["osPlatform"] = "watchOS".into();
        let mut unpaired = wifi("fd00::1");
        unpaired["pairingState"] = "unpaired".into();
        assert!(list(vec![sim, watch, device("U", unpaired), json!({})]).is_empty());
    }

    #[test]
    fn one_phone_is_chosen_and_two_need_a_name() {
        let away = json!({"pairingState": "paired", "state": "disconnected"});
        let a = device("A", wifi("fd00::1"));
        let b = device("B", wifi("fd00::2"));
        assert!(choose(vec![], None).unwrap_err().contains("trust"));
        let one = list(vec![a.clone(), device("C", away)]);
        assert_eq!(choose(one, None).unwrap().udid, "A");
        let two = list(vec![a, b]);
        assert!(choose(two.clone(), None).unwrap_err().contains("--udid"));
        assert_eq!(choose(two.clone(), Some("B")).unwrap().udid, "B");
        assert!(choose(two, Some("X")).is_err());
    }

    /// Without USE_IP, WDA would listen on the Wi-Fi address too.
    #[test]
    fn the_run_file_binds_wda_to_the_tunnel() {
        let v = xctestrun("com.a.xctrunner", "fd00::1".parse().unwrap());
        let t = v.as_dictionary().unwrap()["WebDriverAgentRunner"]
            .as_dictionary()
            .unwrap();
        assert_eq!(
            t["TestHostBundleIdentifier"].as_string(),
            Some("com.a.xctrunner")
        );
        let env = t["EnvironmentVariables"].as_dictionary().unwrap();
        assert_eq!(env["USE_IP"].as_string(), Some("fd00::1"));
    }

    #[test]
    fn the_reason_is_the_last_error_line() {
        let log = "a\nxcodebuild: error: first\n  t = 1s ok\nxcodebuild: error: last\n\n";
        assert_eq!(why(log), "xcodebuild: error: last");
        assert_eq!(why("one\ntwo\n\n"), "two");
        assert_eq!(why(""), "no output");
    }

    /// `--runner` must not skip the look at the phone, nor pass unchecked.
    #[test]
    fn a_named_runner_has_to_be_installed() {
        let ids = [
            "a.WebDriverAgentRunner.xctrunner",
            "b.WebDriverAgentRunner.xctrunner",
        ]
        .map(String::from);
        assert_eq!(pick_runner(&ids, Some(&ids[1])).unwrap(), ids[1]);
        assert!(pick_runner(&ids, Some("c"))
            .unwrap_err()
            .contains("not installed"));
        assert!(pick_runner(&ids, None).unwrap_err().contains("--runner"));
        assert_eq!(pick_runner(&ids[..1], None).unwrap(), ids[0]);
    }

    #[test]
    fn the_hint_sends_only_cable_verbs_to_the_cable() {
        assert!(hint_text(true).contains("needs the cable"));
        assert!(!hint_text(false).contains("cable"));
    }

    #[test]
    fn notes_are_read_back_and_bad_ones_skipped() {
        let dir = TempDir::new().unwrap();
        std::fs::write(dir.0.join("ios-wifi-A"), "fd00::1\n7\n").unwrap();
        std::fs::write(dir.0.join("ios-wifi-B"), "218.38.137.27\n7\n").unwrap();
        std::fs::write(dir.0.join("current"), "fd00::2\n7\n").unwrap();
        let a = noted(&dir.0, None);
        assert_eq!(a.len(), 1);
        assert_eq!((a[0].udid.as_str(), a[0].pid), ("A", 7));
        assert_eq!(noted(&dir.0, Some("A")), a);
        assert!(noted(&dir.0, Some("B")).is_empty());
        assert!(noted(&dir.0.join("none"), None).is_empty());
    }

    /// A killed `wda --wifi` leaves its note; it must not slow every command
    /// for good. One whose owner lives stays: Wi-Fi may only have blinked.
    #[tokio::test]
    async fn a_dead_owners_note_is_removed() {
        let dir = TempDir::new().unwrap();
        let mut gone = std::process::Command::new("true").spawn().unwrap();
        gone.wait().unwrap();
        let (dead, live) = (dir.0.join("ios-wifi-A"), dir.0.join("ios-wifi-B"));
        std::fs::write(&dead, format!("fd00::1\n{}\n", gone.id())).unwrap();
        std::fs::write(&live, format!("fd00::1\n{}\n", std::process::id())).unwrap();
        assert!(running_in(&dir.0, None).await.unwrap().is_none());
        assert!(!dead.exists());
        assert!(live.exists());
    }
}
