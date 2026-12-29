#!/system/bin/sh
# 단풍전용와이파이드라이버 — NEMESIS 패키지 설정(1.18.0~)의 버튼과 설치 뒤 처리
#   버튼(run=)으로 불리면 $1 = 버튼의 키, 설치 뒤(postinstall)로 불리면 $1 이 비어 있다.
#   켜기/끄기 설정은 데몬·서비스가 값 파일을 직접 읽으므로 여기서 할 일이 없다.
#   처음 출력한 한 줄이 Manager 의 버튼 아래에 보인다(0 이 아니면 오류로). 버튼은 60초 안에 끝나야 한다.
case "$0" in */*) app=${0%/*} ;; *) app=. ;; esac
. "$app/wifi.sh"
PATH=$PATH:/system/bin:/system/xbin

case "$1" in
    save-usb)
        # 상태 스크립트의 USB 저장(리포트 + 핫스팟·드라이버 로그 + 부팅 진단 한 파일)을 돌리고, 결과 줄만 골라 알린다
        save_result=''
        save_busy=0
        sh "$app/status.sh" > "$run_dir/setting-save.out" 2>&1
        while IFS= read -r save_line; do
            case "$save_line" in
                "@busy") save_busy=1 ;;
                "저장: "*) save_result=$save_line ;;
                "리포트: USB"*) save_result=$save_line ;;
            esac
        done < "$run_dir/setting-save.out"
        rm -f "$run_dir/setting-save.out"
        if [ $save_busy -eq 1 ]; then echo "다른 리포트 작업이 진행 중입니다. 잠시 뒤 다시 눌러 주세요."; exit 1; fi
        case "$save_result" in
            "저장: "*) echo "USB에 $pkg_id-status.txt 로 저장했습니다."; exit 0 ;;
            *) echo "꽂혀 있는 USB를 찾지 못했습니다. USB를 꽂고 다시 눌러 주세요."; exit 1 ;;
        esac ;;
    clear-logs)
        clear_output=$(sh "$app/status.sh" --clear-logs 2>&1)
        case "$clear_output" in
            "@cleared "*) echo "로그 ${clear_output#@cleared }개를 지웠습니다."; exit 0 ;;
            *) echo "로그를 지우지 못했습니다."; exit 1 ;;
        esac ;;
    retry-drivers)
        # 연속 실패로 쉬게 한 표시를 지운다. 서비스가 다음 확인(몇 초 안) 때 동글이 꽂혀 있으면 그 드라이버를 다시 올린다
        retried_list=''
        for retried_mod in $all_modules; do
            [ -f "$state_dir/off.$retried_mod" ] && retried_list="${retried_list:+$retried_list, }$retried_mod"
        done
        rm -f "$state_dir"/off.* "$state_dir"/fail.*
        setting_put drivers-off ''
        if [ -n "$retried_list" ]; then echo "$retried_list 드라이버를 다시 시도합니다."
        else echo "쉬게 한 드라이버가 없습니다."; fi
        exit 0 ;;
    '')
        # 설치 뒤(postinstall): 예전 끄기 파일(aa-wake.off)로 꺼 둔 "자동 연결 보조"를 설정으로 옮긴다. 설정이 없는 NEMESIS 면 그대로 둔다
        if [ -f "$run_dir/aa-wake.off" ] && [ -f "$settings_file" ]; then
            nemesis setting set "$pkg_id" aa-wake 0 >/dev/null 2>&1 && rm -f "$run_dir/aa-wake.off"
        fi
        exit 0 ;;
    *)
        echo "알 수 없는 설정입니다: $1"; exit 1 ;;
esac
