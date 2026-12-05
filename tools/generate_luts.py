#!/usr/bin/env python3
"""
Generates the colour LUTs shipped in core/rendering/src/main/assets/luts/.

Includes flagship iPhone 16/17 Pro-inspired Photographic Styles (Amber, Rose Gold,
Vibrant, Luminous, Dramatic, Quiet, Cozy, Ethereal, Pro Cine, Stark B&W) plus
classic creative looks (Vivid, Golden, Cinema, Chrome, Fade, Arctic, Neon, Noir, Mono).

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


def smoothstep(edge0, edge1, x):
    t = clamp((x - edge0) / (edge1 - edge0))
    return t * t * (3.0 - 2.0 * t)


def luma(r, g, b):
    return 0.2126 * r + 0.7152 * g + 0.0722 * b


def saturate(r, g, b, s):
    l = luma(r, g, b)
    return l + (r - l) * s, l + (g - l) * s, l + (b - l) * s


def skin_mask(r, g, b):
    """Smooth mask (0..1) isolating warm human skin hues (R > G > B, moderate chroma)."""
    chroma = max(r, g, b) - min(r, g, b)
    return smoothstep(0.0, 0.22, r - g) * smoothstep(0.0, 0.18, g - b) * smoothstep(0.85, 0.15, chroma)


def vibrance(r, g, b, amount):
    """Skin-tone-protecting saturation boost (boosts muted colours without clipping skin)."""
    l = luma(r, g, b)
    chroma = max(r, g, b) - min(r, g, b)
    skin = skin_mask(r, g, b)
    s = 1.0 + amount * (1.0 - chroma) * (1.0 - 0.65 * skin)
    return l + (r - l) * s, l + (g - l) * s, l + (b - l) * s


def contrast(v, c, pivot=0.5):
    return (v - pivot) * c + pivot


def gamma_curve(v, g):
    return math.pow(clamp(v), g)


def s_curve(v, k):
    # Monotone S-curve (derivative 1 - k*cos(2*pi*v) >= 0 for k <= 1); k > 0 adds contrast.
    v = clamp(v)
    return clamp(v - k * math.sin(2 * math.pi * v) / (2 * math.pi))


def filmic_shoulder(v, strength=0.25):
    """Gentle iPhone/filmic highlight roll-off above 0.72 so bright areas stay creamy."""
    v = clamp(v)
    if v <= 0.72:
        return v
    t = (v - 0.72) / 0.28
    rolled = 0.72 + 0.28 * (t / (1.0 + strength * t)) * (1.0 + strength) / (1.0 + strength * 0.65)
    return clamp(rolled)


def lift(v, black, white=1.0):
    return black + v * (white - black)


# --- iPhone 16/17 Pro Photographic Styles & Pro Cine ---


def amber(r, g, b):
    """iPhone Pro Amber: warm golden undertones, radiant skin, soft sculptural contrast."""
    r, g, b = (s_curve(x, 0.14) for x in (r, g, b))
    l = luma(r, g, b)
    mid = 4.0 * l * (1.0 - l)
    skin = skin_mask(r, g, b)
    # Warm honey midtones + gentle golden highlights, clean dark shadows
    r = r * 1.055 + 0.025 * mid + 0.018 * l * l - 0.01 * skin
    g = g * 1.015 + 0.010 * mid
    b = b * 0.905 - 0.018 * mid + 0.012 * (1.0 - l) ** 2
    r, g, b = vibrance(r, g, b, 0.16)
    return filmic_shoulder(r, 0.22), filmic_shoulder(g, 0.22), filmic_shoulder(b, 0.22)


def rose_gold(r, g, b):
    """iPhone Pro Rose Gold: romantic soft peach-rose undertones, luminous highlights."""
    r, g, b = (gamma_curve(x, 0.95) for x in (r, g, b))
    l = luma(r, g, b)
    mid = 4.0 * l * (1.0 - l)
    r = r * 1.06 + 0.026 * mid + 0.015 * l * l
    g = g * 0.985 + 0.008 * l * l
    b = b * 0.96 + 0.014 * (1.0 - l) ** 2
    r, g, b = (lift(x, 0.015, 0.995) for x in (r, g, b))
    r, g, b = vibrance(r, g, b, 0.12)
    return filmic_shoulder(r, 0.28), filmic_shoulder(g, 0.28), filmic_shoulder(b, 0.28)


def vibrant_pro(r, g, b):
    """iPhone Pro Vibrant: crisp smart-HDR contrast + skin-preserving punchy chroma."""
    r, g, b = (s_curve(x, 0.18) for x in (r, g, b))
    r, g, b = vibrance(r, g, b, 0.42)
    r, g, b = saturate(r, g, b, 1.08)
    l = luma(r, g, b)
    # Slight cool shadow clarity + warm sunlit highlights
    r += 0.015 * l * l
    b += 0.012 * (1.0 - l) ** 2
    return filmic_shoulder(r, 0.20), filmic_shoulder(g, 0.20), filmic_shoulder(b, 0.20)


def luminous(r, g, b):
    """iPhone Pro Luminous: airy high-key editorial lift, clean whites, soft skin."""
    r, g, b = (gamma_curve(x, 0.86) for x in (r, g, b))
    r, g, b = (s_curve(x, 0.08) for x in (r, g, b))
    l = luma(r, g, b)
    r, g, b = vibrance(r, g, b, 0.14)
    # Crisp airy highlights with gentle warm neutrality
    r = lift(r, 0.02, 1.0) + 0.01 * l
    g = lift(g, 0.02, 1.0) + 0.006 * l
    b = lift(b, 0.022, 1.0)
    return filmic_shoulder(r, 0.32), filmic_shoulder(g, 0.32), filmic_shoulder(b, 0.32)


def dramatic(r, g, b):
    """iPhone Pro Dramatic: deep sculptural shadows, rich midtone punch, cinematic clarity."""
    r, g, b = (gamma_curve(x, 1.12) for x in (r, g, b))
    r, g, b = (s_curve(x, 0.30) for x in (r, g, b))
    l = luma(r, g, b)
    sh = (1.0 - l) ** 2
    hi = l * l
    r = r - 0.025 * sh + 0.025 * hi
    g = g - 0.010 * sh + 0.010 * hi
    b = b + 0.025 * sh - 0.015 * hi
    r, g, b = vibrance(r, g, b, 0.22)
    return filmic_shoulder(r, 0.25), filmic_shoulder(g, 0.25), filmic_shoulder(b, 0.25)


def quiet(r, g, b):
    """iPhone Pro Quiet: understated cinema desaturation, refined slate shadows."""
    r, g, b = (s_curve(x, 0.16) for x in (r, g, b))
    skin = skin_mask(r, g, b)
    # Desaturate environment more than skin tones
    r, g, b = saturate(r, g, b, 0.72 + 0.18 * skin)
    l = luma(r, g, b)
    sh = (1.0 - l) ** 2
    r = lift(r, 0.025, 0.97) - 0.015 * sh
    g = lift(g, 0.028, 0.97)
    b = lift(b, 0.032, 0.97) + 0.022 * sh
    return r, g, b


def cozy(r, g, b):
    """iPhone Pro Cozy: warm amber tungsten atmosphere, soft nostalgic shadow roll-off."""
    r, g, b = (s_curve(x, 0.12) for x in (r, g, b))
    l = luma(r, g, b)
    r = lift(r, 0.028, 0.98) * 1.07 + 0.02 * l * (1.0 - l)
    g = lift(g, 0.022, 0.97) * 1.01
    b = lift(b, 0.015, 0.94) * 0.87
    r, g, b = saturate(r, g, b, 0.94)
    return filmic_shoulder(r, 0.28), filmic_shoulder(g, 0.28), filmic_shoulder(b, 0.28)


def ethereal(r, g, b):
    """iPhone Pro Ethereal: creamy matte black lift, pastel pearlescent highlight glow."""
    r, g, b = (gamma_curve(x, 0.90) for x in (r, g, b))
    l = luma(r, g, b)
    r, g, b = saturate(r, g, b, 0.84)
    sh = (1.0 - l) ** 2
    hi = l * l
    r = lift(r, 0.055, 0.985) + 0.028 * hi - 0.01 * sh
    g = lift(g, 0.055, 0.985) + 0.012 * hi + 0.008 * sh
    b = lift(b, 0.062, 0.985) - 0.012 * hi + 0.024 * sh
    return filmic_shoulder(r, 0.35), filmic_shoulder(g, 0.35), filmic_shoulder(b, 0.35)


def pro_cine(r, g, b):
    """Apple ProRes Log -> Rec.709 cinematic film look for Video & Photo."""
    # Filmic shoulder + rich shadow toe
    r, g, b = (s_curve(x, 0.26) for x in (r, g, b))
    l = luma(r, g, b)
    sh = (1.0 - l) ** 2.2
    hi = l ** 1.8
    skin = skin_mask(r, g, b)
    # Hollywood teal shadows + golden warm highlights, skin protected
    r = lift(r, 0.015, 0.985) - 0.055 * sh + 0.060 * hi + 0.012 * skin
    g = lift(g, 0.018, 0.985) + 0.018 * sh + 0.022 * hi
    b = lift(b, 0.022, 0.985) + 0.068 * sh - 0.055 * hi - 0.015 * skin
    r, g, b = vibrance(r, g, b, 0.18)
    return filmic_shoulder(r, 0.34), filmic_shoulder(g, 0.34), filmic_shoulder(b, 0.34)


def stark_bw(r, g, b):
    """iPhone Pro Stark B&W: high-contrast silver-gelatin monochrome with radiant skin."""
    # Red-weighted luminance brightens skin tones and deepens blue skies like a yellow-orange filter
    l = clamp(0.36 * r + 0.54 * g + 0.10 * b)
    l = s_curve(contrast(l, 1.24, pivot=0.46), 0.34)
    l = filmic_shoulder(l, 0.24)
    return l, l, l


# --- Classic creative LUTs ---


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
    # Flagship iPhone Pro Photographic Styles & Pro Cine
    "amber": amber,
    "rose_gold": rose_gold,
    "vibrant_pro": vibrant_pro,
    "luminous": luminous,
    "dramatic": dramatic,
    "quiet": quiet,
    "cozy": cozy,
    "ethereal": ethereal,
    "pro_cine": pro_cine,
    "stark_bw": stark_bw,
    # Classic creative looks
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
