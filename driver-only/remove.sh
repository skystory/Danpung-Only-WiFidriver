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
      "$state_dir/wlan.log" "$state_dir/wlan.log.prev" "$state_dir/wlan.boot"
rmdir "$run_dir" 2>/dev/null
echo "AOA guard released ($guard_released), stock Wi-Fi link removed. Reboot to unload the dongle driver"
