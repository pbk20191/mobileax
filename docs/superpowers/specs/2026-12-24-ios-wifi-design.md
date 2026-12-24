# iPhone over Wi-Fi: `mobax-ios wda --wifi`

Status: approved 2026-12-24.

## Why

The goal is the same as for Android's `mobax pair`: no cable while working.
`mobax-ios` reaches an iPhone only through usbmuxd, which does not list an
iPhone that is on Wi-Fi alone.

## What was measured

iPhone 11, iOS 18.5, no cable, 2026-12-24 (a throwaway spike):

| Question | Result |
|---|---|
| lockdown over TCP (tunnel or Wi-Fi address) | port 62078 opens, then "device socket io failed" |
| `xcodebuild test-without-building` on the installed WDA | WDA answers in 5–9 s; Xcode's window need not be open |
| `/status` round trip, Wi-Fi address | median 35 ms, max 116 ms |
| `ui`, home screen, through the tunnel | median 0.53 s, max 0.72 s; 84 reads in 5 min, no error |
| `ui`, a Settings page of 20 rows | about 0.9 s |
| open, swipe, screenshot, home | all work |
| WDA started with no address given | anyone on the Wi-Fi can reach port 8100, with no authentication |
| `USE_IP` = the tunnel address | 8100 and 9100 (video) open on the tunnel, closed on the Wi-Fi address |
| `xcodebuild` killed with SIGKILL | WDA gone within 1 s |
| `devicectl list devices -j` | 0.65 s |
| resolving `UDID.coredevice.local` | also returned a public address from the ISP's DNS |

## Goals

- Start WDA and drive the iPhone with no cable, from the CLI and from MCP.
- WDA is never reachable from the rest of the network, on Wi-Fi or USB.

## Non-goals

- `apps`, `install`, `logs`, `info`, `ddi`, `ax` over Wi-Fi: they use
  lockdown. They say "needs USB".
- First trust and installing WDA without a cable.
- Restarting WDA by itself when Wi-Fi drops.
- Windows and Linux: this needs Xcode's tools.

## Approaches

- **A. `xcodebuild` starts WDA, the system's tunnel carries it (chosen).**
  Measured to work; no admin rights. Needs Xcode on the Mac.
- **B. Our own tunnel** (idevice `remote_pairing`). No Xcode, but a new
  pairing with the phone and much more code; not tried.
- **C. Finder's "Show this iPhone when on Wi-Fi"**, to get the phone into
  usbmuxd. Not tried; the user has to change a setting per phone.

## Behaviour

```
$ mobax-ios wda --wifi
WDA 17.3.2 up over Wi-Fi in 6.1s (com.example.WebDriverAgentRunner.xctrunner); Ctrl-C stops it

$ mobax-ios list
00008030-…	iphone	Wifi
```

**Starting.** `wda --wifi` takes the phone from `--udid`, else the only
paired iPhone whose tunnel is up. It finds the runner with
`devicectl device info apps` (`--runner` overrides), writes an `.xctestrun`
to a private temp directory, and runs `xcodebuild` as a child with
`USE_IP` = the tunnel address. It returns once `/status` answers on the
tunnel, or fails after 90 s with xcodebuild's own error line. If xcodebuild
ends later, `wda` ends with its last error. Ctrl-C interrupts xcodebuild,
waits up to 8 s, then kills it. The temp directory is removed.

Without `--wifi` and without a cable, `wda` names `--wifi` in its error when
an iPhone is on Wi-Fi.

**Choosing a transport.** `wda --wifi` notes the tunnel address in
`~/.mobileax/ios-wifi-UDID` and removes the note when it ends. The other WDA
verbs and `mcp` try USB, then the noted address if WDA answers there, so a
cable plugged in while WDA runs over Wi-Fi changes nothing. With neither, the
booted simulator is used, as now: a paired iPhone that is merely on Wi-Fi
does not take a simulator's place, and no command waits for devicectl.
(Changed from the approved draft, which asked devicectl each time.)

**The tunnel address** comes from `devicectl`'s JSON only, never from a host
name, and is accepted only as a unique local IPv6 address (`fc00::/7`), from
the note too. WDA is bound to it, so it is right for as long as WDA runs.

**Actions are not resent** after a request went out: a tap may have landed.

## USB: the same exposure

Confirmed with a cable: `wda` over USB left 8100 and 9100 open on the
iPhone's Wi-Fi address. With `USE_IP=127.0.0.1` both are closed and usbmuxd
still reaches WDA, so that is what `wda` now passes.

## Code

- `mobax-ios/src/wifi.rs` (new): parse devicectl's JSON, pick the phone,
  the provider that connects to the tunnel, the `.xctestrun`, the child.
- `device.rs`: `list` adds phones on Wi-Fi. `main.rs`: `--wifi`, choice of
  transport, help. `wda.rs`: `USE_IP` for USB.
- `docs/ios.md`: use, limits, the port exposure in earlier versions.

## Tests

Unit: devicectl JSON (none, one, two phones, tunnel down, a public or
link-local address refused), the `.xctestrun`, transport choice, messages.
On the phone: start, drive, stop, plug the cable in while running, Wi-Fi
off for a moment, screen locked, and both ports from the Wi-Fi address.

## Known limits

- Not checked on a phone: the screen locked, Wi-Fi off for a moment, iOS
  other than 18.5.
- Xcode on the Mac; a free account's WDA has to be signed again every 7 days.
- If `mobax-ios` itself is killed with SIGKILL, xcodebuild and WDA stay up;
  the next `wda --wifi` reports that WDA already answers.
