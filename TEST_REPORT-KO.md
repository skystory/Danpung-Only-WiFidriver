# 2.8.0 드라이버 모듈 압축 시험 (2026-12-25)

| 항목 | 결과 |
|---|---|
| 18개 모듈 xz 압축 → ARM 도우미(`wifihelper unxz`, qemu-arm)로 해제 | 18개 모두 원본과 바이트 단위 일치 |
| 잘린 압축 파일 / 중간이 상한 파일 / xz 가 아닌 파일 | 각각 `truncated` / `corrupt data` / `not xz` 로 실패, 출력 파일 남기지 않음 |
| 압축 설정 비교(8851bu·88x2bu·8821au 합) | LZMA2 단독 2,380,496 B < ARM-Thumb 필터 2,381,660 B < ARM 필터 2,517,160 B → LZMA2 단독 채택 |
| 모의 실행 X1 처음 해제·다음 부팅 재사용 | 첫 부팅 1번 해제, 다음 부팅은 해제 없이 캐시로 insmod, 임시 파일 안 남음 |
| X2 상한 압축 파일 | "압축 해제 실패" 기록, insmod 하지 않음, 캐시 안 남음 |
| X3 옛 버전 캐시 | 서비스 시작 때 지움 |
| X4 insmod 실패 | 시도마다 캐시를 지우고 다시 풂(3번), 실패 뒤 캐시 안 남음 |
| X5 도우미 없음 | preinstall 이 rc=34 로 멈춤 |
| X6 패키지 삭제 | 캐시·실행 폴더 모두 지워짐 |
| 칩별 드라이버 선택(N1, 8종) | 압축 모듈로 모두 올라감 (mksh·dash) |
| 기존 모의 시나리오 전체(mksh·dash) | 2.7.3 과 같음 — 바뀐 곳은 리포트 "풀어 둔 모듈" 1줄과 그만큼 늘어난 로그 크기뿐 |
| 압축하지 않은 `.ko` 로 실행 | 2.7.3 과 같은 결과 |
| NEMESIS `hu_script_check`(헤드유닛 셸 호환) | 0 문제 |

---

# 빌드 테스트 리포트 (2026-12-22, 실빌드 완료)

**결과: tcc803x(DN8) 실제 크로스 컴파일 성공 + package.py 검증 통과.**
빌드 중 실버그 1건(`rtw_ips_mode`)을 발견·수정했다.

## 빌드 환경 (이 워크스페이스에서 실제 수행)
- 커널: `gregkh/linux` v3.18.24 (GitHub, git clone)
- 툴체인: `SaberMod/...arm-eabi-4.7` GCC **4.7.4** (GitHub) — AOSP 원본 대용
- 커널 준비: 공용 헤더 패치 + `tcc803x/kernel.config` + `modules_prepare`
- 주의: 호스트 GCC 10+ 의 `-fno-common` 때문에 3.18 호스트 툴(dtc)이 깨져
  `HOSTCFLAGS=-fcommon` 로 해결. git 트리의 `+` 접미사는 빈 `.scmversion` 으로 제거.

## ✅ 통과한 실제 검증
| 항목 | 결과 |
|---|---|
| `8851bu.ko` 빌드 | 성공 (5.7M) |
| **vermagic** | `3.18.24-tcc SMP preempt mod_unload ARMv7 p2v8 ` — package.py 기대값과 **정확히 일치** |
| **hkg_is_usb_wifi export** | `T hkg_is_usb_wifi` + `__ksymtab_hkg_is_usb_wifi` 존재 |
| **AX900mini ID** | `usb:v0BDApB831`, `usb:v0BDApB851` 모두 광고 → **패치 불필요 재확인** |
| `bcmdhd.ko`(HAL 심) 빌드 | 성공, `depends: 8851bu` |
| **package.py verify_module** | `8851bu.ko`, `bcmdhd.ko` **둘 다 PASS** |
| 스크립트 mksh 호환성 | PASS |

## 🐞 발견·수정한 버그
- **`rtw_ips_mode` 는 이 빌드의 모듈에 없음.** 소스(`rtw_cfg.c`)엔 `module_param`
  선언이 있지만 이 커널 설정에선 컴파일되지 않아 `modinfo -F parmtype` 에 안 나온다.
  → `service.sh` 의 insmod 인자와 `package.py` 의 required 집합에서 **제거**.
  (안 고쳤으면 실차에서 `insmod: unknown parameter rtw_ips_mode` 로 드라이버 로드 실패)
- 실제 모듈의 유효 파라미터: `ifname, if2name, rtw_country_code, rtw_en_napi,
  rtw_en_gro, rtw_channel_plan` (+ 다수). `rtw_power_mgnt/rtw_enusbss/rtw_ips_mode` 없음.

## ⚠️ 아직 안 한 것
- **tcc897x 빌드**: DN8 은 tcc803x 라 테스트는 tcc803x 만 수행(tcc897x 도 같은 방법).
- **wlan-watch**: 원본은 Docker(Dockerfile.watch, qemu/mksh)로 빌드하는데 Docker Hub 가
  이 워크스페이스에서 차단돼 미수행. (`arm-linux-gnueabi-gcc -static` 로 직접 빌드 가능)
- 따라서 **완성 설치 zip(package.py 전체)** 은 tcc897x + wlan-watch 가 있어야 완성.
- 이 빌드는 **SaberMod GCC 4.7** 산출물이라 md5 는 참조 패키지와 다르다(기능상 로드는
  가능하나, 실차 적용 전 안전모드 USB 필수 — 일반 원칙과 동일).

## 결론
핵심 통합(hkg 훅·8851bu 드라이버·HAL 심·AX900mini ID·파라미터)이 **실제 컴파일과
package.py 검증을 모두 통과**했다. 남은 것은 tcc897x·wlan-watch 를 더해 설치 zip 을
완성하는 것뿐이며, 이는 Docker+인터넷이 열린 WSL2 에서 `build_docker.sh` 로 한 번에 된다.
