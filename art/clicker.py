"""Auto-clicker companion frames (v0.13, 2026-12-21): hatless base kid with ash-silver hair, his cap in
charcoal and a big red crosshair on the front of it. `fire` is idle with the crosshair lit up; the app
flashes it on every click.

    python3 clicker.py base layers out

Writes out/clk_<frame>.png (512 px) and prints, per frame, how many crosshair pixels land on the face
(must be 0). Hair rule: the cap layer holds only the cap; the hair under it is recoloured by dress().
Needs hatless.py (and scipy), parts.py, layers/.
"""
import os, sys
import numpy as np
from PIL import Image
import parts, hatless as H

B = 4
FRAMES = ['idle_01', 'blink_01', 'listen_01', 'listen_02', 'speak_02', 'speak_03', 'think_01', 'done_01', 'error_01']
SILVER = (215, 0.0, 0.10, 0.98)                  # hue, sat_mul, sat_add, val_mul
CX, CY = 65, 33                                  # crosshair centre in cells (260, 132 px)
R, ARM = 12.0, 17                                # ring radius and arm length in cells
RED, RED_HI, RIM = (232, 48, 44), (255, 120, 104), (250, 244, 236)
HOT, HOT_HI, HOT_RIM = (255, 214, 64), (255, 250, 210), (232, 48, 44)
FACE = ['face_skin', 'forehead_skin', 'eye_white', 'iris', 'eye_dark', 'brow', 'mouth', 'blush']


def charcoal(tq):
    """The tuque layer in charcoal, keeping its knit light and shade."""
    out = tq.copy()
    v = tq[..., :3].max(2).astype(float) / 255
    for k, tint in enumerate((0.92, 0.95, 1.08)):
        out[..., k] = np.clip((v * 0.62 + 0.03) * 255 * tint, 0, 255).astype(np.uint8)
    out[tq[..., 3] == 0] = 0
    return out


def crosshair_cells():
    core = set()
    for j in range(-ARM, ARM + 1):
        for i in range(-ARM, ARM + 1):
            d = (i * i + j * j) ** 0.5
            ring = abs(d - R) <= 1.3
            arm = (abs(i) <= 1 and 5 <= abs(j) <= ARM) or (abs(j) <= 1 and 5 <= abs(i) <= ARM)
            if ring or arm or d <= 1.5: core.add((i, j))
    rim = {(i + a, j + b) for i, j in core for a in (-1, 0, 1) for b in (-1, 0, 1)} - core
    return core, rim


def crosshair(img, hot=False):
    m = np.zeros(img.shape[:2], bool)
    core, rim = crosshair_cells()
    red, hi, edge = (HOT, HOT_HI, HOT_RIM) if hot else (RED, RED_HI, RIM)
    def put(c, colour):
        x, y = (CX + c[0]) * B, (CY + c[1]) * B
        if x < 0 or y < 0: return
        img[y:y + B, x:x + B] = colour + (255,)
        m[y:y + B, x:x + B] = True
    for c in rim: put(c, edge)
    for c in core: put(c, hi if (c[0] + c[1] < -13 and (c[0]**2 + c[1]**2)**.5 > R) else red)
    return m


if __name__ == '__main__':
    base, layers, out = sys.argv[1:4]
    P = parts.load(layers)
    hl = os.path.join(out, '_hatless')
    H.main(base, layers, hl)
    op = lambda p: np.array(Image.open(p).convert('RGBA'))
    for name in FRAMES + ['fire_01']:
        f = 'idle_01' if name == 'fire_01' else name
        lab = np.array(Image.open(f'{hl}/hatless/{f}.labels.png'))
        img = H.dress(op(f'{hl}/hatless/{f}.png'), lab, op(f'{hl}/cuff_hair/{f}.png'),
                      hat=charcoal(op(f'{hl}/tuque/{f}.png')),
                      hair_fn=lambda im, k: H.recolor_hair(im, k, *SILVER)).copy()
        m = crosshair(img, hot=name == 'fire_01')
        bad = int((m & np.isin(lab, [P.ids[n] for n in FACE])).sum())
        Image.fromarray(img).save(f'{out}/clk_{name}.png')
        print(f'{name:10s} crosshair on face {bad}')
