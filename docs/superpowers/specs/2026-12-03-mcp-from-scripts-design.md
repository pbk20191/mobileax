# 스크립트에서 `mobax mcp` 쓰기 — 짧은 설계

## 의도
에이전트가 그때그때 짜서 한 번 돌리는 스크립트(node, python, bash)에서 HTTP 호출, adb와 함께
mobax 화면 조작을 MCP 도구와 같은 이름·같은 의미(settle 후 바뀐 것만, `@N` ref)로 부르게 한다.
조건과 반복은 스크립트 언어가 맡으니, 모델 왕복 없이 여러 단계를 판단하며 돌릴 수 있다
(code execution with MCP의 논지를 mobax에 적용).

## 목표 / 비목표
- 목표: 스크립트가 `mobax mcp`를 자식 프로세스로 띄워 stdin/stdout으로 `tools/call`을 주고받는 경로를
  공식 사용법으로 만든다. macOS, Linux, Windows 같은 방법.
- 비목표: 새 프로토콜, 네트워크 전송(`--listen`), `mobax call`, 상주 서버, batch 흐름 제어(A안, 보류).
- 반(反)목표: 도구 목록 토큰이 늘어 MCP만 쓰는 에이전트가 손해 보는 것.

## 검토한 방식
1. batch에 `if`/`optional`/`repeat` 수식어 — 싸지만 표현력이 한 단계짜리 판단에 그친다. 보류.
2. 기기 쪽 JS(androidx.javascriptengine 1.1 MessagePort) — 가능하지만 Context·WebView 의존, 일이 크다. 보류.
3. 새 JSON 줄 프로토콜 + 소켓/TCP 서버 + `mobax call` — 결국 MCP stdio를 다시 만드는 것.
   공유 상태가 필요하다고 봤으나 기존 MCP 동작(마지막으로 본 화면 대비 diff, `engine.left`로
   오래된 ref 거부, 에이전트는 스크립트가 끝난 뒤 다음 호출)으로 충분했다.
4. **채택: 기존 `mobax mcp` stdio를 스크립트에서 쓴다.** 핸드셰이크 없이 `tools/call`이 바로 동작함을
   에뮬레이터에서 확인(2026-12-03).

## 정해진 것
- 서버는 `initialize` 없이 `tools/call`을 받는다(`mcp.rs` `handle`). 이를 테스트로 고정한다.
- `tools/call`은 워커 스레드에서 돌아 응답 순서가 요청 순서와 다를 수 있다. 예제는 `id`로 응답을 맞춘다
  (가장 단순하게는 한 번에 하나씩 보내고 기다린다).
- 실패 판단은 결과의 `isError`, 본문은 `content[0].text`.
- 기기는 `arguments.device` 또는 `mobax mcp --device SERIAL`; 하나만 붙어 있으면 생략 가능.
- stdin을 닫으면 진행 중인 호출을 마치고 종료한다.
- 문서: `docs/cookbook.md`에 "스크립트에서 쓰기" 절. node, python, bash(`coproc`) 예제 각 20줄 안팎.

## 빌더에게 맡기는 것
- 예제의 정확한 모양(헬퍼 함수 이름 등).
- MCP 안내문(INSTRUCTIONS)에 스크립트 사용 한 줄을 넣을지: 토큰 예산 테스트(1920) 안에 들어갈 때만.
