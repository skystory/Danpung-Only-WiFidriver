# 드라이버 패치 (GPL-2.0)

우리 드라이버 9종의 차량용 패치. (git 이 `*.patch` 를 무시하므로 모두 `.diff` 로 둡니다)

- 8851bu·88x2bu = rtl8851bu(fofajardo) / rtl88x2bu(cilynx) 소스에 공개된 GPL-2.0 차량용 패치(커널 3.18 호환·probe 보호)를 얹은 소스 + 아래 패치
- 2.6.0 추가 7종 = 아래 upstream 소스 + `vehicle-gpl/<모듈>-vehicle.diff` (upstream 대비 바꾼 것 전부: 커널 3.18 호환, usbfs 차단, 뽑힘 대비, ethtool NULL 방지, 분리·수신 오류 보호, PROC_DEBUG=y·RTW_DEBUG=n)

| 모듈 | 칩 | upstream |
|---|---|---|
| 8812au | RTL8812AU | morrownr/8812au-20210820 |
| 8821au | RTL8811AU/8821AU | morrownr/8821au-20210708 |
| 8821cu | RTL8811CU/8821CU | morrownr/8821cu-20210916 |
| 8814au | RTL8814AU | morrownr/8814au |
| 8852bu | RTL8832BU/8852BU | morrownr/rtl8852bu-20250826 |
| 8852au | RTL8832AU/8852AU | lwfinger/rtl8852au (+ 메모리 줄임: 쓰지 않는 외부 펌웨어 버퍼 8MB 를 필요할 때만 할당) |
| 8852cu | RTL8832CU/8852CU | morrownr/rtl8852cu-20251113 (6GHz 는 커널 3.18 에서 끔) |

빌드·검증 기록(크기, 인자, 새 심볼, USB ID): `DRIVERS-BUILD-REPORT.md`

### 8851bu·88x2bu 패치

| 파일 | 내용 |
|---|---|
| `8851bu-ethtool-drvinfo.diff` | (1.2.0, 우리) ethtool 드라이버 정보 조회의 NULL 참조 방지 |
| `vehicle-gpl/8851bu-block-usbfs-while-bound.diff` | (1.3.0, 차량용 GPL 패치) 드라이버가 동글을 잡은 동안 usbfs 열기 차단 — 순정 AA 의 AOA 요청 차단. 모듈 인자 `rtw_usbfs_block=1` |
| `vehicle-gpl/8851bu-surprise-removal-guards.diff` | (1.3.0, 차량용 GPL 패치) 동글이 갑자기 뽑힐 때 커널 오류 방지 |
| `vehicle-gpl/88x2bu-block-usbfs-while-bound.diff` | 88x2bu 용 usbfs 차단 |
| `vehicle-gpl/88x2bu-surprise-removal-guards.diff` | 88x2bu 용 뽑힘 대비 |
| `8851bu-usb_intf-applied.diff`, `88x2bu-usb_intf-applied.diff` | 위 패치를 그 소스에 실제 적용한 `usb_intf.c` 변경(전체) |

- usbfs 차단 패치는 소스에 이미 있던 probe 보호 코드와 겹치는 두 부분(probe 시작·실패 출구)이 그대로 적용되지 않아,
  같은 내용을 그 보호 코드 옆에 손으로 넣었습니다(`*-usb_intf-applied.diff` 에 그대로 보임). 나머지는 원본 패치 그대로입니다.
- 8851bu 의 추가 USB ID 패치는 0bda:b831 이 이미 있어 2001:332a, 2c4e:0128 두 개만 넣었습니다.
- 코드 안의 주석 표시는 `danpungwifi:` 로 통일했습니다.
- 출처(GPL-2.0 제3자 코드 고지): usbfs 차단·뽑힘 대비·USB ID 패치는 공개된 GPL-2.0 차량용 Wi-Fi 패키지의 드라이버 소스에서 가져와 고친 것입니다. 원본 드라이버와 패치는 GPL-2.0(`vehicle-gpl/COPYING`).
