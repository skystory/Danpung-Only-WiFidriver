#!/system/bin/sh
case "$0" in */*) app=${0%/*} ;; *) app=. ;; esac
. "$app/wifi.sh"
# 단풍전용와이파이드라이버 삭제 전 정리: 서비스와 핫스팟 데몬을 먼저 멈춘 뒤(정지 표시 → 서비스가 다음 바퀴에 스스로 끝남, 최대 10초 기다림)
# AOA 가드 풀기, 대역 bcmdhd 내리기, 가드·모듈 기억·상태 리포트 정리.
# 동글 드라이버는 내리지 않는다(rmmod 는 헤드유닛 재부팅 위험) — 다음 재부팅에 사라진다.
# 서비스 로그는 NEMESIS 가 관리하므로 그대로 둔다.
: > "$stop_marker"
for running_pidfile in "$service_pidfile" "$apd_pidfile"; do
    [ -f "$running_pidfile" ] || continue
    read -r running_pid running_bid < "$running_pidfile" 2>/dev/null
    if [ "$running_bid" = "$BID" ]; then
        wait_count=0
        while [ $wait_count -lt 10 ] && [ -d "/proc/$running_pid" ]; do sleep 1; wait_count=$((wait_count + 1)); done
    fi
done
# "덜 급한 앱 쉬게 하기"로 꺼 둔 순정 수신부를 처음 상태로 되돌린다(우리가 끈 기록이 있을 때만). 데몬 프로그램으로 안 되면 pm 으로
quiet_record=$run_dir/quiet-receivers
if [ -s "$quiet_record" ]; then
    java_env
    if [ -f "$app/bin/danpungwifi.dex" ]; then
        CLASSPATH=$app/bin/danpungwifi.dex /system/bin/app_process /system/bin danpungwifi.ApDaemon quiet-restore
    fi
    if [ -s "$quiet_record" ]; then
        quiet_failed=0
        while IFS= read -r quiet_receiver; do
            case "$quiet_receiver" in com.android.*/*.receivers.SearchReceiver) pm enable "$quiet_receiver" </dev/null || quiet_failed=1 ;; esac
        done < "$quiet_record"
        [ $quiet_failed -eq 0 ] && rm -f "$quiet_record"
    fi
fi
guard_release
# 대역 bcmdhd 는 우리 것일 때만 내리고, 순정 HAL 이 "드라이버 없음"으로 보게 한다
if hal_loaded && hal_is_ours; then
    "$rmmod_bin" $hal_module 2>/dev/null
    setprop wlan.driver.status unloaded
fi
# 핫스팟 데몬이 넣은 경로 규칙 정리
ip rule del pref 9780 2>/dev/null
ip rule del pref 9781 2>/dev/null
rm -rf "$run_dir/var" "$module_cache_root"        # 핫스팟 데몬 파일, 풀어 둔 드라이버 모듈
rm -f "$run_dir"/variant.* 2>/dev/null
rm -f "$tryfile" "$modfile" "$gbus_file" "$report_file" "$service_pidfile" "$apd_pidfile" "$run_dir/wifihelper" \
      "$panic_checked_file" "$state_dir"/off.* "$state_dir"/fail.* \
      "$state_dir/wlan.log" "$state_dir/wlan.log.prev" "$state_dir/wlan.boot" \
      "$run_dir/bootdiag.txt" "$run_dir/bootdiag.txt.tmp"
# 부팅 속도 비교표는 업데이트 때 남긴다(NEMESIS 는 새 버전을 stage 폴더에 먼저 풀어 놓고 이 스크립트를 부름)
rm -f "$boot_times_file.tmp" "$last_dongle_file" "$last_dongle_file.tmp"
[ -d "/data/nemesis/stage/$pkg_id" ] || rm -f "$boot_times_file"
rmdir "$run_dir" 2>/dev/null
echo "AOA guard released ($guard_released), stock Wi-Fi link removed. Reboot to unload the dongle driver"
