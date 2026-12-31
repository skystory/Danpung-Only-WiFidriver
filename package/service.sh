#!/system/bin/sh
# 단풍전용와이파이드라이버 서비스 — RTL8851BU / RTL88x2BU USB 동글 드라이버를 직접 로드한다.
#   insmod <모듈>.ko ifname=wlan%d if2name=rtwlan%d <모듈별 인자: wifi.sh mod_meta>
#   모듈: 8851bu 88x2bu 8852bu 8812au 8821cu 8821au 8852au 8852cu 8814au (꽂힌 동글의 USB ID 로 고름)
# 흐름:
#   1) 외부 USB 포트 버스에 AOA 가드를 건다(순정 AA 가 동글에 휴대폰 전환 요청을 보내 먹통으로 만드는 것을 막음)
#   2) 지원 동글이 USB 에 보이면 그 칩에 맞는 드라이버를 올린다(기본값으로 미리 올리지 않음 — 부팅 경합 방지)
#   3) 다른 칩 동글로 바뀌면 기존 드라이버는 그대로 두고(rmmod 는 헤드유닛 재부팅 위험) 맞는 드라이버를 추가로 올린다
#   4) wlan0 이 생기면 핫스팟 준비값을 맞추고, 순정 Wi-Fi HAL 이 볼 대역 bcmdhd 를 /proc/modules 첫 줄에 유지한다
#      — 핫스팟은 순정 Wi-Fi(netd·hostapd)가 띄움(단풍 ap=stock)
# 출력은 stdout/stderr 그대로 → NEMESIS 가 /data/nemesis/logs/<패키지>/wlan.log 에 기록(매니저 로그 화면)
case "$0" in */*) app=${0%/*} ;; *) app=. ;; esac
. "$app/wifi.sh"

# 로그 한 줄: 시각 + 부팅 뒤 초(up=, 헤드유닛 시계는 부팅 직후 01-01 로 잡혔다가 나중에 맞춰지므로 순서는 이 값으로 본다)
# 안드로이드 log 명령은 '-' 로 시작하는 글을 옵션으로 읽으므로 앞에 공백을 붙여 넘긴다
say() {
    say_text="$*"
    echo "$(date '+%m-%d %H:%M:%S') up=$(uptime_s) $say_text"
    case "$say_text" in -*) say_text=" $say_text" ;; esac
    log -t "$pkg_id" "$say_text"
}
log_kernel() {
    echo "---- 커널 메시지(드라이버/동글 관련) ----"; kernel_msgs
    echo "---- 커널 경고·오류 ----"; kernel_warnings; echo "----"
}

# 패닉 가드: 직전 부팅이 드라이버를 올리는 중 끊겼거나, 직전 부팅 커널 기록에 그 드라이버 탓 패닉이 있으면
# 그 드라이버의 실패 횟수를 늘린다. 연속 $fail_limit 번이면 그 드라이버를 끈다(off.<모듈>, 다시 설치하면 풀림).
# 부팅마다 한 번만 센다. 깨끗하게 2분 넘게 돌면 횟수를 0 으로 되돌린다.
panic_guard_check() {
    checked_bid=''
    [ -f "$panic_checked_file" ] && read -r checked_bid < "$panic_checked_file" 2>/dev/null
    [ "$checked_bid" = "$BID" ] && return 0
    blamed_mods=''
    if [ -f "$tryfile" ]; then
        read -r prev_bid prev_work < "$tryfile" 2>/dev/null
        if [ -n "$prev_bid" ] && [ "$prev_bid" != "$BID" ]; then
            case "$prev_work" in insmod-*) blamed_mods="${prev_work#insmod-}"; say "직전 부팅이 ${prev_work#insmod-} 를 올리는 중 끊김" ;; esac
        fi
        rm -f "$tryfile"
    fi
    if [ -x "$helper_bin" ]; then
        panic_result=$("$helper_bin" panicscan /proc/last_kmsg /sys/fs/pstore/console-ramoops /sys/fs/pstore/console-ramoops-0 2>/dev/null)   # apanic_console 은 지워지지 않아 예전 패닉을 매번 다시 셀 수 있어 보지 않음
        panic_module=''
        case "$panic_result" in "panic "*) panic_module=${panic_result#panic } ;; esac
        case " $all_modules " in *" $panic_module "*) ;; *) [ -n "$panic_module" ] && [ "$panic_module" != other ] && panic_result="panic other" ;; esac
        case "$panic_result" in
            "panic other") say "직전 부팅 커널 기록: 패닉 있음(우리 드라이버 탓으로 보이지 않음)" ;;
            "panic "*)
                say "직전 부팅 커널 기록: ${panic_result#panic } 드라이버에서 패닉"
                case " $blamed_mods " in *" ${panic_result#panic } "*) ;; *) blamed_mods="$blamed_mods ${panic_result#panic }" ;; esac ;;
        esac
    fi
    for blamed_mod in $blamed_mods; do
        fail_count=0
        [ -f "$state_dir/fail.$blamed_mod" ] && read -r fail_count < "$state_dir/fail.$blamed_mod" 2>/dev/null
        case "$fail_count" in ''|*[!0-9]*) fail_count=0 ;; esac
        fail_count=$((fail_count + 1))
        echo "$fail_count" > "$state_dir/fail.$blamed_mod"
        if [ $fail_count -ge $fail_limit ]; then
            : > "$state_dir/off.$blamed_mod"
            say "[주의] $blamed_mod 가 연속 ${fail_count}번 실패 → 이 드라이버를 끔(패키지를 다시 설치하면 다시 시도)"
        else
            say "$blamed_mod 실패 ${fail_count}/${fail_limit} — 이번 부팅은 다시 시도"
        fi
    done
    echo "$BID" > "$panic_checked_file"; sync
}
driver_off() { [ -f "$state_dir/off.$1" ]; }

# NEMESIS 패키지 설정(1.18.0~)에 보이는 것을 맞춘다. 같은 값이면 쓰지 않는다(setting_put 이 값 파일과 비교, 여기서는 지난 값과 먼저 비교)
#   drivers-off(숨은 값): 쉬게 한 드라이버 목록 — 있을 때만 Manager 에 "쉬게 한 드라이버 다시 시도" 버튼이 보인다
#   state-dongle(상태 줄): 이번 바퀴에 본 동글·드라이버 상태
drivers_off_sent='-'
dongle_text_sent=''
settings_tick() {
    [ -f "$settings_file" ] || return 0
    drivers_off_list=''
    for off_mod in $all_modules; do driver_off "$off_mod" && drivers_off_list="${drivers_off_list:+$drivers_off_list }$off_mod"; done
    if [ "$drivers_off_list" != "$drivers_off_sent" ]; then setting_put drivers-off "$drivers_off_list"; drivers_off_sent=$drivers_off_list; fi
    if [ -n "$last_dongle" ]; then
        if module_live "$picked_mod" && wlan_present; then dongle_text="$picked_id · $picked_mod 드라이버로 동작 중"
        elif driver_off "$picked_mod"; then dongle_text="$picked_id · $picked_mod 드라이버는 연속 실패로 쉬는 중"
        elif module_live "$picked_mod"; then dongle_text="$picked_id · $picked_mod 드라이버는 올라갔으나 동글이 붙지 않음"
        elif [ $load_attempts -ge $max_attempts ]; then dongle_text="$picked_id · $picked_mod 드라이버를 올리지 못함(이번 부팅)"
        else dongle_text="$picked_id · $picked_mod 드라이버 준비 중"
        fi
    elif find_cdmode; then dongle_text="동글이 CD 모드로 잡힘 — Wi-Fi 모드로 바꾸는 중"
    else dongle_text="동글이 꽂혀 있지 않음"
    fi
    if [ "$dongle_text" != "$dongle_text_sent" ]; then setting_put state-dongle "$dongle_text"; dongle_text_sent=$dongle_text; fi
}

wait_live() {
    wait_count=0
    while [ $wait_count -lt 15 ]; do module_live "$1" && return 0; sleep 1; wait_count=$((wait_count + 1)); done
    module_live "$1"
}

# 모듈 올리기 (부팅당 max_attempts 회까지)
load_attempts=0
max_attempts=3
try_load() {
    target_mod=$1
    load_attempts=$((load_attempts + 1))
    mod_meta "$target_mod"
    module_ready || { say "driver missing: $module_ready_msg"; return 1; }
    [ "$module_unpacked" = 1 ] && say "$target_mod 모듈 압축 해제 → $mod_ko (이 버전에서 처음 한 번)"
    echo "$BID insmod-$target_mod" > "$tryfile" 2>/dev/null; sync      # 작업 중 재부팅되면 다음 부팅이 실패로 센다
    say "Loading $target_mod.ko ($module_variant, ifname=wlan%d if2name=rtwlan%d${mod_arg:+ $mod_arg})"
    "$insmod_bin" "$mod_ko" ifname=wlan%d if2name=rtwlan%d $mod_arg
    insmod_rc=$?
    if [ $insmod_rc -ne 0 ]; then
        rm -f "$tryfile"; sync
        module_cache_drop                                             # 풀어 둔 파일이면 지워 다음 시도에 새로 푼다
        say "insmod 실패 rc=$insmod_rc ($load_attempts/$max_attempts, kernel=$kernel) — 아래 커널 메시지 확인"
        log_kernel
        return 1
    fi
    rm -f "$tryfile"; sync                                           # insmod 가 0 이면 모듈 초기화는 끝남(이후 끊겨도 이 드라이버 탓으로 세지 않음)
    echo "$BID $target_mod" > "$modfile" 2>/dev/null
    if wait_live "$target_mod"; then
        say "$target_mod live"
    else
        say "$target_mod 올라갔으나 초기화 미완료 — dmesg 확인"
    fi
    # 동글이 드라이버에 붙어 wlan0 이 생기는지 잠시 본다
    wait_count=0
    while [ $wait_count -lt 10 ] && ! wlan_present; do sleep 1; wait_count=$((wait_count + 1)); done
    wlan_present || log_kernel                                        # 실패했을 때만 커널 메시지를 남긴다(성공 때 시작이 늦어지지 않게)
    if wlan_present; then
        say "wlan0 생성됨 — 동글이 드라이버에 연결됨"
        remember_bus
    else
        say "wlan0 아직 없음 — 동글이 드라이버에 안 붙음(위 커널 메시지 확인)"
    fi
    return 0
}

# 동글이 붙은 버스를 기록(dwc_otg 가 아닌 차에서 다음 부팅에 가드를 일찍 걸기 위해)
remember_bus() {
    pick_module || return 0
    case "$picked_bus" in ''|*[!0-9]*) return 0 ;; esac
    bus_is_modem "$picked_bus" && return 0
    echo "$picked_bus $(hub_path "$picked_bus")" > "$gbus_file" 2>/dev/null
}

# ---------------------------------------------------------------------------
# 순정 Wi-Fi HAL 연동 유지 (2번 방식)
# ---------------------------------------------------------------------------
hal_absent_since=''    # wlan0 은 있는데 bcmdhd 가 없음을 처음 본 uptime
hal_fail_count=0       # 이번 wlan0 에서 대역 모듈 올리기 실패 횟수
hal_wlan_index=''      # 실패 횟수·핫스팟 준비를 셀 때 기준 wlan0 ifindex
hal_staged_index=''    # 핫스팟 준비를 마친 wlan0 ifindex
hal_was_loaded=0
hal_reorder_count=0    # 이번 부팅에 첫 줄로 되돌린 횟수
hal_reorder_max=10
hal_gate_seen=''        # HAL 게이트가 걸린 것을 확인함
hal_dropped=0           # 이번 부팅에 순정 HAL 이 대역 bcmdhd 를 내린 적이 있음(그때만 다시 올리기 전 2초 기다림)
hal_stub_used=0         # 이번 부팅에 대역 bcmdhd 를 올린 적이 있음(= 이 차는 내장 칩 없이 동글로 씀)
hal_swap_count=0        # 동글이 빠진 사이 순정 HAL 이 올린 순정 bcmdhd 를 대역으로 바꾼 횟수
hal_swap_max=5
hal_real_since=''       # 순정 bcmdhd 가 올라가 있는 것을 처음 본 때(부팅 뒤 초)
hal_chip_wait=10        # 내장 칩 망(wlan1·p2p0)이 늦게 생기는 경우를 기다리는 시간(초) — 그 전에는 동글만 있는 차로 보지 않음
hal_gate_checked_at=''

wlan_ifindex() { wlan_index=''; [ -r /sys/class/net/$ifname/ifindex ] && read -r wlan_index < /sys/class/net/$ifname/ifindex; }

# 감시 루프에서 매번 부른다: 우리 wlan0 이 있으면 핫스팟 준비 + HAL 이 볼 bcmdhd 를 첫 줄에 유지
hal_tick() {
    [ -f "$stub_ko" ] || { say_once nostub "대역 모듈($stub_ko)이 없어 순정 Wi-Fi 연동을 하지 않음"; return 0; }
    # HAL 게이트가 걸려 있는지 30초마다 확인해 한 번 기록한다. 게이트가 있어도 대역 bcmdhd 는 그대로 유지한다
    # (순정 netd 가 핫스팟을 켤 때 /sys/module/bcmdhd/parameters/firmware_path 에 쓸 수 있게)
    if [ -z "$hal_gate_seen" ]; then
        _gate_now=$(uptime_s)
        if [ -z "$hal_gate_checked_at" ] || [ $((_gate_now - hal_gate_checked_at)) -ge 30 ]; then
            hal_gate_checked_at=$_gate_now
            if hal_gated; then hal_gate_seen=1; say "순정 HAL 게이트 적용됨 — wlan0 이 있으면 순정이 드라이버 적재됨으로 봄(대역 bcmdhd 도 함께 유지)"; fi
        fi
    fi
    if hal_loaded && ! hal_is_ours; then
        [ -n "$hal_real_since" ] || hal_real_since=$(uptime_s)
        # 동글이 빠진 사이(예: USB 저장하려고 메모리로 바꿔 꽂음) 누가 핫스팟을 켜려 하면, 게이트가 wlan0 을 못 봐서
        # 순정 HAL 이 /system/wifi/bcmdhd.ko(내장 칩용 진짜 드라이버)를 올려 둔다. 이 차에는 내장 칩이 없으므로
        # 이번 부팅에 대역 모듈을 이미 쓴 적이 있고 wlan0 이 동글 것이면, 그 순정 모듈을 내리고 대역 모듈로 바꾼다.
        # (내장 칩이 있는 차라면 순정 드라이버가 wlan0 을 만들어 wlan_is_ours 가 거짓 → 손대지 않음)
        # USB 메모리로 설치한 직후처럼 동글 없이 서비스가 시작해 순정 bcmdhd 가 먼저 올라가 있던 경우: 동글을 꽂아 wlan0 이
        # 동글 것이 되고, 순정 드라이버가 만든 망(wlan1·p2p0)도 없으면 내장 칩이 없는 차로 보고 똑같이 바꾼다.
        # 순정 bcmdhd 가 막 올라와 망을 아직 못 만든 때일 수 있어, 처음 본 뒤 hal_chip_wait 초가 지나서도 없을 때만.
        hal_swap_ok=0
        hal_chip_nets=0
        { [ -e /sys/class/net/wlan1 ] || [ -e /sys/class/net/p2p0 ]; } && hal_chip_nets=1
        if wlan_present && wlan_is_ours && [ $hal_swap_count -lt $hal_swap_max ]; then
            if [ $hal_stub_used -eq 1 ]; then hal_swap_ok=1
            elif [ $hal_chip_nets -eq 0 ] && [ $(( $(uptime_s) - hal_real_since )) -ge $hal_chip_wait ]; then hal_swap_ok=1; fi
        fi
        if [ $hal_swap_ok -eq 1 ]; then
            hal_swap_count=$((hal_swap_count + 1))
            if [ $hal_stub_used -eq 1 ]; then
                say "순정 bcmdhd 가 올라가 있는데 wlan0 은 동글 것 — 동글이 빠진 사이 순정 HAL 이 올린 것으로 보고 대역 모듈로 바꿈 ($hal_swap_count/$hal_swap_max)"
            else
                say "순정 bcmdhd 가 먼저 올라가 있었는데 동글 wlan0 이 생김 — 내장 칩 망(wlan1·p2p0)이 없어 대역 모듈로 바꿈 ($hal_swap_count/$hal_swap_max)"
            fi
            "$rmmod_bin" $hal_module 2>/dev/null
            if hal_loaded; then say "순정 bcmdhd 를 내리지 못함 — 그대로 둠"; return 0; fi
            hal_was_loaded=0; hal_dropped=0; hal_absent_since=''; hal_fail_count=0; hal_real_since=''
            # 아래로 이어져 대역 모듈을 바로 올린다
        else
            if [ $hal_swap_count -ge $hal_swap_max ]; then
                say_once realbcmdhd-limit "순정 bcmdhd 를 대역 모듈로 바꾼 횟수가 이번 부팅에 $hal_swap_max번이 되어 더 바꾸지 않음 — 재부팅하면 다시 시도"
            elif [ $hal_stub_used -eq 1 ]; then
                say_once realbcmdhd-gone "동글이 빠진 사이 순정 HAL 이 순정 bcmdhd 를 올림 — 동글을 다시 꽂으면 대역 모듈로 바꿈"
            elif wlan_present && wlan_is_ours; then
                [ $hal_chip_nets -eq 1 ] && say_once realbcmdhd-chip "순정 bcmdhd 가 망(wlan1·p2p0)을 만들어 둠 — 내장 칩 차로 보고 대역 모듈을 쓰지 않음"
            else
                say_once realbcmdhd-wait "순정 bcmdhd 드라이버가 올라가 있음 — 동글을 꽂아 wlan0 이 생기면 대역 모듈로 바꿈(내장 칩 차라면 그대로 둠)"
            fi
            return 0
        fi
    else
        hal_real_since=''
    fi
    if ! { wlan_present && wlan_is_ours; }; then hal_absent_since=''; return 0; fi
    wlan_ifindex
    if [ "$hal_wlan_index" != "$wlan_index" ]; then hal_wlan_index=$wlan_index; hal_fail_count=0; fi

    # 핫스팟 준비: wlan0 이 새로 생길 때마다 한 번
    if [ "$hal_staged_index" != "$wlan_index" ]; then
        hal_stage_hotspot
        hal_staged_index=$wlan_index
        stage_changes=${stage_changes# }; say "핫스팟 준비: ${stage_changes:-바꿀 것 없음}"
    fi

    if hal_loaded; then
        [ $hal_was_loaded -eq 1 ] || { hal_param_owner; hal_was_loaded=1; }
        hal_absent_since=''
        # 첫 줄 유지: 다른 모듈이 나중에 올라오면 대역 모듈만 내렸다 다시 올린다
        first_module_name
        if [ "$first_module" != "$hal_module" ] && [ $hal_reorder_count -lt $hal_reorder_max ]; then
            hal_reorder_count=$((hal_reorder_count + 1))
            say "모듈 목록 첫 줄이 '$first_module' — 대역 bcmdhd 를 다시 올려 첫 줄로 ($hal_reorder_count/$hal_reorder_max)"
            "$rmmod_bin" $hal_module 2>/dev/null
            if hal_load_stub; then say "대역 bcmdhd 첫 줄로 되돌림"
            else say "대역 bcmdhd 다시 올리기 실패: $hal_load_msg"; hal_was_loaded=0; fi
            [ $hal_reorder_count -ge $hal_reorder_max ] && say "첫 줄 되돌리기를 이번 부팅에는 더 하지 않음 — 재부팅 필요"
            return 0
        fi
        if [ "$first_module" != "$hal_module" ]; then
            say_once reorder-exhausted "대역 bcmdhd 가 첫 줄이 아니고 되돌리기 횟수도 다 씀 — 재부팅하면 다시 맞춰짐"
            return 0
        fi
        # wlan0 이 있는 동안 wlan.driver.status 는 ok 로 유지
        hal_driver_status
        if [ "$driver_status" != ok ]; then
            setprop wlan.driver.status ok
            say "wlan.driver.status 를 ok 로 되돌림(이전: '${driver_status}')"
        fi
        return 0
    fi
    if [ $hal_was_loaded -eq 1 ]; then
        hal_was_loaded=0; hal_dropped=1
        say "순정 HAL 이 bcmdhd(대역)를 내림 — 핫스팟이 꺼진 것으로 보고 잠시 뒤 다시 올림"
    fi
    [ $hal_fail_count -ge 3 ] && return 0
    _now_up=$(uptime_s)
    # HAL 이 내린 직후 바로 다시 올리면 HAL 의 내림 확인과 겹칠 수 있어 2초 기다린다
    if [ $hal_dropped -eq 1 ]; then
        if [ -z "$hal_absent_since" ]; then hal_absent_since=$_now_up; return 0; fi
        [ $((_now_up - hal_absent_since)) -ge 2 ] || return 0
    fi
    if hal_load_stub; then
        hal_was_loaded=1; hal_absent_since=''; hal_stub_used=1
        say "대역 bcmdhd 올림 + wlan.driver.status=ok — 순정 Wi-Fi 가 wlan0 으로 핫스팟을 띄울 수 있음"
    else
        hal_fail_count=$((hal_fail_count + 1))
        say "대역 bcmdhd 올리기 실패($hal_fail_count/3): $hal_load_msg"
        [ $hal_fail_count -ge 3 ] && say "대역 모듈을 이번 동글 연결에서는 더 시도하지 않음 — 동글을 다시 꽂으면 다시 시도"
        log_kernel
    fi
}

said_keys=' '
say_once() { case "$said_keys" in *" $1 "*) return ;; esac; said_keys="$said_keys$1 "; shift; say "$*"; }

# --- 서비스 진입 ---
# 삭제 중(remove.sh 가 정지 표시를 만든 뒤)에 다시 시작되면 아무것도 걸지 않고 끝낸다
if [ -f "$stop_marker" ]; then say "패키지 삭제 진행 중 — 서비스를 시작하지 않음"; exit 0; fi
if ! preflight; then say "preflight failed"; while :; do sleep 300; done; fi

say "==== $pkg_name ($pkg_id) boot $BID ===="
say "platform=$platform kernel=$kernel 드라이버=$module_variant($variant_source) app=$app state=$state_dir"
say "modules:" $(ls "$modules" 2>/dev/null)
module_cache_prune
say "풀어 둔 모듈:" $(ls "$module_cache" 2>/dev/null)
say "---- USB 포트 구성 ----"; usb_ports
say "---- USB 연결 장치 ----"; usb_devices

# 1) AOA 가드
if find_guard_bus; then
    guard_arm
    say "AOA 가드: 버스 $(pad3 "$guard_bus") ($guard_why, $(hub_path "$guard_bus")) 빈 자리 ${guard_made}개 막음"
else
    say "AOA 가드: 걸지 못함($guard_why) — 동글이 순정 AA 요청을 받을 수 있음"
fi

# NEMESIS 가 서비스를 멈출 때 조용히 끝낸다(드라이버·대역 모듈은 그대로 둔다)
trap 'say "서비스 종료"; exit 0' TERM INT HUP

# 삭제(remove.sh)가 이 서비스가 끝나기를 기다릴 수 있게 pid 를 남긴다
echo "$$ $BID" > "$service_pidfile" 2>/dev/null

# 순정 HAL 라이브러리 확인(로그용)
hal_lib_identify
say "순정 HAL 라이브러리: md5=${hal_md5:-?} ($hal_md5_text)"

# 패닉 가드: 직전 부팅 실패 확인(드라이버별)
panic_guard_check
for checked_mod in $all_modules; do driver_off $checked_mod && say "$checked_mod 는 꺼 둔 상태(연속 실패) — 다시 설치하면 다시 시도"; done

# 부팅 때부터 꽂혀 있던 동글은 가드보다 먼저 노드가 생겨 순정 요청을 받았을 수 있다
if pick_module; then
    dongle_guard_state
    if [ "$dongle_guard" = exposed ]; then
        say "부팅 때부터 꽂힌 동글($picked_id): 순정 AA 요청을 이미 받았을 수 있음 → 무선이 안 되면 동글을 한 번 뺐다 다시 꽂아 주세요(이제 가드로 보호됨)."
    fi
fi

# 2)·3) 감시 루프: 동글이 보이면 맞는 드라이버, 칩이 바뀌면 교체, 가드 유지
started_up=$(read -r up_now _ < /proc/uptime; echo "${up_now%%.*}")
last_dongle=''
guard_retry_at=''
cd_total=0
cd_tried=''
fail_reset_done=''
while :; do
    # 삭제 중이면 끝낸다(remove.sh 가 정리하는 동안 가드·대역 모듈을 다시 걸지 않게)
    if [ -f "$stop_marker" ]; then say "패키지 삭제 진행 — 서비스 종료"; rm -f "$service_pidfile"; exit 0; fi

    # 시작 때 가드를 못 걸었으면(첫 부팅·동글이 늦게 잡힘·CD 모드 등) 10초마다 다시 찾는다
    if [ -z "$guard_bus" ]; then
        guard_retry_now=$(uptime_s)
        if [ -z "$guard_retry_at" ] || [ $((guard_retry_now - guard_retry_at)) -ge 10 ]; then
            guard_retry_at=$guard_retry_now
            if find_guard_bus; then
                guard_arm
                say "AOA 가드: 버스 $(pad3 "$guard_bus") ($guard_why, $(hub_path "$guard_bus")) 늦게 찾아 빈 자리 ${guard_made}개 막음"
            fi
        fi
    fi
    # 가드 유지: 비게 된 자리 다시 막기, 막힌 자리에 들어간 휴대폰 등은 풀기
    if [ -n "$guard_bus" ]; then
        guard_arm
        [ $guard_made -gt 0 ] && say "AOA 가드: 비게 된 자리 ${guard_made}개 다시 막음"
        guard_unblock_others
        [ $guard_freed_others -gt 0 ] && say "AOA 가드: 동글 아닌 USB 장치 ${guard_freed_others}개 자리 풀어줌(유선 연결용)"
    fi

    if pick_module; then
        dongle_key="$picked_id@$picked_bus-$picked_num"
        if [ "$dongle_key" != "$last_dongle" ]; then
            dongle_guard_state
            say "동글 감지: $picked_id → $picked_mod 필요 (bus=$picked_bus dev=$picked_num, AOA 보호=$dongle_guard)"
            last_dongle=$dongle_key
        fi
        if ! module_live "$picked_mod"; then
            other_mod=''
            for candidate_mod in $all_modules; do
                [ "$candidate_mod" != "$picked_mod" ] && [ -d "/sys/module/$candidate_mod" ] && other_mod=$candidate_mod
            done
            if [ -n "$other_mod" ] && module_has_device "$other_mod"; then
                say_once "both-$picked_id" "$other_mod 에 붙은 동글이 있어 $picked_mod 는 올리지 않습니다(동글을 하나만 꽂아 주세요)."
            elif driver_off "$picked_mod"; then
                say_once "off-$picked_mod" "$picked_mod 는 연속 실패로 꺼 둠 — 올리지 않음(패키지를 다시 설치하면 다시 시도)"
            elif [ $load_attempts -lt $max_attempts ]; then
                # 다른 칩 드라이버가 남아 있어도 내리지 않는다(rmmod 는 헤드유닛 재부팅 위험). 장치가 없으니 wlan0 은 비어 있다
                [ -n "$other_mod" ] && say "동글 칩이 바뀜: $other_mod 는 그대로 두고 $picked_mod 를 추가로 올림"
                try_load "$picked_mod"
            else
                say_once load-giveup "드라이버 로드 $max_attempts회 실패 — 이번 부팅에는 다시 시도하지 않습니다."
            fi
        fi
    elif [ -n "$last_dongle" ]; then
        say "동글 빠짐"
        last_dongle=''
    fi

    # CD 모드(0bda:1a2b/1a2c)로 잡힌 Realtek 동글은 꺼내기 명령으로 Wi-Fi 모드로 바꾼다(장치당 3번까지)
    if find_cdmode && [ $cd_total -ge 9 ]; then
        say_once cd-limit "CD 모드 꺼내기를 이번 부팅에 9번 했으나 Wi-Fi 모드로 바뀌지 않음 — 더 시도하지 않음"
    elif find_cdmode; then
        cd_key="$cd_bus-$cd_num"
        case " $cd_tried " in *" $cd_key:3 "*) ;; *)
            cd_total=$((cd_total + 1))
            cd_count=1
            case " $cd_tried " in *" $cd_key:2 "*) cd_count=3 ;; *" $cd_key:1 "*) cd_count=2 ;; esac
            cd_tried="$cd_tried $cd_key:$cd_count"
            eject_result=$("$helper_bin" eject "$cd_bus" "$cd_num" 2>&1)
            say "동글이 CD 모드($cd_id, bus=$cd_bus dev=$cd_num) → 꺼내기 $cd_count/3: $eject_result"
            ;;
        esac
    fi

    # 깨끗하게 2분 넘게 돌면 드라이버 실패 횟수 초기화
    if [ -z "$fail_reset_done" ] && wlan_present; then
        up_check=$(uptime_s)
        if [ $((up_check - started_up)) -ge 120 ]; then
            rm -f "$state_dir"/fail.*; fail_reset_done=1
        fi
    fi

    # 순정 Wi-Fi HAL 이 볼 bcmdhd(대역) 유지
    hal_tick

    # NEMESIS 패키지 설정(1.18.0~)의 상태 줄·숨은 값: 바뀔 때만 쓴다
    settings_tick

    # 처음 2분, 또는 wlan0 이 없을 때(절전 복귀로 동글이 다시 잡히는 중 등)는 2초, 그 밖에는 5초 간격
    up_now=$(read -r up_val _ < /proc/uptime; echo "${up_val%%.*}")
    if [ $((up_now - started_up)) -lt 120 ] || ! wlan_present; then sleep 2; else sleep 5; fi
done
