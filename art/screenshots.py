"""Screenshots companion frames (concept v0.1, 2026-11-29): hatless base kid + small boxy camera
on a neck strap (HANDOFF_v0.10-screenshot-companion.md). The camera hangs under the chin, spilling
outside the head on purpose (Nicholas OK'd that). The strap runs behind the hair: it is drawn only
on empty background, so it never covers hair or face. done_01 gets a lens glint.

    python3 screenshots.py base layers out [hair]      hair = chestnut (default) | blond | ink

Writes out/shot_<frame>.png (512 px) and prints, per frame, how many camera/strap pixels land on the
head (must be 0). Needs hatless.py (and scipy), parts.py, layers/.
"""
import os, sys
import numpy as np
from PIL import Image
import parts, hatless as H

B = 4
FRAMES = ['idle_01', 'blink_01', 'listen_01', 'listen_02', 'speak_02', 'speak_03', 'think_01', 'done_01', 'error_01']

# hair options: (hue, sat_mul, sat_add, val_mul) for hatless.recolor_hair; None = the base blond
HAIR = {'chestnut': (22, 1.05, 0.12, 0.62), 'blond': None, 'ink': (222, 0.35, 0.1, 0.42)}

PAL = {
    'o': (26, 24, 30), 'k': (56, 60, 70), 'K': (78, 84, 96),       # outline, body, body light edge
    's': (196, 202, 210), 'S': (232, 236, 240), 'd': (140, 146, 156),  # top plate, plate shine, plate shade
    'r': (206, 62, 56), 'R': (244, 120, 104),                       # shutter button
    'L': (96, 102, 116), 'g': (38, 64, 104), 'G': (70, 110, 160), 'w': (220, 236, 252),  # lens ring, glass, glare
    'v': (24, 40, 60),                                              # viewfinder window
}
CB = 5                                          # camera cell size (a bit chunkier than the face pixels)
CW, CH = 24, 15                                 # camera size in cells (120 x 75 px)
LENS_C, LENS_R = (7.5, 9.5), 4.8                # lens centre (cells) and outer radius


def camera_cells():
    """{(i, j): colour key} for the camera, built from simple shapes."""
    g = {}
    for i in range(3, 7): g[(i, 0)] = 'o'
    for i in range(2, 8): g[(i, 1)] = 'o' if i in (2, 7) else ('R' if i == 5 else 'r')
    for j in range(2, CH):
        for i in range(CW):
            edge = i in (0, CW - 1) or j in (2, CH - 1)
            if j in (2, CH - 1) and i in (0, CW - 1): continue          # rounded corners
            if edge: g[(i, j)] = 'o'
            elif j == 3: g[(i, j)] = 'S' if i < 6 else 's'
            elif j == 4: g[(i, j)] = 's'
            elif j == 5: g[(i, j)] = 'd'
            else: g[(i, j)] = 'K' if i == 1 else 'k'
    for i in range(16, 21):                                              # viewfinder
        for j in (3, 4): g[(i, j)] = 'o' if i in (16, 20) else 'v'
    g[(17, 3)] = 'w'
    cx, cy = LENS_C
    for j in range(5, CH - 1):
        for i in range(1, 15):
            d = ((i - cx) ** 2 + (j - cy) ** 2) ** 0.5
            if d <= LENS_R - 1.5: g[(i, j)] = 'g'
            elif d <= LENS_R - 0.6: g[(i, j)] = 'L'
            elif d <= LENS_R + 0.2: g[(i, j)] = 'o'
    for i, j in ((6, 8), (7, 8), (6, 9)): g[(i, j)] = 'G'
    g[(6, 8)] = 'w'
    return g


GLINT = [(9, 8), (8, 9), (7, 10)]   # diagonal glare across the lens
SPARK = [(22, -2), (22, -1), (22, 0), (21, -1), (23, -1)]   # little flash sparkle above the viewfinder (done_01)
SPARK_C = (255, 236, 150)
CAM_X, CAM_Y = 256 - CW * CB // 2, 424          # top-left of the camera (just under the chin)
STRAP = (186, 72, 58); STRAP_D = (120, 40, 34)


def camera(img, glint=False):
    """Paint the camera; returns the mask of pixels it covers."""
    m = np.zeros(img.shape[:2], bool)
    for (i, j), ch in camera_cells().items():
        x, y = CAM_X + i * CB, CAM_Y + j * CB
        c = (255, 255, 255) if glint and (i, j) in GLINT else PAL[ch]
        img[y:y + CB, x:x + CB] = c + (255,)
        m[y:y + CB, x:x + CB] = True
    if glint:
        for i, j in SPARK:
            x, y = CAM_X + i * CB, CAM_Y + j * CB
            img[y:y + CB, x:x + CB] = SPARK_C + (255,)
            m[y:y + CB, x:x + CB] = True
    return m


def strap(img, head):
    """A 2-cell-wide strap from behind the jaw down to the camera's top corners; only on empty background."""
    m = np.zeros(img.shape[:2], bool)
    ends = [((176, 392), (CAM_X + 1 * CB, CAM_Y + 2 * CB)), ((336, 392), (CAM_X + (CW - 2) * CB, CAM_Y + 2 * CB))]
    for side, ((x0, y0), (x1, y1)) in enumerate(ends):
        for k in range(121):
            t = k / 120
            x = int(x0 + (x1 - x0) * t) // B * B; y = int(y0 + (y1 - y0) * t) // B * B
            for dx, dy in ((0, 0), (B, 0), (0, B), (B, B)):
                cell = (slice(y + dy, y + dy + B), slice(x + dx, x + dx + B))
                if head[cell].any(): continue
                outer = (dx == 0) if side == 0 else (dx == B)
                img[cell] = (STRAP_D if outer else STRAP) + (255,)
                m[cell] = True
    return m


def frame(hl_dir, f, hair='chestnut'):
    hl = np.array(Image.open(f'{hl_dir}/hatless/{f}.png').convert('RGBA'))
    lab = np.array(Image.open(f'{hl_dir}/hatless/{f}.labels.png'))
    cuff = np.array(Image.open(f'{hl_dir}/cuff_hair/{f}.png').convert('RGBA'))
    h = HAIR[hair]
    fn = None if h is None else (lambda im, msk: H.recolor_hair(im, msk, *h))
    img = H.dress(hl, lab, cuff, hat=None, hair_fn=fn).copy()
    head = img[..., 3] > 0
    s = strap(img, head)
    c = camera(img, glint=(f == 'done_01'))
    on_head = int(((s | c) & head).sum())
    on_face = int((c & np.isin(lab, [lab.max() + 1] + [P_ID[n] for n in FACE])).sum())
    return img, on_head, on_face


FACE = ['face_skin', 'forehead_skin', 'eye_white', 'iris', 'eye_dark', 'brow', 'mouth', 'blush']
P_ID = {}


if __name__ == '__main__':
    base, layers, out = sys.argv[1:4]
    hair = sys.argv[4] if len(sys.argv) > 4 else 'chestnut'
    P = parts.load(layers)
    P_ID.update(P.ids)
    hl_dir = os.path.join(out, '_hatless')
    H.main(base, layers, hl_dir)
    for f in FRAMES:
        img, on_head, on_face = frame(hl_dir, f, hair)
        Image.fromarray(img).save(f'{out}/shot_{f}.png')
        print(f'{f:10s} camera+strap on head {on_head}  camera on face {on_face}')
