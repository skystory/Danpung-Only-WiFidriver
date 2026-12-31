#!/system/bin/sh
# 단풍전용와이파이드라이버 — 공통 환경 + preflight (직접 insmod 방식, 동글 칩별 드라이버 9종).
# 꽂힌 동글의 USB id(vid:pid)로 드라이버를 자동 선택하고, 순정 AA 의 AOA 요청에서 동글을 보호한다(AOA 가드).
# 외부 명령은 Android 4.4 toolbox 기본 명령만 쓴다(grep/awk/sed 등에 의존하지 않음).

# 직접 실행(preinstall)될 때는 스크립트 위치를 app 으로 쓴다. source 될 때는 호출한 쪽 app 유지.
case "$0" in */wifi.sh) app=${0%/*} ;; esac
app=${app:-.}

platform=$(getprop ro.board.platform 2>/dev/null)
[ -n "$platform" ] || platform=$(/system/bin/getprop ro.board.platform 2>/dev/null)   # PATH 에 getprop 이 없을 때 대비
read -r kernel < /proc/sys/kernel/osrelease
read -r BID < /proc/sys/kernel/random/boot_id 2>/dev/null
[ -n "$BID" ] || BID=unknown            # 읽기 실패 시 가드가 오판하지 않도록 고정값
kernel_expected=3.18.24-tcc        # 드라이버 vermagic 과 같아야 한다
pkg_id=Danpung-Only-WiFidriver      # NEMESIS id(영문·숫자·-._ 만 허용)
pkg_name=단풍전용와이파이드라이버
run_dir=/data/local/tmp/$pkg_id     # 실행 중 상태(pid 등)
boot_times_file=$run_dir/boot-times     # 부팅 속도 비교표, 최근 10번(데몬 BOOT_TIMES_FILE 과 같은 경로)
last_dongle_file=/dev/.danpungwifi-last-dongle   # 동글을 빼기 직전 상태(데몬 LAST_DONGLE_FILE 과 같은 경로)
boot_diag_file=$run_dir/bootdiag.txt   # 데몬이 부팅 뒤 90초 동안 남기는 부팅 진단(데몬 BOOT_DIAG_FILE 과 같은 경로)
helper_bin=$app/bin/wifihelper
[ -d "$run_dir" ] || mkdir "$run_dir" 2>/dev/null
# 압축 해제 때 실행 권한이 빠졌으면 붙이고, 앱 폴더에서 못 붙이면 실행 폴더로 복사해 쓴다
if [ -f "$helper_bin" ] && [ ! -x "$helper_bin" ]; then
    chmod 755 "$helper_bin" 2>/dev/null
    if [ ! -x "$helper_bin" ] && cat "$helper_bin" > "$run_dir/wifihelper" 2>/dev/null; then
        chmod 755 "$run_dir/wifihelper" 2>/dev/null; helper_bin=$run_dir/wifihelper
    fi
fi
# 커널 맞춤: 스택 보호(__stack_chk_fail)가 있는 커널이면 stack 빌드, 없으면 nostack 빌드
#   (nostack = tcc897x 계열 설정, stack = tcc803x 계열 설정. 못 읽으면 플랫폼으로 고른다)
module_variant=''
variant_cache=$run_dir/variant.$BID
[ -f "$variant_cache" ] && read -r module_variant < "$variant_cache" 2>/dev/null
case "$module_variant" in stack|nostack) ;; *) module_variant='' ;; esac
if [ -z "$module_variant" ] && [ -x "$helper_bin" ]; then
    case "$("$helper_bin" ksym __stack_chk_fail 2>/dev/null)" in
        yes) module_variant=stack ;;
        no)  module_variant=nostack ;;
    esac
    # 같은 부팅에서 다시 불릴 때(서비스 재시작·상태 앱) /proc/kallsyms 를 또 훑지 않게 저장
    if [ -n "$module_variant" ] && [ -d "$run_dir" ]; then
        rm -f "$run_dir"/variant.* 2>/dev/null; echo "$module_variant" > "$variant_cache" 2>/dev/null
    fi
fi
if [ -z "$module_variant" ]; then
    case "$platform" in tcc803x) module_variant=stack ;; *) module_variant=nostack ;; esac
    variant_source=platform
else
    variant_source=kallsyms
fi
modules=$app/modules/$module_variant
# 드라이버 모듈은 패키지 용량을 줄이려고 xz 로 압축해 둔다(modules/<빌드>/<칩>.ko.xz, 대역 bcmdhd.ko 만 그대로).
# 처음 쓸 때 한 번 풀어 아래 폴더에 두고 이후에는 그대로 쓴다. 패키지 버전마다 폴더가 달라 업데이트하면 새로 푼다
package_version=unknown
if [ -f "$app/NEMESIS.data" ]; then
    while IFS='=' read -r meta_key meta_value; do [ "$meta_key" = package-version ] && package_version=$meta_value; done < "$app/NEMESIS.data"
fi
module_cache_root=$run_dir/modcache
module_cache=$module_cache_root/$package_version/$module_variant
ifname=wlan0
usb_sys=/sys/bus/usb/devices
insmod_bin=/system/bin/insmod; [ -x "$insmod_bin" ] || insmod_bin=insmod   # 순정 insmod 우선
rmmod_bin=/system/bin/rmmod;   [ -x "$rmmod_bin" ]  || rmmod_bin=rmmod

# 상태 파일 폴더: 앱 폴더에 쓸 수 있으면 거기, 아니면 /data/local/tmp 아래로.
state_dir=$app
if ! ( : > "$state_dir/.write_test" ) 2>/dev/null; then
    state_dir=/data/local/tmp/$pkg_id
    [ -d "$state_dir" ] || mkdir "$state_dir" 2>/dev/null
fi
rm -f "$app/.write_test" 2>/dev/null
tryfile=$state_dir/dongle.try        # 드라이버 올리는 중 기록: "부팅id insmod-모듈" (끊기면 다음 부팅이 실패로 셈)
panic_checked_file=$state_dir/panic.checked   # 패닉 검사를 마친 부팅 id
# 드라이버별 실패 횟수 fail.<모듈>, 끔 표시 off.<모듈> (연속 2번 실패하면 끔, 다시 설치하면 풀림)
fail_limit=2
modfile=$state_dir/dongle.mod        # 이번 부팅에 우리가 올린 모듈: "부팅id 모듈"
gbus_file=$state_dir/dongle.gbus     # 동글이 붙었던 버스: "버스번호 컨트롤러경로" (dwc_otg 가 아닌 차에서 다음 부팅 가드용)

# 로그 위치: NEMESIS 매니저 로그 화면이 읽는 /data/nemesis/logs/<패키지 id>/
log_dir=/data/nemesis/logs/$pkg_id
[ -d "$log_dir" ] || mkdir "$log_dir" 2>/dev/null
[ -d "$log_dir" ] || log_dir=$state_dir
service_log=$log_dir/wlan.log
report_file=$log_dir/status.log

# 동글 드라이버 목록(모듈 이름). 순서 = 같은 동글을 두 드라이버가 받을 수 있을 때의 우선순위
all_modules='8851bu 88x2bu 8852bu 8812au 8821cu 8821au 8852au 8852cu 8814au'
# 드라이버별 지원 USB id (vid:pid, 소문자) — 각 모듈 modinfo alias 에서 추출, 서로 겹치지 않게 정리
#   8851bu  RTL8851BU (AX900 1x1)            88x2bu  RTL8812BU/8822BU (AC1200 2x2)
#   8852bu  RTL8832BU/8852BU (AX1800 2x2)    8852au  RTL8832AU/8852AU (AX1800 2x2) — 0b05:1a62·35bc:0100 은 8852bu 가 가짐
#   8812au  RTL8812AU (AC1200 2x2)           8821au  RTL8811AU/8821AU (AC600 1x1)   8821cu  RTL8811CU/8821CU (AC600 1x1)
#   8852cu  RTL8832CU/8852CU (AX 2x2, 6GHz 는 이 커널에서 못 씀)   8814au  RTL8814AU (AC1900 4x4) — 둘 다 고출력 제품이 많음(고속 충전 포트 권장)
ids_8851bu='0bda:b831 0bda:b851 2001:332a 2c4e:0128 3625:010b 7392:e611'
ids_88x2bu='0846:9055 0b05:1841 0b05:184c 0bda:b812 0bda:b82c 13b1:0043 13b1:0045 2001:331c 2001:331e 2001:331f 20f4:808a 2357:0115 2357:012d 2357:012e 2357:0138 7392:b822 7392:c822'
ids_8852bu='0411:038a 0586:3428 0b05:1a62 0bda:a85b 0bda:b832 0bda:b83a 0bda:b852 0bda:b85a 0db0:6931 0db0:f0c8 2001:3327 3574:6121 3574:6241 35bc:0100 35bc:0108 7392:6822'
ids_8852au='0411:0312 056e:4020 0b05:1997 0bda:8832 0bda:885a 0bda:885c 2001:0141 2001:3321 2357:013f 2357:0140 2357:0141'
ids_8812au='0409:0408 0411:025d 04bb:0952 050d:1106 050d:1109 0586:3426 0789:016e 07b8:8812 0846:9051 0b05:17d2 0bda:8812 0bda:881a 0bda:881b 0bda:881c 0df6:0074 0e66:0022 1058:0632 13b1:003f 148f:9097 1740:0100 2001:330e 2001:3313 2001:3315 2001:3316 2019:ab30 20f4:805b 2357:0101 2357:0103 2357:010d 2357:010e 2357:010f 2357:0122 2604:0012 7392:a822'
ids_8821au='0411:0242 0411:029b 04bb:0953 056e:4007 056e:400e 056e:400f 0846:9052 0bda:0811 0bda:0820 0bda:0821 0bda:0823 0bda:8822 0bda:a811 0e66:0023 2001:3314 2001:3318 2019:ab32 20f4:804b 2357:011e 2357:011f 2357:0120 3823:6249 7392:a811 7392:a812 7392:a813 7392:b611'
ids_8852cu='0bda:c832 0bda:c85a 0bda:c85d 0db0:991d 2c4e:0127 3574:6251 35b2:0502 35bc:0101 35bc:0102'
ids_8814au='056e:400b 056e:400d 0846:9054 0b05:1817 0b05:1852 0b05:1853 0bda:8813 0e66:0026 2001:331a 20f4:809a 20f4:809b 2357:0106 7392:a833 7392:a834'
ids_8821cu='0bda:2006 0bda:8731 0bda:8811 0bda:b820 0bda:b82b 0bda:c80c 0bda:c811 0bda:c820 0bda:c821 0bda:c82a 0bda:c82b 2001:331d 7392:c811 7392:d811'

# 모듈 메타: mod_ko / mod_drvn(USB 드라이버 등록 이름 = /proc/net 폴더 이름) / mod_proc / mod_arg
#   모두 국가 KR, NAPI·GRO 끔, 드라이버의 usbfs 차단 켬(순정 AA 의 AOA 요청 차단).
#   절전 인자가 있는 드라이버(옛 v5 계열·8852au)는 절전도 끔(AP 안정). 인자 이름은 각 모듈에 실제로 있는 것만(없는 인자는 insmod 실패)
mod_meta() {
    mod_name=$1
    mod_ko=$modules/$1.ko                        # 압축하지 않은 모듈(있으면 그대로 씀). 압축본이면 module_ready 가 풀린 파일로 바꾼다
    mod_xz=$modules/$1.ko.xz
    case "$1" in
        8851bu|8852bu|8852cu)
            mod_drvn=rtl$1; mod_arg='rtw_country_code=KR rtw_en_napi=0 rtw_en_gro=0 rtw_usbfs_block=1' ;;
        88x2bu|8812au|8821au|8821cu|8814au)
            mod_drvn=rtl$1; mod_arg='rtw_country_code=KR rtw_power_mgnt=0 rtw_ips_mode=0 rtw_enusbss=0 rtw_en_napi=0 rtw_en_gro=0 rtw_usbfs_block=1' ;;
        8852au)
            mod_drvn=rtl$1; mod_arg='rtw_country_code=KR rtw_power_mgnt=0 rtw_ips_mode=0 rtw_en_napi=0 rtw_en_gro=0 rtw_usbfs_block=1' ;;
        *)  mod_drvn=''; mod_arg='' ;;
    esac
    mod_proc=/proc/net/$mod_drvn/$ifname
}

# ---------------------------------------------------------------------------
# NEMESIS 패키지 설정(1.18.0~): Manager 의 패키지 페이지에 보이는 설정. 값은 NEMESIS 가 아래 파일에 "키=값" 줄로 쓰고 누구나 읽을 수 있다.
# 1.18 미만이면 파일이 없어 기본값으로 동작한다(설정 화면이 없을 뿐 기능은 같음). 파일은 NEMESIS 만 쓴다(직접 쓰지 않음).
settings_file=/data/nemesis/settings/$pkg_id

# setting_get <키> <기본값> → setting_value. 주석(#) 줄은 건너뛰고 첫 = 에서 자른다(값을 셸로 실행하지 않음)
setting_get() {
    setting_value=$2
    [ -f "$settings_file" ] || return 0
    while IFS= read -r setting_line || [ -n "$setting_line" ]; do
        case "$setting_line" in
            "#"*) ;;
            "$1="*) setting_value=${setting_line#*=}; return 0 ;;
        esac
    done < "$settings_file"
}

# setting_put <키> <값>: 상태 줄(info)·숨은 값(hidden)을 패키지에 알리지 않고(--quiet) 저장한다.
#   같은 값이면 쓰지 않는다(쓸 때마다 저장소에 기록되므로). 값 파일이 없으면(1.18 미만) 아무것도 하지 않는다
setting_put() {
    [ -f "$settings_file" ] || return 0
    setting_get "$1" ''
    [ "$setting_value" = "$2" ] && return 0
    nemesis setting set --quiet "$pkg_id" "$1" "$2" >/dev/null 2>&1
}

# mod_meta 다음에 불러 mod_ko 를 insmod 할 수 있는 파일로 맞춘다. 압축본이면 캐시에 풀어 두고 그 경로로 바꾼다.
#   성공 0, 실패 1(module_ready_msg 에 이유). 풀 때는 임시 파일에 쓰고 끝까지 풀렸을 때만 이름을 바꿔(xz 의 CRC 로 검증) 반쯤 풀린 파일을 쓰지 않는다
module_ready() {
    module_ready_msg=''
    module_unpacked=0
    [ -s "$mod_ko" ] && return 0
    [ -s "$mod_xz" ] || { module_ready_msg="모듈 파일 없음: $mod_xz"; return 1; }
    mod_ko=$module_cache/$mod_name.ko
    [ -s "$mod_ko" ] && return 0
    [ -x "$helper_bin" ] || { module_ready_msg="압축 해제 도우미 없음: $helper_bin"; return 1; }
    for cache_dir in "$module_cache_root" "$module_cache_root/$package_version" "$module_cache"; do
        [ -d "$cache_dir" ] || mkdir "$cache_dir" 2>/dev/null
    done
    module_partial=$mod_ko.part
    rm -f "$module_partial"
    module_ready_msg=$("$helper_bin" unxz "$mod_xz" "$module_partial" 2>&1) || {
        rm -f "$module_partial"; module_ready_msg="압축 해제 실패: ${module_ready_msg:-unxz 오류}"; return 1; }
    mv "$module_partial" "$mod_ko" 2>/dev/null || { rm -f "$module_partial"; module_ready_msg="풀린 모듈 저장 실패: $mod_ko"; return 1; }
    sync
    module_unpacked=1
    return 0
}

# insmod 가 실패하면 풀어 둔 파일이 상했을 수 있으니 지워 다음 시도에 새로 풀게 한다(압축하지 않은 원본은 건드리지 않음)
module_cache_drop() {
    case "$mod_ko" in "$module_cache"/*) rm -f "$mod_ko"; sync ;; esac
}

# 지금 버전이 아닌 캐시 폴더(옛 버전이 풀어 둔 모듈)를 지운다 — 서비스 시작 때 한 번
module_cache_prune() {
    for cache_dir in "$module_cache_root"/*; do
        [ -d "$cache_dir" ] || continue
        [ "$cache_dir" = "$module_cache_root/$package_version" ] || rm -rf "$cache_dir"
    done
}

# vid:pid → 필요한 모듈 (없으면 빈 값)
module_for_id() {
    for id_module in $all_modules; do
        eval "id_list=\$ids_$id_module"
        case " $id_list " in *" $1 "*) echo "$id_module"; return ;; esac
    done
}

# 꽂힌 지원 동글을 찾는다. 찾으면 picked_mod/picked_id/picked_dev(sysfs 폴더)/picked_bus/picked_num 설정 후 0
# Realtek 동글이 드라이버 CD 모드로 잡힌 ID (꺼내기 명령을 받으면 Wi-Fi 모드로 다시 잡힌다)
ids_cdmode='0bda:1a2b 0bda:1a2c'
find_cdmode() {
    cd_id=''; cd_bus=''; cd_num=''
    for vendor_file in $usb_sys/*/idVendor; do
        [ -f "$vendor_file" ] || continue
        device_dir=${vendor_file%/idVendor}
        read -r vid < "$vendor_file" 2>/dev/null
        read -r pid < "$device_dir/idProduct" 2>/dev/null
        case " $ids_cdmode " in *" $vid:$pid "*) ;; *) continue ;; esac
        cd_id="$vid:$pid"
        [ -f "$device_dir/busnum" ] && read -r cd_bus < "$device_dir/busnum"
        [ -f "$device_dir/devnum" ] && read -r cd_num < "$device_dir/devnum"
        return 0
    done
    return 1
}

pick_module() {
    picked_mod=''; picked_id=''; picked_dev=''; picked_bus=''; picked_num=''
    for vendor_file in $usb_sys/*/idVendor; do
        [ -f "$vendor_file" ] || continue
        device_dir=${vendor_file%/idVendor}
        read -r vid < "$vendor_file" 2>/dev/null
        read -r pid < "$device_dir/idProduct" 2>/dev/null
        found_mod=$(module_for_id "$vid:$pid")
        [ -n "$found_mod" ] || continue
        picked_mod=$found_mod; picked_id="$vid:$pid"; picked_dev=$device_dir
        [ -f "$device_dir/busnum" ] && read -r picked_bus < "$device_dir/busnum"
        [ -f "$device_dir/devnum" ] && read -r picked_num < "$device_dir/devnum"
        return 0
    done
    return 1
}

preflight() {
    # 커널 맞춤 검사: 커널 버전(드라이버 vermagic)과 스택 보호 여부로 드라이버를 고른다(플랫폼 이름은 기록만)
    if [ "$kernel" != "$kernel_expected" ]; then
        echo "커널 버전이 맞지 않습니다: '$kernel' (필요: $kernel_expected)"; return 31
    fi
    # 알려진 플랫폼은 커널 설정이 정해져 있다(tcc897x=스택 보호 없음, tcc803x=있음). 커널 기록과 어긋나면 구조체 배치가
    # 다를 수 있어 드라이버를 올리지 않는다(잘못 올리면 커널이 깨질 수 있음)
    case "$platform:$module_variant" in
        tcc897x:stack|tcc803x:nostack)
            echo "커널 맞춤 불일치: 플랫폼 $platform 인데 커널 스택 보호 여부는 $module_variant — 이 커널용 드라이버가 없습니다"; return 32 ;;
    esac
    for required_module in $all_modules; do
        [ -s "$modules/$required_module.ko" ] || [ -s "$modules/$required_module.ko.xz" ] || {
            echo "missing $modules/$required_module.ko(.xz)"; return 33; }
        if [ ! -s "$modules/$required_module.ko" ] && [ ! -x "$helper_bin" ]; then
            echo "압축 해제 도우미가 없습니다: $helper_bin"; return 34
        fi
    done
    return 0
}

# (추정) USB ADB 가 켜져 있으면 USB 포트가 host 모드가 아니라 동글이 안 보일 수 있다.
usb_adb_on() {
    case "$(getprop sys.usb.config 2>/dev/null)" in
        *host*) return 1 ;;
        *adb*)  return 0 ;;
        *)      return 1 ;;
    esac
}

# ---------------------------------------------------------------------------
# AOA 가드
#   순정 USB 호스트/AA 는 새 USB 장치의 usbfs 노드(/dev/bus/usb/BBB/DDD)를 열어 AOA(휴대폰 전환) 요청을 보내는데,
#   Wi-Fi 동글 칩은 이걸 받으면 먹통이 된다. 그래서 외부 USB 포트 버스의 빈 번호 자리(002~127)에 빈 폴더를 먼저 만들어
#   ueventd 가 노드를 만들지 못하게 한다. 커널 드라이버(동글 드라이버·usb-storage)는 usbfs 를 쓰지 않아 상관없다.
#   - 지원 동글·Realtek(0bda) 장치가 아닌 것(유선 연결용 휴대폰 등)이 막힌 자리에 들어오면 그 자리를 풀고 다시 알린다 → 유선 AA 유지.
#   - 모뎀 등 tcc-ehci 컨트롤러 버스는 막지 않는다.
#   - 기록은 /dev(tmpfs)에 둔다: 재부팅하면 /dev 가 새로 생겨 폴더와 기록이 함께 사라진다.
# ---------------------------------------------------------------------------
usbfs_root=/dev/bus/usb
guard_record=/dev/.danpungwifi-aoa.dirs

# 세 자리 수 (1 → 001)
pad3() { case ${#1} in 1) echo "00$1" ;; 2) echo "0$1" ;; *) echo "$1" ;; esac; }

# 루트 허브 usbN 의 컨트롤러 경로 마지막 두 마디(예: dwc_otg.0/usb1). 못 읽으면 1
hub_path() {
    hub_real=$(cd -P "$usb_sys/usb$1" 2>/dev/null && pwd -P)
    [ -n "$hub_real" ] || return 1
    hub_parent=${hub_real%/*}
    echo "${hub_parent##*/}/${hub_real##*/}"
}
bus_is_modem() { case "$(hub_path "$1")" in *tcc-ehci*) return 0 ;; esac; return 1; }

# 막을 버스 결정 → guard_bus(숫자), guard_why
#   1) dwc_otg 컨트롤러의 루트 허브(외부 USB 포트)  2) 지난번 동글이 붙었던 버스(같은 컨트롤러일 때)  3) 지금 동글이 꽂힌 버스
find_guard_bus() {
    guard_bus=''; guard_why=''
    for hub in $usb_sys/usb[0-9]*; do
        [ -d "$hub" ] || continue
        hub_real=$(cd -P "$hub" 2>/dev/null && pwd -P)
        case "$hub_real" in
            *dwc_otg*) [ -f "$hub/busnum" ] && read -r guard_bus < "$hub/busnum"; guard_why=dwc_otg; break ;;
        esac
    done
    if [ -z "$guard_bus" ] && [ -f "$gbus_file" ]; then
        read -r rec_bus rec_path < "$gbus_file" 2>/dev/null
        if [ -n "$rec_bus" ] && [ "$(hub_path "$rec_bus")" = "$rec_path" ]; then guard_bus=$rec_bus; guard_why=recorded; fi
    fi
    if [ -z "$guard_bus" ] && pick_module; then guard_bus=$picked_bus; guard_why=dongle; fi
    if [ -z "$guard_bus" ] && find_cdmode; then guard_bus=$cd_bus; guard_why=cdmode; fi
    case "$guard_bus" in ''|*[!0-9]*) guard_bus=''; guard_why=none; return 1 ;; esac
    if bus_is_modem "$guard_bus"; then guard_why="modem(bus $guard_bus)"; guard_bus=''; return 1; fi
    [ "$guard_bus" -ge 1 ] && [ "$guard_bus" -le 127 ] || { guard_bus=''; guard_why=range; return 1; }
    return 0
}

# 기록에 있는 경로인가 (첫 줄은 부팅 id)
guard_listed() {
    [ -f "$guard_record" ] || return 1
    { read -r _first_line; while read -r listed_path; do [ "$listed_path" = "$1" ] && return 0; done; } < "$guard_record"
    return 1
}

# 막을 버스의 빈 자리에 빈 폴더. 만든 수 guard_made
guard_arm() {
    guard_made=0
    [ -n "$guard_bus" ] || return 0
    bus_dir=$usbfs_root/$(pad3 "$guard_bus")
    [ -d "$bus_dir" ] && [ ! -L "$bus_dir" ] || return 0
    record_bid=''; [ -f "$guard_record" ] && read -r record_bid < "$guard_record" 2>/dev/null
    [ "$record_bid" = "$BID" ] || { echo "$BID" > "$guard_record" 2>/dev/null || return 0; }
    # 지금 장치가 쓰고 있는 번호는 새로 막지 않는다(풀어 준 휴대폰 자리에 노드가 생기기 전 다시 막는 일 방지).
    # 이미 막혀 있던 자리(빈 폴더)는 건드리지 않으므로, 막힌 자리로 들어온 동글은 계속 보호된다.
    occupied_nums=' '
    for dev in $usb_sys/*; do
        case "${dev##*/}" in usb*|*:*) continue ;; esac
        [ -f "$dev/busnum" ] && [ -f "$dev/devnum" ] || continue
        read -r dev_bus < "$dev/busnum"; read -r dev_num < "$dev/devnum"
        [ "$dev_bus" = "$guard_bus" ] && occupied_nums="$occupied_nums$dev_num "
    done
    slot=2
    while [ $slot -le 127 ]; do
        case $slot in ?) slot_name=00$slot ;; ??) slot_name=0$slot ;; *) slot_name=$slot ;; esac   # 감시 루프마다 126번 도는 곳이라 서브셸 없이
        slot_path=$bus_dir/$slot_name
        case "$occupied_nums" in *" $slot "*) slot=$((slot + 1)); continue ;; esac
        if [ ! -e "$slot_path" ] && [ ! -L "$slot_path" ]; then
            if mkdir "$slot_path" 2>/dev/null; then
                guard_listed "$slot_path" || echo "$slot_path" >> "$guard_record"   # 풀었다 다시 막은 자리는 한 번만 기록
                guard_made=$((guard_made + 1))
            fi
        fi
        slot=$((slot + 1))
    done
    return 0
}

# 계속 막아 둘 장치인가: 지원 동글이거나 Realtek(0bda, 드라이버 CD 모드로 먼저 붙는 동글 포함)
guard_keep_blocked() {
    [ -n "$(module_for_id "$1:$2")" ] && return 0
    [ "$1" = 0bda ] && return 0
    return 1
}

# 막힌 자리에 들어간 동글 아닌 장치(휴대폰 등)의 자리를 풀고 다시 알린다. 푼 수 guard_freed_others
guard_unblock_others() {
    guard_freed_others=0
    [ -n "$guard_bus" ] && [ -f "$guard_record" ] || return 0
    for dev in $usb_sys/*; do
        dev_name=${dev##*/}
        case "$dev_name" in usb*|*:*) continue ;; esac
        [ -f "$dev/busnum" ] && [ -f "$dev/devnum" ] && [ -f "$dev/idVendor" ] || continue
        read -r dev_bus < "$dev/busnum"; read -r dev_num < "$dev/devnum"
        [ "$dev_bus" = "$guard_bus" ] || continue
        dev_class=''; [ -f "$dev/bDeviceClass" ] && read -r dev_class < "$dev/bDeviceClass"
        [ "$dev_class" = "09" ] && continue                      # 허브는 usbfs 가 필요 없음
        read -r dev_vid < "$dev/idVendor"; read -r dev_pid < "$dev/idProduct"
        guard_keep_blocked "$dev_vid" "$dev_pid" && continue
        slot_path=$usbfs_root/$(pad3 "$dev_bus")/$(pad3 "$dev_num")
        [ -d "$slot_path" ] && [ ! -L "$slot_path" ] || continue
        guard_listed "$slot_path" || continue
        rmdir "$slot_path" 2>/dev/null || continue
        echo add > "$dev/uevent" 2>/dev/null                      # ueventd 가 노드를 다시 만들게
        guard_freed_others=$((guard_freed_others + 1))
    done
    return 0
}

# 기록된 빈 폴더를 모두 지운다(이번 부팅 기록일 때만, rmdir 만)
guard_release() {
    guard_released=0
    [ -f "$guard_record" ] || return 0
    record_bid=''; read -r record_bid < "$guard_record" 2>/dev/null
    if [ "$record_bid" = "$BID" ]; then
        { read -r _first_line
          while read -r listed_path; do
              case "$listed_path" in "$usbfs_root"/[0-9][0-9][0-9]/[0-9][0-9][0-9]) ;; *) continue ;; esac
              [ -d "$listed_path" ] && [ ! -L "$listed_path" ] && rmdir "$listed_path" 2>/dev/null && guard_released=$((guard_released + 1))
          done; } < "$guard_record"
    fi
    rm -f "$guard_record"
    return 0
}

# 이번 부팅에 막혀 있는 자리 수
guard_count() {
    guard_blocked_slots=0
    [ -f "$guard_record" ] || return 0
    record_bid=''; read -r record_bid < "$guard_record" 2>/dev/null
    [ "$record_bid" = "$BID" ] || return 0
    { read -r _first_line
      while read -r listed_path; do [ -d "$listed_path" ] && guard_blocked_slots=$((guard_blocked_slots + 1)); done; } < "$guard_record"
}

# 꽂힌 동글이 AOA 에서 보호되는가 (pick_module 뒤에 부름) → dongle_guard = protected | exposed | unknown
dongle_guard_state() {
    dongle_guard=unknown
    case "$picked_bus$picked_num" in ''|*[!0-9]*) return ;; esac
    node_path=$usbfs_root/$(pad3 "$picked_bus")/$(pad3 "$picked_num")
    if [ -c "$node_path" ]; then dongle_guard=exposed            # 장치 노드가 있음 → 순정이 열 수 있음
    else dongle_guard=protected; fi                              # 빈 폴더(가드) 또는 노드 없음
}

# ---------------------------------------------------------------------------
# 진단 출력
# ---------------------------------------------------------------------------
# 헤드유닛 USB 컨트롤러(루트 허브)별 포트 사용 현황 — 다른/빈 USB 포트 확인용.
usb_ports() {
    for hub in $usb_sys/usb*; do
        [ -d "$hub" ] || continue
        hub_name=${hub##*/}            # usb1
        bus_num=${hub_name#usb}        # 1
        max_child='?'; [ -f "$hub/maxchild" ] && read -r max_child < "$hub/maxchild"
        used_ports=0
        for child in $usb_sys/${bus_num}-*; do
            child_name=${child##*/}
            case "$child_name" in *.*|*:*) continue ;; esac   # 하위 허브 포트/인터페이스 제외
            [ -d "$child" ] && used_ports=$((used_ports + 1))
        done
        hub_tag=''
        hub_full=$(cd -P "$hub" 2>/dev/null && pwd -P)
        case "$hub_full" in *dwc_otg*) hub_tag=' [외부포트 dwc_otg]' ;; *tcc-ehci*) hub_tag=' [모뎀 tcc-ehci]' ;; esac
        echo "  컨트롤러 $hub_name: 포트 ${max_child}개 중 ${used_ports}개 사용  ($(hub_path "$bus_num"))$hub_tag"
        if [ "$max_child" != "?" ] && [ "${max_child:-0}" -gt "$used_ports" ] 2>/dev/null; then
            echo "      → 빈 포트 $((max_child - used_ports))개 (다른 USB 포트 있음)"
        fi
    done
    echo "  ※ 포트 수는 컨트롤러의 논리 포트 기준 — 내장 장치(BT·DMB·카메라 등)가 쓰는 포트도 포함되어"
    echo "    실제 외부 USB 소켓 수와 다를 수 있습니다."
}

# 현재 USB 에 연결된 장치 목록(포트 경로 + 버스/번호 + vid:pid + 이름)
usb_devices() {
    for dev in $usb_sys/*; do
        dev_name=${dev##*/}
        case "$dev_name" in *:*) continue ;; esac
        [ -f "$dev/idVendor" ] || continue
        read -r dev_vid < "$dev/idVendor" 2>/dev/null
        read -r dev_pid < "$dev/idProduct" 2>/dev/null
        dev_bus='?'; [ -f "$dev/busnum" ] && read -r dev_bus < "$dev/busnum"
        dev_num='?'; [ -f "$dev/devnum" ] && read -r dev_num < "$dev/devnum"
        dev_product=''; [ -f "$dev/product" ] && read -r dev_product < "$dev/product"
        dev_class='';   [ -f "$dev/bDeviceClass" ] && read -r dev_class < "$dev/bDeviceClass"
        kind=''; case "$dev_name" in usb*) kind=' [루트허브]' ;; esac
        [ "$dev_class" = "09" ] && kind="$kind [허브]"
        wifi_tag=''
        found_mod=$(module_for_id "$dev_vid:$dev_pid")
        [ -n "$found_mod" ] && wifi_tag="  <== Wi-Fi 동글($found_mod)"
        echo "  $dev_name  bus=$dev_bus dev=$dev_num  $dev_vid:$dev_pid  ${dev_product}${kind}${wifi_tag}"
    done
}

# 커널 메시지(dmesg) 중 드라이버·동글 관련 줄만 — insmod 실패 원인(심볼/버전 불일치 등)이 여기 나온다
# 로그 삭제(status.sh --clear-logs) 때 적어 둔 "이번 부팅 BID + 그때 마지막 커널 줄의 초" — 이후 줄만 보여 준다
kmsg_mark_file=$log_dir/.kmsg_cleared
kmsg_mark_load() {
    kmsg_mark_sec=''
    [ -r "$kmsg_mark_file" ] || return 0
    read -r kmsg_mark_bid kmsg_mark_value _kmsg_rest < "$kmsg_mark_file"
    [ "$kmsg_mark_bid" = "$BID" ] || return 0                   # 다른 부팅에서 지운 것 → 지금 커널 메시지는 모두 새것
    case "$kmsg_mark_value" in ''|*[!0-9]*) ;; *) kmsg_mark_sec=$kmsg_mark_value ;; esac
}
# 커널 줄 "<6>[  684.759534] ..." 의 초(정수) → kernel_line_sec (못 읽으면 빈 값)
kernel_line_seconds() {
    kernel_line_sec=${1#*\[}
    [ "$kernel_line_sec" = "$1" ] && { kernel_line_sec=''; return; }
    kernel_line_sec=${kernel_line_sec%%.*}
    kernel_line_sec=${kernel_line_sec##* }
    case "$kernel_line_sec" in ''|*[!0-9]*) kernel_line_sec='' ;; esac
}
kernel_msgs() {
    kmsg_mark_load
    dmesg 2>/dev/null | while IFS= read -r kernel_line; do
        if [ -n "$kmsg_mark_sec" ]; then                        # 로그 삭제 전 줄은 건너뜀
            kernel_line_seconds "$kernel_line"
            [ -n "$kernel_line_sec" ] && [ "$kernel_line_sec" -le "$kmsg_mark_sec" ] && continue
        fi
        case "$kernel_line" in
            *"Modules linked in"*|*"WARNING: CPU:"*|*"[<"*">]"*) ;;     # 경고·호출 경로는 kernel_warnings 가 통째로 보여 준다
            *8851bu*|*88x2bu*|*8852bu*|*8852au*|*8852cu*|*8812au*|*8814au*|*8821au*|*8821cu*|*rtl88*|*RTW*|*rtw_*|*"Unknown symbol"*|*disagrees*|*"invalid module"*|*"Exec format"*|*"no symbol version"*|*wlan0*|*kpp0*|*"New USB device found"*|*"USB disconnect"*)
                echo "    $kernel_line" ;;
        esac
    done
}

# 커널 경고·오류를 내용째로: 제목 줄부터 호출 경로(end trace)까지. 어느 드라이버에서 났는지 가릴 때 본다
#   - 제목을 모르는 경고는 "Modules linked in" 줄로 알아채고, 바로 앞 3줄을 함께 보여 준다
#   - 한 건에 40줄, 모두 3건까지. 끝 줄이 없으면 시각이 2초 넘게 벌어진 줄에서 끝난 것으로 본다
kernel_warning_max=3 kernel_warning_lines=40
kernel_warnings() {
    kmsg_mark_load
    dmesg 2>/dev/null | {
        warning_count=0 in_warning=0 warning_line_count=0 warning_sec=''
        before_1='' before_2='' before_3=''
        while IFS= read -r kernel_line; do
            if [ -n "$kmsg_mark_sec" ]; then                    # 로그 삭제 전 줄은 건너뜀
                kernel_line_seconds "$kernel_line"
                [ -n "$kernel_line_sec" ] && [ "$kernel_line_sec" -le "$kmsg_mark_sec" ] && continue
            fi
            if [ $in_warning -eq 1 ]; then
                kernel_line_seconds "$kernel_line"
                if [ -n "$kernel_line_sec" ] && [ -n "$warning_sec" ] && [ $((kernel_line_sec - warning_sec)) -gt 2 ]; then in_warning=0; fi
            fi
            if [ $in_warning -eq 0 ]; then
                warning_start=''
                case "$kernel_line" in
                    *"cut here ]"*|*"WARNING: CPU:"*|*"BUG: "*|*"kernel BUG at"*|*"Unable to handle kernel"*|*"Internal error: "*|*"blocked for more than"*|*"detected stall"*|*"page allocation failure"*) warning_start=title ;;
                    *"Modules linked in"*) warning_start=middle ;;
                esac
                if [ -n "$warning_start" ]; then
                    in_warning=1 warning_line_count=0 warning_count=$((warning_count + 1))
                    kernel_line_seconds "$kernel_line"; warning_sec=$kernel_line_sec
                    if [ $warning_count -le $kernel_warning_max ]; then
                        echo "    [$warning_count]"
                        if [ $warning_start = middle ]; then
                            for before_line in "$before_3" "$before_2" "$before_1"; do [ -n "$before_line" ] && echo "    $before_line"; done
                        fi
                    fi
                fi
            fi
            before_3=$before_2 before_2=$before_1 before_1=$kernel_line
            [ $in_warning -eq 1 ] || continue
            warning_line_count=$((warning_line_count + 1))
            if [ $warning_count -le $kernel_warning_max ] && [ $warning_line_count -le $kernel_warning_lines ]; then echo "    $kernel_line"; fi
            case "$kernel_line" in *"end trace"*) in_warning=0 ;; esac
        done
        if [ $warning_count -eq 0 ]; then echo "    (없음)"
        elif [ $warning_count -gt $kernel_warning_max ]; then echo "    (모두 ${warning_count}건 — 처음 ${kernel_warning_max}건만 표시)"; fi
    }
}

# ---------------------------------------------------------------------------
# 모듈 상태
# ---------------------------------------------------------------------------
# 모듈이 올라가 초기화까지 끝났는가 — 커널의 /sys/module/<이름>/initstate 로 판단
module_live() {
    [ -n "$1" ] && [ -d "/sys/module/$1" ] || return 1
    [ -f "/sys/module/$1/initstate" ] || return 0
    read -r init_state < "/sys/module/$1/initstate" 2>/dev/null
    [ "$init_state" = "live" ]
}
any_module()    { for any_name in $all_modules; do [ -d /sys/module/$any_name ] && return 0; done; return 1; }
loaded_module() { for loaded_name in $all_modules; do [ -d /sys/module/$loaded_name ] && { echo "$loaded_name"; return; }; done; }
wlan_present()  { [ -d /sys/class/net/$ifname ]; }

# 그 모듈(USB 드라이버)에 붙은 USB 장치가 있는가
module_has_device() {
    mod_meta "$1"
    [ -n "$mod_drvn" ] || return 1
    for interface_dir in $usb_sys/*:*; do
        [ -d "$interface_dir/driver" ] || continue
        driver_real=$(cd -P "$interface_dir/driver" 2>/dev/null && pwd -P)
        [ "${driver_real##*/}" = "$mod_drvn" ] && return 0
    done
    return 1
}

# 이번 부팅에 우리가 올린 모듈인가
module_is_ours() {
    [ -f "$modfile" ] || return 1
    read -r mod_bid mod_loaded < "$modfile" 2>/dev/null
    [ "$mod_bid" = "$BID" ] && [ "$mod_loaded" = "$1" ]
}

# ---------------------------------------------------------------------------
# 순정 Wi-Fi 연동 (2번 방식: 순정 통합 USB Wi-Fi) — 단풍이 "ap=stock"으로 보는 꼴
#   이 패키지는 핫스팟을 직접 띄우지 않는다. 순정 Android Wi-Fi(WifiService → netd → 순정 hostapd·dnsmasq)가
#   USB 동글의 wlan0 으로 차 핫스팟을 띄우도록 순정 Wi-Fi HAL 의 조건만 맞춘다.
#   - 순정 HAL(libhardware_legacy.so)의 is_wifi_driver_loaded() 는 wlan.driver.status=ok 이고
#     /proc/modules 의 "첫 줄"이 bcmdhd 로 시작할 때만 드라이버가 올라간 것으로 본다(첫 줄만 읽음).
#     내장 칩이 없는 차에는 bcmdhd 가 없으므로, 우리 대역 모듈 modules/<플랫폼>/bcmdhd.ko 를 동글 드라이버 "뒤에" 올려 첫 줄에 둔다.
#     (대역 모듈은 장치를 건드리지 않는다. wlan0 이 있을 때만 올라가고, firmware_path 쓰기를 받아 주고, 깨끗이 내려간다)
#   - 다른 모듈이 나중에 올라와 첫 줄을 차지하면 대역 모듈만 내렸다 다시 올려 첫 줄로 되돌린다.
#   - 핫스팟이 꺼질 때 HAL 이 bcmdhd 를 내리면(rmmod) 감시 루프가 2초쯤 뒤 다시 올린다.
#   - 핫스팟 준비: wifi.info.macaddress·channel 속성, all_sta.list·dnsmasq.leases 파일.
#   - 우리 hostapd/dnsmasq 는 없다(독립 hostapd 가 있으면 단풍이 3번 경로로 판정). 동글 드라이버는 절대 rmmod 하지 않는다.
#   - 이전 패키지(USB 동글 드라이버 1.x)는 먼저 삭제하고 설치한다. 그 패키지의 삭제 스크립트가 자기 흔적을 정리한다.
# ---------------------------------------------------------------------------
stub_ko=$modules/bcmdhd.ko
hal_module=bcmdhd
hal_lib=/system/lib/libhardware_legacy.so
stop_marker=/dev/.danpungwifi-stop              # remove.sh 가 만들면 서비스가 다음 바퀴에 끝난다(재부팅하면 사라짐)
service_pidfile=$run_dir/service.pid          # "pid 부팅id"
apd_pidfile=$run_dir/apd.pid                  # 핫스팟 데몬 "pid 부팅id"
apd_dex=$app/bin/danpungwifi.dex

hal_loaded()  { module_live $hal_module; }
# 올라가 있는 bcmdhd 가 우리 대역 모듈인가 (대역 모듈만 danpungwifi_stub 파라미터가 있다)
hal_is_ours() { [ -r /sys/module/$hal_module/parameters/danpungwifi_stub ]; }
# /proc/modules 첫 줄의 모듈 이름 → first_module
first_module_name() { first_module=''; read -r first_module _first_rest < /proc/modules 2>/dev/null; }
hal_driver_status() { driver_status=$(getprop wlan.driver.status 2>/dev/null); }

# wlan0 이 우리 드라이버의 것인가
wlan_is_ours() {
    for _drv in $all_modules; do
        mod_meta "$_drv"
        [ -d "$mod_proc" ] && return 0
    done
    return 1
}

# HAL 이 쓰는 파라미터 파일을 순정처럼 system:wifi 0664 로 (netd·system 어느 쪽이 써도 되게)
hal_param_owner() {
    for _param in firmware_path nvram_path; do
        _param_file=/sys/module/$hal_module/parameters/$_param
        [ -e "$_param_file" ] || continue
        chown 1000:1010 "$_param_file" 2>/dev/null
        chmod 664 "$_param_file" 2>/dev/null
    done
}

# 대역 모듈 올리기 → 성공하면 곧바로 wlan.driver.status=ok (HAL 이 그 틈에 직접 insmod 하지 않게), 그다음 권한. 결과: hal_load_msg
hal_load_stub() {
    hal_load_msg=''
    if [ ! -f "$stub_ko" ]; then hal_load_msg="대역 모듈 파일 없음($stub_ko)"; return 1; fi
    hal_load_msg=$("$insmod_bin" "$stub_ko" 2>&1)
    if hal_loaded; then
        setprop wlan.driver.status ok
        hal_param_owner
        return 0
    fi
    [ -n "$hal_load_msg" ] || hal_load_msg="insmod 실패"
    return 1
}

# 순정 HAL 라이브러리에 게이트(LivePatch, bin/hal-gate)가 걸려 있는가: 걸려 있으면 대역 bcmdhd 가 필요 없다
hal_gated_md5s='257a8a42268916576a16816219ea929c afcf78f5f2109e8e61ccdc26319cf32d'
uptime_s() { read -r _up_val _up_rest < /proc/uptime; echo "${_up_val%%.*}"; }   # 부팅 뒤 초(status.sh·service.sh 공용)

# 순정 HAL 라이브러리 md5 — 한 부팅 안에서는 바뀌지 않으므로(LivePatch 는 부팅 때만) 한 번만 계산
hal_md5_cached=''
hal_lib_md5() {
    if [ -z "$hal_md5_cached" ]; then
        set -- $(md5 "$hal_lib" 2>/dev/null)
        hal_md5_cached=${1:-none}
    fi
    [ "$hal_md5_cached" = none ] && hal_lib_md5_value='' || hal_lib_md5_value=$hal_md5_cached
}
hal_gated() {
    [ -r "$hal_lib" ] || return 1
    hal_lib_md5
    [ -n "$hal_lib_md5_value" ] || return 1
    case " $hal_gated_md5s " in *" $hal_lib_md5_value "*) return 0 ;; esac
    return 1
}

# 핫스팟 데몬 상태(상태 앱용): ap_state ap_mode wifi_state / security / hostapd projection clients hal_gated
# app_process 가 쓰는 환경(BOOTCLASSPATH·ANDROID_ROOT)이 비어 있으면 /init.environ.rc 에서 가져온다
java_env() {
    [ -n "$ANDROID_ROOT" ] || export ANDROID_ROOT=/system
    if [ -z "$BOOTCLASSPATH" ] && [ -r /init.environ.rc ]; then
        while read -r env_word env_name env_value; do
            [ "$env_word" = export ] && [ "$env_name" = BOOTCLASSPATH ] && export BOOTCLASSPATH="$env_value"
        done < /init.environ.rc
    fi
    mkdir -p "$run_dir/var/dalvik-cache" 2>/dev/null
    export ANDROID_DATA=$run_dir/var
}
# 핫스팟 데몬 상태: 데몬이 5초마다 메모리(/dev)에 적는 스냅샷이 15초 안의 것이면 그것을 쓰고(apd_source=snapshot),
# 아니면 VM 을 띄워 직접 묻는다(apd_source=direct, 데몬 쪽 10초 시간 제한). 첫 줄에 apd_source=… 를 낸다
apd_snapshot_file=/dev/.danpungwifi-apd.status
apd_status_text() {
    if [ -r "$apd_snapshot_file" ]; then
        snapshot_up=''
        read -r snapshot_line < "$apd_snapshot_file" 2>/dev/null
        case "$snapshot_line" in snapshot_up=*) snapshot_up=${snapshot_line#snapshot_up=} ;; esac
        case "$snapshot_up" in ''|*[!0-9]*) ;; *)
            snapshot_now=$(uptime_s)
            if [ $((snapshot_now - snapshot_up)) -le 15 ] && [ $((snapshot_now - snapshot_up)) -ge 0 ]; then
                echo "apd_source=snapshot"                     # $(...) 안에서 불리므로 출처도 출력으로 알린다
                { read -r _skip_line; while IFS= read -r snapshot_body; do echo "$snapshot_body"; done; } < "$apd_snapshot_file"
                return
            fi ;;
        esac
    fi
    echo "apd_source=direct"
    apd_status
}
apd_status() {
    [ -f "$apd_dex" ] || { echo "dex 없음"; return; }
    ( java_env; CLASSPATH=$apd_dex /system/bin/app_process /system/bin danpungwifi.ApDaemon status 2>&1 )
}
# 명령을 정해진 초 안에만 돌린다(4.4 toolbox 에는 timeout 이 없음). 출력은 그대로, 넘으면 "(시간 초과)"
run_limited() {
    limit_seconds=$1; shift
    limited_out=$run_dir/limited.$$
    mkdir -p "$run_dir" 2>/dev/null
    "$@" > "$limited_out" 2>&1 &
    limited_pid=$!
    limited_waited=0
    while kill -0 "$limited_pid" 2>/dev/null; do
        if [ $limited_waited -ge "$limit_seconds" ]; then kill -9 "$limited_pid" 2>/dev/null; echo "(${limit_seconds}초 안에 끝나지 않아 중단)"; break; fi
        sleep 1; limited_waited=$((limited_waited + 1))
    done
    wait "$limited_pid" 2>/dev/null
    cat "$limited_out" 2>/dev/null; rm -f "$limited_out"
}
apd_running() {
    [ -f "$apd_pidfile" ] || return 1
    read -r _apd_pid _apd_bid < "$apd_pidfile" 2>/dev/null
    [ "$_apd_bid" = "$BID" ] && [ -d "/proc/$_apd_pid" ]
}

# 순정 연동 상태 한 줄 판정 → hal_state(ready|nostub|real|notfirst|status|absent|nowlan), hal_state_text
hal_judge() {
    first_module_name; hal_driver_status
    if hal_gated; then
        if wlan_present; then hal_state=ready; hal_state_text="순정 연동 준비됨(HAL 게이트 적용 — wlan0 이 있으면 드라이버 적재됨으로 봄)"
        else hal_state=nowlan; hal_state_text="HAL 게이트 적용, wlan0 없음 — 순정 연동 대기"; fi
        return
    fi
    if hal_loaded && ! hal_is_ours; then hal_state=real; hal_state_text="순정 bcmdhd(내장 칩) 사용 중 — 대역 모듈 안 씀"; return; fi
    if ! wlan_present; then hal_state=nowlan; hal_state_text="wlan0 없음 — 순정 연동 대기"; return; fi
    if ! hal_loaded; then
        if [ -f "$stub_ko" ]; then hal_state=absent; hal_state_text="대역 bcmdhd 안 올라감 — 순정이 드라이버를 못 봄"
        else hal_state=nostub; hal_state_text="대역 모듈 파일 없음"; fi
        return
    fi
    if [ "$first_module" != "$hal_module" ]; then hal_state=notfirst; hal_state_text="모듈 목록 첫 줄이 '${first_module:-?}' — 순정이 bcmdhd 를 못 봄"; return; fi
    if [ "$driver_status" != ok ]; then hal_state=status; hal_state_text="wlan.driver.status='${driver_status}' — ok 가 아님"; return; fi
    hal_state=ready; hal_state_text="순정 연동 준비됨(bcmdhd 첫 줄, wlan.driver.status=ok)"
}

# 핫스팟 준비(순정이 wlan0 으로 AP 를 띄울 때 읽는 값·파일). 결과: stage_changes(바꾼 항목, 값은 남기지 않음)
hal_stage_hotspot() {
    stage_changes=''
    _wlan_mac=''
    [ -r /sys/class/net/$ifname/address ] && read -r _wlan_mac < /sys/class/net/$ifname/address
    if [ -n "$_wlan_mac" ] && [ "$(getprop wifi.info.macaddress 2>/dev/null)" != "$_wlan_mac" ]; then
        setprop wifi.info.macaddress "$_wlan_mac"; stage_changes="$stage_changes macaddress"
    fi
    # 내장 모듈용 공장 값이 남아 있으면 비운다(순정이 동글 대신 그 값을 쓰지 않게)
    for _info_prop in wifi.info.auth wifi.info.factory_ssid wifi.info.factory_pw; do
        if [ -n "$(getprop $_info_prop 2>/dev/null)" ]; then setprop $_info_prop ""; stage_changes="$stage_changes ${_info_prop#wifi.info.}(비움)"; fi
    done
    if [ -z "$(getprop wifi.info.channel 2>/dev/null)" ]; then setprop wifi.info.channel 149; stage_changes="$stage_changes channel=149"; fi
    if [ ! -e /data/misc/wifi/all_sta.list ] && [ -d /data/misc/wifi ]; then
        : > /data/misc/wifi/all_sta.list && chown 1000:1010 /data/misc/wifi/all_sta.list && chmod 660 /data/misc/wifi/all_sta.list
        stage_changes="$stage_changes all_sta.list"
    fi
    if [ ! -d /data/misc/dnsmasq ]; then
        mkdir /data/misc/dnsmasq 2>/dev/null && chown 1000:1000 /data/misc/dnsmasq && chmod 770 /data/misc/dnsmasq
    fi
    if [ ! -e /data/misc/dnsmasq/dnsmasq.leases ] && [ -d /data/misc/dnsmasq ]; then
        : > /data/misc/dnsmasq/dnsmasq.leases && chown 1000:1000 /data/misc/dnsmasq/dnsmasq.leases && chmod 640 /data/misc/dnsmasq/dnsmasq.leases
        stage_changes="$stage_changes dnsmasq.leases"
    fi
}

# 순정 HAL 라이브러리 md5 와 알려진 파일 대조 → hal_md5, hal_md5_text
hal_lib_identify() {
    hal_md5=''; hal_md5_text=''
    [ -r "$hal_lib" ] || { hal_md5_text="읽을 수 없음"; return; }
    hal_lib_md5
    hal_md5=$hal_lib_md5_value
    case "$hal_md5" in
        f81b0eb4b392bc766e0bcc1488272e0e) hal_md5_text="알려진 순정 파일 1 — 다음 부팅에 게이트가 걸림" ;;
        5491a1a37e2c252dc55fc3e2036f0f6b) hal_md5_text="알려진 순정 파일 2 — 다음 부팅에 게이트가 걸림" ;;
        257a8a42268916576a16816219ea929c|afcf78f5f2109e8e61ccdc26319cf32d) hal_md5_text="게이트 적용됨(이 패키지 bin/hal-gate)" ;;
        ef847b5075e01067a071c59434a9ac44) hal_md5_text="이전 수정본(빌드 1) — 다음 부팅에 게이트가 걸림" ;;
        '') hal_md5_text="md5 계산 실패" ;;
        *)  hal_md5_text="알려진 파일 아님 — 게이트 없이 대역 bcmdhd 방식으로 동작" ;;
    esac
}


# 시스템의 hostapd 목록: "pid 부모 설정파일" — 순정이면 부모가 netd
hostapd_list() {
    for _comm_file in /proc/[0-9]*/comm; do
        [ -r "$_comm_file" ] || continue
        read -r _comm_name < "$_comm_file" 2>/dev/null || continue
        case "$_comm_name" in hostapd_cli|hostapd-cli) continue ;; hostapd*) ;; *) continue ;; esac
        _proc_dir=${_comm_file%/comm}
        read -r _st_pid _st_comm _st_state _st_ppid _st_rest < "$_proc_dir/stat" 2>/dev/null
        _parent_name=?; [ -r "/proc/$_st_ppid/comm" ] && read -r _parent_name < "/proc/$_st_ppid/comm"
        echo "pid=$_st_pid 부모=$_parent_name"
    done
}

# 단풍 제공자 판정(sys.danpung.grt.ap = "1;<상태>;...") → danpung_code, danpung_text
danpung_ap_state() {
    danpung_raw=$(getprop sys.danpung.grt.ap 2>/dev/null)
    danpung_code=''
    _dp_rest=${danpung_raw#*;}
    [ "$_dp_rest" != "$danpung_raw" ] && danpung_code=${_dp_rest%%;*}
    case "$danpung_code" in
        1)  danpung_text="순정 관리 Wi-Fi 로 판단 — 2번 방식(ap=stock) 정상 경로" ;;
        0)  danpung_text="독립 USB AP(ap=usb)로 판단 — 다른 hostapd 가 돌고 있음" ;;
        2)  danpung_text="판정 불확실 — 순정 Wi-Fi 서비스 응답 대기" ;;
        3)  danpung_text="Wi-Fi 없음으로 판단 — wlan0 이 안 보임(드라이버·동글 확인)" ;;
        7)  danpung_text="부적합 — 독립 hostapd 설정 불일치" ;;
        8)  danpung_text="전환 중" ;;
        '') danpung_text="값 없음 — 단풍 제공자가 아직 안 돌았거나 단풍 미설치" ;;
        *)  danpung_text="상태 $danpung_code" ;;
    esac
}
# 단풍 감시기 상태(sys.danpung.wlan = "1;시각;모드;aa;cp;ip") → danpung_mode, danpung_mode_text
danpung_wlan_state() {
    danpung_wlan_raw=$(getprop sys.danpung.wlan 2>/dev/null)
    danpung_mode=''
    _dw_rest=${danpung_wlan_raw#*;}; _dw_rest=${_dw_rest#*;}
    [ -n "$danpung_wlan_raw" ] && danpung_mode=${_dw_rest%%;*}
    case "$danpung_mode" in
        stock)   danpung_mode_text="순정 AP 켜짐 — 단풍이 무선 프로젝션에 사용" ;;
        idle)    danpung_mode_text="순정 관리 확인, 프로젝션용 AP 대기 중(휴대폰 연결 시 순정이 켬)" ;;
        usb)     danpung_mode_text="독립 USB AP 로 사용 중(2번 방식이 아님)" ;;
        missing) danpung_mode_text="Wi-Fi 미인식" ;;
        unready) danpung_mode_text="AP 주소 확인 중" ;;
        sta)     danpung_mode_text="외부 Wi-Fi 접속(STA) 모드" ;;
        invalid) danpung_mode_text="외부 AP 설정 부적합" ;;
        wait|'') danpung_mode_text="확인 중" ;;
        *)       danpung_mode_text="$danpung_mode" ;;
    esac
}

case "$0" in
    *wifi.sh)
        preflight || exit $?
        rm -f "$stop_marker"          # 다시 설치하면 서비스가 돌 수 있게
        rm -f "$state_dir"/off.* "$state_dir"/fail.*                     # 꺼 둔 드라이버 다시 시도
        exit 0 ;;
esac
