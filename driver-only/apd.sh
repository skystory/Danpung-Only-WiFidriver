#!/system/bin/sh
# 단풍전용와이파이드라이버 — 핫스팟 데몬 서비스 (순정 Wi-Fi 통합 방식)
#   순정 Wi-Fi(IWifiManager)에 USB 동글 wlan0 으로 차 핫스팟을 켜 달라고 요청하고 지켜본다.
#   (STA 끄기, WPA2 확인, 켜기, 멈춤·실패·모드 감시와 껐다 켜기, eth0 192.168.0.x 정리, ip rule 9780/9781)
#   본체는 bin/danpungwifi.dex (소스 src/ApDaemon.java), app_process 로 root 권한 실행.
#   출력은 NEMESIS 로그 화면(ap)으로 간다.
case "$0" in */*) app=${0%/*} ;; *) app=. ;; esac
. "$app/wifi.sh"
# 삭제 중이면 데몬을 띄우지 않고 기다린다(끝내면 mode=restart 로 계속 다시 불리므로)
if [ -f "$stop_marker" ]; then echo "패키지 삭제 진행 중 — 핫스팟 데몬을 시작하지 않음"; while :; do sleep 300; done; fi
dex_file=$app/bin/danpungwifi.dex
if [ ! -f "$dex_file" ]; then echo "missing $dex_file"; while :; do sleep 300; done; fi
java_env
echo "$$ $BID" > "$apd_pidfile" 2>/dev/null
export CLASSPATH=$dex_file
exec /system/bin/app_process /system/bin danpungwifi.ApDaemon daemon
