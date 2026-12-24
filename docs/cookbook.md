# Cookbook

*Recipes for driving Android with `mobax`. Each one is copy-pasteable into a
real terminal.*

These build on the agent loop in the [README](index.md) and the verb
table in `mobax --help`. If you've never run `mobax use`, start there. The
shared action flags (`--timeout`, `--retries`, `--visible`, `--unique`,
`--nth`, `--json`, …) work on every action verb; this page shows them in
context rather than restating the table.

---

## Fast agent loop

Use the UI table as the primary model input. It is small, text-first, and
already contains the center coordinates mobileAX will tap.

```bash
mobax use
mobax ui > /tmp/mobax-screen.txt
```

Only add an image when the visual layout matters. Keep it agent-sized:

```bash
mobax see --size 768 /tmp/mobax-screen.jpg
```

`mobax see out.jpg` without `--size` is a native-resolution export for bug
reports and pixel debugging. It is slower and much larger than the 768px
agent path. PNG is lossless/debug only:

```bash
mobax see --native /tmp/full.jpg
mobax see --native /tmp/full.png
```

## Logging in

The canonical flow: find the email field, fill it, find the password
field, fill it, submit, and wait for the dashboard.

```bash
mobax use
mobax wait idle 200ms

mobax tap   "Sign in"              --visible --unique --timeout 5s
mobax fill  '#email'                'you@example.com'   # same as [id=email]
mobax fill  'EditText[resource-id=com.example:id/password]' "hunter2"
mobax submit
mobax wait  "Dashboard"            --timeout 15s
```

If the app has two "Sign in" buttons (header and footer, for example),
`--unique` will fail with exit 4 (`AMBIGUOUS`); pick the one you want
with `--nth 1` or tighten the selector. When IDs aren't stable, lean on
the relational pseudo-classes:

```bash
mobax fill 'EditText:below(TextView[text=Email])'    "you@example.com"
mobax fill 'EditText:below(TextView[text=Password])' "hunter2"
```

`fill` waits for its field like `tap` does. Some fields refuse set-text
while they are still opening (a search view, for one); `fill` then clicks
the field, lets it settle and sets it again, and as a last resort types
the text (ASCII) or pastes it (anything else).

If the field already has focus and you want the real keyboard path rather
than atomic set-text, use `type`:

```bash
mobax type "you@example.com"
mobax submit
```

## Waiting for the next screen

`mobax wait` is overloaded by argument shape so it stays readable:

```bash
mobax wait idle 200ms        # block until the UI settles for 200 ms
mobax wait "Welcome"         # block until that text appears anywhere
mobax wait com.foo           # block until that package is in the foreground
mobax wait com.foo/.MainAct  # block on a specific activity
mobax wait 500ms             # client-side sleep (no daemon hop)
mobax wait '#results'        # block until a node matches a selector
mobax wait 'Button[text="OK"]'
```

Text waits match case-sensitively ("Battery Saver" isn't "Battery saver");
copy the label from `mobax ui`.

All forms honour `--timeout`. The default is 10 s — bump it for slow
launches. Prefer these waits over shell `sleep`; a fixed sleep is both
slower on fast devices and flaky on slow ones.

## Do then verify in one call

Tap a button and only succeed if the expected next state appears. This is
the usual replacement for `tap && sleep && wait` chains:

```bash
mobax act --tap   "Send"          --until "Sent"             --timeout 8s
mobax act --fill  '[id=q]' "llm"  --until-selector RecyclerView --timeout 5s
mobax act --swipe up 300          --until-idle               --timeout 2s
```

Exit 0 only if both halves succeeded. `TIMEOUT` means the predicate never
appeared; `NOT_FOUND` means the action itself could not execute.

## Retrying a flaky tap

Daemon-side waits get retried automatically when a `TIMEOUT` comes back,
so the script stays linear:

```bash
mobax tap  "Refresh" --retries 4 --retry-delay 500ms --timeout 3s
mobax wait "Synced"  --retries 4 --timeout 5s
```

For unattended jobs, branch on the exit code instead of parsing stderr.
There are only three codes worth a `case` arm:

```bash
mobax tap "Submit" --unique --timeout 5s
case $? in
  0)  echo "submitted" ;;
  2)  echo "no Submit button on screen" ;;        # NOT_FOUND
  3)  echo "tap acked but UI hung — escalating"   # TIMEOUT
      mobax see --size 768 /tmp/hung.jpg ;;
  4)  echo "ambiguous — narrow the selector" ;;   # AMBIGUOUS
  *)  echo "unexpected failure"; exit 1 ;;
esac
```

The full structured `ErrCode` (`DAEMON_ERROR`, `PRECONDITION`,
`SECURE_WINDOW`, …) is preserved in `--json` output as `error.code` —
use that when you need to dispatch on the long tail.

## Scrolling until something is visible

When the match is in the tree but below (or above) the screen, `mobax tap`
swipes toward it and looks again, up to six times. Long lists only keep
the rows near the screen in the tree, though (a RecyclerView recycles the
rest), so for a row far down, scroll first. A 12-attempt scroll-then-tap
loop in five lines:

```bash
for _ in $(seq 1 12); do
  mobax tap "Settings" --visible --unique --timeout 500ms && break
  mobax swipe up 250
done
```

If you already know one scroll is enough, batch the scroll and tap over a
single warm socket:

```bash
mobax run - <<'EOF'
set timeout=500ms
swipe up 250
tap "Settings" --visible --unique
EOF
```

`mobax run` executes one command per line. Do not put multiple verbs on one
line with semicolons. Use the shell `for` loop above when you need
conditional looping.

## Debugging selectors

Start broad, inspect the JSON, then tighten. This is faster than guessing
at coordinates.

```bash
mobax find 'Button:has-text("Continue")' --json | jq .
mobax find '*[text=Continue], *[text=Next]' --visible --json | jq .
```

If there are multiple matches, either make the selector structural or pick
an index explicitly:

```bash
mobax tap 'Button:has-text("Continue"):in(LinearLayout[id~=footer])' --unique
mobax tap 'Button:has-text("Continue")' --visible --nth 2
```

Other ways to narrow it down:

```bash
mobax tap 'LinearLayout:has(TextView[text=Wi-Fi])'      # the row holding the label (innermost row only)
mobax tap '[text="continue" i]'                           # case-insensitive
mobax tap '[text=/^(log|sign) ?in$/i]'                    # regex (search; anchor with ^ $)
mobax fill 'EditText:below(TextView[text=Email])' me@x    # nearest field under the label comes first
```

## Two-factor SMS

`mobax sms` reads the inbox directly via `IContentProvider` — no installed
helper app, no permission grants.

```bash
mobax wait "Enter the code"
CODE=$(mobax sms inbox --limit 1 --json | jq -r '.[0].body' | grep -oE '[0-9]{6}')
mobax type   "$CODE"
mobax submit
```

For apps that put the code on the clipboard, read or paste it directly:

```bash
CODE=$(mobax clip)
mobax type "$CODE"
mobax paste 'EditText:focused'
```

Clipboard watch is useful for magic-link and OTP handoff scripts:

```bash
mobax clip --watch --interval 250
```

## Notifications and push flows

Trigger a server-side push, then read recent notifications. Filter by
package when you know it:

```bash
mobax notif com.example.app --limit 5 --json | jq .
mobax notif --history --limit 20 --json | jq .
```

For login links that open a browser or app, wait on the resulting package
or activity instead of sleeping:

```bash
mobax wait com.example.app --timeout 15s
mobax wait com.example.app/.MainActivity --timeout 15s
```

## A phone without a cable

Android 11 or later, with the phone and the computer on the same Wi-Fi. On
the phone, turn on Developer options > Wireless debugging, then:

```bash
mobax pair                      # shows a QR code
```

Scan it from Wireless debugging > "Pair device with QR code". Without a
terminal (an agent, CI), use "Pair device with pairing code" and pass the six
digits while they show:

```bash
mobax pair 123456                        # finds the phone on the network
mobax pair 123456 192.168.0.7:41235      # where discovery is blocked
```

Pairing is once per computer. From then on adb connects whenever wireless
debugging is on; `mobax use` as usual. A phone on USB and Wi-Fi at once counts
as one device, by USB. Pull the cable and calls go on over Wi-Fi.

## Running against many devices

`mobax fan` runs the same verb against each serial in parallel and exits
non-zero if any device fails:

```bash
mobax fan PIXEL6,PIXEL7,EMU -- tap "Continue" --visible --timeout 5s
```

For machine-readable per-device output, add the global `--json`:

```bash
mobax --json fan PIXEL6,EMU -- wait "Welcome" --timeout 10s | jq -c
```

## Screenshotting on failure

A one-line `bash -e` trap that captures whatever was on screen the
moment a verb failed. Use the fast 768px JPEG path for unattended runs:

```bash
set -e
trap 'mobax see --size 768 /tmp/mobileax-$$-failure.jpg' ERR

mobax tap  "Sign in" --unique
mobax wait "Dashboard" --timeout 10s
```

When you need a full artifact bundle for CI, collect the UI, device state,
logs, and screenshot together:

```bash
DIR=/tmp/mobileax-failure-$$
mkdir -p "$DIR"
trap 'mobax ui --json > "$DIR/ui.json"; mobax ui --xml > "$DIR/ui.xml"; mobax info > "$DIR/info.txt"; mobax logs --tail 200 > "$DIR/logs.txt"; mobax see --size 768 "$DIR/screen.jpg"; echo "$DIR"' ERR
```

If you expect a black screenshot from a banking, password, or incognito
screen, opt into the slower FLAG_SECURE check:

```bash
mobax see --secure-check --size 768 /tmp/secure-check.jpg
```

## Selectors when text alone isn't enough

Real Android UIs rarely give you stable resource IDs. Lean on the
relational pseudo-classes:

```bash
# The OK button inside a specific dialog:
mobax tap '*[text="OK"]:in(LinearLayout[id~=dialog])' --unique

# The EditText below the "Email" label, visible only:
mobax tap 'EditText:below(TextView[text=Email]):visible' --unique

# Buttons near a specific icon:
mobax find 'Button:near(ImageView[desc~=cart], 200)'

# OR groups — "Continue" or "Next", whichever shipped this build:
mobax tap '*[text=Continue], *[text=Next]' --visible --unique --timeout 5s

# Playwright-style sugar:
mobax tap 'Button:has-text("Sign in")'
mobax tap 'Button:text-is("Sign in")'
```

## Driving from Python

There's a first-party SDK that wraps the CLI as a context manager and
maps the exit codes to typed exceptions:

```python
# pip install ./bindings/python  (from a checkout)
from mobileax import Session, NotFound, Timeout

with Session() as d:
    d.tap("Continue", visible=True, unique=True, timeout="5s")
    d.fill("[resource-id=com.example:id/email]", "you@example.com")
    d.submit()
    try:
        d.wait(text="Dashboard", timeout="15s")
    except Timeout:
        d.go("back")
```

For tight loops, the SDK opens a warm-socket batching context that
shares one `mobax run -` subprocess across calls — per-call process
startup collapses into one startup for the whole batch:

```python
with Session() as d:
    with d.batch(timeout="5s", retries=2) as b:
        for label in labels:
            b.tap(label, visible=True)
        b.wait(text="Done")
```

For Node, Go, or anything else, drive `mobax --json` as a subprocess and
parse one JSON line per call:

```python
import json, subprocess
r = subprocess.run(
    ["mobax", "--json", "tap", "Sign in", "--visible", "--unique", "--timeout", "5s"],
    capture_output=True, text=True,
)
match r.returncode:
    case 0: print("tapped at", json.loads(r.stdout)["result"]["x"])
    case 2: raise RuntimeError("no Sign-in button on screen")
    case 3: raise TimeoutError("tap timed out")
```

## Scripts that see what the agent sees

When a script needs the replies an agent gets from the MCP server — what
changed after each action, `@N` rows it can act on next — while it also
calls HTTP endpoints, adb or anything else, run `mobax mcp` as a child
process and talk to it over stdin and stdout. Loops and branches then live
in the script, with no model round trip per step.

`mobax mcp --help` prints this offline, with every tool and its arguments
(`mobax mcp --help TOOL` for one).

Each request is one JSON line; no `initialize` is needed first. Tool names
and arguments are the MCP tools' (`ui`, `tap`, `fill`, `go`, `watch`, …):

```json
{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"tap","arguments":{"target":"Sign in"}}}
```

- One JSON line goes each way. Calls can finish out of order, so match a
  reply to its request by `id` (or send one call at a time).
- `result.isError` says whether the call failed. The reply is a list of
  parts in `result.content`: `{"type":"text","text":…}`, and for
  `screenshot` `{"type":"image","mimeType":"image/jpeg","data":<base64>}`.
  The helpers below return the text parts. A request the server can't
  read (bad JSON, unknown tool, a missing or unknown argument) gets a
  JSON-RPC `error` instead of a `result`; everything else that fails,
  a bad `batch` step included, is `isError` with an `ERR:CODE` text.
- Call `use` first if the daemon may not be running on the device.
- The process keeps the device connection and the last screen between
  calls, so replies are diffs and `@N` refs stay usable, as for an agent.
- Pick the device with a `device` argument or `mobax mcp --device SERIAL`.
- Close stdin to stop; calls in flight finish first. Logs go to stderr.

Node, saved as a `.mjs` file (works the same on Windows):

```js
import { spawn } from "node:child_process";
import readline from "node:readline";

const mcp = spawn("mobax", ["mcp"], { stdio: ["pipe", "pipe", "inherit"] });
const waiting = new Map();
let next = 1;
readline.createInterface({ input: mcp.stdout }).on("line", (line) => {
  const msg = JSON.parse(line);
  waiting.get(msg.id)?.(msg);
  waiting.delete(msg.id);
});
// mobax missing, or gone mid-call: fail every call still waiting.
const gone = (why) => {
  for (const settle of waiting.values()) settle({ error: { message: `mobax mcp ${why}` } });
  waiting.clear();
};
mcp.on("error", (e) => gone(`failed to start: ${e.message}`));
mcp.on("exit", (code) => gone(`exited (${code})`));

// One tool call; resolves with the reply's text, throws on an error reply.
function call(name, args = {}) {
  const id = next++;
  const reply = new Promise((resolve, reject) => waiting.set(id, (msg) => {
    const text = msg.result?.content?.filter((c) => c.type === "text").map((c) => c.text).join("\n");
    msg.result && !msg.result.isError ? resolve(text) : reject(new Error(text || msg.error?.message));
  }));
  if (mcp.exitCode === null && mcp.stdin.writable) {
    mcp.stdin.write(JSON.stringify({ jsonrpc: "2.0", id, method: "tools/call", params: { name, arguments: args } }) + "\n");
  } else gone("is not running (is mobax on PATH?)");
  return reply;
}

try {
  const res = await fetch("http://localhost:8080/test/reset", { method: "POST" });
  if (!res.ok) throw new Error(`reset: HTTP ${res.status}`);
  console.log(await call("ui"));
  console.log(await call("tap", { target: "Sign in" }));
} catch (e) {
  console.error(e.message);
  process.exitCode = 1;
} finally {
  mcp.stdin.end();
}
```

Python (works the same on Windows; one call at a time, so don't share
`call` between threads):

```python
import json, subprocess, sys

mcp = subprocess.Popen(["mobax", "mcp"], stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                       text=True, encoding="utf-8")  # replies are UTF-8 whatever the locale
next_id = 0

def call(name, **args):
    """One tool call; returns the reply's text, raises RuntimeError on an error reply."""
    global next_id
    next_id += 1
    try:
        mcp.stdin.write(json.dumps({"jsonrpc": "2.0", "id": next_id, "method": "tools/call",
                                    "params": {"name": name, "arguments": args}}) + "\n")
        mcp.stdin.flush()
    except OSError:  # BrokenPipeError: the child is gone
        raise RuntimeError(f"mobax mcp exited ({mcp.wait()})") from None
    for line in mcp.stdout:
        msg = json.loads(line)
        if msg.get("id") != next_id:
            continue
        if "error" in msg:
            raise RuntimeError(msg["error"]["message"])
        text = "\n".join(c["text"] for c in msg["result"]["content"] if c["type"] == "text")
        if msg["result"]["isError"]:
            raise RuntimeError(text)
        return text
    raise RuntimeError(f"mobax mcp exited ({mcp.wait()})")

try:
    print(call("ui"))
    print(call("fill", selector="#email", text="you@example.com"))
except RuntimeError as e:
    print(e, file=sys.stderr)
    sys.exit(1)
finally:
    try:
        mcp.stdin.close()
    except OSError:
        pass
    mcp.wait()
```

Bash (Unix; named pipes rather than `coproc`, so macOS's bash 3.2 runs it;
needs `jq`; one call at a time; JSON arguments on one line):

```bash
#!/usr/bin/env bash
set -eu
trap '' PIPE  # a write to a gone mobax fails the call instead of killing the script
dir=$(mktemp -d); mkfifo "$dir/in" "$dir/out"
mobax mcp <"$dir/in" >"$dir/out" &
exec 3>"$dir/in" 4<"$dir/out"
trap 'exec 3>&-; wait || true; rm -rf "$dir"' EXIT
id=0

# call TOOL [JSON-ARGS]: prints the reply's text; on an error reply prints it
# to stderr and returns 1.
call() {
  id=$((id + 1)); local args=${2:-'{}'} reply
  printf '{"jsonrpc":"2.0","id":%d,"method":"tools/call","params":{"name":"%s","arguments":%s}}\n' \
    "$id" "$1" "$args" >&3 2>/dev/null &&
  IFS= read -r reply <&4 || { echo "mobax mcp exited" >&2; return 1; }
  if jq -e '.result.isError == false' <<<"$reply" >/dev/null; then
    jq -r '[.result.content[] | select(.type == "text") | .text] | join("\n")' <<<"$reply"
  else
    jq -r '.error.message // ([.result.content[] | select(.type == "text") | .text] | join("\n"))' <<<"$reply" >&2
    return 1
  fi
}

curl -fsS -X POST http://localhost:8080/test/reset
call ui
call go '{"key":"home"}'
```

## Batch scripts

For longer flows where the per-call socket churn matters, `mobax run` reads
verb lines from a file (or stdin) and executes them over one warm
socket. The `set` directives raise defaults without touching every line:

```text
# flow.mobax
set timeout=8s
set retries=2
set continue-on-error
set dump-ttl=200ms

wait idle
tap   "Continue"   --visible --unique
fill  [id=email]   "you@example.com"
fill  [id=pw]      "hunter2"
submit
wait  "Dashboard"  --timeout 15s
```

```bash
mobax init my-flow.mobax       # scaffold a starter file
mobax run  my-flow.mobax       # run it
```

For ad-hoc batching, pipe directly:

```bash
printf '%s\n' 'tap "Refresh"' 'wait "Synced"' | mobax run -
```

## App lifecycle setup

Bring an app to the foreground, close it, or use raw shell commands for
setup that is not yet a first-class verb. Pipe shell commands into
`mobax shell` so streamed command output is drained correctly:

```bash
mobax open com.example.app/.MainActivity
mobax close com.example.app
printf '%s\n' 'pm clear com.example.app' | mobax shell
```

For deeplink-driven flows, inspect what the APK declares:

```bash
mobax links com.example.app
mobax open com.example.app/.MainActivity
```
