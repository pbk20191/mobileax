# `mobax mcp --help` — 짧은 설계

## 의도
스크립트가 `mobax mcp`를 stdio로 쓰는 방법을 바이너리 자신이 알려준다. 버전이 항상 맞고,
레포나 웹 문서가 없는 번들 설치에서도 보인다. 보조 스크립트 동봉(바이너리 리소스 포함)의 대안.

## 현재
`mobax mcp --help`는 도움말 없이 서버로 시작해 빈 stdin에 바로 끝난다. `mobax --help`에는
"MCP server on stdio" 한 줄뿐. MCP 안내문은 번들에 없는 `docs/cookbook.md`를 가리킨다.

## 검토한 방식
- 보조 스크립트를 번들 파일로 동봉 — 패키저 두 곳 수정, 버전 어긋남 가능. 보류.
- 바이너리에 넣고 버전별 폴더로 꺼내기 — 동작은 좋으나 지금 외부 사용자가 없어 급하지 않다. 보류.
- **채택: `--help`를 개선**한다. 도구 목록은 서버의 도구 표에서 만들어 늘 맞는다.

## 정해진 것
- `mobax mcp --help` / `-h` (어느 위치든): stdin을 읽지 않고 도움말을 stdout에 내고 0으로 끝난다.
- 내용: 요청 한 줄 예시(핸드셰이크 불필요), 규칙(`id`로 응답 맞추기, `isError`,
  `content`의 text/image 부분, stdin 닫으면 종료, 로그는 stderr, `--device`, 먼저 `use`),
  즉시 확인(`wait` + `timeout_ms:0`), 도구 목록(이름, 인자 — 필수는 표시, 한 줄 설명),
  python 최소 예제, cookbook 웹 주소
  (https://pbk20191.github.io/mobileax/cookbook/#scripts-that-see-what-the-agent-sees).
- `mobax mcp --help TOOL`: 그 도구의 설명과 인자(이름, 타입, 필수, 설명, enum). 모르는 도구면
  stderr에 도구 목록과 함께 알리고 2로 끝난다.
- MCP 안내문의 스크립트 한 줄은 `mobax mcp --help`를 가리킨다. 토큰 예산 2000 유지.
- `mobax --help`의 mcp 줄에 `--help` 언급을 더한다.

## 비목표
보조 스크립트 동봉, `--json` 구조화 응답, 기기 잠금 공유, 스크립트 저장 관례(별도 작업).

## 빌더에게 맡기는 것
도움말 문장과 열 배치. python 예제는 cookbook 것을 줄인 형태로, 실제 기기에서 돌아야 한다.
