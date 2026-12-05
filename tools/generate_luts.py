#!/usr/bin/env python3
"""
Generates the colour LUTs shipped in core/rendering/src/main/assets/luts/.

Format: 512x512 RGB PNG holding a 64x64x64 colour cube as an 8x8 grid of 64x64 tiles
(the GPUImage "lookup" layout consumed by grade.frag):
    tile index   = blue  (0..63), tile x = index % 8, tile y = index // 8
    inside tile  : x = red (0..63), y = green (0..63, top to bottom)

Pure standard library (zlib + struct) – no Pillow needed.
Run:  python tools/generate_luts.py
"""
import math
import os
import struct
import zlib

OUT = os.path.join(os.path.dirname(__file__), "..", "core", "rendering", "src", "main", "assets", "luts")


def clamp(v):
    return 0.0 if v < 0.0 else 1.0 if v > 1.0 else v


def luma(r, g, b):
    return 0.2126 * r + 0.7152 * g + 0.0722 * b


def saturate(r, g, b, s):
    l = luma(r, g, b)
    return l + (r - l) * s, l + (g - l) * s, l + (b - l) * s


def contrast(v, c, pivot=0.5):
    return (v - pivot) * c + pivot


def s_curve(v, k):
    # Monotone S-curve (derivative 1 - k*cos(2*pi*v) >= 0 for k <= 1); k > 0 adds contrast.
    return clamp(v - k * math.sin(2 * math.pi * v) / (2 * math.pi))


def lift(v, black, white=1.0):
    return black + v * (white - black)


def vivid(r, g, b):
    r, g, b = saturate(r, g, b, 1.35)
    r, g, b = (contrast(x, 1.12) for x in (r, g, b))
    return r * 1.02, g, b * 0.98


def golden(r, g, b):
    l = luma(r, g, b)
    r = r * 1.07 + 0.02
    g = g * 1.01 + 0.01
    b = b * 0.86
    r, g, b = saturate(r, g, b, 1.08)
    # warm highlights
    r += 0.05 * l * l
    return r, g, b


def cinema(r, g, b):
    l = luma(r, g, b)
    shadow = (1 - l) ** 2
    high = l ** 2
    r = r - 0.07 * shadow + 0.09 * high
    g = g + 0.02 * shadow + 0.03 * high
    b = b + 0.09 * shadow - 0.08 * high
    r, g, b = (contrast(x, 1.15) for x in (r, g, b))
    return saturate(r, g, b, 1.05)


def chrome(r, g, b):
    r, g, b = (s_curve(x, 0.35) for x in (r, g, b))
    r, g, b = saturate(r, g, b, 1.22)
    l = luma(r, g, b)
    b += 0.04 * (1 - l) ** 2
    r *= 1.03
    return r, g, b


def fade(r, g, b):
    r, g, b = saturate(r, g, b, 0.78)
    r, g, b = (lift(contrast(x, 0.88), 0.08, 0.95) for x in (r, g, b))
    return r * 1.02, g * 1.0, b * 0.97


def arctic(r, g, b):
    r, g, b = saturate(r, g, b, 0.9)
    return r * 0.92, g * 1.0 + 0.01, b * 1.08 + 0.03


def neon(r, g, b):
    l = luma(r, g, b)
    shadow = (1 - l) ** 1.5
    r = r + 0.10 * shadow
    b = b + 0.16 * shadow
    g = g - 0.04 * shadow
    r, g, b = saturate(r, g, b, 1.4)
    return tuple(contrast(x, 1.08) for x in (r, g, b))


def noir(r, g, b):
    l = luma(r, g, b)
    l = s_curve(contrast(l, 1.25), 0.4)
    return l * 0.98, l * 0.99, l * 1.03


def mono(r, g, b):
    l = luma(r, g, b)
    return l, l, l


LUTS = {
    "vivid": vivid,
    "golden": golden,
    "cinema": cinema,
    "chrome": chrome,
    "fade": fade,
    "arctic": arctic,
    "neon": neon,
    "noir": noir,
    "mono": mono,
}


def write_png(path, width, height, rows):
    def chunk(tag, data):
        c = struct.pack(">I", len(data)) + tag + data
        return c + struct.pack(">I", zlib.crc32(tag + data) & 0xFFFFFFFF)

    raw = b"".join(b"\x00" + bytes(row) for row in rows)
    png = b"\x89PNG\r\n\x1a\n"
    png += chunk(b"IHDR", struct.pack(">IIBBBBB", width, height, 8, 2, 0, 0, 0))
    png += chunk(b"IDAT", zlib.compress(raw, 9))
    png += chunk(b"IEND", b"")
    with open(path, "wb") as f:
        f.write(png)


def build(fn):
    rows = [bytearray(512 * 3) for _ in range(512)]
    for bi in range(64):
        tx, ty = bi % 8, bi // 8
        bf = bi / 63.0
        for gi in range(64):
            row = rows[ty * 64 + gi]
            gf = gi / 63.0
            for ri in range(64):
                r, g, b = fn(ri / 63.0, gf, bf)
                o = (tx * 64 + ri) * 3
                row[o] = int(round(clamp(r) * 255))
                row[o + 1] = int(round(clamp(g) * 255))
                row[o + 2] = int(round(clamp(b) * 255))
    return rows


def main():
    os.makedirs(OUT, exist_ok=True)
    write_png(os.path.join(OUT, "identity.png"), 512, 512, build(lambda r, g, b: (r, g, b)))
    for name, fn in LUTS.items():
        write_png(os.path.join(OUT, name + ".png"), 512, 512, build(fn))
        print("wrote", name)


if __name__ == "__main__":
    main()
