#!/usr/bin/env python3
"""Muse Bridge icon pipeline (owner's decision, 2026-12-10).

The ORIGINAL icon artwork (assets/icon-original.webp) is the icon.
The only change ever applied to it: the white area OUTSIDE its rounded
square is made transparent (flood fill from the borders over near-white
pixels; the artwork's own whites are enclosed and untouched).

Outputs: assets/icon.png + assets/icon.webp (transparent master) and the
legacy mipmap PNGs at every density. There is deliberately NO adaptive
icon — launchers must show this artwork as-is, transparency included.
"""
from collections import deque
from PIL import Image
import os

ROOT = os.path.join(os.path.dirname(__file__), "..")


def make_transparent(src_path):
    src = Image.open(src_path).convert("RGB")
    W, H = src.size
    px = src.load()

    def whiteish(p):
        return min(p) >= 235

    alpha = [[255] * W for _ in range(H)]
    seen = [[False] * W for _ in range(H)]
    q = deque()
    for x in range(W):
        for y in (0, H - 1):
            if whiteish(px[x, y]) and not seen[y][x]:
                seen[y][x] = True
                q.append((x, y))
    for y in range(H):
        for x in (0, W - 1):
            if whiteish(px[x, y]) and not seen[y][x]:
                seen[y][x] = True
                q.append((x, y))
    while q:
        x, y = q.popleft()
        alpha[y][x] = 0
        for nx, ny in ((x + 1, y), (x - 1, y), (x, y + 1), (x, y - 1)):
            if 0 <= nx < W and 0 <= ny < H and not seen[ny][nx] and whiteish(px[nx, ny]):
                seen[ny][nx] = True
                q.append((nx, ny))

    out = src.convert("RGBA")
    opx = out.load()
    for y in range(H):
        for x in range(W):
            if alpha[y][x] == 0:
                r, g, b, _ = opx[x, y]
                opx[x, y] = (r, g, b, 0)
            else:
                near = any(
                    0 <= x + dx < W and 0 <= y + dy < H and alpha[y + dy][x + dx] == 0
                    for dx, dy in ((1, 0), (-1, 0), (0, 1), (0, -1))
                )
                if near and min(px[x, y]) > 205:
                    r, g, b, _ = opx[x, y]
                    opx[x, y] = (r, g, b, 110)
    return out


def main():
    icon = make_transparent(os.path.join(ROOT, "assets", "icon-original.webp"))
    icon.save(os.path.join(ROOT, "assets", "icon.png"))
    icon.save(os.path.join(ROOT, "assets", "icon.webp"), quality=92)
    res = os.path.join(ROOT, "app", "src", "main", "res")
    for folder, size in [("mipmap-mdpi", 48), ("mipmap-hdpi", 72), ("mipmap-xhdpi", 96),
                         ("mipmap-xxhdpi", 144), ("mipmap-xxxhdpi", 192)]:
        icon.resize((size, size), Image.LANCZOS).save(os.path.join(res, folder, "ic_launcher.png"))
    print("transparent icon set written from the original artwork")


if __name__ == "__main__":
    main()
