    .syntax unified
    .thumb
    .text
    .global _start
    .thumb_set CAVE, CAVE_ADDR
    .thumb_func
_start:
    bl      CAVE                @ 원래 호출 대신 위 함수로
