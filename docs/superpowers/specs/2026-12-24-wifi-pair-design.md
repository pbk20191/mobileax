# `mobax pair`: 케이블 없이 폰 붙이기

## 왜

USB 케이블을 없애는 것이 목표다. mobileAX는 adb 서버를 거치므로 무선 기기도
`adb devices`에 뜨면 쓸 수 있는 구조지만, 처음 붙이는 일은 `adb pair`를 직접
쳐야 하고, 같은 폰이 USB와 Wi-Fi로 함께 보이면 두 대로 세어 막힌다.

## 접근

- A. `use --wifi` (`adb tcpip`): 페어링이 없지만 재부팅마다 케이블이 필요하다.
- **B. `mobax pair` (무선 디버깅 페어링): 선택.** 컴퓨터마다 한 번이면 되고
  케이블이 전혀 필요 없다. Android 11 이상.
- C. 안내 문구만: 매번 손이 간다.

## 동작

### `mobax pair`

터미널에서 `adb pair --qr`를 그대로 띄운다. 폰에서 무선 디버깅 > QR 코드로
기기 페어링. 끝나면 adb가 그 폰에 붙을 때까지 최대 10초 기다렸다가 serial을
알려 주고, 안 붙으면 폰과 컴퓨터가 같은 Wi-Fi인지 보라고 한다.

`adb help`에 `--qr`가 없으면 QR 대신 아래의 코드 방식을 안내한다.

### `mobax pair CODE [IP:PORT]`

폰의 "페어링 코드로 기기 페어링" 화면에 뜬 6자리 코드. 주소를 빼면 mDNS의
`_adb-tls-pairing._tcp` 서비스에서 찾는다. 없거나 둘 이상이면 폰 화면의
IP:PORT를 함께 달라고 한다.

MCP에서는 `mobax` 도구로 이 형태만 받는다. 코드 없는 `pair`는 QR을 보여 줄
수 없으므로, 사용자에게 터미널에서 `mobax pair`를 실행해 달라고 답한다.

### 같은 폰은 한 대

adb가 스스로 붙인 무선 기기의 serial은
`adb-<하드웨어 serial>-<임의값>._adb-tls-connect._tcp`이고, USB의 serial은
`<하드웨어 serial>`이다. 하드웨어 serial이 같으면 같은 폰이다.

- 기기를 자동으로 고를 때 같은 폰은 하나로 세고 USB를 먼저 쓴다.
- 지정했거나 기억해 둔 serial이 붙어 있지 않으면, 같은 폰의 다른 연결을 쓴다.
  케이블을 빼도 `use` 없이 이어지고, 포트가 바뀌어도 이름은 그대로다.
- `adb connect`로 직접 붙인 `IP:PORT` 기기는 지금처럼 별개로 센다.

### 기기가 없을 때

mDNS에 무선 디버깅을 켠 기기가 보이면 "no devices" 오류에 그 이름과
`mobax pair`를 덧붙인다. 남의 폰일 수도 있으므로 자동으로 연결하지는 않는다.

## 하지 않는 것

- `adb tcpip`, `use --wifi`
- 폰의 무선 디버깅을 대신 켜기
- mDNS나 페어링 프로토콜을 직접 구현하기 (adb에 맡긴다)
- MCP 도구 추가 (토큰 예산 유지)

## 실제 폰으로 확인할 것

- QR과 코드로 각각 페어링한 뒤 `use`, `ui`, `tap`
- 케이블을 뺐을 때 데몬이 살아 있는지, 다음 호출이 이어지는지
- 무선 디버깅을 껐다 켠 뒤 다시 붙는지
- Wi-Fi에서 `ping` 왕복 시간. 0.5초 제한에 걸리면 무선 기기만 늘린다.

## 문서

README의 Install, `docs/cookbook.md`, `docs/sharp-edges.md`, `mobax --help`.
