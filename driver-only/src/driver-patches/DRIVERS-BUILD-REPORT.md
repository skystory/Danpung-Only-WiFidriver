# 추가 USB Wi-Fi 드라이버 7종: 차량용 빌드 보고서

대상 기기는 Gen5W 헤드유닛(Android 4.4, 커널 3.18.24-tcc)입니다. cfg80211은 커널에 내장되어 있고 mac80211은 없습니다.
드라이버마다 두 가지 빌드를 만들었습니다.

| 빌드 | 커널 트리 | 스택 보호 | 비고 |
|---|---|---|---|
| nostack | `/home/claude/k897x/linux-3.18.24` (tcc897x) | 없음 (`-fno-stack-protector`) | 사용자 차량. VMSPLIT_2G, 경고 기준 프레임 1024 |
| stack | `/home/claude/linux-3.18.24` (tcc803x) | `CONFIG_CC_STACKPROTECTOR_REGULAR` (`-fstack-protector`) | LPAE, VMSPLIT_3G, 경고 기준 프레임 2048 |

- 툴체인은 `arm-eabi-4.7`입니다. 빌드 명령은 `make -j2 ARCH=arm CROSS_COMPILE=arm-eabi- KSRC=<트리> KVER=3.18.24-tcc USER_EXTRA_CFLAGS=-g`이고, 빌드 뒤 `arm-eabi-strip --strip-debug`를 했습니다.
- 소스는 빌드마다 따로 복사했습니다(`/home/claude/drvtest/build/<빌드>/<드라이버>`). 패치를 적용한 원본은 `/home/claude/drvtest/src/<드라이버>`에 있고 git으로 관리됩니다(HEAD는 upstream 그대로).
- 빌드가 끝난 뒤 두 커널 트리의 디렉터리 mtime이 바뀌지 않은 것을 확인했습니다.

## 1. 결과 요약

모든 빌드가 성공했습니다(`rc=0`). vermagic은 14개 모두 `3.18.24-tcc SMP preempt mod_unload ARMv7 p2v8`로 정확히 같습니다.
아래 크기는 strip 후 크기입니다. "메모리"는 모듈 영역에서 차지하는 text+data+bss이고, 모듈 영역 크기는 14 MiB입니다.

| 드라이버 | 칩 | 빌드 | 결과 | .ko 크기 | 메모리 | 파라미터 수 | 미정의 심볼 |
|---|---|---|---|---|---|---|---|
| 8812au | RTL8812AU | nostack | OK | 1,886,032 | 1,262,246 | 122 | 196 |
| 8812au | | stack | OK | 1,910,888 | 1,275,234 | 122 | 198 |
| 8821au | RTL8811AU/8821AU | nostack | OK | 2,081,132 | 1,318,896 | 123 | 202 |
| 8821au | | stack | OK | 2,105,076 | 1,331,096 | 123 | 204 |
| 8821cu | RTL8811CU/8821CU | nostack | OK | 2,216,020 | 1,598,904 | 127 | 203 |
| 8821cu | | stack | OK | 2,241,984 | 1,612,528 | 127 | 205 |
| 8852bu | RTL8832BU/8852BU | nostack | OK | 5,967,228 | 4,450,263 | 152 | 200 |
| 8852bu | | stack | OK | 5,997,960 | 4,466,307 | 152 | 202 |
| 8852au | RTL8832AU/8852AU | nostack | OK | 5,184,392 | 4,331,668 | 119 | 195 |
| 8852au | | stack | OK | 5,205,308 | 4,342,824 | 119 | 197 |
| 8814au | RTL8814AU | nostack | OK | 2,734,660 | 1,570,910 | 108 | 191 |
| 8814au | | stack | OK | 2,754,720 | 1,581,914 | 108 | 193 |
| 8852cu | RTL8832CU/8852CU | nostack | OK | 6,462,204 | 4,925,091 | 148 | 201 |
| 8852cu | | stack | OK | 6,493,200 | 4,941,295 | 148 | 203 |

stack 빌드의 미정의 심볼이 2개 많은 것은 `__stack_chk_fail`, `__stack_chk_guard` 때문입니다. 검증된 stack 88x2bu/8851bu도 같은 두 심볼을 씁니다.

산출물:

- `final/nostack/<드라이버>.ko`, `final/stack/<드라이버>.ko`
- `final/patches/<드라이버>-vehicle.patch`: upstream 커밋과 달라진 부분 전체(git diff, 빌드 산출물 제외)
- 검증 원본 출력: `/home/claude/drvtest/verify2/<빌드>-<드라이버>.txt`
- 빌드 로그: `/home/claude/drvtest/logs2/`
- 빌드·패치·검증 스크립트: `/home/claude/drvtest/scripts2/`

upstream 저장소와 커밋:

| 드라이버 | 저장소 | 커밋 | 버전 문자열 |
|---|---|---|---|
| 8812au | morrownr/8812au-20210820 | 4722250 | v5.13.6-23-g232107d9b.20210820 |
| 8821au | morrownr/8821au-20210708 | 1a81999 | v5.12.5.2-0-g70054197b.20210708 |
| 8821cu | morrownr/8821cu-20210916 | bda65aa | v5.12.0.4-1-g9241a6516.20210916 |
| 8814au | morrownr/8814au | 1840d7b | v5.8.5.1_35583.20191029 |
| 8852bu | morrownr/rtl8852bu-20250826 | b6a299b | v1.19.21-86-g85f01e54fa.20250826 |
| 8852au | lwfinger/rtl8852au | 865ab0f | v1.15.0.1-0-g487ee886.20210714 |
| 8852cu | morrownr/rtl8852cu-20251113 | fcb70aa | v1.19.22-103-g802e0ec15.20251113 |

## 2. 빌드 설정: 기존 드라이버와 같은 기준

기존 드라이버의 빌드 설정을 비교했습니다. 8851bu는 897x용(d51)과 803x용(drv-tcc803x)을, 88x2bu는 897x용(d88)과 803x용(x2build)을 비교했습니다.

- 두 빌드의 컴파일 플래그 차이는 커널 설정에서 오는 `-fstack-protector`와 `-Wframe-larger-than` 두 가지뿐입니다. stack 빌드라고 해서 추가한 CFLAGS는 없습니다. 이번 7종도 같은 방식으로 빌드했습니다.
- Makefile은 upstream 기본값을 두고 아래 두 가지만 바꿨습니다. 기존 두 드라이버와 같은 원칙입니다.
  - `CONFIG_PROC_DEBUG=y`: `/proc/net/rtl<드라이버>/<ifname>`이 생깁니다.
  - `CONFIG_RTW_DEBUG=n`
- 플랫폼은 upstream 기본값(AUTODETECT 또는 I386_PC)입니다. 이 값은 일반 리눅스용이며 `-DCONFIG_LITTLE_ENDIAN -DCONFIG_IOCTL_CFG80211 -DRTW_USE_CFG80211_STA_EVENT`를 넣습니다. `CONFIG_RTW_ANDROID`는 0입니다.
- `CONFIG_CONCURRENT_MODE`는 7종 모두 upstream 기본값인 꺼짐입니다. 기존 드라이버에서도 88x2bu는 꺼짐이고, 8851bu가 켜짐인 것은 그 드라이버의 upstream 기본값이 켜짐이기 때문입니다. 그래서 인터페이스는 wlan0 하나만 생기고 `if2name`은 무시됩니다.
- 이번 빌드의 컴파일 플래그는 이전 시험 빌드(`/home/claude/drvtest/<드라이버>`)와 같습니다. os_intfs.o 기준으로 비교했습니다.
- 8852bu, 8852cu의 Makefile은 `make -C $(KSRC) kernelversion`을 실행해 커널 트리를 건드립니다. 이 부분을 `$(KSRC)/include/config/kernel.release`를 읽기만 하는 방식으로 바꿨습니다. 결과 값은 같습니다(3.18이므로 `KER_*`는 0).
- 이전 시험 빌드의 호환 수정은 그대로 유지했습니다.
  - 8821au: 4.3 미만 커널을 위한 `strscpy` → `strlcpy`
  - 8852bu, 8852cu: gcc 4.7용 `REGDB_OPS_BUILD_BUG_ON`
  - 8852cu: 5.4 미만 커널에서는 6 GHz를 끔, `div_u64` 사용(`__aeabi_uldivmod` 제거)
  - 8852au: `fallthrough` 매크로, proc 함수에서 static 제거, lowmem 패치(외부 펌웨어 버퍼 4 MiB×2를 static 대신 필요할 때 할당)
  - 8814au: `EFUSE_MAP_PATH`, `rtw_proc_ops` 정의

## 3. 차량 패치 적용 현황

주석 태그는 `danpungwifi:`로 통일했습니다. 동작, 파라미터 이름(`rtw_usbfs_block`), `RTW_USBFS_HIDE_BIT`(0x00080000)는 원본과 같습니다. `rtw_usbfs_block`은 7종 모두 기본값 1, 권한 0644이고 설명 문자열도 원본과 같습니다.

### 3-1. v5 계열: 8812au, 8821au, 8821cu, 8814au (88x2bu용 GPL 패치를 적용)

1. **usbfs 차단**(`vehicle-gpl/88x2bu-block-usbfs-while-bound.patch`)
   - 4종 모두 줄 위치만 다르고 내용 수정 없이 그대로 적용됐습니다.
   - 바뀐 곳: `drv_types.h`의 `dvobj_priv.usbfs_hidden`, `usb_intf.c`의 hide/unhide, probe 시작·실패 출구, remove 시작.
2. **갑작스러운 분리 대비**(`vehicle-gpl/88x2bu-surprise-removal-guards.patch`)
   - 적용한 곳: rtw_ap, rtw_cmd_filter, ioctl_cfg80211 4곳, os_intfs의 close 2곳과 unload, usb_intf의 intf_stop tasklet_kill, remove의 NOTATTACHED 처리와 PS 해제 생략, usb_ops의 vendorreq 재시도 중단과 tx tasklet 재예약 금지, xmit_linux.
   - 위치가 어긋난 hunk(fuzz)는 하나씩 직접 확인했습니다.
   - **손으로 고친 부분**: 8812au, 8821au, 8821cu에서 `rtw_cfg80211_indicate_sta_disassoc()`에 들어가야 할 "netdev 해제 뒤 반환" 블록이 fuzz 때문에 `rtw_cfg80211_indicate_sta_assoc()`에 들어갔습니다. 이 블록을 disassoc 함수로 옮겼습니다. 8814au는 처음부터 올바른 위치에 들어갔습니다.
   - 나머지 hunk가 모두 의도한 함수에 들어간 것을 확인했습니다(`scripts2/markers.py`).
3. **ethtool 수정**
   - 8812au, 8821au, 8821cu의 `rtw_ethtool_get_drvinfo`에서 wiphy 부모, driver, driver 이름 포인터를 모두 검사하도록 바꿨습니다.
   - 대체 이름은 `rtl8812au`, `rtl8821au`, `rtl8821cu`이고, bus_info의 대체 값은 `"usb"`입니다. fw_version은 upstream대로 hal_data에서 읽습니다.
   - 8814au에는 이 함수가 없습니다. 검증된 88x2bu와 같은 경우이며, 커널의 기본 처리(부모 장치 검사 포함)가 응답하므로 수정할 곳이 없습니다.
4. **probe·제거 보호 코드 이식**(88x2bu 의 보호 코드에서 동작 부분만 가져옴)
   - `netdev_open`: 장치를 내리는 중이거나 장치가 NOTATTACHED면 `-ENODEV`로 거부합니다.
   - `rtw_usb_if1_deinit`: `rtw_dev_unload()` 뒤에 rx/tx tasklet을 `tasklet_kill` 합니다. 해제 전에 tasklet이 끝나도록 보장합니다.
   - `usb_read_port_complete`(두 가지 변형 모두): 수신 오류 때 즉시 재전송하는 것을 초당 200회로 제한하고, 장치가 CONFIGURED보다 낮은 상태면 멈춥니다(`kp_rx_err_stop`). 메시지는 최대 3회만 남깁니다.
   - remove 때 NOTATTACHED이면 뽑힘 표시를 먼저 세우는 동작은 2번 패치에 같은 코드가 있어 중복으로 넣지 않았습니다.
   - probe 단계 로그 같은 printk는 넣지 않았습니다.

### 3-2. PHL 계열: 8852bu, 8852au, 8852cu (8851bu용 패치를 손으로 이식)

1. **usbfs 차단**(`vehicle-gpl/8851bu-block-usbfs-while-bound.patch` 기준)
   - 주변 코드가 달라 그대로 적용되지 않는 hunk가 있었습니다. 8852bu는 5개 중 2개, 8852cu는 2개, 8852au는 1개입니다. 차이는 `drv_types_usb.h`의 구조체 끝부분, `rtw_dev_shutdown` 시그니처, remove 시작부입니다.
   - 그래서 전체를 앵커 기반 스크립트(`scripts2/vehicle_phl.py`)로 같은 내용을 넣었습니다.
   - 넣은 내용: `usb_data.usbfs_hidden`, hide/unhide 함수와 모듈 파라미터, probe 첫 단계에서 숨김, `dvobj_to_usb(dvobj)->usbfs_hidden` 기록, 실패 출구(`exit:`)에서 해제, remove 첫 단계에서 해제.
2. **갑작스러운 분리 대비**(8851bu 패치 0004 기준)
   - vendorreq의 `RTW_CANNOT_IO` 재시도 중단: 3종 모두 넣었습니다.
   - write_port_complete에서 장치가 제거됐으면 `rtw_phl_tx_req_notify`를 하지 않음: 3종 모두 넣었습니다. 8852bu는 `RTW_WKARD_REDUCE_SER` 블록 때문에 hunk가 적용되지 않아 손으로 넣었습니다.
   - remove 때 NOTATTACHED면 `dev_set_surprise_removed`: 8852au에 넣었습니다. 8852bu와 8852cu는 upstream이 이미 remove 시작에서 무조건 `dev_set_surprise_removed()`를 호출하므로 불필요해서 넣지 않았습니다.
3. **ethtool 수정**: 3종 모두 8851bu 수정과 같은 함수 본문으로 바꿨습니다. 대체 이름은 `rtl8852bu`, `rtl8852au`, `rtl8852cu`입니다.
4. **probe·제거 보호 코드 이식**(8851bu 의 보호 코드 기준)
   - `netdev_open` 거부를 넣었습니다.
   - `rtw_usb_read_port_complete`: `urb->dev`가 없거나 CONFIGURED보다 낮으면 바로 `dev_set_surprise_removed`(rxgone)를 넣었습니다.
   - tasklet 정리는 3종 모두 이미 같은 동작이 있습니다. PHL이 `phl_deregister_handler()`에서 tx/rx/event tasklet을 `tasklet_kill` 합니다. 8852au(v1.15)에서도 확인했습니다.

### 3-3. 확인 사항

- 옛 패치 태그 이름은 `src/`, `build/`, `final/` 전체와 모든 .ko 문자열에서 대소문자 구분 없이 검색해 0건입니다.
- 7종 모두 .ko 안에 `usbfs access to this device blocked while bound` 문자열이 있습니다.
- v5 4종에는 수신 오류 반복을 멈췄다는 커널 로그 한 줄이 있습니다.
- 7종 모두 ethtool 대체 이름 문자열과 `rtw_drv_proc_init`가 있습니다.
- 패치한 파일에서 새로 생긴 컴파일 경고는 없습니다. 남은 경고는 모두 upstream 코드에서 나옵니다.

## 4. 이름, proc, 파라미터

7종 모두 USB 드라이버 등록 이름과 proc 디렉터리 이름이 `DRV_NAME`과 같습니다(`.usbdrv.name = DRV_NAME`, `RTW_PROC_NAME = DRV_NAME`).

| 모듈(.ko) | 모듈 이름 | USB 드라이버 이름 | proc 경로 |
|---|---|---|---|
| 8812au.ko | 8812au | rtl8812au | /proc/net/rtl8812au/wlan0 |
| 8821au.ko | 8821au | rtl8821au | /proc/net/rtl8821au/wlan0 |
| 8821cu.ko | 8821cu | rtl8821cu | /proc/net/rtl8821cu/wlan0 |
| 8814au.ko | 8814au | rtl8814au | /proc/net/rtl8814au/wlan0 |
| 8852bu.ko | 8852bu | rtl8852bu | /proc/net/rtl8852bu/wlan0 |
| 8852au.ko | 8852au | rtl8852au | /proc/net/rtl8852au/wlan0 |
| 8852cu.ko | 8852cu | rtl8852cu | /proc/net/rtl8852cu/wlan0 |

7종 모두 공통으로 있는 파라미터는 `ifname`(charp), `if2name`(charp), `rtw_country_code`(charp), `rtw_en_napi`(int), `rtw_en_gro`(int), `rtw_usbfs_block`(int)입니다.

전원 관련 파라미터(O=있음, -=없음):

| 드라이버 | rtw_power_mgnt | rtw_ips_mode | rtw_enusbss | rtw_lps_mode |
|---|---|---|---|---|
| 8812au, 8821au, 8821cu, 8814au | O | O | O | - |
| 8852bu | - | O | - | O |
| 8852au | O | O | - | - |
| 8852cu | - | - | - | - |

- 8852cu는 upstream `autoconf.h`에서 `CONFIG_RTW_IPS`와 `CONFIG_RTW_LPS`가 꺼져 있습니다. 그래서 절전이 컴파일 단계에서 빠져 있고 항상 켜진 상태로 동작합니다.
- 3.18 커널은 모르는 파라미터를 경고("unknown parameter ... ignored")만 남기고 무시합니다(`kernel/module.c`). 없는 파라미터를 넘겨도 insmod는 실패하지 않지만, 드라이버별로 실제 있는 파라미터만 넘기는 것이 깔끔합니다.

## 5. 심볼 검증

- vermagic: 14개 모두 일치합니다.
- libgcc 도우미 함수: 쓰는 것은 `__aeabi_idiv`, `__aeabi_idivmod`, `__aeabi_uidiv`, `__aeabi_uidivmod`뿐이고, 8852au만 `__aeabi_llsl`, `__aeabi_llsr`을 추가로 씁니다. 모두 `arch/arm/kernel/armksyms.c`에서 export 됩니다. `__aeabi_uldivmod`, `__aeabi_ldivmod`, 부동소수점 도우미, `__udivdi3` 같은 함수는 없습니다.
- stack 빌드: `__stack_chk_fail`(kernel/panic.c)과 `__stack_chk_guard`(arch/arm/kernel/process.c)를 참조하며, 둘 다 export 됩니다. 검증된 stack 88x2bu와 같습니다. nostack 빌드에는 `__stack_chk_*` 참조가 없습니다.
- 검증된 모듈(8851bu, 88x2bu의 nostack 또는 stack)이 쓰지 않는 새 심볼은 아래와 같습니다. 모두 kernel.org 3.18.24 소스에서 export 되고 트리 설정에서 빌트인입니다. 트리에 Module.symvers가 없어 소스와 설정으로 확인했습니다.

| 새 심볼 | 사용하는 드라이버 | export 위치와 조건 | 위험도 |
|---|---|---|---|
| `scnprintf` | 8812au, 8821au, 8821cu | lib/vsprintf.c, 항상 | 낮음 |
| `ktime_get_ts64` | 8812au, 8821au, 8821cu | kernel/time/timekeeping.c(GPL), 3.17 이상 | 낮음 |
| `ieee80211_radiotap_iterator_init`, `_next` | 8821au, 8821cu | net/wireless/radiotap.c, cfg80211 내장의 일부 | 낮음 |
| `wiphy_apply_custom_regulatory` | 8814au | net/wireless/reg.c, cfg80211 | 낮음 |
| `div64_s64`, `div64_u64`, `div64_u64_rem` | 8852bu, 8852cu | lib/div64.c(obj-y, 32비트), 항상 | 낮음 |
| `pskb_expand_head` | 8852cu | net/core/skbuff.c, 항상 | 낮음 |
| `kmalloc_order_trace` | 8852au | mm/slab_common.c, **CONFIG_TRACING=y일 때만** | 중간 |

`kmalloc_order_trace`의 근거와 위험:

- 803x 트리의 설정은 실제 차에서 받은 설정에서 왔고 `CONFIG_TRACING=y`입니다.
- 897x 트리 설정은 재구성한 것입니다. 순정 struct module에 tracepoint 필드가 있다는 근거로 FTRACE를 켰고, 그 결과 TRACING=y입니다.
- 실제 커널에 TRACING이 없으면 "Unknown symbol"로 로드에 실패하지만, 커널이 깨지지는 않습니다.

## 6. USB ID (vid:pid)

- 8812au (34개): 0409:0408 0411:025d 04bb:0952 050d:1106 050d:1109 0586:3426 0789:016e 07b8:8812 0846:9051 0b05:17d2 0bda:8812 0bda:881a 0bda:881b 0bda:881c 0df6:0074 0e66:0022 1058:0632 13b1:003f 148f:9097 1740:0100 2001:330e 2001:3313 2001:3315 2001:3316 2019:ab30 20f4:805b 2357:0101 2357:0103 2357:010d 2357:010e 2357:010f 2357:0122 2604:0012 7392:a822
- 8821au (26개): 0411:0242 0411:029b 04bb:0953 056e:4007 056e:400e 056e:400f 0846:9052 0bda:0811 0bda:0820 0bda:0821 0bda:0823 0bda:8822 0bda:a811 0e66:0023 2001:3314 2001:3318 2019:ab32 20f4:804b 2357:011e 2357:011f 2357:0120 3823:6249 7392:a811 7392:a812 7392:a813 7392:b611
- 8821cu (14개): 0bda:2006 0bda:8731 0bda:8811 0bda:b820 0bda:b82b 0bda:c80c 0bda:c811 0bda:c820 0bda:c821 0bda:c82a 0bda:c82b 2001:331d 7392:c811 7392:d811
- 8814au (14개): 056e:400b 056e:400d 0846:9054 0b05:1817 0b05:1852 0b05:1853 0bda:8813 0e66:0026 2001:331a 20f4:809a 20f4:809b 2357:0106 7392:a833 7392:a834
- 8852bu (16개): 0411:038a 0586:3428 0b05:1a62 0bda:a85b 0bda:b832 0bda:b83a 0bda:b852 0bda:b85a 0db0:6931 0db0:f0c8 2001:3327 3574:6121 3574:6241 35bc:0100 35bc:0108 7392:6822
- 8852au (13개): 0411:0312 056e:4020 0b05:1997 0b05:1a62 0bda:8832 0bda:885a 0bda:885c 2001:0141 2001:3321 2357:013f 2357:0140 2357:0141 35bc:0100
- 8852cu (9개): 0bda:c832 0bda:c85a 0bda:c85d 0db0:991d 2c4e:0127 3574:6251 35b2:0502 35bc:0101 35bc:0102

모듈의 실제 alias 기준으로 검증된 8851bu(6개), 88x2bu(17개)까지 포함해 9종 전체의 겹침을 확인했습니다.

- **겹치는 ID는 `0b05:1a62`와 `35bc:0100` 두 개뿐이고, 둘 다 8852au와 8852bu에 있습니다.**
  - 8852bu 소스 주석에는 각각 "ASUS USB-AX55 Nano"와 "TP-LINK Archer TX20U"로 적혀 있습니다(RTL8852B).
  - 8852au(lwfinger) 쪽은 ASUS USB-AX56 항목에 같이 넣었거나, 2024년 커밋 "Add device 35bc:0100"으로 추가한 것입니다.
  - **8852bu가 소유하도록 하는 것을 권장합니다.** 8852bu가 더 최신 PHL(2025)이고, 8852au에는 아래 7번의 할당 위험이 있습니다.
  - 현재 wifi.sh의 `ids_8852au`도 이 두 ID를 빼 둔 상태입니다.
  - 선택 사항으로, 8852bu probe가 칩 불일치로 실패하는 경우에만 8852au로 다시 시도하는 방식을 둘 수 있습니다.
- 그 밖의 겹침은 없습니다.
  - 0bda:b820과 0bda:b82b는 88x2bu(cilynx) 소스에도 있지만 `RTL8821C` 항목이라 88x2bu.ko에는 컴파일되지 않았습니다. 따라서 8821cu 소유가 맞습니다.
  - 2c4e:0127(8852cu)과 2c4e:0128(8851bu)은 서로 다른 ID입니다.
- 현재 wifi.sh의 `ids_*` 7개 목록은 모듈 alias와 정확히 같습니다. 8852au만 위의 두 ID가 빠져 있습니다.

## 7. 위험과 주의

- **8852au(오래된 PHL v1.15)**
  - `phl_register_tx_ring()`이 `struct rtw_phl_tring_list`(약 160 KB: 링 10개 × 4096개 엔트리 포인터)를 kmalloc으로 받습니다. order-6, 즉 256 KB 연속 메모리이고, atomic 문맥에서는 GFP_ATOMIC으로 받습니다.
  - 이 할당은 스테이션이나 링을 등록할 때마다 일어납니다. 오래 켜져 있어 메모리가 조각난 헤드유닛에서는 할당이 실패해 접속이 안 될 수 있습니다.
  - upstream 구조라 이번에는 바꾸지 않았습니다. 8852bu는 링을 동적으로 할당해 이 문제가 없습니다.
  - `halbb_get_mp_rssi_physts`의 스택 프레임이 1360 B로 nostack 기준 1024를 넘습니다. MP(생산 시험) 모드 전용 함수라 일반 경로에서는 호출되지 않습니다.
- **8852bu, 8852cu**: upstream remove 코드가 rmmod 때도 바로 surprise-removed를 세웁니다. 그래서 rmmod 때 칩을 정상 절차로 끄지 않습니다. upstream 동작이고 차량에서는 문제가 없습니다.
- **PHL 3종의 크기**: 메모리 4.3~4.9 MB를 차지합니다. 모듈 영역 14 MiB 안이므로 한 번에 하나씩 올리면 충분합니다.
- **CONCURRENT_MODE 꺼짐**: wlan0만 생깁니다. service.sh가 넘기는 `if2name`은 무시됩니다.
- PHL 빌드 로그의 경고가 많지만(8852bu 357개, 8852cu 336개) 모두 upstream 코드에서 나온 것입니다.

## 8. 하지 못한 것

- 차량이나 실제 동글로 로드와 동작을 시험하지 못했습니다. 하드웨어가 없습니다.
- 실제 차량 커널의 `/proc/kallsyms`나 Module.symvers가 없어서 심볼은 kernel.org 3.18.24 소스와 트리 `.config`로만 확인했습니다. 897x 설정은 재구성한 것이라 TRACING 같은 설정은 추정입니다.
- 8852au의 160 KB kmalloc은 구조를 바꿔야 해서 손대지 않았습니다.
