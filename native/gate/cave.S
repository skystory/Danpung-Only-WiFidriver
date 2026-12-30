@ 순정 libhardware_legacy.so 의 "드라이버 적재 확인" 호출 자리를 대신하는 함수 (Thumb-2)
@   /sys/class/net/wlan0 이 있으면 1(적재됨)을 돌려주고, 없으면 원래 함수를 그대로 부른다.
    .syntax unified
    .thumb
    .text
    .global _start
    .type   ACCESS_PLT, %function
    .set    ACCESS_PLT, ACCESS_ADDR        @ ARM PLT 항목
    .thumb_set ORIG_FUNC, ORIG_ADDR        @ Thumb 원래 함수
    .thumb_func
_start:
    push    {r3, lr}
    adr     r0, wlan_path
    movs    r1, #0              @ F_OK
    blx     ACCESS_PLT          @ access(path, F_OK)  (ARM PLT)
    cmp     r0, #0
    beq     1f
    bl      ORIG_FUNC           @ 원래 함수
    pop     {r3, pc}
1:  movs    r0, #1
    pop     {r3, pc}
    .align  2
wlan_path:
    .asciz  "/sys/class/net/wlan0"
    .space  48 - (. - _start), 0
