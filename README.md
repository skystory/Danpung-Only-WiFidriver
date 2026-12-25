# 단풍전용와이파이드라이버 (Danpung-Only-WiFidriver)

내장 Wi-Fi 가 없는 Gen5W 헤드유닛(현대 쏘나타 DN8 HEV 등, tcc897x/tcc803x · Android 4.4 · 커널 `3.18.24-tcc`)에서
Realtek USB Wi-Fi 동글로 순정 핫스팟을 띄워, 단풍(Danpung)의 무선 Android Auto·CarPlay 를 쓸 수 있게 하는 NEMESIS 패키지입니다.

## 하는 일

- 꽂힌 동글의 칩에 맞는 드라이버를 골라 올림 — 9종: RTL8851BU, RTL88x2BU, RTL8832BU/8852BU, RTL8832AU/8852AU,
  RTL8832CU/8852CU, RTL8812AU, RTL8814AU, RTL8811CU/8821CU, RTL8811AU/8821AU (지원 동글 표: [`driver-only/README.md`](driver-only/README.md))
- 순정 Wi-Fi 가 동글(`wlan0`)로 핫스팟을 띄우도록 연결(순정 HAL 게이트 + 대역 `bcmdhd`), 시동에 맞춰 핫스팟을 켜고 끔
- 시동 직후 Android Auto 가 저절로 붙지 않으면 순정 프로젝션 서비스에 연결을 대신 요청(AA 깨우기)
- NEMESIS '런처'로 상태 화면: 항목별 상태, 리포트·핫스팟 로그·드라이버 로그, USB 저장, 로그 삭제

## 설치

1. 같은 동글 드라이버를 올리는 다른 무선 프로젝션 패키지가 있으면 먼저 제거하고, USB ADB 를 끕니다.
2. 릴리스에서 둘 중 하나로 설치합니다(NEMESIS `usb-handler` 1.17.1 이상).
   - `Danpung-Only-WiFidriver-<버전>-usb.zip` — 압축을 풀어 USB 최상위에 `NEMESIS.data` 와 `packages/` 가 오게 넣고 헤드유닛에 꽂음
   - `Danpung-Only-WiFidriver-<버전>-nemesis.zip` — NEMESIS 패키지 그대로(패키지 스토어 제출·NEMESIS Manager 설치용)
3. 동글을 꽂고 재부팅한 뒤, NEMESIS 에서 **단풍전용와이파이드라이버 → 런처**로 상태를 확인합니다.

자세한 안내는 [`README-KO.md`](README-KO.md), 동작 방식·로그 보는 법은 [`driver-only/README.md`](driver-only/README.md),
변경 내역은 [`CHANGES-KO.md`](CHANGES-KO.md) 에 있습니다.

## 저장소 구성

| 경로 | 내용 |
|---|---|
| `driver-only/` | 패키지 원본: `NEMESIS.data`, 서비스 스크립트, `bin/hal-gate` |
| `driver-only/src/` | 핫스팟 데몬(`ApDaemon.java`), 상태 앱(`app/`), 도우미(`wifihelper.c`), HAL 게이트 조각(`gate/`), 대역 bcmdhd, 드라이버 패치(`driver-patches/`) |

빌드 결과물(`.ko`·`.ko.xz`·`.dex`·`.apk`)과 설치 zip 은 저장소에 넣지 않고 릴리스에 올립니다.

## 라이선스

GPL-2.0 ([`LICENSE`](LICENSE)). 드라이버 모듈은 각 upstream 드라이버 소스(GPL-2.0)에
[`driver-only/src/driver-patches/`](driver-only/src/driver-patches/) 의 패치를 적용해 빌드합니다.
