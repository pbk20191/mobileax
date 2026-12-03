# Scripts drive `mobax mcp` Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** One-off scripts (node, python, bash) drive a device through `mobax mcp` over stdio and get the same replies an agent gets.

**Architecture:** No new code path. Pin with a test that `tools/call` works without `initialize`, document the stdio recipe in the cookbook with three runnable examples, and add one hint line to the MCP instructions if the token budget allows.

**Tech Stack:** Rust (`mobax-cli/src/mcp.rs` tests), Markdown docs, node / python3 / bash for the examples.

**Spec:** `docs/superpowers/specs/2026-12-03-mcp-from-scripts-design.md`

## Global Constraints

- No new protocol, no network transport, no `mobax call`, no resident server.
- Tool-list token budget test `session_cost_stays_within_budget` stays at `<= 1920`; the instructions line is dropped rather than raising it.
- Examples work the same on macOS, Linux, Windows (node and python); bash example is Unix-only and says so.
- Commit trailer: `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`. Commit on a branch, not main.

## Review Focus

1. Several calls in flight at once: replies can come back out of order (worker threads) — examples match replies by `id`.
2. Reply text holds newlines and quotes — examples parse the JSON line, never grep it.
3. No device, or two devices and no `device`: reply has `isError: true` and an `ERR:` text — examples check `isError` and exit non-zero.
4. Script ends: examples close the child's stdin and wait for it, so no `mobax mcp` is left running.
5. Logs on stderr: examples leave stderr alone (inherit) and read only stdout.

---

### Task 1: Pin `tools/call` without `initialize`

**Files:**
- Modify: `mobax-cli/src/mcp.rs` (tests module, next to the `initialize` tests near line 1946)

**Interfaces:**
- Consumes: `handle(line: &str, engine: &Engine) -> Option<String>`, `Engine::new(&[])`.
- Produces: nothing new.

- [ ] **Step 1: Write the test** `tools_call_needs_no_initialize`:
  on a fresh `Engine::new(&[])`, with no `initialize` sent first,
  `handle(r#"{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"tap","arguments":{}}}"#, …)`
  returns a line that contains `"result"` and `"isError":true` and does not contain `"error":`.
  Comment: scripts send `tools/call` straight away (cookbook "Scripts that see what the agent sees").
  This pins existing behaviour, so it passes on first run; to watch it fail, temporarily make
  `handle` return `error_reply(&id, -32002, "not initialized")` for `tools/call`, run, then revert.
- [ ] **Step 2: Run** `cargo test --workspace -q tools_call_needs_no_initialize`
  Expected: 1 passed (and 1 failed during the temporary break).
- [ ] **Step 3: Commit** `mcp: pin tools/call without initialize (scripts rely on it)`.

### Task 2: Cookbook recipe with three examples

**Files:**
- Modify: `docs/cookbook.md` — new section `## Scripts that see what the agent sees`, placed right after `## Driving from Python`.
- Create (scratch only, not committed): the three example files under the session scratchpad for running them.

**Interfaces:**
- Consumes: `mobax mcp` stdio; reply shape `{"jsonrpc":"2.0","id":N,"result":{"content":[{"type":"text","text":…}],"isError":bool}}`.

- [ ] **Step 1: Write the section.** Content, in order:
  - Two sentences: when to use it over `mobax --json` / `mobax run` — you want the agent's replies
    (what changed after each action, `@N` rows) while mixing in HTTP calls, adb, anything else.
  - The request line: `{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"tap","arguments":{"target":"Sign in"}}}`;
    no `initialize` needed; tool names and arguments are the MCP tools'; `device` argument or `mobax mcp --device SERIAL`.
  - Rules: one JSON line each way; match replies by `id`; check `result.isError`; text is `result.content[0].text`;
    close stdin to stop (calls in flight finish first); logs go to stderr.
  - node example: `spawn("mobax", ["mcp"], {stdio: ["pipe","pipe","inherit"]})`, `readline` on stdout,
    a `call(name, args)` returning a Promise resolved by `id`; demo: `await fetch(...)` placeholder comment, `call("ui")`,
    `call("go",{key:"home"})`, print texts, exit 1 on `isError`; `child.stdin.end()` at the end.
  - python example: `subprocess.Popen(["mobax","mcp"], stdin=PIPE, stdout=PIPE, text=True)`, a `call(name, **args)`
    that writes one line and reads lines until the matching `id`; same demo; `p.stdin.close(); p.wait()`.
  - bash example (Unix): `coproc MOBAX { mobax mcp; }`, a `call` function that `printf`s the line to `${MOBAX[1]}`,
    `read -r` from `${MOBAX[0]}`, and uses `jq -r '.result.content[0].text'`, returning 1 when `.result.isError`;
    note that it sends one call at a time.
  - One line: works the same on Windows with node or python.
- [ ] **Step 2: Run each example** against emulator-5554 (copy to scratchpad, `mobax` = `target/debug/mobax`).
  Expected: each prints a screen whose first line is `<package> · N rows`, then a reply for `go`, exits 0;
  `pgrep -f "mobax mcp"` shows no leftover process afterwards.
- [ ] **Step 3: Run one failure case**: the python example with `device="nope"`.
  Expected: prints an `ERR:` text and exits 1.
- [ ] **Step 4: Commit** `docs: cookbook recipe for driving mobax mcp from scripts`.

### Task 3: Hint in the MCP instructions (only if it fits)

**Files:**
- Modify: `mobax-cli/src/mcp.rs` — `INSTRUCTIONS`, after the `batch` paragraph.

- [ ] **Step 1: Add the sentence** `For loops or branches, write a script that runs \`mobax mcp\` and sends these same calls (see docs/cookbook.md).`
- [ ] **Step 2: Run** `cargo test --workspace -q session_cost_stays_within_budget`
  Expected: pass. If it fails, remove the sentence, ledger `Ruling: instructions hint dropped — over the 1920 budget`, and skip Step 3.
- [ ] **Step 3: Commit** `mcp: point agents at scripts for loops and branches`.
- [ ] **Step 4: Full suite** `cargo test --workspace -q` — Expected: all pass.
