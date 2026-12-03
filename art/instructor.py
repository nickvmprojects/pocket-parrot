"""French instructor companion frames (concept v0.1, 2026-12-02): hatless base kid with ink-dark hair,
a wine-red beret (Nicholas asked for "a French bonnet" = beret), half-moon reading glasses sitting
below the eyes, and a small chalkboard under the chin. The chalk changes with the state:
"é" (idle, listen, speak, blink), "?" (think), a tick (done), a cross (error).

    python3 instructor.py base layers out

Writes out/tcf_<frame>.png (512 px) and prints, per frame, how many added pixels land on the eyes,
brows or mouth (must be 0). Hair rule: the beret layer holds only the beret; the hair under it is
the hatless kid's own hair (recoloured with dress()), so a hair recolour never leaves old strands.
Needs hatless.py (and scipy), parts.py, layers/.
"""
import os, sys
import numpy as np
from PIL import Image
import parts, hatless as H

B = 4
FRAMES = ['idle_01', 'blink_01', 'listen_01', 'listen_02', 'speak_02', 'speak_03', 'think_01', 'done_01', 'error_01']
INK = (222, 0.35, 0.1, 0.42)          # same "ink" hair as screenshots.py

BERET = {'o': (30, 14, 22), 'b': (150, 34, 54), 'B': (188, 62, 80), 'd': (104, 20, 38), 'h': (220, 110, 120)}
GLASS = (36, 30, 34)
GLASS_HI = (200, 170, 120)            # thin gold highlight on the rims
BOARD = {'o': (40, 26, 16), 'w': (150, 98, 54), 'W': (186, 132, 78), 'g': (34, 62, 50), 'c': (236, 240, 232)}


def cells_to_px(img, mask, cells, colour):
    for (i, j) in cells:
        x, y = i * B, j * B
        if 0 <= x < 512 and 0 <= y < 512:
            img[y:y + B, x:x + B] = colour + (255,)
            mask[y:y + B, x:x + B] = True


def beret(img):
    """Flat round beret, tilted (lower on the left), with a little stalk on top."""
    m = np.zeros(img.shape[:2], bool)
    cx, cy, rx, ry = 62.0, 36.0, 32.0, 10.5          # in cells (centre ≈ 248,144 px)
    g = {}
    for j in range(18, 52):
        for i in range(24, 102):
            tilt = (i - cx) * 0.16                    # right side sits higher
            d = ((i - cx) / rx) ** 2 + ((j - cy + tilt) / ry) ** 2
            if d <= 1.0:
                y_rel = (j - cy + tilt) / ry
                g[(i, j)] = 'd' if y_rel > 0.55 else ('B' if y_rel < -0.35 else 'b')
            elif d <= 1.22:
                g[(i, j)] = 'o'
    for (i, j) in [(50, 29), (51, 29), (52, 29)]:      # shine streak on top
        if (i, j) in g and g[(i, j)] != 'o': g[(i, j)] = 'h'
    for (i, j) in [(66, 22), (67, 22), (66, 23), (67, 23)]:   # stalk
        g[(i, j)] = 'd'
    for (i, j) in [(65, 21), (66, 21), (67, 21), (68, 21), (65, 22), (68, 22), (65, 23), (68, 23)]:
        g.setdefault((i, j), 'o')
    for (i, j), k in g.items():
        cells_to_px(img, m, [(i, j)], BERET[k])
    return m


def glasses(img, lab, forbid_ids):
    """Half-moon reading glasses below the eyes: a bottom arc per lens plus a bridge. Cells that would
    land on the eyes, brows or mouth are skipped (and counted by the caller as a check)."""
    m = np.zeros(img.shape[:2], bool)
    rims = []
    for (x0, x1) in ((40, 59), (67, 86)):              # lens spans in cells (160–236 px, 268–344 px)
        cxl = (x0 + x1) / 2; half = (x1 - x0) / 2
        for i in range(x0, x1 + 1):
            t = (i - cxl) / half
            depth = int(round(5 * (1 - t * t) ** 0.5))  # arc depth below the top line
            rims.append((i, 83 + depth))
        rims += [(x0, 82), (x1, 82)]                    # short upright ends
    rims += [(i, 82) for i in range(60, 67)]            # bridge over the nose
    for (i, j) in rims:
        x, y = i * B, j * B
        if np.isin(lab[y:y + B, x:x + B], forbid_ids).any():
            continue
        cells_to_px(img, m, [(i, j)], GLASS)
    for (i, j) in rims[2:5]:
        x, y = i * B, j * B
        if m[y, x]: img[y:y + B, x:x + B] = GLASS_HI + (255,)
    return m


CHALK = {
    'e': ["..#..", ".#...", ".###.", "#...#", "#####", "#....", ".###."],   # é
    'q': [".###.", "#...#", "....#", "...#.", "..#..", ".....", "..#.."],   # ?
    'tick': [".....", "....#", "...#.", "#.#..", ".#...", ".....", "....."],
    'x': [".....", "#...#", ".#.#.", "..#..", ".#.#.", "#...#", "....."],
}


def board(img, chalk):
    """A small slate in a wooden frame hanging under the chin."""
    m = np.zeros(img.shape[:2], bool)
    W, Hh = 22, 13                                     # cells
    x0, y0 = 64 - W // 2, 104                          # top-left cell (≈ 212,416 px)
    for j in range(Hh):
        for i in range(W):
            corner = (i in (0, W - 1)) and (j in (0, Hh - 1))
            if corner: continue
            edge = i in (0, W - 1) or j in (0, Hh - 1)
            frame = i in (1, W - 2) or j in (1, Hh - 2)
            k = 'o' if edge else ('W' if (frame and j == 1) else 'w') if frame else 'g'
            cells_to_px(img, m, [(x0 + i, y0 + j)], BOARD[k])
    glyph = CHALK[chalk]
    gx, gy = x0 + W // 2 - 2, y0 + 3
    for j, row in enumerate(glyph):
        for i, ch in enumerate(row):
            if ch == '#': cells_to_px(img, m, [(gx + i, gy + j)], BOARD['c'])
    for (i, j) in ((x0 + 3, y0 + Hh - 3), (x0 + 4, y0 + Hh - 3)):   # a stub of chalk on the ledge
        cells_to_px(img, m, [(i, j)], BOARD['c'])
    return m


def chalk_for(f):
    return {'think_01': 'q', 'done_01': 'tick', 'error_01': 'x'}.get(f, 'e')


def frame(hl_dir, f, P):
    hl = np.array(Image.open(f'{hl_dir}/hatless/{f}.png').convert('RGBA'))
    lab = np.array(Image.open(f'{hl_dir}/hatless/{f}.labels.png'))
    cuff = np.array(Image.open(f'{hl_dir}/cuff_hair/{f}.png').convert('RGBA'))
    img = H.dress(hl, lab, cuff, hat=None, hair_fn=lambda im, msk: H.recolor_hair(im, msk, *INK)).copy()
    forbid = [P.ids[n] for n in ('eye_white', 'iris', 'eye_dark', 'brow', 'mouth')]
    face = [P.ids[n] for n in ('face_skin', 'forehead_skin', 'eye_white', 'iris', 'eye_dark', 'brow', 'mouth', 'blush')]
    b = beret(img)
    g = glasses(img, lab, forbid)
    k = board(img, chalk_for(f))
    bad = int(((b | g | k) & np.isin(lab, forbid)).sum())
    beret_face = int((b & np.isin(lab, face)).sum())
    return img, bad, beret_face


if __name__ == '__main__':
    base, layers, out = sys.argv[1:4]
    os.makedirs(out, exist_ok=True)
    P = parts.load(layers)
    hl_dir = os.path.join(out, '_hatless')
    H.main(base, layers, hl_dir)
    for f in FRAMES:
        img, bad, beret_face = frame(hl_dir, f, P)
        Image.fromarray(img).save(f'{out}/tcf_{f}.png')
        print(f'{f:10s} on eyes/brows/mouth {bad}  beret on face {beret_face}')
