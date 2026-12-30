# 단풍전용와이파이드라이버 (Danpung-Only-WiFidriver)

내장 Wi-Fi가 없는 Gen5W 헤드유닛에서 **Realtek USB Wi-Fi 동글로 차량 핫스팟을 띄워**, 단풍(Danpung)의 무선 Android Auto·CarPlay를 쓸 수 있게 하는 NEMESIS 패키지입니다.

쏘나타 DN8 HEV(tcc897x, Android 4.4, 커널 `3.18.24-tcc`)에서 확인했습니다. 설치 파일은 [릴리스](https://github.com/skystory/Danpung-Only-WiFidriver/releases)에 있습니다.

## 주요 기능

- 꽂은 동글에 맞는 드라이버를 자동으로 고릅니다(9종).
- 순정 Wi-Fi가 동글(`wlan0`)로 핫스팟을 띄우고, 시동에 맞춰 켜고 끕니다.
- 시동 직후 Android Auto가 스스로 붙지 않으면 대신 연결을 요청합니다.
- NEMESIS의 **런처** 버튼으로 상태와 로그를 보고 USB에 저장합니다.

## 필요한 것

| 대상 | 조건 |
| --- | --- |
| 헤드유닛 | Gen5W tcc897x 또는 tcc803x, 커널 `3.18.24-tcc` |
| NEMESIS | `usb-handler` 1.17.1 이상 (패키지 설정 화면은 1.18.0 이상) |
| 동글 | 아래 칩을 쓰는 USB 무선랜 |

| 칩 | 지원 동글 예 | 차에서 확인 |
| --- | --- | --- |
| RTL8851BU | ipTIME AX900mini, D-Link AX9U | 됨 |
| RTL8812BU/8822BU | ipTIME A3000UA, TP-Link Archer T3U | 됨 |
| RTL8852BU·8852AU·8852CU, RTL8812AU·8814AU, RTL8811CU/8821CU, RTL8811AU/8821AU | [전체 표](docs/GUIDE.md#드라이버-9종과-동작-순서) | 아직 |

## 설치

1. 같은 동글을 쓰는 다른 무선 프로젝션 패키지와 이 패키지의 1.x 버전이 있으면 먼저 제거합니다.
2. **USB ADB를 끕니다.** 켜져 있으면 동글이 보이지 않습니다.
3. 차를 세우고 동글을 뺀 상태에서 둘 중 하나로 설치합니다.
   - `Danpung-Only-WiFidriver-<버전>-usb.zip`: 압축을 풀어 USB 최상위에 `NEMESIS.data`와 `packages/`가 오게 넣고 꽂습니다.
   - `Danpung-Only-WiFidriver-<버전>-nemesis.zip`: NEMESIS Manager로 설치합니다.
4. 동글을 꽂고 재부팅한 뒤 NEMESIS에서 **단풍전용와이파이드라이버 → 런처**로 상태를 확인합니다. 결과가 초록이면 정상입니다.

## 주의할 점

- 커널에 직접 드라이버를 올립니다. 커널 버전이 다르면 올리지 않지만, 만일을 위해 안전모드 USB를 준비해 두세요.
- 문제가 생기면 **동글을 빼고 재부팅**하면 돌아옵니다. 같은 드라이버가 연속 두 번 실패하면 스스로 쉽니다.

동작 방식, 패키지 설정, 로그 보는 법은 [상세 안내](docs/GUIDE.md)에 있습니다.

## 폴더 구조

| 폴더 | 내용 |
| --- | --- |
| `package/` | NEMESIS 패키지에 그대로 들어가는 파일: 정보, 서비스 스크립트, 도우미(`bin/`), 드라이버(`modules/`) |
| `app/` | 상태 화면 앱 |
| `daemon/` | 핫스팟 데몬(`ApDaemon.java`) |
| `native/` | 도우미·HAL 게이트·대역 bcmdhd 소스와 [드라이버 패치](native/driver-patches/README.md) |
| `tools/` | 빌드·배포 스크립트 |
| `docs/` | 상세 안내 |
| `dist/` | 만들어진 설치 파일(저장소에 없음) |

## 빌드와 배포

Windows에서 Android Studio(JDK 17 이상, Android SDK)와 Python 3이 필요합니다.

| 명령 | 하는 일 |
| --- | --- |
| `build.bat` | 시험하고 빌드해 `dist/`에 `Danpung-Only-WiFidriver-<버전>-usb.zip`, `Danpung-Only-WiFidriver-<버전>-nemesis.zip` 만들기 |
| `build.bat -Version 1.2.3` | 버전을 올리고 빌드 |
| `release.bat` | 작업 메모의 새 작업을 읽어 커밋·푸시하고, 새 버전이면 GitHub 릴리스까지 만들기 (관리자용) |
| `release.bat -DryRun` | 무엇을 올릴지 미리보기 |

Linux에서는 `PLATFORM_JAR`와 `D8_JAR`(또는 `BUILD_TOOLS`)를 지정하고 `python3 tools/build_app.py`를 실행합니다.

서명 키 `app/release.keystore`는 저장소에 없습니다. 다른 키로 서명한 앱은 이미 설치한 앱을 업데이트할 수 없습니다.

드라이버 모듈(`package/modules/*/*.ko.xz`)도 저장소에 없습니다. 릴리스의 `-nemesis.zip`에서 `modules/` 폴더를 꺼내 `package/` 아래에 넣은 뒤 빌드하세요. `package/bin/`의 도우미와 드라이버 모듈은 미리 빌드한 파일이라 `build.bat`이 다시 만들지 않습니다.

## 저장소에 올리지 않는 것

서명 키, 작업 메모(`WORKLOG.md`), 빌드 결과(`dist/`, `build/`, `out/`), PC 설정, 로그는 올리지 않습니다. 규칙은 [`.gitignore`](.gitignore)에 있습니다. 설치 파일은 릴리스에서 받을 수 있습니다.

## 라이선스

GPL-2.0 ([LICENSE](LICENSE)). 드라이버 모듈은 각 원본 드라이버 소스(GPL-2.0)에 [`native/driver-patches/`](native/driver-patches/)의 패치를 적용해 빌드했습니다.
