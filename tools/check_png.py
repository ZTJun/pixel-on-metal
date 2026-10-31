#!/usr/bin/env python3
"""POM dump PNG 像素校验（stdlib-only：zlib 解压 + 5 种 filter 还原）。

用法:
  uv run --no-project tools/check_png.py <png> [--expect R G B] [--corner X Y --expectc R G B] [--tol N]
  uv run --no-project tools/check_png.py <png> --mean        # 打印均值 RGBA
  uv run --no-project tools/check_png.py <png> --nonmono     # P1c: 非单色断言
      [--grid N] [--minstd F] [--mindistinct K]
"""
import argparse
import struct
import sys
import zlib


def decode_png(path):
    data = open(path, "rb").read()
    if data[:8] != b"\x89PNG\r\n\x1a\n":
        raise SystemExit(f"{path}: not a PNG")
    pos = 8
    w = h = bitdepth = colortype = None
    idat = b""
    while pos < len(data):
        ln, ty = struct.unpack(">I4s", data[pos:pos + 8])
        pos += 8
        chunk = data[pos:pos + ln]
        if ty == b"IHDR":
            w, h, bitdepth, colortype = struct.unpack(">IIBB", chunk[:10])
        elif ty == b"IDAT":
            idat += chunk
        pos += ln + 4
    if bitdepth != 8 or colortype != 6:
        raise SystemExit(f"{path}: only 8-bit RGBA supported (bd={bitdepth} ct={colortype})")
    raw = zlib.decompress(idat)
    bpp = 4
    stride = w * bpp + 1
    out = bytearray(w * h * bpp)
    prev = bytearray(w * bpp)
    for row in range(h):
        f = raw[row * stride]
        line = bytearray(raw[row * stride + 1:(row + 1) * stride])
        if f == 1:
            for i in range(bpp, len(line)):
                line[i] = (line[i] + line[i - bpp]) & 255
        elif f == 2:
            for i in range(len(line)):
                line[i] = (line[i] + prev[i]) & 255
        elif f == 3:
            for i in range(len(line)):
                a = line[i - bpp] if i >= bpp else 0
                line[i] = (line[i] + ((a + prev[i]) >> 1)) & 255
        elif f == 4:
            for i in range(len(line)):
                a = line[i - bpp] if i >= bpp else 0
                b = prev[i]
                c = prev[i - bpp] if i >= bpp else 0
                p = a + b - c
                pa, pb, pc = abs(p - a), abs(p - b), abs(p - c)
                pr = a if pa <= pb and pa <= pc else (b if pb <= pc else c)
                line[i] = (line[i] + pr) & 255
        out[row * w * bpp:(row + 1) * w * bpp] = line
        prev = line
    return w, h, out


def pixel(buf, w, x, y):
    off = (y * w + x) * 4
    return tuple(buf[off:off + 4])


def mean_rgb(buf):
    n = len(buf) // 4
    sr = sum(buf[0::4])
    sg = sum(buf[1::4])
    sb = sum(buf[2::4])
    return sr // n, sg // n, sb // n


def grid_stats(buf, w, h, grid):
    """把画面切成 grid×grid 单元，求每格 RGB 均值。
    返回 (distinct_quantized_colors, luminance_stddev, per-cell means)。"""
    cw, ch = max(1, w // grid), max(1, h // grid)
    cells = []
    for gy in range(grid):
        for gx in range(grid):
            x0, y0 = gx * cw, gy * ch
            x1, y1 = min(w, x0 + cw), min(h, y0 + ch)
            sr = sg = sb = n = 0
            # 格内隔点采样（上限 ~4096 样本/格，纯 python 控时）
            step = max(1, (cw * ch) // 4096)
            for y in range(y0, y1):
                for x in range(x0, x1, step):
                    off = (y * w + x) * 4
                    sr += buf[off]
                    sg += buf[off + 1]
                    sb += buf[off + 2]
                    n += 1
            cells.append((sr // n, sg // n, sb // n))
    distinct = len({(r >> 4, g >> 4, b >> 4) for r, g, b in cells})
    lums = [r * 0.2126 + g * 0.7152 + b * 0.0722 for r, g, b in cells]
    mu = sum(lums) / len(lums)
    std = (sum((v - mu) ** 2 for v in lums) / len(lums)) ** 0.5
    return distinct, std, cells


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("png")
    ap.add_argument("--mean", action="store_true")
    ap.add_argument("--expect", type=int, nargs=3, metavar=("R", "G", "B"))
    ap.add_argument("--corner", nargs=2, default=None, metavar=("X", "Y"))
    ap.add_argument("--expectc", type=int, nargs=3, metavar=("R", "G", "B"))
    ap.add_argument("--tol", type=int, default=8)
    ap.add_argument("--nonmono", action="store_true",
                    help="P1c 断言：非单色画面（grid 亮度 std / 量化色彩数阈值）")
    ap.add_argument("--grid", type=int, default=8)
    ap.add_argument("--minstd", type=float, default=3.0)
    ap.add_argument("--mindistinct", type=int, default=3)
    a = ap.parse_args()

    w, h, buf = decode_png(a.png)
    ok = True
    mr, mg, mb = mean_rgb(buf)
    if a.mean or not (a.expect or a.expectc or a.nonmono):
        print(f"{a.png}: {w}x{h} mean=({mr},{mg},{mb})")
    if a.nonmono:
        distinct, std, _ = grid_stats(buf, w, h, a.grid)
        stat = "OK" if (distinct >= a.mindistinct and std >= a.minstd) else "FAIL"
        ok &= distinct >= a.mindistinct and std >= a.minstd
        print(f"nonmono grid={a.grid} distinct={distinct} (>= {a.mindistinct}) "
              f"lumStd={std:.2f} (>= {a.minstd}) -> {stat}")
    if a.expect:
        d = max(abs(mr - a.expect[0]), abs(mg - a.expect[1]), abs(mb - a.expect[2]))
        stat = "OK" if d <= a.tol else "FAIL"
        ok &= d <= a.tol
        print(f"mean=({mr},{mg},{mb}) expect={tuple(a.expect)} tol={a.tol} -> {stat}")
    if a.expectc:
        # 相对坐标：w-N / h-N 从右/下边缘计（免硬编码窗口尺寸）
        def rel(v, dim):
            if isinstance(v, str) and (v.startswith("w-") or v.startswith("h-")):
                return dim - int(v[2:])
            return int(v)
        raw = a.corner or (0, 0)
        cx, cy = rel(str(raw[0]), w), rel(str(raw[1]), h)
        c = pixel(buf, w, cx, cy)
        d = max(abs(c[0] - a.expectc[0]), abs(c[1] - a.expectc[1]), abs(c[2] - a.expectc[2]))
        stat = "OK" if d <= a.tol else "FAIL"
        ok &= d <= a.tol
        print(f"corner({cx},{cy})={c} expect={tuple(a.expectc)} tol={a.tol} -> {stat}")
    sys.exit(0 if ok else 1)


if __name__ == "__main__":
    main()
