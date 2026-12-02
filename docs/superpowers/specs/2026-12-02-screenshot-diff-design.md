# MCP `screenshot diff` — 직전 스크린샷 이후 바뀐 부분만 — 설계

날짜: 2026-12-02 · 대상: `mobax-cli/src/mcp.rs`, 데몬(`Screenshot.kt`, `Server.kt`/`Dispatch.kt`), `docs/wire.md`

## 1. 의도와 이유

MCP `screenshot`은 매번 화면 전체 JPEG을 보낸다. 에이전트가 같은 화면을 다시 찍거나 일부만 바뀐 화면을 찍어도
이미지 토큰을 통째로 낸다. Claude 이미지 토큰은 대략 가로×세로÷750이라, 기본 768px(346×768) 한 장이 약 350 토큰,
`native`(긴 변 1568px로 축소)가 약 1,500 토큰이다.

에이전트가 원할 때 "직전에 받은 스크린샷과 비교해 바뀐 부분만" 받을 수 있게 한다.
- 화면이 같으면 이미지 없이 한 줄.
- 일부만 바뀌었으면 바뀐 영역 조각만, 화면 좌표와 함께.

사용자 결정:
- **opt-in.** `screenshot`에 `diff: true`를 줄 때만 이 동작을 한다. 기본 동작은 바뀌지 않는다.
- **기준(에이전트가 마지막으로 받은 화면)은 MCP 서버가 든다.** 데몬은 상태를 갖지 않는다. 실기기 데몬은 클라이언트가
  없으면 30초 뒤 내려가고(`Lease`), "에이전트가 무엇을 봤나"는 MCP 세션의 정보라서다.
- **픽셀 대신 타일 해시를 든다.** 768px 기준 약 2 KB.

## 2. 목표 / 비목표 / 안티목표

**목표**
- `screenshot diff:true`의 응답이 셋 중 하나다: 같음(텍스트만) / 조각들(영역별 좌표 + 이미지) / 전체(지금과 같은 이미지).
- 해시와 조각이 같은 프레임에서 나온다(한 번의 왕복).
- 데몬 메모리가 늘지 않는다. MCP 서버는 기기당 수 KB.

**비목표**
- 기본 동작 변경, CLI(`mobax see`) 변경, `stream_*` 변경.
- `target`(요소 캡처)의 diff.
- 원격 데몬(`in_process()`가 아닌 경우)의 diff. 이 경우 `diff`는 무시하고 지금처럼 전체를 보낸다.

**안티목표**
- 바뀐 곳을 "같음"으로 보고하는 것. 에이전트가 옛 화면을 믿고 행동하게 된다. 그래서 해시는 64비트다.
- 조각의 좌표가 `ui` 행 좌표와 다른 기준인 것.

## 3. 접근법

| 접근 | 장단점 | 결정 |
|---|---|---|
| A. 데몬이 기준 프레임을 키별로 기억 | 왕복 1회. 데몬 메모리(768px 1 MB, native 10 MB/키), 데몬이 내려가면 기준 소실, 키 관리 필요 | 버림 |
| B. MCP 서버가 해시를 들고, 비교·자르기는 데몬이 한 번에 | 데몬 무상태, 기준이 세션과 같이 산다. 요청에 해시(약 2.8 KB base64)를 실음 | **채택** |
| C. MCP 서버가 JPEG을 풀어 비교·자르기 | 호스트에 JPEG 디코더/인코더 추가, 손실 압축 재압축 | 버림 |
| D. MCP 서버가 비교 후 바뀐 영역만 다시 요청 | 두 요청 사이 화면이 바뀌면 해시와 조각이 다른 프레임 | 버림 |

## 4. 설계

### 4.1 와이어: 새 verb `screenshot_diff`

```
screenshot_diff  [size=N] [max=1] [q=N] [tile=N] [since=BASE64]
```
- `size`/`max`/`q`는 `screenshot`과 같다. `tile` 기본 32.
- `since`: 직전 응답의 `hashes` 그대로(`W,H,TILE:BASE64`). 없거나 크기·타일이 맞지 않으면 전체.
- 응답(프레임 1개): `u32 BE 헤더길이` + 헤더(UTF-8 JSON) + 이미지 바이트를 이어 붙임.

```json
{"kind":"same|parts|full", "w":346, "h":768, "screen":[1080,2400], "tile":32,
 "hashes":"W,H,TILE:BASE64(u64 BE × 타일 수)",
 "parts":[{"rect":[l,t,r,b], "len":1234}]}
```
- `w`,`h`: 비교·인코딩한 프레임 크기. `screen`: 화면 크기(회전 반영). `rect`는 **화면 좌표**(`ui` 행과 같은 기준).
- `full`이면 이미지 하나(`parts`는 그 하나, rect=화면 전체). `same`이면 이미지 없음.
- (구현 중 변경) 해시는 미러가 없는 경로(`DisplayCapture`, `takeScreenshot`)에서도 그 비트맵으로 만든다.
  데몬은 스크린샷이 몰릴 때만 미러를 띄우므로, 띄엄띄엄 찍는 에이전트에게도 diff가 동작해야 해서다.
  경로가 바뀌어 픽셀이 다르면 `full`이 될 뿐 "같음" 오판은 없다. MCP는 빈 해시를 기준 없음으로 다룬다.
- (구현 중 변경) 데몬 명령은 256바이트로 제한되므로(`MAX_CMD`) `since=next`를 주고 해시 문자열을
  다음 프레임으로 보낸다.
- 오류는 지금처럼 `ERR:...` 텍스트.

### 4.2 데몬

- 미러(`mirrorIfWorth`)의 `withFrame` 안에서: `copyPixelsToBuffer` → 타일별 64비트 해시(줄 간격 `rowBytes/4`,
  화면 밖 패딩 제외) → `since`와 비교 → 판정 → 같은 비트맵에서 조각/전체 인코딩.
- 판정:
  - `since`가 없음/길이 불일치/`w`·`h`·`tile` 불일치 → `full`.
  - 바뀐 타일 0 → `same`.
  - 바뀐 타일을 8방향 연결 덩어리로 묶어 덩어리별 경계 사각형. 덩어리 3개 이하이고 사각형 넓이 합이 프레임의
    절반 이하 → `parts`. 아니면 `full`.
- 해시: 타일 픽셀 `int`를 순서대로 섞는 64비트 해시(예: `h = (h xor v) * 0x100000001b3`류 + 최종 섞기).
  해시·판정은 Android 의존 없는 순수 Kotlin(`ShotDiff.kt`)으로 두고 JVM 테스트로 고정.
- 기준은 크기와 한 묶음이다. 응답의 `hashes` 값 자체가 `W,H,TILE:BASE64` 형태이고(예: `346,768,32:AAAx…`),
  MCP는 이 문자열을 해석하지 않고 그대로 `since=`에 돌려준다. 데몬은 `W,H,TILE`이 지금 프레임과 다르면 `full`.
  크기가 달라도 타일 수가 같아 잘못 비교하는 일이 없다. MCP는 추가로 `size`/`native`가 바뀌면 `since`를 보내지 않는다.

### 4.3 MCP

- `screenshot` 스키마에 `"diff":{"type":"boolean","description":"…"}` 추가.
- `Engine`에 `shots: Mutex<HashMap<Target, ShotBase>>`, `ShotBase { size, native, w, h, hashes }`.
- `diff:true`, `target` 없음, `in_process()`: `screenshot_diff`를 `since`(같은 `size`/`native`일 때만)와 함께 호출하고
  응답의 `hashes`로 기준을 바꾼다(빈 해시면 기준 제거).
- `diff` 없음/false: 지금 경로 그대로, 그리고 기준을 지운다(에이전트가 새 전체 화면을 봤으므로 옛 기준으로 비교하면
  안 된다). `target` 캡처는 기준을 건드리지 않는다.
- 응답 문구(영어, 기존 도구 문구 톤):
  - same: `unchanged since your last screenshot (diff=false for the full image)`
  - parts: `N region(s) changed since your last screenshot; the rest is unchanged` 다음, 영역마다
    텍스트 `region K: L,T,R,B (screen px)` + 이미지.
  - full: 이미지 하나(지금과 같음).
- 도구 설명에 diff를 한 문장으로: 직전 스크린샷 이후 바뀐 부분만, 이전 이미지를 기억하고 있을 때 쓰라고.

## 5. 검증

- JVM 테스트(`ShotDiff`): 같은 프레임 → same; 타일 하나 변경 → parts 1개, 좌표; 떨어진 두 영역 → parts 2개;
  4개 영역 → full; 절반 초과 → full; 해시 길이 불일치 → full; 줄 패딩 변경 무시; 붙은 타일은 한 덩어리.
- Rust 테스트(`mcp.rs`): `screenshot_diff` 응답 파싱(헤더·조각 분리), 기준 저장/삭제 규칙(size 변경 시 since 생략,
  diff=false가 기준 지움), 응답 JSON 형태(same은 이미지 없음, parts는 text+image 쌍).
- 기기: MCP로 `screenshot diff:true` 두 번(같음), 토글 하나 누른 뒤(조각), 화면 전환 후(전체). 조각 좌표가 `ui` 행
  좌표와 맞는지, 조각 이미지가 그 영역인지 확인. 토큰은 이미지 크기로 추정해 보고.
- 회귀: `cargo test --workspace`, `wire-smoke.py`(기존 verb 무변화).

## 6. 내가 정한 것 (확인 부탁)
- 타일 32px, 덩어리 최대 3개, 넓이 절반 기준.
- `diff:false` 스크린샷은 기준을 지운다.
- 원격 데몬·미러 없는 경로에서는 조용히 전체로 동작한다.
- 응답 문구는 위 영어 문장.
