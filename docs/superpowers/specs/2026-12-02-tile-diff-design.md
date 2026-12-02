# `stream_tilejpeg` 변경 감지를 해시에서 직접 비교로 — 설계

날짜: 2026-12-02 · 대상: `daemon/core/src/main/kotlin/dev/mobileax/daemon/TileStreamer.kt`

## 1. 의도와 이유

`TileStreamer`는 프레임마다 모든 타일에 대해 `Bitmap.getPixels`(타일마다 JNI 왕복 + premultiplied→ARGB 변환)를
부르고 `31*h + a[i]` 해시를 계산한다. 해시는 앞 결과에 의존해 벡터화가 안 되고, 32비트 충돌이 나면 바뀐 타일이
전송되지 않아 뷰어에 옛 그림이 남는다. 0.5초마다 나가는 keep-alive도 새 프레임이 없는데 프레임 전체를 다시 해시한다.

NDK 없이 줄일 수 있는지 스파이크로 쟀다(API 37 arm64 에뮬레이터, 128px 타일, p50, 변경 감지만).

| 1080×2400 | 지금 (`getPixels`+해시) | `int[]` 직접 비교 | `Arrays.mismatch` | `ByteBuffer.mismatch` | `Bitmap.sameAs` 전체 |
|---|---:|---:|---:|---:|---:|
| 정지 화면 | 4.8–5.9 ms | 3.0–3.6 ms | 7.2–7.9 ms | 54.8 ms | 0.21–0.28 ms |
| 타일 하나만 변경 | 4.4 ms | 2.5–2.7 ms | — | — | — |
| 전부 변경 | 4.3–4.7 ms | 0.20–0.24 ms | 0.21 ms | 0.21 ms | — |

- `Arrays.mismatch`/`ByteBuffer.mismatch`는 ART에서 벡터화되지 않아 탈락.
- 평범한 `int[]` 루프가 NDK 없이 가장 빠르다. 첫 차이에서 끝나서 화면 전체가 바뀌면 거의 복사 비용뿐이다.
- 정지 화면은 비교 자체가 필요 없다: 새 프레임이 오지 않으면 `Mirror.frameSeq`가 그대로다.

## 2. 목표 / 비목표 / 안티목표

**목표**
- 새 프레임이 없으면(`frameSeq` 불변, 강제 keyframe 아님) 픽셀을 읽지 않고 빈 delta를 보낸다.
- 새 프레임이면 `copyPixelsToBuffer`로 `int[]`에 한 번 꺼내 이전에 보낸 프레임과 타일별로 직접 비교한다.
- 바뀐 타일은 해시 충돌 없이 항상 전송된다.

**비목표**
- JPEG 인코딩(`writeKeyframe`/`writeDelta`) 변경, libjpeg-turbo/NDK 도입. 별도 작업으로 판단한다.
- 와이어 포맷, 호스트(CLI·viewer·TUI) 변경.

**안티목표**
- `Bitmap` 참조를 프레임 교체 뒤까지 붙잡는 것. `absorbHardware`는 이전 비트맵을 바로 `recycle()`하고,
  API 28 경로(`absorbLocked`)는 이전 비트맵을 다음 프레임 버퍼로 재사용한다.
- 바뀐 타일을 하나라도 놓치는 것(뷰어 그림이 깨짐).

## 3. 접근법

| 접근 | 장단점 | 결정 |
|---|---|---|
| A. `Bitmap.sameAs` 선검사 + `int[]` 비교 | 정지 화면 0.2 ms. 이전 `Bitmap`을 붙잡아야 해서 위의 재활용 문제에 걸린다 | 버림 |
| B. `frameSeq` 선검사 + `int[]` 비교 | 정지 화면은 비교 0. 기존 필드만 쓴다. 이전 프레임은 `int[]` 복사본이라 수명 문제 없음 | **채택** |
| C. JNI `memcmp` + libjpeg-turbo | 일부 변경 프레임에서 2–3 ms 더 줄 여지. ABI 4종 빌드와 jar의 `.so` 로딩이 필요 | 보류 |

사용자가 G+E 조합 스파이크 결과를 보고 진행을 골랐고, `sameAs` 대신 `frameSeq`를 쓰는 B로 바꾼 설계를 승인했다.

## 4. 설계

- `withFrame` 블록은 이미 `frameMutex` 아래에서 돈다. 그 안에서 `mirror.frameSeq`를 읽으면 비트맵과 번호가 일치한다.
- 상태: `lastSeq: Long = -1`, `cur: IntArray`, `prev: IntArray`, `rowPix: Int`(비트맵의 실제 줄 너비 = `bmp.width`).
- `bmp.width`나 높이가 바뀌면(회전, 재생성) 배열을 다시 만들고 keyframe을 강제한다.
- 흐름: 강제 아님 && `seq == lastSeq` → `EMPTY_DELTA`. 아니면 `bmp.copyPixelsToBuffer(IntBuffer.wrap(cur))`,
  타일별 비교(`off = y * rowPix + tx`, 첫 차이에서 다음 타일로), keyframe/delta 작성, `cur`↔`prev` 교체, `lastSeq = seq`.
- `copyPixelsToBuffer`는 비트맵 바이트 순서(RGBA) 그대로 복사한다. 같은 방식으로 꺼낸 두 배열의 동등 비교라 순서는 상관없다.
- 메모리: 스트림당 `int[]` 두 장(1080×2400에서 약 20 MB). `stream_tilejpeg`는 `--codec tilejpeg`일 때만 돈다.

## 5. 검증

데몬에 단위 테스트가 없어서 기기에서 확인한다.
- 측정: 변경 감지 시간을 로그로 남겨(임시) 전후를 비교한다.
- 정확성: `mobax see --codec tilejpeg`로 정지 화면, 스크롤, 화면 전환에서 그림이 깨지지 않는지 본다.
  `frameSeq`가 정지 화면에서 정말 멈추는지도 여기서 확인한다.
- 회귀: `scripts/wire-smoke.py`.

## 6. 빌더에게 남긴 것
- 임시 측정 로그는 커밋 전에 지운다.
