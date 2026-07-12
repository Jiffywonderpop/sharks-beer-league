#!/usr/bin/env python3
"""
Generates icon16.png, icon48.png, and icon128.png for the extension.
Uses Pillow if installed (nicer), otherwise falls back to stdlib-only PNG.

Install Pillow for better results:  pip3 install pillow
"""

import math, os, struct, zlib

SCRIPT_DIR = os.path.dirname(os.path.abspath(__file__))

# ── Colour palette ────────────────────────────────────────────────────────────
NAVY  = (13,  27,  42)   # --bg
TEAL  = (0,  168, 181)   # --teal
WHITE = (255, 255, 255)

# ── Pillow path (richer icon) ─────────────────────────────────────────────────

def generate_pillow(size):
    from PIL import Image, ImageDraw, ImageFont

    img  = Image.new('RGB', (size, size), NAVY)
    draw = ImageDraw.Draw(img)

    # Teal circle — occupies ~78 % of the canvas
    margin = round(size * 0.11)
    draw.ellipse([margin, margin, size - margin - 1, size - margin - 1], fill=TEAL)

    # White inner highlight ring (small sizes skip it)
    if size >= 48:
        gap  = round(size * 0.22)
        ring = round(size * 0.06)
        draw.ellipse(
            [gap, gap, size - gap - 1, size - gap - 1],
            outline=WHITE, width=ring,
        )

    return img


def save_pillow():
    sizes = [128, 48, 16]
    for s in sizes:
        img = generate_pillow(s)
        path = os.path.join(SCRIPT_DIR, f'icon{s}.png')
        img.save(path, 'PNG')
        print(f'  ✓  icon{s}.png  (Pillow)')

# ── Stdlib fallback path ──────────────────────────────────────────────────────

def make_png(width, height, pixels):
    """pixels: list-of-rows, each row a list of (r, g, b) tuples."""
    def chunk(tag, data):
        c = tag + data
        return struct.pack('>I', len(data)) + c + struct.pack('>I', zlib.crc32(c) & 0xFFFFFFFF)

    raw = b''.join(
        b'\x00' + b''.join(bytes(px) for px in row)
        for row in pixels
    )
    return (
        b'\x89PNG\r\n\x1a\n'
        + chunk(b'IHDR', struct.pack('>IIBBBBB', width, height, 8, 2, 0, 0, 0))
        + chunk(b'IDAT', zlib.compress(raw, 9))
        + chunk(b'IEND', b'')
    )


def circle_pixels(size):
    """Dark navy background with a teal circle (~78 % diameter)."""
    cx = cy = (size - 1) / 2
    outer_r = size * 0.39   # teal circle radius
    inner_r = size * 0.24   # white ring inner radius (for sizes >= 48)
    ring_r  = size * 0.27   # white ring outer radius

    pixels = []
    for y in range(size):
        row = []
        for x in range(size):
            d = math.hypot(x - cx, y - cy)
            if d <= outer_r:
                if size >= 48 and inner_r <= d <= ring_r:
                    row.append(WHITE)
                else:
                    row.append(TEAL)
            else:
                row.append(NAVY)
        pixels.append(row)
    return pixels


def save_stdlib():
    sizes = [128, 48, 16]
    for s in sizes:
        path = os.path.join(SCRIPT_DIR, f'icon{s}.png')
        data = make_png(s, s, circle_pixels(s))
        with open(path, 'wb') as f:
            f.write(data)
        print(f'  ✓  icon{s}.png  (stdlib)')

# ── Entry point ───────────────────────────────────────────────────────────────

if __name__ == '__main__':
    try:
        import PIL  # noqa: F401
        save_pillow()
    except ImportError:
        print('  Pillow not found — using stdlib fallback (run "pip3 install pillow" for a nicer icon)')
        save_stdlib()
