# 단풍전용와이파이드라이버 (Danpung-Only-WiFidriver) — DN8 HEV + Realtek USB 동글(드라이버 9종)

> 2.0.0 부터 패키지 이름 변경: 표시 이름 **단풍전용와이파이드라이버**, NEMESIS id **`Danpung-Only-WiFidriver`**(id 는 영문만 허용).
> 1.x 버전이 설치돼 있으면 먼저 삭제한 뒤 설치하세요.

DN8 HEV(tcc897x) 등 Gen5W(tcc897x/tcc803x) 헤드유닛에서 **RTL8851BU USB 무선랜 동글**(USB `0bda:b831`)을 올리는
NEMESIS 드라이버 프로젝트.
> 2.6.0 부터 RTL8851BU·RTL88x2BU 외에 RTL8832BU/8852BU·RTL8832AU/8852AU·RTL8832CU/8852CU·RTL8812AU·RTL8814AU·RTL8811CU/8821CU·RTL8811AU/8821AU 동글도 지원합니다(지원 동글 표: `driver-only/README.md`).
> 2.7.0 부터 시동 직후 AA 가 저절로 붙지 않으면 핫스팟 데몬이 순정에 AA 연결을 대신 부탁하고(AA 깨우기), 상태 화면의 "USB 저장"·"로그 삭제"가 3개 탭 로그를 모두 다룹니다.


> **메인 방식 = `driver-only/` (직접 insmod).** DN8처럼 내장 Wi-Fi가 없는 차량에서
> 실제로 드라이버가 올라가고 연결되는 것이 확인된 방식입니다.
> 이전의 bcmdhd 심(shim) 방식은 `backup/bcmdhd-shim-backup.zip` 으로 보관합니다.

---

## 방식 비교 — 왜 driver-only가 메인인가

| 구분 | bcmdhd 심 방식 (백업) | **driver-only (메인)** |
|---|---|---|
| 폴더 | `backup/bcmdhd-shim-backup.zip` | **`driver-only/`** |
| 드라이버 로드 | `/system/wifi/bcmdhd.ko`에 심 bind-mount 후 로드 | `insmod 8851bu.ko` **직접 로드** |
| 내장 Wi-Fi(bcmdhd.ko) | **필요** | **불필요** |
| DN8(내장 Wi-Fi 없음) | 실패 — `bcmdhd.ko` 없어 로드 안 됨 | **정상 동작 확인** |
| 근거 | 기존 USB Wi-Fi 패키지(RTL88x2BU) 포팅 | 드라이버 직접 로드 |

bcmdhd 심 방식은 내장 Wi-Fi가 있는 차를 전제로 `bcmdhd.ko` 위에 심을 얹습니다.
DN8 HEV는 내장 Wi-Fi가 없어 `bcmdhd.ko`가 존재하지 않으므로 드라이버가 올라가지
않았습니다. driver-only 방식은 드라이버를 직접 올려
이 문제를 피합니다:

```
insmod 8851bu.ko ifname=wlan0 if2name=kpp%d rtw_country_code=KR
```

---

## 저장소 구조

```
Danpung-Only-WiFidriver/
├── release.bat, release.ps1   ← GitHub 배포(커밋·푸시·태그·릴리스 등록, 아래 "GitHub 배포")
├── driver-only/        ← ★ 메인 (직접 insmod + 순정 Wi-Fi 연동, 단풍 ap=stock, 연결확인)
│   ├── NEMESIS.data    id=Danpung-Only-WiFidriver, name=단풍전용와이파이드라이버
│   ├── wifi.sh         공통 환경·preflight(커널 맞춤)
│   ├── service.sh      서비스 wlan: 드라이버 insmod, 패닉 가드, CD 모드 꺼내기, AOA 가드, 대역 bcmdhd
│   ├── apd.sh          서비스 ap: 핫스팟 데몬 실행(bin/danpungwifi.dex)
│   ├── status.sh       연결 확인 앱
│   ├── setting.sh      NEMESIS 패키지 설정 버튼·설치 뒤 처리(1.18.0~)
│   ├── remove.sh
│   ├── README.md       driver-only 상세
│   ├── bin/            wifihelper, danpungwifi.dex, hal-gate + gate/*.bin
│   ├── src/            ApDaemon.java, wifihelper.c, xz/(모듈 압축 해제), bcmdhd_stub.c, gate/*.S, driver-patches/
│   └── modules/{nostack,stack}/{8851bu,88x2bu,8852bu,8852au,8852cu,8812au,8814au,8821au,8821cu}.ko.xz + bcmdhd.ko
├── dist/
│   ├── Danpung-Only-WiFidriver-<버전>-nemesis.zip   ← NEMESIS 패키지(스토어·Manager 설치용)
│   └── Danpung-Only-WiFidriver-<버전>-usb.zip       ← USB 설치용(풀어서 USB 최상위에)
└── backup/
    └── bcmdhd-shim-backup.zip   ← 이전 심 방식 전체(패키지·빌드·문서·구 dist zip)
```

---

## 전제 — 꼭 먼저 확인

| 항목 | 요구 | 비고 |
|---|---|---|
| 차량 플랫폼 | **tcc897x** 또는 tcc803x | DN8 HEV = tcc897x, 플랫폼별 드라이버 자동 선택 |
| 커널 | `3.18.24-tcc` | `cat /proc/sys/kernel/osrelease` 로 확인 |
| NEMESIS | 1.17 이상 (`usb-handler@>=1.17`) | |
| 내장 Wi-Fi | **없어도 됨** (동글로 wlan0 생성) | driver-only의 핵심 |
| 동글 USB ID | `0bda:b831` 등 Realtek RTL8851B | 드라이버가 기본 지원 |

---

## 설치 (driver-only, 차량 정차 상태)

> **설치 전**
> 1. 같은 동글 드라이버를 올리는 다른 무선 프로젝션 패키지가 있다면 **먼저 제거** (드라이버 충돌 →
>    `NEMESIS.data` 의 `depends` 에 충돌 패키지 명시).
> 2. **USB ADB를 끄세요.** 켜져 있으면 USB 포트가 host 모드가 아니라 동글이 안 보입니다.
> 3. 안전모드 USB 준비(문제 시 동글 뽑고 재부팅으로 복구).

1. 동글을 뽑은 상태에서 설치(1.x 버전이 있으면 먼저 삭제):
   `Danpung-Only-WiFidriver-<버전>-usb.zip` 을 풀어 USB 최상위에 `NEMESIS.data`·`packages/` 가 오게 넣고 꽂음
   (또는 `-nemesis.zip` 을 NEMESIS Manager 로 설치).
2. 동글을 꽂고 재부팅(드라이버 로드).
3. NEMESIS/단풍 메뉴에서 **단풍전용와이파이드라이버 → 상태** 실행.
   - `[OK] USB Wi-Fi 동글 감지됨` / `[OK] 8851bu 드라이버 로드됨 (Live)` /
     `[OK] wlan0 존재` → `>> 결과: 무선랜 USB 연결 정상`

자세한 내용은 `driver-only/README.md`.

---

## 패키지 설정 (NEMESIS 1.18.0~)

NEMESIS Manager 의 이 패키지 페이지에서 상태(동글·드라이버, 핫스팟, 안드로이드 오토)를 보고,
"안드로이드 오토 자동 연결 보조", "핫스팟 자동 복구", "안드로이드 오토 끊김 원인 기록"을 켜고 끌 수 있습니다(기본 모두 켬).
로그를 USB에 저장·삭제하는 버튼과, 연속 실패로 쉬게 한 드라이버가 있을 때 "다시 시도" 버튼도 있습니다.
NEMESIS 1.18 미만에서는 설정 화면만 없고 기본값으로 똑같이 동작합니다. 자세한 내용: `driver-only/README.md` "패키지 설정".

## 위험 (반드시 인지)

- **부트루프 위험**: 드라이버/커널 vermagic이 안 맞으면 부팅 불가 → 안전모드 USB 필수.
  driver-only는 insmod 전 `dongle.try` 마커를 남겨 2차 로드를 막는 가드를 둡니다.
- **커널 일치**: `.ko`의 vermagic `3.18.24-tcc` 와 차량 커널이 일치해야 로드됩니다.
- **드라이버 바이너리**: 이 차량에서 로드가 확인된 소스 기반이나,
  최종 로드 여부는 실차에서 상태 앱으로 확인하세요.

---

## (백업) bcmdhd 심 방식

`backup/bcmdhd-shim-backup.zip` 안에 이전 심 방식 전체가 보관되어 있습니다:
이전 심 방식의 패키지·빌드 스크립트(kernel_build 포함)·문서·커널 덤프, 구 `dist/` 설치 zip 2종.
내장 Wi-Fi가 있는 차량이나 projection 경로 연구용 참고 자료입니다.

---

## GitHub 배포 (release.bat)

저장소 최상위의 `release.bat` 을 더블클릭하면 차례로 합니다.
1. 바뀐 파일 커밋(작성자 `Skystory <skystory@users.noreply.github.com>` 고정) → `main` 푸시
2. `driver-only/NEMESIS.data` 의 `package-version` 으로 태그 `v<버전>` 을 만들어 푸시
3. GitHub 릴리스를 만들고 `dist/` 의 배포 파일 2개를 첨부(같은 버전 릴리스가 있으면 설명을 고치고 파일을 새로 올림).
   릴리스 설명은 `NEMESIS.data` 의 `changelog` 와 `CHANGES-KO.md` 의 그 버전 항목으로 채움

- 먼저 `dist/` 에 그 버전의 `-usb.zip`·`-nemesis.zip` 이 있어야 합니다.
- 릴리스 등록에는 GitHub CLI(`gh auth login` 된 상태) 또는 토큰이 필요합니다. 토큰은
  https://github.com/settings/personal-access-tokens/new 에서 Repository access = 이 저장소만,
  Permissions → Contents = Read and write 로 만들고, 실행 중 물을 때 붙여 넣습니다(스크립트는 저장하지 않음).
  매번 붙여 넣기 싫으면 환경 변수 `GITHUB_TOKEN` 에 넣어 둡니다.
- 옵션(명령 창에서 `release.bat -DryRun` 처럼): `-DryRun` 할 일만 보여 줌, `-Yes` 확인 질문 생략,
  `-NoRelease` 릴리스 등록 생략, `-MoveTag` 같은 버전 태그가 다른 커밋에 있으면 지금 커밋으로 옮김.
- 올릴 커밋에 다른 메일(회사 메일 등)이 섞여 있거나 100MB 넘는 파일이 있으면 올리기 전에 멈춥니다.
  지난 git 작업이 남긴 `.git\index.lock` 은 실행 중인 git 이 없을 때 지우고 진행합니다.

## 출처·라이선스

- RTL8851BU 드라이버: `fofajardo/rtl8851bu` (GPL-2.0) + 공개된 GPL-2.0 차량용 패치
  (커널 3.18 / gcc4.7 / 핫플러그 / USB표)
- 심 방식 원본: 공개된 GPL-2.0 Gen5W USB Wi-Fi 패키지
- 본 프로젝트도 GPL-2.0 을 따릅니다.
