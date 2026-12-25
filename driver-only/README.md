# 단풍전용와이파이드라이버 (Danpung-Only-WiFidriver)

> 표시 이름 **단풍전용와이파이드라이버**, NEMESIS id **`Danpung-Only-WiFidriver`**
> (NEMESIS id 는 영문·숫자·`-._` 만 쓸 수 있어 한글 이름은 표시 이름으로 씁니다).
> 2.0.0 에서 id 가 바뀌었습니다. 그 전 버전(1.x)이 설치돼 있으면 **먼저 삭제**한 뒤 설치하세요(함께 두면 드라이버를 서로 올리려 해 충돌).

Realtek USB 무선랜 동글(9개 칩 계열)의 **드라이버를 직접 로드**하고, 동글을 **순정 Wi-Fi처럼** 쓰게 하는 NEMESIS 패키지입니다.
꽂힌 동글의 USB id로 **9개 드라이버 중 맞는 것을 자동 선택**합니다. 내장 Wi-Fi 불필요.
핫스팟은 이 패키지가 띄우지 않습니다. **순정 Android Wi-Fi(netd → 순정 hostapd·dnsmasq)가 동글의 wlan0 으로 차 핫스팟을 띄우고**,
단풍(Danpung)은 이를 **순정 관리 경로(`ap=stock`)** 로 받아들여 무선 Android Auto·CarPlay 에 씁니다(2번 방식).

대상: Gen5W 내비 **tcc897x / tcc803x** (커널 3.18.24-tcc). 쏘나타 DN8 HEV 는 tcc897x 입니다.
플랫폼마다 커널 구조체 배치가 달라 드라이버를 **플랫폼별로 따로 빌드**해 넣었고, `ro.board.platform` 값으로 맞는 폴더를 씁니다.

---

## 드라이버 9종과 동작 순서

| 모듈 | 칩 | 등급 | 지원 동글(예) | 차에서 확인 |
|------|----|------|--------------|------|
| `8851bu` | RTL8851BU | AX900 1x1 | ipTIME AX900mini(`0bda:b831`), D-Link AX9U(`2001:332a`) | 됨 |
| `88x2bu` | RTL8812BU/8822BU | AC1200 2x2 | ipTIME A3000UA·AC1200 동글(`0bda:b812`), TP-Link Archer T3U(`2357:012d`) | 됨 |
| `8852bu` | RTL8832BU/8852BU | AX1800 2x2 | TP-Link Archer TX20U(`35bc:0100`)·TX20U Nano(`35bc:0108`), ASUS USB-AX55 Nano(`0b05:1a62`) | 아직 |
| `8852au` | RTL8832AU/8852AU | AX1800 2x2 | ipTIME AX2000U(`0bda:8832`), ASUS USB-AX56, D-Link DWA-X1850, TP-Link(`2357:013f`/`0141`) | 아직 |
| `8852cu` | RTL8832CU/8852CU | AX 2x2 (6GHz 는 못 씀) | TP-Link TXE70UH·TX50UH, MSI AXE5400 | 아직 |
| `8812au` | RTL8812AU | AC1200 2x2 | TP-Link(`2357:0101`/`0103`/`010d`), ASUS(`0b05:17d2`), Netgear(`0846:9051`) | 아직 |
| `8814au` | RTL8814AU | AC1900 4x4 | TP-Link(`2357:0106`), ASUS·Edimax·Netgear 4x4 동글 | 아직 |
| `8821cu` | RTL8811CU/8821CU | AC600 1x1 | 저가 AC600 나노(`0bda:c811`/`b820`) | 아직 |
| `8821au` | RTL8811AU/8821AU | AC600 1x1 | TP-Link(`2357:011e`/`011f`/`0120`), Netgear(`0846:9052`), D-Link(`2001:3314`) | 아직 |

- insmod 인자는 모두 `ifname=wlan%d if2name=rtwlan%d rtw_country_code=KR rtw_en_napi=0 rtw_en_gro=0 rtw_usbfs_block=1`에,
  절전 인자가 있는 드라이버는 절전 끔(`rtw_power_mgnt=0 rtw_ips_mode=0`, 옛 v5 계열은 `rtw_enusbss=0` 도)을 더합니다(`wifi.sh` `mod_meta`).
- 겹치는 ID `0b05:1a62`·`35bc:0100` 은 8852bu 가 맡습니다. 2x2 AX·4x4 동글은 전력을 많이 쓰니 고속 충전이 되는 포트에 꽂으세요.

- 드라이버 빌드는 **커널 맞춤**으로 고릅니다: 커널 버전이 `3.18.24-tcc` 여야 하고, 커널에 스택 보호(`__stack_chk_fail`)가 없으면
  `modules/nostack`(tcc897x 계열 설정, DN8 등), 있으면 `modules/stack`(tcc803x 계열 설정). 알려진 플랫폼과 어긋나면 올리지 않습니다.
- 동글이 **CD 모드**(`0bda:1a2b`/`1a2c`, 드라이버 설치 CD 로 잡힘)로 보이면 꺼내기 명령을 보내 Wi-Fi 모드로 바꿉니다(장치당 3번까지).

1. **AOA 가드**: 서비스가 시작되면 외부 USB 포트 버스(`dwc_otg`)의 빈 장치 번호 자리(002~127)에 빈 폴더를 만들어,
   새로 꽂히는 장치의 usbfs 노드가 생기지 않게 합니다. 순정 Android Auto 가 동글을 휴대폰으로 착각해 보내는
   **AOA(휴대폰 전환) 요청을 막기 위해서**입니다 — 동글 칩은 이 요청을 받으면 먹통이 됩니다.
   - 커널 드라이버(8851bu/88x2bu, USB 메모리)는 usbfs 를 쓰지 않아 영향이 없습니다.
   - 지원 동글·Realtek 장치가 아닌 것(**유선 연결용 휴대폰 등**)이 들어오면 자리를 풀어 줘서 유선 AA 는 그대로 됩니다.
   - 모뎀 컨트롤러(`tcc-ehci`) 버스는 막지 않습니다. 외부 포트가 `dwc_otg` 가 아닌 차는 동글이 붙었던 버스를 기억해 다음 부팅부터 막습니다.
   - 기록은 `/dev`(메모리)에 있어 재부팅하면 사라지고, 패키지를 지우면 풀립니다.
2. **동글이 보이면 맞는 드라이버를 올립니다.** 미리 기본값 드라이버를 올리지 않습니다(부팅 중 동글이 늦게 잡혀 엉뚱한 드라이버가 올라가던 문제 수정).
3. **동글 칩을 바꿔 꽂으면** 기존 드라이버는 그대로 두고(rmmod 는 헤드유닛 재부팅 위험) 맞는 드라이버를 추가로 올립니다.
4. **부팅 때부터 꽂혀 있던 동글**은 가드보다 먼저 잡혀 순정 요청을 받았을 수 있습니다. 상태 앱이 "뺐다 다시 꽂기"를 안내합니다.
   다시 꽂으면 막힌 자리로 들어가 보호됩니다.

## 순정 Wi-Fi 연동 (2번 방식: 순정 Wi-Fi 통합)

단풍은 Wi-Fi 를 셋으로 나눕니다: 내장 칩(1번), **순정 Wi-Fi 가 관리하는 USB wlan0(2번, `ap=stock`)**, 독립 hostapd AP(3번, `ap=usb`).
이 패키지는 2번(순정 Wi-Fi 통합) 방식입니다. 2.2.0 부터 핫스팟을 부팅 완료 직후(절전 복귀 때도) 바로 켜고, 2.3.0 부터 시동이 꺼지면 핫스팟을 끄고, 2.5.0 부터 NEMESIS '런처'로 상태 화면을 보며, 2.6.0 부터 드라이버 9종을 지원하고, 2.7.0 부터 시동 직후 AA 가 저절로 붙지 않으면 순정에 AA 연결을 대신 부탁합니다(AA 깨우기, 2.7.1 에서 부팅 직후 바로 붙도록 개선).

| 하는 일 | 방법 |
|---|---|
| 순정 HAL 이 동글을 드라이버로 보게 하기 | **HAL 게이트**: NEMESIS LivePatch 로 `libhardware_legacy.so` 의 "드라이버 적재 확인" 호출 한 곳을 "wlan0 이 있으면 적재됨" 함수로 바꿈(`bin/hal-gate`). 알려진 순정 파일 2종만 바꾸고 결과 md5 를 확인. **설치 후 한 번 재부팅하면** 걸림. |
| 게이트를 못 거는 차(모르는 라이브러리) | **대역 bcmdhd**: 동글 드라이버 뒤에 올려 `/proc/modules` 첫 줄에 유지 + `wlan.driver.status=ok` (HAL 이 첫 줄만 봄) |
| 핫스팟 켜기 | **핫스팟 데몬(서비스 ap)**: 부팅 완료 → 무선 프로젝션 기능 확인 → 동글 wlan0·HAL 준비 확인 → 순정 STA 끄기(`wifi_on=0`) → WPA2-PSK·비밀번호 8~63자 확인(고칠 때만 저장) → `setWifiApEnabledForConnectivity(null,true)` → `wifi_ap_on=0` |
| 핫스팟 감시 | 켜는 중 15초 멈춤 / 켜졌는데 hostapd 없음 10초 / 꺼짐 30초 / 프로젝션 모드(2) 아님 10초 / 일반 모드에 연결 기기 없음 20초 / 실패 → 껐다 켬. 무선 AA·CarPlay 연결(40515·7000) 중엔 손대지 않음, 20초 간격·10분에 6번까지 |
| AA 깨우기 (2.7.0~, 2.7.3 신호 기반) | 콜드 부팅 때 폰이 블루투스로 붙으면 AA 앱(GPM)이 폰 프로젝션에 "준비" 신호를 보내는데, 폰 프로젝션이 아직 뜨지 않았으면 그 신호를 놓치고 순정은 다시 보내지 않습니다. 핫스팟 데몬이 logcat 으로 그 신호와 폰 프로젝션 시작(`PP Service is Running`)을 지켜보다가, 신호를 놓쳤으면 시작 0.5초 뒤 순정 `phoneprojection` 서비스에 `connectPP(AA, 폰 주소)` 를 요청합니다(훅 없음). 신호가 시작 뒤에 오면 순정이 스스로 연결하므로 4초 지켜본 뒤에만 요청합니다. 폰이 준비되기 전에는 요청하지 않고(소용없음) 최대 3분 기다립니다. 대상 폰은 순정 기록에서 **자동 연결이 켜진 AA 폰**. 이미 연결됨·통화 중·후진 화면·순정 AA 설정 꺼짐이면 하지 않음. 끄려면 `/data/local/tmp/Danpung-Only-WiFidriver/aa-wake.off` 파일을 만듦 |
| AA 연결 감시 (2.7.3) | 시동이 켜져 있는 동안 AA 세션 시작·끊김을 핫스팟 로그에 적고(유지 시간, 이번 시동 끊김 횟수), 끊길 때의 커널 메시지(동글·USB·wlan0)와 hostapd·AA·블루투스의 끊김 원인 줄(`excessive missing acks`, `inactivity`, `AP-STA-DISCONNECTED`, 시간 초과 등)을 남김. 상태 화면 "AA 자동 연결" 줄에 끊김 횟수 표시 |
| 핫스팟 설정 | 켜기 전에 저장된 핫스팟 설정을 프로젝션 모드(`apMode=2`, `vendorSpecific`)로 맞춰 둠(단풍이 부팅 직후 핫스팟을 한 번 껐다 켜지 않게) |
| 네트워크 | eth0 의 `192.168.0.x` 삭제, 핫스팟이 켜져 있는 동안 `ip rule` 9780(192.168.0.0/24)·9781(wlan0 대역) → main |
| 핫스팟 준비 | `wifi.info.macaddress`, 비어 있으면 `wifi.info.channel=149`, 공장값 비움, `all_sta.list`·`dnsmasq.leases` |
| 드라이버 | 절대 rmmod 안 함, usbfs 차단·뽑힘 대비 패치, 국가 KR·NAPI/GRO 끔·88x2bu 절전 끔 |

- 순정 `bcmdhd` 가 이미 올라가 있는 차(내장 칩)에서는 대역 모듈을 쓰지 않습니다.
  단, 이번 부팅에 대역 모듈을 쓴 적이 있고 wlan0 이 동글 것이면(= 동글이 빠진 사이 순정 HAL 이 진짜 드라이버를 올려 둔 경우) 그것을 내리고 대역 모듈로 바꿉니다(2.7.0, 부팅당 5회까지).
- 삭제할 때는 정지 표시(`/dev/.danpungwifi-stop`)로 두 서비스를 먼저 멈춘 뒤 정리합니다(다시 설치하면 표시가 지워짐).

### 단풍 인식 확인
- 상태 화면(NEMESIS '런처')의 결과가 초록 `무선랜 USB 연결 정상, 순정 연동 준비됨`, 핫스팟 `핫스팟 켜짐(모드 2)`, 단풍 `단풍 ap=stock 대기` → 휴대폰 무선 연결 시 `단풍 ap=stock 사용 중`.
- 핫스팟 데몬 로그: NEMESIS 로그 화면 → `단풍전용와이파이드라이버 / ap`.
- 리포트의 "순정 Wi-Fi 연동" 부분: 연동 판정(첫 줄·status), 핫스팟 준비값, 순정 HAL 라이브러리 md5(게이트를 걸 수 있는 알려진 순정 파일인지),
  hostapd 와 부모(netd 여야 순정), 단풍 판정, `dumpsys wifi` 요약, HAL 문자열(도우미 `bin/wifihelper`, 소스 `src/wifihelper.c`).
- 단풍 conn.txt 에 `wifiproj ap=stock` 이 보이면 2번 경로로 인식된 것입니다.

## 왜 직접 insmod 방식인가 (이전 실패와의 차이)

| 구분 | 이전 (bcmdhd 심 방식) | **이번 (직접 insmod 방식)** |
|------|----------------------|----------------------------|
| 드라이버 로드 | `/system/wifi/bcmdhd.ko`에 심(shim) bind-mount 후 로드 | `insmod <모듈>.ko` **직접 로드** |
| 내장 Wi-Fi(bcmdhd.ko) | **필요** → DN8엔 없어서 실패(error 33) | **불필요** |
| 근거 | 기존 USB Wi-Fi 패키지 구조 | **드라이버 직접 로드**(이 차량서 동작 확인) |

---

## 설치 전 (중요)

1. **같은 동글 드라이버를 올리는 다른 무선 프로젝션 패키지가 있다면 먼저 제거하세요.**
   (같은 `8851bu`/`88x2bu` 드라이버를 올려 충돌 → `NEMESIS.data` 의 `depends` 에 충돌 패키지가 적혀 있어 함께 설치되지 않음)
2. **USB ADB를 끄세요.** USB ADB가 켜져 있으면 USB 포트가 host 모드가 아니라 **동글이 안 보입니다.**
   (이전에 "랜카드가 확인 안 됨"의 흔한 원인) — 상태 앱이 이걸 경고합니다.
3. 부트루프 대비: 문제가 생기면 **동글을 뽑고 재부팅**하면 복구됩니다. 가드가 2차 로드를 막습니다.

## 설치

- 배포 파일(릴리스·`dist/`) 두 가지 — 같은 패키지를 담고 있습니다.
  - `Danpung-Only-WiFidriver-<버전>-nemesis.zip`: NEMESIS 패키지 그대로(`NEMESIS.data` 가 맨 위). NEMESIS 패키지 스토어 제출·NEMESIS Manager 설치용
  - `Danpung-Only-WiFidriver-<버전>-usb.zip`: USB 설치용. 압축을 풀어 USB 최상위에 `NEMESIS.data` 와 `packages/` 가 오게 넣고 꽂음
- 설치 → 동글을 꽂고 재부팅.

## 확인 방법

NEMESIS/단풍 패키지 메뉴에서 **단풍전용와이파이드라이버 → 상태(앱)** 실행. 표시 항목:

- `[OK] USB Wi-Fi 동글 감지됨: <vid:pid> → 드라이버 '<8851bu|88x2bu>' 필요`
- `[OK] 드라이버 로드됨: <모듈> (Live)`
- `[OK] wlan0 존재` — 동글이 드라이버에 연결됨 (+ MAC/IP)
- `>> 결과: 무선랜 USB 연결 정상` — 최종 판정

꽂힌 동글과 로드된 드라이버가 다르면(동글 교체 후 재부팅 안 함) 불일치 경고를 띄웁니다.
문제 시 각 항목이 `[--]`로 표시되고, USB ADB 경고/부트루프 가드 상태를 함께 보여줍니다.

---

## 구성 파일

- `NEMESIS.data` — 매니페스트 (id `Danpung-Only-WiFidriver`, 이름 단풍전용와이파이드라이버, 충돌: 같은 동글·핫스팟을 다루는 다른 패키지 — `depends` 참고)
- `service.sh` — (서비스 wlan) 동글 판별 → 맞는 `.ko` 직접 insmod, 패닉 가드, CD 모드 꺼내기, AOA 가드, 대역 bcmdhd·핫스팟 준비
- `apd.sh` + `bin/danpungwifi.dex` — (서비스 ap) 핫스팟 데몬, 소스 `src/ApDaemon.java`
- `bin/hal-gate` + `bin/gate/*.bin` — 순정 HAL 게이트 LivePatch 도구, 조각 소스 `src/gate/cave.S`, `site.S`
- `wifi.sh` — 공통 환경·preflight + 드라이버 9종 USB 표(`all_modules`, `ids_<모듈>`) + `pick_module`(동글→모듈 선택)
- `app/DanpungWifiStatus.apk` — **상태 화면 앱** (NEMESIS '런처'로 뜸. 소스·빌드·서명 키: `src/app/`)
- `status.sh` — 상태 판정·리포트 (`--app` 요약만, `--report` 요약+전체 리포트, `--log wlan|ap` 로그 끝, `--clear-logs` 3개 탭 로그 비우기, 인자 없으면 3개 탭을 USB 파일 하나로 저장+요약)
- `remove.sh` — 서비스 정지 대기, 가드 해제, 순정 연동 해제(대역 모듈), 재부팅 시 언로드 안내
- `modules/nostack/*.ko.xz`, `modules/stack/*.ko.xz` — 드라이버 9개(xz 압축) + 대역 `bcmdhd.ko`(압축 안 함, 소스 `src/bcmdhd_stub.c`).
  처음 쓸 때 꽂힌 동글의 드라이버 하나만 `/data/local/tmp/Danpung-Only-WiFidriver/modcache/<버전>/<빌드>/` 에 풀어 두고 이후엔 그대로 씀
  (xz CRC 로 검증, 업데이트하면 옛 버전 캐시는 지우고 새로 풂, insmod 가 실패하면 캐시를 지워 다음 시도에 다시 풂, 패키지 삭제 때 같이 지움).
  압축하지 않은 `.ko` 가 같은 폴더에 있으면 그것을 그대로 씀
- `bin/wifihelper` — 도우미(정적 ARM, 소스 `src/wifihelper.c` + `src/xz/`): 모듈 압축 해제(`unxz`, XZ Embedded), 커널 심볼 확인, 패닉 기록 검사, CD 모드 꺼내기, HAL 문자열

### 로그와 상태 확인
- **서비스 로그**: NEMESIS 매니저의 **로그 화면 → `단풍전용와이파이드라이버 / wlan`**.
  부팅 정보, USB 포트·장치 목록, insmod 결과, **드라이버 관련 커널 메시지(dmesg)** 가 남습니다.
  줄마다 `up=`(부팅 뒤 초)가 붙습니다 — 헤드유닛 시계는 부팅 직후 `01-01 18:30` 처럼 잡혔다가 나중에 맞춰지므로 순서는 `up=` 로 봅니다.
  (실제 파일: `/data/nemesis/logs/Danpung-Only-WiFidriver/wlan.log`, 크기 관리는 NEMESIS 가 함)
- **상태 화면(런처)**: NEMESIS 패키지 목록에서 '런처'를 누르면 뜹니다.
  - 왼쪽: 결과 한 줄과 항목별 상태(● 초록 정상 / 노랑 확인 필요 / 빨강 문제 / 회색 정보), 15초마다 자동 갱신(가벼운 요약만 — 핫스팟 데몬이 메모리에 적어 둔 상태를 읽음). "AA 자동 연결" 줄에 이번 시동의 AA 깨우기 결과가 나옴
  - 오른쪽: 리포트 / 핫스팟 로그(ap) / 드라이버 로그(wlan) — 새로고침 버튼을 누르거나 탭을 열 때 갱신
  - **USB 저장**: USB 가 꽂혀 있으면 **USB 최상위 `Danpung-Only-WiFidriver-status.txt` 한 파일에 3개 탭(리포트 + 핫스팟 로그 전체 + 드라이버 로그 전체, 회전된 이전 로그 포함)** 을 저장
  - **로그 삭제**: 확인 창 뒤 3개 탭의 로그를 모두 비움(드라이버·핫스팟·리포트 로그와 회전된 이전 로그). 커널 메시지는 시스템 것이라 지우지 않고, 리포트에서 삭제 시점 이후 줄만 보이게 함
  - 리포트(로그 제외)는 NEMESIS 로그 화면 → `단풍전용와이파이드라이버 / status` 에도 남음
  - 앱은 일반 권한으로 돌고, 루트 정보는 NEMESIS 의 `nemesis root -c` 로 `status.sh` 를 불러 받습니다.
- 로그 전체를 USB 로 옮기려면 NEMESIS 로그 화면의 복사 기능을 쓰면 `NEMESIS-logs` 폴더로 저장됩니다.
- 상태 파일(`dongle.try` 부트루프 가드, `dongle.mod` 마지막 모듈)은 앱 폴더, 쓸 수 없으면 `/data/local/tmp/Danpung-Only-WiFidriver/` 에 둡니다.

### 패닉 가드
- 드라이버를 올리는 중에 재부팅됐거나, 직전 부팅 커널 기록(`/proc/last_kmsg`, pstore)에 그 드라이버 탓 패닉이 있으면 그 드라이버의 실패 횟수를 늘립니다.
- **연속 2번** 실패하면 그 드라이버를 끕니다(`off.<모듈>`). 패키지를 **다시 설치**하면 풀립니다. 깨끗하게 2분 넘게 돌면 횟수는 0 으로.
- 로드가 실패하면(예: 커널 불일치) 부팅당 최대 3회까지만 다시 시도합니다.

## 드라이버 바이너리

- 8851bu 소스: fofajardo/rtl8851bu + 공개된 GPL-2.0 차량용 패치(커널 3.18 호환·probe 보호) + `src/driver-patches/`(ethtool NULL 방지, 차량용 GPL 패치: usbfs 차단·뽑힘 대비·USB ID)
- 88x2bu 소스: cilynx/rtl88x2bu + 공개된 GPL-2.0 차량용 패치(커널 3.18 호환·probe 보호) + `src/driver-patches/`(차량용 GPL 패치: usbfs 차단·뽑힘 대비)
- 2.6.0 추가 7종(8852bu·8852au·8852cu·8812au·8814au·8821au·8821cu): upstream 소스 + `src/driver-patches/vehicle-gpl/<모듈>-vehicle.diff` (출처·내용은 `src/driver-patches/README.md`)
- 공통: 커널 3.18.24 / SaberMod GCC 4.7, vermagic `3.18.24-tcc SMP preempt mod_unload ARMv7 p2v8` (18개 모두 동일)
- 대역 bcmdhd: `src/bcmdhd_stub.c`, 같은 커널·툴체인으로 빌드별
- nostack(tcc897x 계열): `vexpress_defconfig` + 설정 조각(결과 설정이 이 차량에서 모듈 로드가 확인된 커널 설정과 바이트 동일) + 공용 헤더 패치
- stack(tcc803x 계열): 차량 `/proc/config.gz` 설정 + 공용 헤더 패치 + tcc803x 전용 헤더 패치
- 8851bu USB ID: `0bda:b851`, `0bda:b831`, `2001:332a`, `2c4e:0128`, `3625:010b`, `7392:e611`
- 88x2bu USB ID: `0bda:b812/b82c`, `2357:012d/012e/0138/0115`, `2001:331c/e/f`, `7392:b822/c822`, `0b05:1841/184c`, `13b1:0043/0045`, `0846:9055`, `20f4:808a`
- 나머지 7종의 USB ID: `wifi.sh` 의 `ids_<모듈>` (각 모듈의 USB 별칭과 같음)
  (2.6.0 부터 감지 목록은 각 드라이버가 실제로 지원하는 USB ID 만 담습니다)
- CD 모드 ID: `0bda:1a2b`, `0bda:1a2c` (꺼내기 대상)
