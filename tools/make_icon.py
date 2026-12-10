#!/usr/bin/env python3
"""Muse Bridge icon generator.

Full-bleed artwork: the teal gradient fills the ENTIRE square edge to edge
(no baked rounded corners, no white) — the launcher/Android applies its own
mask. Also emits an adaptive-icon pair: gradient background + transparent
foreground with the artwork inside the adaptive safe zone.
"""
from PIL import Image, ImageDraw, ImageFilter
import os

S = 1600  # master canvas

# Palette (matches docs/UI-UX-PLAN.md)
DEEP = (4, 34, 46)
MID = (11, 85, 99)
TEAL = (20, 184, 166)
BRIGHT = (127, 240, 223)
WHITE = (240, 255, 251)


def gradient(size):
    """Diagonal deep-teal -> teal gradient with a soft glow top-centre."""
    img = Image.new("RGB", (size, size))
    px = img.load()
    for y in range(size):
        for x in range(0, size, 4):  # coarse then blur-smooth via resize trick below
            t = (x + y) / (2 * size)
            if t < 0.5:
                k = t / 0.5
                c = tuple(int(DEEP[i] + (MID[i] - DEEP[i]) * k) for i in range(3))
            else:
                k = (t - 0.5) / 0.5
                c = tuple(int(MID[i] + (TEAL[i] - MID[i]) * k) for i in range(3))
            for dx in range(4):
                if x + dx < size:
                    px[x + dx, y] = c
    glow = Image.new("L", (size, size), 0)
    gd = ImageDraw.Draw(glow)
    gd.ellipse([size * 0.18, -size * 0.38, size * 0.82, size * 0.30], fill=90)
    glow = glow.filter(ImageFilter.GaussianBlur(size // 6))
    white = Image.new("RGB", (size, size), (190, 255, 240))
    img = Image.composite(white, img, glow.point(lambda v: v // 3))
    return img


def draw_art(canvas):
    """Two devices joined by bridge arcs over a centre keyhole."""
    d = ImageDraw.Draw(canvas, "RGBA")
    cx = S // 2

    # --- bridge arcs (three concentric strokes above the devices) ---
    for r, w, col in [(560, 34, (*WHITE, 235)), (452, 26, (*BRIGHT, 190)), (352, 20, (*BRIGHT, 130))]:
        d.arc([cx - r, 640 - r, cx + r, 640 + r], start=180, end=360, fill=col, width=w)

    # --- devices (glassy rounded rectangles) ---
    for x0 in (268, 1052):
        x1 = x0 + 280
        d.rounded_rectangle([x0, 620, x1, 1240], radius=64,
                            fill=(255, 255, 255, 46), outline=(*WHITE, 245), width=26)
        d.ellipse([x0 + 118, 1148, x0 + 162, 1192], fill=(*WHITE, 220))  # home dot

    # --- centre keyhole with soft halo ---
    halo = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    hd = ImageDraw.Draw(halo)
    hd.ellipse([cx - 190, 660, cx + 190, 1040], fill=(160, 255, 235, 110))
    halo = halo.filter(ImageFilter.GaussianBlur(60))
    canvas.alpha_composite(halo)
    d = ImageDraw.Draw(canvas, "RGBA")
    d.ellipse([cx - 108, 742, cx + 108, 958], fill=(*WHITE, 255))
    d.polygon([(cx - 52, 920), (cx + 52, 920), (cx + 78, 1130), (cx - 78, 1130)],
              fill=(*WHITE, 255))
    return canvas


def main():
    root = os.path.join(os.path.dirname(__file__), "..")
    res = os.path.join(root, "app", "src", "main", "res")

    bg = gradient(S).convert("RGBA")
    full = draw_art(bg.copy())

    # Legacy launcher icons: full-bleed square at each density.
    for folder, px in [("mipmap-mdpi", 48), ("mipmap-hdpi", 72), ("mipmap-xhdpi", 96),
                       ("mipmap-xxhdpi", 144), ("mipmap-xxxhdpi", 192)]:
        out = os.path.join(res, folder)
        os.makedirs(out, exist_ok=True)
        full.resize((px, px), Image.LANCZOS).convert("RGB").save(os.path.join(out, "ic_launcher.png"))

    # Adaptive icon: background = gradient only, foreground = art in safe zone.
    anydpi = os.path.join(res, "mipmap-anydpi-v26")
    os.makedirs(anydpi, exist_ok=True)
    bg.resize((432, 432), Image.LANCZOS).convert("RGB").save(
        os.path.join(anydpi, "ic_launcher_bg.png"))
    art_only = draw_art(Image.new("RGBA", (S, S), (0, 0, 0, 0)))
    fg = Image.new("RGBA", (S, S), (0, 0, 0, 0))
    scaled = art_only.resize((int(S * 0.70), int(S * 0.70)), Image.LANCZOS)
    fg.alpha_composite(scaled, ((S - scaled.width) // 2, (S - scaled.height) // 2))
    fg.resize((432, 432), Image.LANCZOS).save(os.path.join(anydpi, "ic_launcher_fg.png"))
    with open(os.path.join(anydpi, "ic_launcher.xml"), "w") as f:
        f.write('<?xml version="1.0" encoding="utf-8"?>\n'
                '<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">\n'
                '    <background android:drawable="@mipmap/ic_launcher_bg" />\n'
                '    <foreground android:drawable="@mipmap/ic_launcher_fg" />\n'
                '    <monochrome android:drawable="@mipmap/ic_launcher_fg" />\n'
                '</adaptive-icon>\n')

    # Repo asset copy.
    full.convert("RGB").save(os.path.join(root, "assets", "icon.png"))
    full.convert("RGB").save(os.path.join(root, "assets", "icon.webp"), quality=90)
    print("icon set written")


if __name__ == "__main__":
    main()
