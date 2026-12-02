# Wire reference

The on-device daemon speaks a length-prefixed binary protocol: each
frame is `uint32 big-endian length` + payload (in both directions).
Commands are ASCII text, `verb [k=v …]` style. This document lists
every wire verb the daemon dispatches in
`daemon/core/src/main/kotlin/dev/mobileax/daemon/Server.kt` (and `Dispatch.kt`).

Use these directly via `mobax do <wire>` or `mobax shell` (one socket, many
commands). `ERR:<msg>` is returned on failure.

## Lifecycle

```
ping                                                  → pong
ready                                                 → ready (once UiAutomation is connected; `use --instr` waits on it)
info                                                  → "<srcW> <srcH>"
quit                                                  → bye   (daemon exits)
```

## Inspect — accessibility tree

```
dump             [display=N]                          full JSON dump, every window (another display: SDK 30+)
dump_active                                           active window only
```

A node's `bounds` are the part of it that shows: cut to its window and to
every scrolling ancestor, so a half-hidden row's centre is on screen. A node
nothing of which shows keeps the framework's bounds (often cut at one edge,
even inverted) and has `off`: `below`, `above`, `left` or `right`. A Compose
node with no resource id but a `testTag` reports the tag as `rid`.

## Capture — screenshots and streams

`screenshot` returns one frame; the `stream_*` verbs hold the socket
open and push continuously.

```
screenshot       [size=N] [q=N] [fmt=jpeg|webp|png] [max=1] [secure_check=1] [rect=L,T,R,B]
stream           [size=N] [q=N] [fps=N]                  JPEG, native by default
stream_h264      [size=N] [max=1] [fps=N] [bitrate=KBPS] [gop=SEC]
stream_tilejpeg  [size=N] [q=N] [tile=N]
keyframe                                                 force IDR on all H.264 streams
```

`size=N` = long edge in pixels, default 768. `q` clamps to [1, 100],
default 80. `fmt=jpeg` is the default and preferred hot path for agents.
`fmt=webp` is available for compact lossy exports, though it may encode
slower than JPEG on emulators. `fmt=png` is intended for debug/export only;
Android's PNG encoder is much slower than JPEG.
`max=1` = native resolution (overrides `size`). `secure_check=1` enables
an extra FLAG_SECURE probe for suspiciously small black frames; it is off
by default because it shells out to `dumpsys window`.

```
screenshot_diff  [size=N] [q=N] [fmt=…] [max=1] [tile=N] [since=next]
```

Only what changed since a previous `screenshot_diff`. The daemon keeps no
state: each reply carries `hashes`, 64-bit hashes of `tile`-px tiles (default
32) as `W,H,TILE:BASE64` (u64 BE per tile, row-major), and the caller sends
that string back. Because it is KBs, past the 256-byte command limit,
`since=next` means the next frame the client sends is that string (at most
1 MiB). Without `since`, or when its `W,H,TILE` doesn't match this frame, or
it doesn't decode, the reply is `full`.

The reply is one frame: `u32 BE header length`, a UTF-8 JSON header, then
the images of `parts` back to back.

```json
{"kind":"same|parts|full","w":346,"h":768,"screen":[1080,2400],"tile":32,
 "hashes":"346,768,32:…","parts":[{"rect":[799,2200,999,2300],"len":1234}]}
```

- `same`: no tile changed; `parts` is empty.
- `parts`: the changed tiles, grouped into 8-connected regions, each region's
  bounding box cut from the frame. At most 3 regions covering at most half
  the frame; otherwise `full`.
- `full`: one part, the whole frame.

`w`×`h` is the frame compared and cut; `rect` is in screen pixels (`screen`,
the same basis as dump bounds), widened outward to whole pixels. Errors are
`ERR:…` text with no header.

## Input

```
tap         x=NUM y=NUM [display=N]
swipe       x1=NUM y1=NUM x2=NUM y2=NUM [dur=MS] [display=N]
swipe_dir   left|right|up|down [dur=MS] [display=N]                  60% travel from screen centre
pinch       in|out [x=NUM y=NUM] [span=PX] [dur=MS] [display=N]      two fingers together (in) or apart (out)
down        x=NUM y=NUM                                  pointer down (sticks)
move        x=NUM y=NUM
up          x=NUM y=NUM                                  releases the down pointer
scroll      x=NUM y=NUM dy=NUM                           wheel scroll at point
key         NAME                                         e.g. BACK, HOME, ENTER
key         code=N                                       raw KeyEvent code
key         ACCEPT | DISMISS                             answer the dialog on screen (`go accept|dismiss`):
                                                         a permission prompt's first allow/deny button,
                                                         an alert's button1/button2, else (Compose,
                                                         custom) the bottom row of a window smaller
                                                         than the screen: right accepts, left dismisses
key         HIDE_KEYBOARD                                back, only while the soft keyboard is up
                                                         key/scroll take wait=0: don't wait for the
                                                         window to handle it or for animations to
                                                         end (a live viewer; Back in Recents took 5 s)
text        STRING                                       insert at the focused field's cursor
                                                         (KeyEvents for a password field or a
                                                         view with no editable focus)
```

## Waits — event-driven, no polling

```
wait_for_idle      [idle_ms=200] [timeout_ms=5000]     → ok elapsed=N idle=M | ERR:timeout
                                                         elapsed: ms waited; idle: ms the
                                                         screen had been quiet by then
event_seq                                              → seq=N  (events seen so far)
settle             since=N [first_ms=200] [idle_ms=120] [timeout_ms=1500]
                                                       → ok elapsed=N changed=0|1 | ERR:TIMEOUT
                                                         read event_seq before an action, then
                                                         settle: waits up to first_ms for the
                                                         action's first event, then idle_ms of
                                                         quiet; changed=0 when nothing happened
settle_dump        since=N [first_ms=200] [idle_ms=120] [timeout_ms=1500]
                                                       → ok elapsed=N changed=0|1 moving=0|1
                                                         then a newline and the `dump` JSON
                                                         settle, then the screen once it holds
                                                         still: while an app window reaches past
                                                         the screen's edge (sliding in) it waits
                                                         for the next event, and two dumps 40 ms
                                                         apart must agree; moving=1: never quiet
wait_for_text      text="…" [match=sub|exact] [scope=all|app|active] [timeout_ms=5000]
                                                       → ok x=… y=… w=… h=… elapsed=…
wait_for_activity  n=COMPONENT [timeout_ms=5000]       prefix-matches the package
```

## Composites

Tap then await the UI to settle — saves a wire round-trip versus
`tap` + `wait_for_idle`.

```
tap_and_dump   x=NUM y=NUM [idle_ms=200] [timeout_ms=2000]   → dump_active JSON
tap_and_settle x=NUM y=NUM [idle_ms=200] [timeout_ms=2000]   → ok elapsed=N idle=M
```

## State — push-mirrored snapshot

`ui_watch [min_ms=250] [moves=0|1]` keeps the socket and pushes the window
tree (the `dump` payload) each time it changes:
`{"seq":N,"ev":EVENTS,"dump":{…}}`. Driven by accessibility events, not
polling; a dump equal to the last one is not sent, frames are at least
`min_ms` apart (floor 50), the last change is always sent, and a slow reader
gets only the newest frame. Changes in position only (an animation, a
scroll in flight) are held until events have been quiet for 300 ms, then
sent once with the resting positions; `moves=1` sends them as they happen.
Hang up to stop.

`state` reads a single field from the cached snapshot the daemon
maintains via accessibility / lifecycle hooks. `state_watch` keeps the
socket open and pushes a fresh JSON frame on every state change.

```
state interactive | battery_level | battery_charging | top | procs | device | device_fresh
state_watch                                            chunked JSON frames
```

## Node actions — AccessibilityNodeInfo

`<selector>` is a by: query without the prefix (see By queries below),
which also reads the older form: `id=com.app:id/x text="Sign in"`,
`desc~=menu`, `class=EditText` or a bare `EditText`. Visible nodes only.

```
node_click       <selector>
node_long_click  <selector>
node_set_text    <selector> value="STRING"     atomic ACTION_SET_TEXT
node_scroll      <selector> [dir=forward|backward|up|down|left|right]
scroll_forward                                 the biggest list one page on (ERR:scroll-end, ERR:no-scrollable)
toasts           since=SEQ                     toast texts after event SEQ, one per line (empty: none)
node_focus       <selector>
submit           [<selector>]                  ACTION_IME_ENTER on focused
                                               EditText (or matched selector) —
                                               fires the field's IME action
                                               (Search / Go / Send / Done / …)
```

## By queries — UiAutomator, live

`by:` queries run UiAutomator's `By` (`ByEngine`) against the live tree,
visible nodes only. Options come first; `q=` takes the rest of the line.
The CLI and MCP route any target or selector starting `by:` here.

```
by_find q=by:QUERY                                  → {"nodes":[…]} (dump node fields)
by_wait [timeout_ms=N] [gone=1] q=by:QUERY          → ok x= y= elapsed= | ERR:TIMEOUT
by_tap [timeout_ms=N] [nth=N] [long=1] [new_window_ms=N] q=by:QUERY
                                                    → ok x= y= [new_window=true|false]
by_swipe dir=up|down|left|right [pct=0.8] [fling=1] [nth=N] q=by:QUERY
                                                    → ok scroll|swipe|fling [end]
by_pinch in|out [pct=0.8] [nth=N] q=by:QUERY        → ok pinch in|out
by_drag to=X,Y [speed=N] [nth=N] q=by:QUERY         → ok drag X,Y -> X,Y
```

QUERY: space-separated terms, all of which hold. `text=V` (also `~=`
contains, `^=`, `$=`, `=/re/i`) for text, desc, hint, res, class, pkg;
`res=title` and `class=Button` match any package's. Flags `clickable`,
`checked`, `!enabled`, …; `has(Q)` `child(Q)` `parent(Q)` `in(Q)`;
`depth=N`; `window(pkg=… title~=… type=app|ime|system|overlay active
focused display=N)`. A value with spaces goes in `"quotes"`. `dir` on
`by_swipe` is the finger's: a scrollable element scrolls (the content moves
the other way) and says `end` when nothing is left.

## XPath queries — Appium's document, on the device (experimental)

Not advertised in the README, usage or MCP instructions: kept for people
bringing Appium locators, and may change or go.

`xpath:` queries (`XPathEngine`) build the screen as Appium's UiAutomator2
server shows it — elements named after the class under `hierarchy`, with
`index package class text resource-id checkable checked clickable enabled
focusable focused long-clickable password scrollable selected displayed
content-desc bounds` (plus `hint`, `state-description`) — and evaluate the
XPath there, so Appium Inspector's XPaths work. `bounds` are the visible
ones; a node nothing of which shows has `off`. A Compose testTag is the
`resource-id` when there is none. XPath 1.0 (Android's engine) plus
`matches(s, re[, flags])`, `lower-case`, `upper-case`, `ends-with`. Class
names that aren't XML names get `_` for the offending characters (`@class`
is exact). The CLI and MCP route `xpath:` targets for find, wait and tap
here; tap scrolls toward an `off` node as it does for any other.

```
xpath_find [scope=app|all] q=XPATH                       → {"nodes":[…],"ms":N,"build_ms":N}
                                                           | {"value":"…"} (count(), string(), …)
xpath_wait [scope=app|all] [timeout_ms=N] [gone=1] q=XPATH → ok x= y= elapsed= | ERR:TIMEOUT
```

`scope=app` (default): the app's windows, the one on top first; `all`:
every window. `xpath_wait` rechecks on accessibility events and ignores
nodes marked `off`.

## Packages

```
pm_list   [3] [s]                       3 = third-party only, s = system only
pm_path   PKG
pm_uninstall PKG
pm_grant  PKG PERM
pm_revoke PKG PERM
deeplinks PKG                           dump declared deeplink URI templates
                                        (parsed from the APK's binary
                                        AndroidManifest.xml — sees every
                                        scheme/host/path attribute, not just
                                        what IPackageManager surfaces)
install   size=N [reinstall=1] [grant=1]           then stream APK chunks → ok | ERR
install_multi sizes=N1,N2,… [reinstall=1] [grant=1] then stream APKs concatenated
```

## User-data providers

Reach ContentProviders directly via `IContentProvider.query` over
`getContentProviderExternal` — no installed app, no `pm grant` needed.
shell UID carries the read permission for all four authorities by
default on AOSP / stock Pixel. Response is NDJSON: line 1 = JSON array
of column names, then one JSON-array row per line.

```
sms       [type=inbox|sent|all] [limit=N]      content://sms[/inbox|/sent]
calls     [type=in|out|missed|all] [limit=N]   content://call_log/calls
contacts  [limit=N]                            content://com.android.contacts/contacts
calendar  [from=MS] [to=MS] [limit=N]          content://com.android.calendar/instances/when/<from>/<to>
```

## Clipboard

```
clip_get                                       → current primary clip text
clip_set <text>                                → "ok" | "ERR:…"  (everything after the space is the literal text)
clip_watch [interval_ms=500]                   → chunked stream, one frame per clipboard change
```

## Activities

```
am_start       n=COMPONENT [a=ACTION] [d=DATA] [f=FLAGS] [display=N]
am_force_stop  PKG
am_kill        PKG
am_broadcast   [n=COMPONENT] [a=ACTION] [d=DATA]
```

## Files

`pull` streams `[len][chunk]…[len=0]` back. `push` expects the same
shape from the client after the header.

```
pull   path=PATH                                       → chunked stream
push   path=PATH size=N [mode=0NNN]                    client streams chunks → ok | ERR
```

## Props / settings / system

```
getprop      KEY
setprop      KEY VALUE
settings_get NS KEY                                    NS ∈ {system, secure, global}
settings_put NS KEY VALUE
wm_info                                                display + rotation summary
wm_rotation  N                                         force rotation
```

## Diagnostics

```
dumpsys SERVICE [ARGS…]                                chunked stream
logcat  [ARGS…]                                        chunked stream
logcat_uid UID[,UID…] [ARGS…]                         logcat's lines of those uids (ARGS has `-v uid`; Android ≤10, no --uid)
shell   ARGV…                                          chunked stream + `__exit__ N` trailer
monitor                                                am-monitor lifecycle stream
```

## Quoting and escaping

- Arguments are split on ASCII whitespace.
- `"..."` quoted strings are honoured for `text="…"` / `value="…"`
  and similar — useful when the value contains spaces or `=`.
- Selectors are passed as-is; quote any embedded whitespace.

## Errors

Every failure path returns a single frame whose payload starts with
`ERR:` followed by a short tag (e.g. `ERR:tap_and_dump-needs-x-y`).
Streamed responses send the `ERR:` frame then the `len=0` terminator.
