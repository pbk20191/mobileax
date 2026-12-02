# MCP screenshot diff Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** `screenshot diff:true` on the MCP server replies "unchanged", changed-region crops, or the full image, measured against the last screenshot the agent got.

**Architecture:** A new stateless daemon verb `screenshot_diff` hashes 32 px tiles of one frame, compares them with the `since=` hashes the caller sends, and returns a JSON header + images. Pure hashing/verdict logic lives in `ShotDiff.kt` (JVM-tested). The MCP `Engine` keeps the last `hashes` string per device and sends it back.

**Tech Stack:** Kotlin (daemon, Android `Bitmap`), JUnit 4 for JVM tests, Rust (`mobax-cli`, in-house `mobax_core::json`).

**Spec:** `docs/superpowers/specs/2026-12-02-screenshot-diff-design.md`

## Global Constraints

- Opt-in only: without `diff`, the `screenshot` tool and the `screenshot` wire verb behave exactly as today.
- Daemon keeps no per-client state; the MCP server holds `ShotBase` per `Target`.
- Hash: 64-bit per tile; tile default 32; ≤3 regions and total region area ≤ half the frame → `parts`, else `full`.
- `hashes` string format: `W,H,TILE:BASE64` (u64 big-endian per tile, row-major). MCP never parses it, only stores and echoes it.
- `rect` in replies is in **screen** pixels, same basis as `ui` rows: `screen = frame * screenW / frameW`, `l,t` floored, `r,b` ceiled, clamped to the screen.
- Reply copy (exact):
  - same: `unchanged since your last screenshot (diff=false for the full image)`
  - parts: `N region(s) changed since your last screenshot; the rest is unchanged`, then per region `region K: L,T,R,B (screen px)` + image (K from 1).
- `diff` absent/false clears the device's baseline; a `target` capture neither uses nor touches it; not `in_process()` → `diff` ignored.
- Commits end with `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.

**Plan ruling (deviates from spec §4.1 "fallback → empty hashes"):** the daemon only keeps a mirror up during a burst (3 shots in 5 s), so an agent's spaced-out screenshots normally take the fallback path. With empty hashes there, diff would almost never work. So `screenshot_diff` hashes whatever bitmap it captured — mirror frame, `DisplayCapture` bitmap, or the scaled `takeScreenshot` — and returns hashes in every case. Paths that produce different pixels only cost a `full` (all tiles differ); they can never produce a false `same`. Task 2 updates the spec line.

## Review Focus

1. Frame stride padding (`rowBytes/4 > w`) must not affect hashes — tested in Task 1 (`paddingIgnored`).
2. Changing `size`/`native` between diff calls must give `full`, never crops at the wrong scale — Task 1 (`sizeMismatchIsFull`) + Task 3 (`since_dropped_when_size_changes`).
3. A malformed / truncated `since` (agent restart, garbage) must give `full`, not an error — Task 1 (`malformedSinceIsFull`).
4. Edge tiles narrower than 32 px (346 = 10×32+26) must still be compared and their rect clamped to the frame — Task 1 (`edgeTileRect`).
5. Rotation between calls changes W,H → `full` — covered by the W,H check in item 2; device step in Task 4 optional.

---

### Task 1: `ShotDiff` — tile hashes, baseline string, verdict

**Files:**
- Modify: `daemon/core/build.gradle.kts` (add `testImplementation("junit:junit:4.13.2")`)
- Create: `daemon/core/src/main/kotlin/dev/mobileax/daemon/ShotDiff.kt`
- Test: `daemon/core/src/test/kotlin/dev/mobileax/daemon/ShotDiffTest.kt`

**Interfaces:**
- Produces:
  ```kotlin
  internal object ShotDiff {
      const val DEFAULT_TILE = 32
      fun hashes(px: IntArray, rowPix: Int, w: Int, h: Int, tile: Int): LongArray      // row-major tiles
      fun base(w: Int, h: Int, tile: Int, hashes: LongArray): String                    // "W,H,TILE:BASE64"
      fun parseBase(since: String?, w: Int, h: Int, tile: Int): LongArray?              // null: absent, malformed, or W/H/TILE/count mismatch
      fun decide(cur: LongArray, prev: LongArray?, w: Int, h: Int, tile: Int): Verdict
      sealed interface Verdict {
          object Full : Verdict
          object Same : Verdict
          class Parts(val rects: List<IntArray>) : Verdict   // frame px [l,t,r,b), r/b exclusive, clamped to w/h
      }
  }
  ```

- [ ] **Step 1: Write the failing tests** (helper: `frame(w,h,rowPix)` = IntArray filled with a fixed pattern; `paint(px,rowPix,x,y,w,h,color)`)
  - `sameFrameIsSame`: hashes of one frame vs itself → `Verdict.Same`.
  - `oneTileChangedIsOnePart`: 346×768, change pixel (40,70) → `Parts` with one rect `[32,64,64,96]`.
  - `twoDistantRegionsAreTwoParts`: change (5,5) and (300,700) → 2 rects.
  - `adjacentTilesAreOneRegion`: change (31,0) and (32,32) (diagonal neighbours) → 1 rect `[0,0,64,64]`.
  - `fourRegionsIsFull`: four isolated changed tiles → `Full`.
  - `overHalfAreaIsFull`: repaint the top 60% of the frame → `Full`.
  - `noSinceIsFull`: `decide(cur, null, …)` → `Full`.
  - `sizeMismatchIsFull`: `parseBase(base(346,768,32,h), 360,768,32)` → null; also tile 64 → null.
  - `malformedSinceIsFull`: `parseBase("x", …)`, `parseBase("346,768,32:@@", …)`, base64 one tile short → null.
  - `roundTrip`: `parseBase(base(w,h,t,h0), w,h,t)` contentEquals `h0`.
  - `paddingIgnored`: same visible pixels, rowPix 352 vs 346 with different garbage in the padding → equal hash arrays.
  - `edgeTileRect`: change pixel (345,767) → one rect `[320,736,346,768]`.
  - `singlePixelChangeChangesHash`: flipping the low bit of one pixel in a tile changes that tile's hash (guards a weak mix).

- [ ] **Step 2: Run tests to verify they fail**
  Run: `cd daemon && ./gradlew :core:testDebugUnitTest --tests '*ShotDiffTest*' -q`
  Expected: compile failure, `ShotDiff` unresolved.

- [ ] **Step 3: Implement `ShotDiff`**
  - Hash per tile: start `0xcbf29ce484222325`, for each pixel `h = (h xor v.toLong()) * 0x100000001b3`, then a final avalanche (`h ^= h ushr 33; h *= -0xae502812aa7333L; h ^= h ushr 33`). Pixel offset `y*rowPix + x`, only `x < w`.
  - `base`: `"$w,$h,$tile:" + java.util.Base64.getEncoder().encodeToString(bytes)` with each hash big-endian.
  - `parseBase`: split on the first `:`; the prefix must equal `"$w,$h,$tile"`; decode in try/catch; byte count must be `8 * tilesX * tilesY`.
  - `decide`: changed-tile grid → 8-connected components (iterative BFS/stack) → per-component tile bbox → pixel rect clamped to w/h. `>3` components or Σ rect areas `* 2 > w*h` → `Full`.

- [ ] **Step 4: Run tests to verify they pass**
  Run: same command. Expected: 13 tests PASS.

- [ ] **Step 5: Commit**
  ```bash
  git add daemon/core/build.gradle.kts daemon/core/src/main/kotlin/dev/mobileax/daemon/ShotDiff.kt daemon/core/src/test/kotlin/dev/mobileax/daemon/ShotDiffTest.kt
  git commit -m "daemon: ShotDiff, tile hashes and the changed-region verdict"
  ```

### Task 2: daemon verb `screenshot_diff`

**Files:**
- Modify: `daemon/core/src/main/kotlin/dev/mobileax/daemon/Screenshot.kt` (new `captureDiff`, `Mirror.withFrame` use; `CaptureArgs.since`)
- Modify: `daemon/core/src/main/kotlin/dev/mobileax/daemon/Server.kt:104-118, 392-424` (route `screenshot_diff`, parse `since`)
- Modify: `daemon/core/src/main/kotlin/dev/mobileax/daemon/Dispatch.kt:47`
- Modify: `docs/wire.md` (Capture section), spec §4.1 fallback line (plan ruling)
- Test: `scripts/wire-smoke.py` unchanged verbs; device check below

**Interfaces:**
- Consumes: Task 1 `ShotDiff`.
- Produces (wire): `screenshot_diff [size=N] [max=1] [q=N] [tile=N] [since=W,H,TILE:BASE64]` → one frame: `u32 BE header length` + UTF-8 JSON
  `{"kind":"same|parts|full","w":W,"h":H,"screen":[SW,SH],"tile":T,"hashes":"W,H,T:…","parts":[{"rect":[l,t,r,b],"len":N}]}` + the images concatenated in `parts` order. `full` has one part with rect `[0,0,SW,SH]`; `same` has `"parts":[]`. Errors stay `ERR:...` text (no header).
- Kotlin: `suspend fun Screenshot.captureDiff(args: CaptureArgs): ByteArray`; `CaptureArgs.since: String?`; `CaptureArgs.tile` reused (0 → `ShotDiff.DEFAULT_TILE`).

- [ ] **Step 1: Implement `captureDiff`.** Bitmap source, same order as `capture`: `mirrorIfWorth(longEdge)` → inside `withFrame { bmp, rowPix -> … }` on `Loop.Work` (w,h = `outW`,`outH`); else `DisplayCapture.capture(s, null, screen…)`; else `ua.takeScreenshot()` scaled like `fallbackCapture`. Then one shared function `diffReply(bmp, rowPix, w, h, screen: Point, args): ByteArray` that: copies pixels (`IntArray(rowPix*bmp.height)` via `copyPixelsToBuffer(IntBuffer.wrap)`), hashes, `parseBase(args.since…)`, `decide`, crops with `Bitmap.createBitmap(bmp, l, t, r-l, b-t)` and encodes with the existing private `encode`, maps rects to screen px (Global Constraints rule), writes header + images. Recycle crops and any fallback bitmap.
- [ ] **Step 2: Wire it.** `Dispatch.kt:47` adds `"screenshot_diff"`; `Server.capture` routes it to `h.shot.captureDiff(parseScreenshotArgs(cmd))` and reports errors like `screenshot`; `parseScreenshotArgs` gains `"since" -> a.since = v`.
- [ ] **Step 3: Build.** Run: `cd daemon && ./gradlew :core:testDebugUnitTest mobaxJar -q` Expected: BUILD SUCCESSFUL.
- [ ] **Step 4: Device check** (emulator-5554, scratch script `shotdiff.py` using `scripts/wire-smoke.py` helpers): call `screenshot_diff` with no since → `kind=full`, one image decodes to W×H; call again with returned hashes on a static screen → `same`, zero bytes after header; toggle a Settings switch (`input tap` at a `ui` row's centre) → `parts`, each rect contains the tapped point, each image decodes; also call with since built for a different size → `full`. Do it once with the mirror path (3 quick calls first) and once spaced >5 s apart (fallback path).
  Expected: all four outcomes as listed on both paths.
- [ ] **Step 5: Docs.** `docs/wire.md` Capture section: the verb line and the response layout above. Spec §4.1: replace the fallback bullet with the plan ruling (hashes on every path).
- [ ] **Step 6: Regression.** Run: `scripts/wire-smoke.py` against the new jar. Expected: same pass list as main.
- [ ] **Step 7: Commit**
  ```bash
  git add daemon/core/src/main/kotlin/dev/mobileax/daemon/{Screenshot,Server,Dispatch}.kt docs/wire.md docs/superpowers/specs/2026-12-02-screenshot-diff-design.md
  git commit -m "daemon: screenshot_diff, changed regions against the caller's tile hashes"
  ```

### Task 3: MCP `diff` parameter and per-device baseline

**Files:**
- Modify: `mobax-cli/src/mcp.rs` — `Engine` (≈217-256), `Engine::screenshot` (≈714), tool schema (≈956), handler (≈1144-1185), tests module (≈1777)

**Interfaces:**
- Consumes: Task 2 wire format.
- Produces:
  ```rust
  struct ShotBase { size: i64, native: bool, hashes: String }        // Engine.shots: Mutex<HashMap<Target, ShotBase>>
  struct ShotDiff { kind: String, hashes: String, parts: Vec<((i64,i64,i64,i64), Vec<u8>)> }
  fn parse_shot_diff(bytes: &[u8]) -> Result<ShotDiff, String>
  fn since_for(base: Option<&ShotBase>, size: i64, native: bool) -> Option<&str>
  fn shot_diff_json(d: &ShotDiff) -> String                           // MCP tools/call result
  impl Engine { fn screenshot_diff(&self, device: Option<&str>, size: Option<i64>, native: bool) -> Result<ShotDiff, String>; fn forget_shot(&self, device: Option<&str>) }
  ```

- [ ] **Step 1: Write the failing tests** in `mod tests`:
  - `parse_shot_diff_splits_parts`: build bytes = u32 BE len + `{"kind":"parts",…,"hashes":"10,20,32:AA==","parts":[{"rect":[1,2,3,4],"len":3},{"rect":[5,6,7,8],"len":2}]}` + `abc` + `de` → 2 parts, rects and bytes match, hashes kept.
  - `parse_shot_diff_rejects_short`: header len past the end, or part lengths past the end → `Err`; bytes starting `ERR:` → `Err` with that text.
  - `since_dropped_when_size_changes`: base `{768,false,"h"}`: `since_for(Some(&b),768,false)==Some("h")`; size 1024 → None; native true → None; None base → None; empty hashes → None.
  - `same_reply_has_no_image`: `shot_diff_json(kind same)` contains the exact same-copy and no `"type":"image"`.
  - `parts_reply_pairs_text_and_image`: 2 parts → contains `2 region(s) changed since your last screenshot; the rest is unchanged`, `region 1: 1,2,3,4 (screen px)`, `region 2: 5,6,7,8 (screen px)`, and exactly 2 `"type":"image"`.
  - `full_reply_is_one_image`: kind full → one image, no region text.
  - `screenshot_takes_diff`: schema contains `"diff"`.
- [ ] **Step 2: Run to fail.** Run: `cargo test -p mobax-cli mcp::tests -q` Expected: compile errors for the new names.
- [ ] **Step 3: Implement.** `parse_shot_diff` with `json::parse` / `obj_get` / `as_arr` / `as_num`. `screenshot_diff` sends `screenshot_diff size=N` or `max=1`, plus ` since=…` from `since_for`, then stores `ShotBase` (or removes it when `hashes` is empty). Handler: `diff` true + no `target` + `in_process()` → diff path; else today's path, and when `target` is None call `forget_shot`. Schema: `"diff":{"type":"boolean","description":"only what changed since your last screenshot of this device (same/regions/full); use when you still have that image in context"}`. Tool description unchanged except appending one sentence: `With diff, only what changed since your last screenshot.`
- [ ] **Step 4: Run to pass.** Run: `cargo test --workspace -q` Expected: all pass (131 + 7).
- [ ] **Step 5: Commit**
  ```bash
  git add mobax-cli/src/mcp.rs
  git commit -m "mcp: screenshot diff, only what changed since the last screenshot"
  ```

### Task 4: end-to-end on the emulator

**Files:** scratch only (`shotdiff_mcp.py` in the session scratchpad); no repo changes unless a bug is found.

- [ ] **Step 1:** Build `cargo build -p mobax-cli`, push the Task 2 jar (`mobax use` path the MCP takes). Drive `target/debug/mobax mcp` over stdin JSON-RPC: `use`, `screenshot diff:true` (expect one image), again (expect the same-copy, no image), `tap` a Settings toggle, `screenshot diff:true` (expect region text + images whose rects contain the toggle's `ui` centre), `screenshot` (no diff), `screenshot diff:true` (expect full: baseline cleared), `screenshot diff:true size:1024` (expect full).
  Expected: each reply as listed. Record image pixel sizes and the ~w*h/750 token estimate for the report.
