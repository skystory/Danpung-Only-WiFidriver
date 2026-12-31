#!/system/bin/sh
# 단풍전용와이파이드라이버 — 무선랜(USB 동글) 연결 확인 앱 (NEMESIS Launch).
#   NEMESIS 는 앱 출력을 토스트로만 보여주므로, 토스트에는 짧은 요약만 출력하고
#   전체 리포트는 파일로 남긴다:
#     - NEMESIS 매니저 로그 화면: 단풍전용와이파이드라이버(Danpung-Only-WiFidriver) / status
#     - USB 가 꽂혀 있으면: USB 최상위의 Danpung-Only-WiFidriver-status.txt
#   상태 화면 앱(app/DanpungWifiStatus.apk)은 nemesis root -c 로 아래 모드를 부른다:
#     status.sh --app          요약만(@summary: 키=수준|글). 가벼움 — 화면이 15초마다 부름
#     status.sh --report       요약 + 전체 리포트(@report). 새로고침 버튼·리포트 탭
#     status.sh --log wlan|ap  서비스 로그 끝부분(최대 64KB)
#     status.sh --clear-logs   상태 화면 3개 탭의 로그를 모두 비움: 드라이버 로그(wlan)·핫스팟 로그(ap)·리포트(status),
#                              회전된 .1 포함. 리포트의 커널 메시지도 이 시점 이후 줄만 보이게 표시를 남긴다. 부팅 진단도 지움
#   인자 없이 부르면(USB 저장): 리포트 + 드라이버 로그 전체 + 핫스팟 로그 전체 + 부팅 진단을 USB 파일 하나에 저장하고 토스트 요약 출력.
PATH=$PATH:/system/bin:/system/xbin
case "$0" in */*) app=${0%/*} ;; *) app=. ;; esac
. "$app/wifi.sh"

app_mode=''
case "$1" in
    --app) app_mode=summary ;;
    --report) app_mode=report ;;
    --clear-logs)
        # NEMESIS 는 서비스 로그를 O_APPEND 로 열어 두므로 내용만 비우면(truncate) 실행 중에도 안전하다(파일은 지우지 않음)
        cleared_count=0
        for log_name in wlan ap status; do
            log_path=$log_dir/$log_name.log
            if [ -f "$log_path" ]; then : > "$log_path" && cleared_count=$((cleared_count + 1)); fi
            [ -f "$log_path.1" ] && rm -f "$log_path.1"
        done
        rm -f "$boot_diag_file"
        # 커널 메시지는 시스템 것이라 지우지 않고(dmesg -c 안 씀), 마지막 줄의 초를 적어 리포트에서 그 뒤만 보여 준다
        kernel_last_line=$(dmesg 2>/dev/null | { last_line=''; while IFS= read -r kernel_line; do last_line=$kernel_line; done; echo "$last_line"; })
        kernel_line_seconds "$kernel_last_line"
        if [ -n "$kernel_line_sec" ]; then echo "$BID $kernel_line_sec" > "$kmsg_mark_file"; else rm -f "$kmsg_mark_file"; fi
        echo "@cleared $cleared_count"
        exit 0 ;;
    --log)
        case "$2" in wlan|ap) ;; *) echo "알 수 없는 로그: $2"; exit 2 ;; esac
        if [ -x "$helper_bin" ]; then "$helper_bin" tail "$log_dir/$2.log" 65536
        else cat "$log_dir/$2.log" 2>/dev/null || echo "(로그 없음)"; fi
        exit 0 ;;
esac

usb_report_name=$pkg_id-status.txt

# 무거운 모드(전체 리포트·USB 저장)는 한 번에 하나만: 앞선 실행이 살아 있으면 "@busy" 만 내고 끝낸다
if [ "$app_mode" != summary ]; then
    status_lock=$run_dir/status.lock
    mkdir -p "$run_dir" 2>/dev/null
    if ! mkdir "$status_lock" 2>/dev/null; then
        lock_pid=''; read -r lock_pid < "$status_lock/pid" 2>/dev/null
        if [ -n "$lock_pid" ] && [ -d "/proc/$lock_pid" ]; then echo "@busy"; echo "리포트: 이전 리포트 작업이 아직 진행 중"; exit 0; fi
        rm -f "$status_lock/pid"; rmdir "$status_lock" 2>/dev/null; mkdir "$status_lock" 2>/dev/null
    fi
    echo $$ > "$status_lock/pid" 2>/dev/null
    trap 'rm -f "$status_lock/pid"; rmdir "$status_lock" 2>/dev/null' EXIT
    trap 'exit 1' INT TERM HUP PIPE                               # 출력을 받던 쪽이 끊겨도(SIGPIPE) 잠금을 푼다
fi
report_tmp=$report_file.$$                                       # 실행마다 자기 임시 파일(겹쳐도 서로 덮어쓰지 않음)

full_report() {
    echo "== $pkg_name 상태 리포트 ($(date '+%Y-%m-%d %H:%M:%S')) =="
    echo "platform=$platform kernel=$kernel 드라이버 빌드=$module_variant (고른 근거: $variant_source)"
    for checked_mod in $all_modules; do
        fail_count=''; [ -f "$state_dir/fail.$checked_mod" ] && read -r fail_count < "$state_dir/fail.$checked_mod"
        if [ -f "$state_dir/off.$checked_mod" ]; then echo "[!!]  $checked_mod 는 연속 실패로 꺼 둠 — 패키지를 다시 설치하면 다시 시도"
        elif [ -n "$fail_count" ]; then echo "      $checked_mod 실패 기록 ${fail_count}/${fail_limit}"; fi
    done
    echo "app=$app state=$state_dir log=$log_dir"
    echo "modules:" $(ls "$modules" 2>/dev/null)
    if [ -f "$settings_file" ]; then
        settings_text=''
        for setting_pair in "aa-wake:1:자동 연결 보조" "auto-repair:1:핫스팟 자동 복구" "link-log:1:끊김 원인 기록" "keep-hotspot:0:시동 꺼도 핫스팟 유지" "cp-wake:0:카플레이 자동 연결 보조(실험)" "fast-first:1:빠른 첫 연결 시도" "bt-early:0:블루투스 먼저 깨우기(실험)" "quiet-apps:0:덜 급한 앱 쉬게 하기(실험)" "boot-diag:0:부팅 진단 기록"; do
            setting_key=${setting_pair%%:*}; setting_rest=${setting_pair#*:}
            setting_get "$setting_key" "${setting_rest%%:*}"
            case "$setting_value" in 0) setting_state=끔 ;; *) setting_state=켬 ;; esac
            settings_text="${settings_text:+$settings_text · }${setting_rest#*:} $setting_state"
        done
        setting_get drivers-off ''
        echo "패키지 설정: $settings_text${setting_value:+ · 쉬게 한 드라이버: $setting_value}"
    else
        echo "패키지 설정: 없음(NEMESIS 1.18 미만) — 모두 기본값$([ -f "$run_dir/aa-wake.off" ] && echo ", 자동 연결 보조는 aa-wake.off 로 끔")"
    fi
    echo "풀어 둔 모듈($package_version):" $(ls "$module_cache" 2>/dev/null)
    echo
    # 동글을 빼고 USB 를 꽂아 저장할 때: 빼기 직전까지 어떤 상태였는지 함께 보여 준다
    if ! wlan_present && [ -s "$last_dongle_file" ]; then
        echo "-- 동글을 빼기 직전 상태 --"
        while IFS= read -r dongle_line; do echo "  $dongle_line"; done < "$last_dongle_file"
        echo
    fi
    echo "-- 부팅 속도 비교 (최근 10번, 숫자는 부팅 뒤 초 / '신호 뒤'는 AA 신호부터 연결까지) --"
    if [ -s "$boot_times_file" ]; then while IFS= read -r boot_line; do echo "  $boot_line"; done < "$boot_times_file"
    else echo "  (아직 없음 — 시동을 켜고 휴대폰이 붙은 부팅부터 쌓임)"; fi
    echo

    if usb_adb_on; then
        echo "[주의] USB ADB 가 켜져 있는 것으로 보입니다 → host 모드가 아니면 동글이 안 보입니다."
        echo "       (sys.usb.config=$(getprop sys.usb.config))"
        echo
    fi

    echo "-- USB 포트 구성 --"
    usb_ports
    echo "-- USB 연결 장치 --"
    usb_devices
    echo

    if [ "$guard_blocked_slots" -gt 0 ]; then
        echo "[OK]  AOA 가드: 버스 $(pad3 "${guard_bus:-0}") 막힌 자리 ${guard_blocked_slots}개 (순정 AA 요청에서 동글 보호)"
    else
        echo "[--]  AOA 가드: 걸려 있지 않음 (서비스 미실행 또는 외부 포트 버스를 못 찾음 — 서비스 로그 확인)"
    fi

    if pick_module; then
        echo "[OK]  USB Wi-Fi 동글 감지됨: $picked_id → 드라이버 '$picked_mod' 필요 (bus=$picked_bus dev=$picked_num)"
        case "$dongle_guard" in
            protected) echo "      AOA 보호: 됨" ;;
            exposed)   echo "      [주의] AOA 보호: 안 됨 — 가드 전에 꽂혀 순정 요청을 받았을 수 있음 → 동글을 뺐다 다시 꽂아 주세요" ;;
        esac
    else
        echo "[--]  지원 USB Wi-Fi 동글이 USB 목록에 안 보임 (미삽입·지원 목록에 없는 ID·USB ADB)"
    fi

    if [ -n "$loaded" ]; then
        if module_live "$loaded"; then echo "[OK]  드라이버 로드됨: $loaded (live)"
        else echo "[~~]  $loaded 모듈 있으나 초기화 미완료"; fi
        if pick_module && [ "$picked_mod" != "$loaded" ]; then
            echo "      [주의] 꽂힌 동글은 '$picked_mod' 가 필요하나 아직 '$loaded' 만 있음 → 서비스가 곧 추가로 올림(안 되면 동글 꽂은 채 재부팅)"
        fi
    else
        echo "[--]  드라이버 미로드 (동글 드라이버가 하나도 올라가 있지 않음)"
        [ -f "$tryfile" ] && echo "      (드라이버를 올리는 중 — 이 상태로 재부팅되면 다음 부팅에 실패 1번으로 셈)"
    fi

    if wlan_present; then
        echo "[OK]  wlan0 존재"
        if [ -n "$loaded" ]; then
            mod_meta "$loaded"
            if [ -n "$mod_proc" ] && [ -d "$mod_proc" ]; then echo "      wlan0 소유: $loaded ($mod_proc)"
            else echo "      [주의] wlan0 이 $loaded 드라이버 것이 아닐 수 있음 ($mod_proc 없음)"; fi
        fi
        [ -r /sys/class/net/$ifname/address ] && { read -r mac < /sys/class/net/$ifname/address; echo "      MAC=$mac"; }
        ip addr show dev $ifname 2>/dev/null
    else
        echo "[--]  wlan0 없음"
    fi
    echo
    echo "-- 순정 Wi-Fi 연동 (2번 방식: 순정이 핫스팟을 띄움) --"
    case "$hal_state" in
        ready) echo "[OK]  $hal_state_text" ;;
        nowlan|real) echo "[--]  $hal_state_text" ;;
        *) echo "[!!]  $hal_state_text" ;;
    esac
    if hal_loaded; then
        if hal_is_ours; then echo "      bcmdhd: 대역 모듈(우리 것)"
        elif wlan_present; then echo "      bcmdhd: 순정 드라이버(대역 아님)"
        else echo "      bcmdhd: 순정 드라이버(대역 아님 — 동글이 없을 때 순정 HAL 이 올린 것, 동글을 다시 꽂으면 대역으로 바꿈)"; fi
    else
        echo "      bcmdhd: 없음"
    fi
    echo "      /proc/modules 첫 줄=${first_module:-?}  wlan.driver.status=${driver_status:-없음}  wifi.interface=$(getprop wifi.interface 2>/dev/null)"
    factory_state=''
    for info_prop in wifi.info.auth wifi.info.factory_ssid wifi.info.factory_pw; do
        if [ -n "$(getprop $info_prop 2>/dev/null)" ]; then factory_state="$factory_state ${info_prop#wifi.info.}=값있음"; fi
    done
    echo "      핫스팟 준비: wifi.info.macaddress=$(getprop wifi.info.macaddress 2>/dev/null) channel=$(getprop wifi.info.channel 2>/dev/null) 공장값:${factory_state:- 비어 있음}"
    if [ -e /data/misc/wifi/all_sta.list ]; then sta_list_state=있음; else sta_list_state=없음; fi
    if [ -e /data/misc/dnsmasq/dnsmasq.leases ]; then leases_state=있음; else leases_state=없음; fi
    echo "      all_sta.list=$sta_list_state  dnsmasq.leases=$leases_state"
    echo "      순정 HAL 라이브러리 md5=${hal_md5:-?} → $hal_md5_text"
    echo "-- 핫스팟 데몬 (순정에 켜기 요청·감시) --  [상태 출처: ${apd_source:-?}]"
    if apd_running; then echo "[OK]  핫스팟 데몬 실행 중"; else echo "[--]  핫스팟 데몬이 돌고 있지 않음 — NEMESIS 로그 화면(ap) 확인"; fi
    echo "$apd_report" | while IFS= read -r apd_line; do echo "      $apd_line"; done
    echo "      (상태 11 꺼짐, 12 켜는 중, 13 켜짐, 14 실패 / 모드 0 없음, 1 일반, 2 프로젝션)"
    hostapd_found=$(hostapd_list)
    if [ -n "$hostapd_found" ]; then
        echo "      hostapd: $hostapd_found"
        case "$hostapd_found" in
            *"부모=netd"*)
                if wlan_present; then echo "[OK]  순정(netd) hostapd 가 핫스팟을 띄움"
                else echo "[--]  hostapd 는 떠 있지만 동글(wlan0)이 없어 핫스팟은 켜져 있지 않음"; fi ;;
            *) echo "      [주의] netd 가 아닌 hostapd — 단풍이 독립 AP(3번)로 판정할 수 있음" ;;
        esac
    else
        echo "[--]  hostapd 없음 — 핫스팟 꺼짐(휴대폰 무선 연결을 시작하면 순정이 켬)"
    fi
    if wlan_present; then
        wlan_ipv4=$(ip -4 addr show dev $ifname 2>/dev/null)
        case "$wlan_ipv4" in *inet*) for wlan_word in $wlan_ipv4; do case "$wlan_word" in */[0-9]*) echo "      wlan0 주소: $wlan_word"; break ;; esac; done ;; *) echo "      wlan0 주소 없음" ;; esac
    fi
    danpung_ap_state
    echo "      단풍 판정 sys.danpung.grt.ap=${danpung_raw:-없음} → $danpung_text"
    danpung_wlan_state
    echo "      단풍 무선 sys.danpung.wlan=${danpung_wlan_raw:-없음} → $danpung_mode_text"
    echo "      순정 Wi-Fi 서비스(dumpsys wifi) 요약:"
    dumpsys_lines=0
    run_limited 5 dumpsys wifi | while IFS= read -r dumpsys_line; do
        case "$dumpsys_line" in
            *"Wi-Fi is"*|*"curState"*|*"current state"*|*"mWifiApState"*|*"ApState"*|*"SoftAp"*|*"softap"*|*"Driver"*|*"driver"*|*"ApMode"*|*"apMode"*)
                case "$dumpsys_line" in *SSID*|*ssid*|*PSK*|*psk*|*assword*) continue ;; esac
                echo "        $dumpsys_line"; dumpsys_lines=$((dumpsys_lines + 1))
                [ $dumpsys_lines -ge 15 ] && break ;;
        esac
    done
    if [ -x "$helper_bin" ] && [ -r "$hal_lib" ]; then
        echo "      순정 HAL($hal_lib) 드라이버 관련 문자열:"
        "$helper_bin" halscan "$hal_lib" 2>&1 | while IFS= read -r hal_line; do echo "        $hal_line"; done
    fi
    echo
    echo ">> 결과: $verdict"
    echo
    echo "-- 커널 메시지(드라이버/동글 관련) --"
    kmsg_mark_load
    [ -n "$kmsg_mark_sec" ] && echo "    (로그 삭제 뒤의 줄만 — 커널 시각 ${kmsg_mark_sec}초 이후)"
    kernel_msgs
    echo "-- 커널 경고·오류 --"
    kernel_warnings
}

# 로그 파일 하나를 통째로(회전된 .1 이 있으면 그것부터) — USB 저장용
print_whole_log() {
    whole_log_path=$1
    echo
    echo "======== $2 ($whole_log_path) ========"
    if [ ! -s "$whole_log_path.1" ] && [ ! -s "$whole_log_path" ]; then echo "(비어 있음)"; return 0; fi
    [ -s "$whole_log_path.1" ] && cat "$whole_log_path.1"
    [ -s "$whole_log_path" ] && cat "$whole_log_path"
    return 0
}
# 부팅 진단(시동을 켠 마지막 부팅): 데몬이 부팅 뒤 90초 동안 순정 블루투스·폰 프로젝션이 뜨는 시각을 모아 둔 것.
# 시동이 꺼진 채 깨어난 부팅은 지난 진단을 그대로 두므로, 파일 머리의 기록 시각으로 어느 부팅인지 본다
print_boot_diag() {
    echo
    echo "======== 부팅 진단 ($boot_diag_file) ========"
    if [ -s "$boot_diag_file" ]; then
        # 진단 머리의 부팅 ID 와 지금 부팅 ID(앞 8자)를 비교해 어느 부팅의 기록인지 먼저 적음
        # (헤드유닛에는 sed·cut 이 없을 수 있어 셸만 씀)
        diag_boot_id=''; current_boot_id=''
        while IFS= read -r diag_line; do
            case "$diag_line" in "부팅 ID: "*) diag_boot_id=${diag_line#"부팅 ID: "}; diag_boot_id=${diag_boot_id%% *}; break ;; "-- "*) break ;; esac
        done < "$boot_diag_file"
        read -r current_boot_id < /proc/sys/kernel/random/boot_id 2>/dev/null
        current_boot_id=${current_boot_id%"${current_boot_id#????????}"}
        if [ -n "$diag_boot_id" ] && [ -n "$current_boot_id" ]; then
            if [ "$diag_boot_id" = "$current_boot_id" ]; then echo "(이번 부팅의 기록)"; else echo "(지난 부팅의 기록 — 이번 부팅은 시동이 꺼진 채 깨어났거나, 아직 부팅 뒤 90초 전이거나, 데몬이 늦게 켜져 기록하지 않음)"; fi
        fi
        cat "$boot_diag_file"
    else echo "(없음 — 설정 '부팅 진단 기록'이 꺼져 있거나(기본 꺼짐, 켜면 다음 부팅부터), 켠 뒤 시동을 켠 부팅이 아직 없거나, 부팅 뒤 90초가 아직 안 지났거나, 데몬이 부팅 1분 뒤에 켜졌거나(설치 직후 등), 로그 삭제로 지움)"; fi
    return 0
}
# 상태 화면 3개 탭(리포트·핫스팟 로그·드라이버 로그)과 부팅 진단을 한 파일로
all_tabs_report() {
    cat "$report_tmp"
    print_whole_log "$log_dir/ap.log" "핫스팟 로그 탭"
    print_whole_log "$service_log" "드라이버 로그 탭"
    print_boot_diag
}

# 판정을 먼저 계산(리포트와 토스트가 같은 결과를 쓰도록)
find_guard_bus >/dev/null 2>&1
guard_count
dongle_guard=unknown
picked_mod=''
if pick_module; then dongle_text="동글 $picked_id"; dongle_guard_state; else dongle_text="동글 없음"; fi
# 두 드라이버가 함께 올라가 있을 수 있다(칩이 바뀌어도 rmmod 하지 않음): 꽂힌 동글의 드라이버를 우선
if [ -n "$picked_mod" ] && module_live "$picked_mod"; then loaded=$picked_mod; else loaded=$(loaded_module); fi
if [ -n "$loaded" ]; then driver_text="$loaded 로드됨"; else driver_text="드라이버 미로드"; fi
if wlan_present; then wlan_text="wlan0 있음"; else wlan_text="wlan0 없음"; fi
hal_judge
hal_lib_identify
case "$hal_state" in
    ready)  hal_text="순정 연동 준비됨" ;;
    real)   hal_text="순정 bcmdhd 사용" ;;
    nowlan) hal_text="순정 연동 대기" ;;
    *)      hal_text="순정 연동 안 됨" ;;
esac
apd_report=$(apd_status_text)
ap_state_value=''; ap_mode_value=''; apd_source=''
for apd_word in $apd_report; do
    case "$apd_word" in
        ap_state=*) ap_state_value=${apd_word#ap_state=} ;;
        ap_mode=*) ap_mode_value=${apd_word#ap_mode=} ;;
        apd_source=*) apd_source=${apd_word#apd_source=} ;;
    esac
done
case "$ap_state_value" in
    13) ap_text="핫스팟 켜짐(모드 ${ap_mode_value:-?})" ;;
    12) ap_text="핫스팟 켜는 중" ;;
    11) ap_text="핫스팟 꺼짐" ;;
    14) ap_text="핫스팟 실패" ;;
    *)  ap_text="핫스팟 상태 모름" ;;
esac
# 동글이 없으면 순정이 "켜는 중"에 머물러도 핫스팟은 나오지 않는다
case "$ap_state_value" in 12|13) wlan_present || ap_text="핫스팟 대기(동글 없음)" ;; esac
danpung_wlan_state
case "$danpung_mode" in
    stock) danpung_short="단풍 ap=stock 사용 중" ;;
    idle)  danpung_short="단풍 ap=stock 대기" ;;
    '')    danpung_short="단풍 판정 없음" ;;
    *)     danpung_short="단풍 ap=$danpung_mode" ;;
esac
if [ -n "$picked_mod" ] && [ -f "$state_dir/off.$picked_mod" ]; then
    verdict="$picked_mod 드라이버가 연속 실패로 꺼짐 - 패키지 다시 설치"; verdict_level=bad
elif [ "$dongle_guard" = exposed ]; then
    verdict="동글을 한 번 뺐다 다시 꽂아 주세요(순정 요청에 노출된 상태)"; verdict_level=warn
elif [ -n "$loaded" ] && module_live "$loaded" && wlan_present; then
    case "$hal_state" in
        ready|real) verdict="무선랜 USB 연결 정상, 순정 연동 준비됨"; verdict_level=ok ;;
        *)          verdict="무선랜 USB 연결 정상, 순정 연동 안 됨 - 리포트 확인"; verdict_level=bad ;;
    esac
    # 연결은 정상이어도 핫스팟 쪽이 멈췄으면 알린다
    if [ "$verdict_level" = ok ] && ! apd_running; then verdict="핫스팟 데몬이 멈춤 - 로그(ap) 확인"; verdict_level=warn
    elif [ "$verdict_level" = ok ] && [ "$ap_state_value" = 14 ]; then verdict="핫스팟 켜기 실패 - 로그(ap) 확인"; verdict_level=warn; fi
elif [ -n "$loaded" ] && module_live "$loaded"; then
    verdict="드라이버는 올라감, 동글 미연결"; verdict_level=warn
elif [ -n "$picked_mod" ] && [ -z "$loaded" ]; then
    verdict="동글은 보이나 드라이버 미로드 - 리포트 확인"; verdict_level=bad
else
    verdict="드라이버 미로드 - 리포트 확인"; verdict_level=bad
fi

# --- 상태 화면 앱용 출력: 항목마다 "키=수준|글" (수준 ok·warn·bad) ---
if [ -n "$app_mode" ]; then
    level_of() { if [ "$1" -eq 1 ]; then echo ok; else echo "${2:-bad}"; fi; }
    case "$hal_state" in ready|real) hal_level=ok ;; nowlan) hal_level=warn ;; *) hal_level=bad ;; esac
    case "$ap_state_value:$ap_mode_value" in 13:2) ap_level=ok ;; 14:*) ap_level=bad ;; *) ap_level=warn ;; esac
    # 단풍 "대기"는 핫스팟이 아직 안 켜졌을 때는 정상(회색), 핫스팟이 켜졌는데도 대기면 확인 필요
    case "$danpung_mode" in
        stock) danpung_level=ok ;;
        idle)  if [ "$ap_level" = ok ]; then danpung_level=warn; else danpung_level=info; fi ;;
        *)     danpung_level=warn ;;
    esac
    acc_off_value=''; acc_from_value=''
    for apd_word in $apd_report; do case "$apd_word" in acc_off=*) acc_off_value=${apd_word#acc_off=} ;; acc_from=*) acc_from_value=${apd_word#acc_from=} ;; esac; done
    # 데몬은 단어 안의 공백을 _ 로 적는다 → 다시 공백으로
    if [ -n "$acc_from_value" ]; then
        saved_ifs=$IFS; IFS=_; set -- $acc_from_value; IFS=' '; acc_from_value="$*"; IFS=$saved_ifs
    fi
    case "$acc_off_value" in 0) acc_level=ok; acc_text="켜짐" ;; 1) acc_level=warn; acc_text="꺼짐(핫스팟 끔)" ;; *) acc_level=warn; acc_text="모름" ;; esac
    # AA 깨우기(핫스팟 데몬이 시동 한 번에 1회 순정 프로젝션에 AA 연결을 부탁) 결과
    aa_wake_value=''; aa_link_value=''; aa_drop_count=0
    for apd_word in $apd_report; do
        case "$apd_word" in
            aa_wake=*)  aa_wake_value=${apd_word#aa_wake=} ;;
            aa_link=*)  aa_link_value=${apd_word#aa_link=} ;;
            aa_drops=*) aa_drop_count=${apd_word#aa_drops=} ;;
        esac
    done
    case "$aa_drop_count" in ''|*[!0-9]*) aa_drop_count=0 ;; esac
    if [ -n "$aa_wake_value" ]; then
        saved_ifs=$IFS; IFS=_; set -- $aa_wake_value; IFS=' '; aa_wake_value="$*"; IFS=$saved_ifs
    fi
    case "$aa_wake_value" in
        연결됨*|"이미 연결됨") aa_level=ok ;;
        "연결 안 됨"|"호출 실패"|"서비스 없음"|"AA 채널 없음"|오류) aa_level=warn ;;
        *) aa_level=info ;;
    esac
    # 지금 AA 세션이 있으면 "연결 중", 이번 시동에 끊긴 횟수(시동·핫스팟이 켜진 채 끊김)
    if [ "$aa_link_value" = 연결됨 ]; then
        aa_level=ok
        case "$aa_wake_value" in
            "연결됨(순정)") aa_wake_value="연결 중 (순정이 연결)" ;;
            연결됨*)        aa_wake_value="연결 중 (AA 깨우기로 연결)" ;;
            *)              aa_wake_value="연결 중" ;;
        esac
    fi
    if [ "$aa_drop_count" -gt 0 ]; then aa_wake_value="${aa_wake_value} · 이번 시동 끊김 ${aa_drop_count}회"; [ "$aa_level" = ok ] && aa_level=warn; fi
    if apd_running; then apd_level=ok; apd_text="실행 중"; else apd_level=bad; apd_text="멈춤 - 로그(ap) 확인"; fi
    package_version=''
    if [ -f "$app/NEMESIS.data" ]; then
        while IFS='=' read -r meta_key meta_value; do [ "$meta_key" = package-version ] && package_version=$meta_value; done < "$app/NEMESIS.data"
    fi
    picked_flag=0; [ -n "$picked_mod" ] && picked_flag=1
    loaded_flag=0; [ -n "$loaded" ] && module_live "$loaded" && loaded_flag=1
    wlan_flag=0; wlan_present && wlan_flag=1
    guard_text=''
    case "$dongle_guard" in protected) guard_text=" (AOA 보호됨)" ;; exposed) guard_text=" (AOA 노출 - 동글 다시 꽂기)" ;; esac
    echo "@summary"
    echo "version=info|${package_version:-?}"
    echo "verdict=$verdict_level|$verdict"
    dongle_level=$(level_of $picked_flag); [ "$dongle_guard" = exposed ] && dongle_level=warn
    driver_level=$(level_of $loaded_flag)
    [ -n "$loaded" ] && [ $loaded_flag -eq 0 ] && { driver_level=warn; driver_text="$loaded 초기화 중"; }
    echo "dongle=$dongle_level|$dongle_text$guard_text"
    echo "driver=$driver_level|$driver_text ($module_variant 빌드)"
    echo "wlan=$(level_of $wlan_flag)|$wlan_text"
    echo "hal=$hal_level|$hal_text"
    echo "ap=$ap_level|$ap_text"
    echo "daemon=$apd_level|핫스팟 데몬 $apd_text"
    echo "acc=$acc_level|시동 $acc_text${acc_from_value:+ ($acc_from_value)}"
    echo "danpung=$danpung_level|$danpung_short"
    echo "aa=$aa_level|${aa_wake_value:-정보 없음(이전 버전 데몬)}"
    [ "$app_mode" = report ] || exit 0                          # 요약만(가벼운 자동 갱신)
    echo "@report"
    full_report > "$report_tmp" 2>&1                            # 4.4 toolbox 에는 tee 가 없음
    cat "$report_tmp"
    mv "$report_tmp" "$report_file" 2>/dev/null || rm -f "$report_tmp"   # 기기 toolbox mv 는 옵션이 없음(덮어쓰기는 기본)
    exit 0
fi

full_report > "$report_tmp" 2>&1

# 꽂혀 있는(마운트된) USB 에 리포트 + 두 로그 전체 + 부팅 진단을 한 파일로 저장 (NEMESIS 의 status 로그에는 리포트만 — 로그는 wlan·ap 로그에 따로 있음)
usb_saved=''
for usb_root in /storage/usb0 /storage/usb1 /storage/usb2 /storage/usb3; do
    mounted=0
    while read -r _dev mount_point _rest; do
        [ "$mount_point" = "$usb_root" ] && { mounted=1; break; }
    done < /proc/mounts
    [ $mounted -eq 1 ] || continue
    if all_tabs_report > "$usb_root/$usb_report_name" 2>/dev/null; then
        usb_saved=$usb_root/$usb_report_name
        break
    fi
done
mv "$report_tmp" "$report_file" 2>/dev/null || rm -f "$report_tmp"   # 기기 toolbox mv 는 옵션이 없음(덮어쓰기는 기본)
sync

# --- 토스트 요약 (짧게) ---
echo "$dongle_text / $driver_text / $wlan_text"
echo "결과: $verdict"
echo "$hal_text / $ap_text / $danpung_short"
if [ -n "$usb_saved" ]; then
    echo "저장: USB의 $usb_report_name (리포트·핫스팟 로그·드라이버 로그·부팅 진단)"
else
    echo "리포트: USB 를 찾지 못함 — NEMESIS 로그 > $pkg_name > status 에만 저장"
fi
