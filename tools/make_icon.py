#!/usr/bin/env python3
# 사용: python3 make_icon.py ../res/icon.png  (pip install cairocffi)
# 스토어 아이콘(256x256): 앱 아이콘과 같은 모양(어두운 둥근 사각형 + 초록 Wi-Fi), 원본 디자인
import math, sys
import cairocffi as cairo
size = 256
surface = cairo.ImageSurface(cairo.FORMAT_ARGB32, size, size)
ctx = cairo.Context(surface)
corner = 52
ctx.new_sub_path()
ctx.arc(size - corner, corner, corner, -math.pi / 2, 0)
ctx.arc(size - corner, size - corner, corner, 0, math.pi / 2)
ctx.arc(corner, size - corner, corner, math.pi / 2, math.pi)
ctx.arc(corner, corner, corner, math.pi, 3 * math.pi / 2)
ctx.close_path()
ctx.set_source_rgb(0x1f / 255, 0x23 / 255, 0x29 / 255)
ctx.fill()
green = (0x3d / 255, 0xd6 / 255, 0x6b / 255)
center_x, center_y = size / 2, 186
ctx.set_source_rgb(*green)
ctx.set_line_cap(cairo.LINE_CAP_ROUND)
ctx.set_line_width(20)
for radius in (40, 76, 112):
    ctx.new_path()
    ctx.arc(center_x, center_y, radius, math.radians(-135), math.radians(-45))
    ctx.stroke()
ctx.arc(center_x, center_y, 15, 0, 2 * math.pi)
ctx.fill()
surface.write_to_png(sys.argv[1])
