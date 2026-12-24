# iOS (experimental)

`mobax-ios` drives an iPhone or an iOS Simulator with the same screen model
as mobileAX on Android: the screen as rows numbered `@1`, `@2`, …, and
actions that reply with what changed. It talks to
[WebDriverAgent](https://github.com/appium/appium-ios) (WDA) over the cable
(usbmuxd) or, on a Mac with Xcode, [over Wi-Fi](#without-the-cable), so it needs no iproxy, no Appium server and no admin rights.

It ships apart from `mobax`, because its iPhone stack (tokio, rustls) more
than doubles the download: **`mobileax-ios-macos-arm64.tar.gz`** and
**`mobileax-ios-macos-arm64.mcpb`** on each
[release](https://github.com/pbk20191/mobileax/releases). macOS on Apple
silicon only, for now.

## Simulator

No signing. Appium's simulator build of WDA starts with `simctl`:

```bash
xcrun simctl boot "iPhone 18 Pro"
scripts/ios-wda-sim.sh --out wda-sim          # needs the gh CLI
mobax-ios --sim wda --app wda-sim/WebDriverAgentRunner-Runner.app
mobax-ios --sim ui
```

## iPhone

WDA has to be signed with your Apple team. A free Apple ID works:

1. Turn on Developer Mode on the iPhone (Settings › Privacy & Security), plug
   it in over USB and trust the Mac.
2. Add the Apple ID in Xcode › Settings › Accounts, then sign and install:

    ```bash
    mobax-ios list                  # the iPhone's UDID is the first column
    scripts/ios-wda-sign.sh --xcode --udid UDID
    mobax-ios install build/ios-wda/WebDriverAgentRunner-Runner.app
    ```

    On the iPhone, trust the developer once (Settings › General › VPN & Device
    Management). A free account's profile lasts 7 days: run the script again
    after that.
3. Start WDA and leave it running (about 3 s to come up):

    ```bash
    mobax-ios wda          # stays in the foreground; Ctrl-C stops it
    ```

## Without the cable

Do the steps above once with the cable: trust, sign, install. Then, on a Mac
with Xcode and with the iPhone unlocked on the same network:

```bash
mobax-ios list                 # the iPhone shows as Wifi
mobax-ios wda --wifi           # about 7 s; stays in the foreground
mobax-ios ui                   # the other commands and `mcp` find it
```

For Claude Desktop, start WDA before the app, or set the iPhone's UDID in the
extension's settings: then the order does not matter.

WDA is opened on the Mac's own tunnel to the iPhone only, so nobody else on
the Wi-Fi reaches it. `apps`, `install`, `info`, `logs`, `ddi` and `ax` still
need the cable.

## Use

```bash
mobax-ios ui                       # the screen as rows
mobax-ios tap "Continue"           # by label, #accessibility-id, or x y
mobax-ios fill "Email" ada@example.com   # empty the field, then type
mobax-ios type "안녕하세요"          # into the focused field
mobax-ios launch com.example.app
mobax-ios ui --json                # WDA's tree as read, to see why a row is missing
```

The device is picked as: `--udid` / `MOBAX_IOS_UDID`, `--sim[=UDID|NAME]` /
`MOBAX_IOS_SIM`, else the attached iPhone, else the one `wda --wifi` runs
on, else the booted simulator.
Coordinates are points, as WDA takes them.

For an agent, `mobax-ios mcp` is an MCP server on stdio with the tools
`ui`, `tap`, `fill`, `type`, `swipe`, `go`, `open`, `close`, `wait`,
`watch`, `batch`, `screenshot` and `info`. Taps by ref or label are aimed
at a fresh read, so a list that moved since the last `ui` still gets the
right row. The `.mcpb` bundle installs it in Claude Desktop with one click.

## Sharp edges

- **WDA must be running.** On an iPhone it lives as long as `mobax-ios wda`;
  if USB drops, the runner ends ("test runner disconnected") and has to be
  started again.
- **WDA has no password.** `mobax-ios wda` opens it to the cable only,
  `wda --wifi` to the Mac's tunnel only.
  On a simulator it listens on localhost only. Up to 0.7.0 anyone on the
  same network could reach it (ports 8100 and 9100) while it ran; a WDA
  started on a simulator by 0.7.0 stays that way until it is started again.
  Checked with WDA 17.3.2.
- **The signature ends**: after 7 days with a free Apple ID, after a year with
  a paid team. `mobax-ios wda` says until when, and warns from 14 days before.
  Then sign and install again over USB. It reads the provisioning profile on
  the iPhone; the certificate can end sooner. Over Wi-Fi it knows only the
  profiles Xcode made.
- **Not tried over Wi-Fi yet**: locking the iPhone while WDA runs, and Wi-Fi
  dropping for a moment. If WDA ends, `wda --wifi` says why and has to be
  started again.
- **A locked screen** makes `launch` fail with HTTP 400
  (FBSOpenApplicationServiceErrorDomain). Turn off auto-lock while testing.
- **`devicectl` showing "available (paired)"** does not mean the cable is
  in; `mobax-ios list` shows `Usb` for a connected iPhone.
- **The keyboard moves things.** An alert with fields slides up when the
  keyboard opens. Tap by label, `#id` or `@N` (looked up again before each
  tap) rather than by a remembered x,y.
- **`go hide_keyboard`** fails where WDA does not know the keyboard's way
  out (Settings' search on iOS 18). Tap the screen's own Cancel or Done
  row, or `go enter`.
- **System prompts** (local network, microphone) appear as an alert in
  `ui`. Opening Control Center makes the app inactive, which some apps
  react to.
- **Signing is Mac-only** (`codesign`, Xcode). On Windows the binary builds
  and reaches a device through Apple Devices, but WDA must be signed
  elsewhere.

The background, measurements and what is left are in
[the study](studies/2026-11-06-ios-iphone-control.md) (Korean).
