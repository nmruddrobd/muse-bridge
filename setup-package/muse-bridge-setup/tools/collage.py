#!/usr/bin/env python3
"""Combine a batch of images into grid collage(s) so Muse views ONE
image instead of many (saves the user's tokens — their rule, 2026-12-10).

Usage: python3 collage.py <img1> <img2> ... 
- Up to 9 images -> a single 3x3-style grid collage.
- More -> split into balanced groups of <=9 (10 = 5+5, never 9+1),
  one collage per group.
Writes ~/workspace/collages/collage-<n>.jpg and prints their paths.
Does NOT inspect image contents — pure geometry.
"""
import math
import os
import sys

from PIL import Image

OUT_DIR = os.path.expanduser("~/workspace/collages")
CELL_W = 640          # each screenshot scaled to this width
PAD = 12
BG = (24, 24, 24)


def balanced_groups(n):
    if n <= 9:
        return [n]
    k = math.ceil(n / 9)
    base, extra = divmod(n, k)
    return [base + 1] * extra + [base] * (k - extra)


def make_collage(paths, out_path):
    imgs = []
    for p in paths:
        im = Image.open(p).convert("RGB")
        scale = CELL_W / im.width
        imgs.append(im.resize((CELL_W, int(im.height * scale)), Image.LANCZOS))
    cols = math.ceil(math.sqrt(len(imgs)))
    rows = math.ceil(len(imgs) / cols)
    cell_h = max(i.height for i in imgs)
    W = cols * CELL_W + PAD * (cols + 1)
    H = rows * cell_h + PAD * (rows + 1)
    canvas = Image.new("RGB", (W, H), BG)
    for idx, im in enumerate(imgs):
        r, c = divmod(idx, cols)
        canvas.paste(im, (PAD + c * (CELL_W + PAD), PAD + r * (cell_h + PAD)))
    canvas.save(out_path, quality=82)
    return out_path


def main():
    files = sys.argv[1:]
    if not files:
        print("no images given")
        return
    os.makedirs(OUT_DIR, exist_ok=True)
    groups = balanced_groups(len(files))
    pos = 0
    made = []
    for gi, size in enumerate(groups, 1):
        chunk = files[pos:pos + size]
        pos += size
        out = os.path.join(OUT_DIR, f"collage-{gi}.jpg")
        made.append(make_collage(chunk, out))
    for m in made:
        print(m)


if __name__ == "__main__":
    main()
