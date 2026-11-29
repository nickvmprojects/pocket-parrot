"""Claude note taker frames: ginger hair, orange tuque, spark pin, spiral glasses.
Built from the original v0.2 frames. Python 3 + Pillow.
Usage: python3 notetaker.py frames out
"""
from PIL import Image, ImageDraw
import colorsys, math, os, sys

B = 4                      # art-pixel size used for added elements
LENS = 21                  # lens diameter in art pixels (84 px)
CENTERS = [(187, 304), (313, 304)]   # lens centres (measured eye positions, same in all frames)
PIN_C = (256, 165)         # tuque cuff centre (same spot as the Quebec patch)
PB = 3                     # pin art-pixel size (finer, so the star reads)

OUT = (40, 36, 52, 255)      # frame/outline
LENSF = (238, 242, 248, 255) # lens fill
LENSS = (214, 222, 236, 255) # lens shade (lower rim)
SPIR = (78, 92, 140, 255)    # spiral ink
GLINT = (255, 255, 255, 255)


def hsv(p):
    r, g, b, a = p
    return colorsys.rgb_to_hsv(r / 255, g / 255, b / 255)


def is_teal(p):
    if p[3] < 200: return False
    h, s, v = hsv(p); return 170 < h * 360 < 220 and s > 0.3


def recolor(im):
    """Blond hair -> ginger, teal tuque -> orange."""
    px = im.load()
    for y in range(im.height):
        for x in range(im.width):
            r, g, b, a = px[x, y]
            if a == 0: continue
            h, s, v = hsv((r, g, b, a)); hd = h * 360
            if 170 < hd < 220 and s > 0.3:                 # tuque -> bright orange
                h = 29 / 360; s = min(1, s * 1.2 + 0.25); v = min(1, v * 2.0 + 0.1)
            elif 32.5 < hd <= 66 and s >= 0.12:              # hair, every shade -> ginger
                h = 15 / 360; s = min(1, s * 1.25 + 0.1); v = v * 0.88
            elif 27 < hd <= 32.5 and s > 0.3 and not (v > 0.8 and s < 0.5):  # hair edge tones
                h = 13 / 360; s = min(1, s * 1.15); v = v * 0.85
            else: continue
            px[x, y] = tuple(round(c * 255) for c in colorsys.hsv_to_rgb(h, s, v)) + (a,)
    return im


def spiral_grid(n, rot):
    """n x n grid: 0 empty, 1 fill, 2 shade, 3 frame, 4 spiral. rot = quarter turns."""
    c = (n - 1) / 2; R = n / 2
    g = [[0] * n for _ in range(n)]
    for y in range(n):
        for x in range(n):
            d = math.hypot(x - c, y - c)
            if d <= R - 0.2:
                g[y][x] = 3 if d > R - 1.3 else (2 if (y - c) > 0 and d > R - 2.4 else 1)
    # Archimedean spiral, ~2.6 turns
    turns = 2.6; rmax = R - 2.2
    steps = 900
    for i in range(steps + 1):
        t = i / steps * turns * 2 * math.pi
        r = rmax * t / (turns * 2 * math.pi)
        a = t + rot * math.pi / 2
        x = round(c + r * math.cos(a)); y = round(c + r * math.sin(a))
        if g[y][x] in (1, 2): g[y][x] = 4
    return g


def face_grid(n, kind, side):
    """Lens with a drawn eye instead of a spiral: 'happy' (^), 'angry' (> <)."""
    g = spiral_grid(n, 0)
    for y in range(n):
        for x in range(n):
            if g[y][x] == 4: g[y][x] = 1
    c = n // 2
    pts = []
    if kind == 'happy':   # thick upside-down U  (^)
        for i in range(-5, 6):
            y = c - 3 + abs(i) * 4 // 5 if abs(i) >= 2 else c - 3
            pts += [(c + i, y), (c + i, y + 1)]
    else:                 # thick chevron pointing to the nose (> <)
        for i in range(-4, 5):
            x = c - 2 + (4 - abs(i)) if side < 0 else c + 2 - (4 - abs(i))
            pts += [(x, c + i), (x - side, c + i)]
    for x, y in pts:
        if g[y][x] in (1, 2): g[y][x] = 4
    return g


def flash_grid(n):
    """Spiral lens with a bright diagonal flash (used as the 'blink')."""
    g = spiral_grid(n, 0)
    for y in range(n):
        for x in range(n):
            if g[y][x] in (1, 2, 4) and (3 <= x + y - 6 <= 5 or 9 <= x + y - 6 <= 10): g[y][x] = 5
    return g


def glint_grid(n, big):
    g = [[0] * n for _ in range(n)]
    pts = [(5, 4), (4, 5), (6, 5), (5, 6), (5, 5)] if big else [(5, 5), (6, 4), (4, 6)]
    if big: pts += [(5, 3), (3, 5), (7, 5), (5, 7), (13, 13), (14, 14)]
    for x, y in pts: g[y][x] = 1
    return g


def paint(im, grid, x0, y0, colors, only_on_head=False, size=None):
    px = im.load(); B_ = size or B
    for y, row in enumerate(grid):
        for x, v in enumerate(row):
            if not v: continue
            X, Y = x0 + x * B_, y0 + y * B_
            if only_on_head and px[X + 1, Y + 1][3] < 200: continue
            im.paste(colors[v], (X, Y, X + B_, Y + B_))


def pin_grid():
    n = 11; c = 5
    g = [[0] * n for _ in range(n)]
    for y in range(n):
        for x in range(n):
            d = math.hypot(x - c, y - c)
            if d <= 5.4: g[y][x] = 1 if d > 4.4 else 2
    # four-point star: diamond centre, tapering arms
    for y in range(n):
        for x in range(n):
            dx, dy = abs(x - c), abs(y - c)
            if dx + dy <= 2 or (dx + dy <= 3 and min(dx, dy) == 0) or (dx == 0 and dy <= 4) or (dy == 0 and dx <= 4): g[y][x] = 3
    g[c][c] = 4; g[c - 1][c] = 4; g[c][c - 1] = 4
    return g


def make(src, dst, rot=0, glint=None, brows=False):
    im = Image.open(src).convert('RGBA')
    orig = im.copy(); opx = orig.load()
    # --- placement checks on the ORIGINAL frame ---
    pg = pin_grid(); pw = len(pg) * PB
    px0, py0 = PIN_C[0] - pw // 2, PIN_C[1] - pw // 2
    m = 4
    pin_bad = sum(1 for y in range(py0 - m, py0 + pw + m) for x in range(px0 - m, px0 + pw + m) if not is_teal(opx[x, y]))
    lw = LENS * B
    lens_bad = 0
    for cx, cy in CENTERS:
        for y in range(cy - lw // 2, cy + lw // 2):
            for x in range(cx - lw // 2, cx + lw // 2):
                if math.hypot(x - cx, y - cy) <= lw / 2 and opx[x, y][3] < 200: lens_bad += 1
    # --- draw ---
    recolor(im)
    paint(im, pg, px0, py0, {1: (250, 236, 214, 255), 2: (44, 40, 56, 255), 3: (238, 130, 84, 255), 4: (255, 214, 180, 255)}, size=PB)
    d = ImageDraw.Draw(im)
    for i, (cx, cy) in enumerate(CENTERS):
        if glint == 'flash': g = flash_grid(LENS)
        elif glint in ('happy', 'angry'): g = face_grid(LENS, glint, -1 if i == 0 else 1)
        else: g = spiral_grid(LENS, rot)
        paint(im, g, cx - lw // 2, cy - lw // 2, {1: LENSF, 2: LENSS, 3: OUT, 4: SPIR, 5: (255, 255, 255, 255)})
        if glint == 'flash':  # tint the rest of the lens so the flash reads
            for y2, row in enumerate(g):
                for x2, v in enumerate(row):
                    if v in (1, 2):
                        X, Y = cx - lw // 2 + x2 * B, cy - lw // 2 + y2 * B
                        im.paste((196, 212, 240, 255), (X, Y, X + B, Y + B))
    # bridge (2 art px tall) and arms toward the hair
    by = CENTERS[0][1] - 6
    im.paste(OUT, (CENTERS[0][0] + lw // 2 - 2, by, CENTERS[1][0] - lw // 2 + 2, by + 2 * B))
    for side in (-1, 1):
        cx = CENTERS[0][0] if side < 0 else CENTERS[1][0]
        edge = cx + side * (lw // 2 - 2)
        for k in range(1, 6):
            X = edge + side * k * B if side > 0 else edge - k * B
            if im.getpixel((X + 2, by + 2))[3] >= 200:
                im.paste(OUT, (X, by, X + B, by + B))
    if brows:  # angry brows above the lenses for the error face
        for cx, s in ((CENTERS[0][0], 1), (CENTERS[1][0], -1)):
            for i in range(6):
                X = cx - 12 * s + (i * B) * s - (B if s < 0 else 0)
                Y = 248 + i * 2
                im.paste(OUT, (min(X, X + B), Y, min(X, X + B) + B, Y + B))
    im.save(dst)
    return pin_bad, lens_bad


if __name__ == '__main__':
    src, out = sys.argv[1], sys.argv[2]
    os.makedirs(out, exist_ok=True)
    jobs = [
        ('idle_01', 'idle_01', 0, None, False),
        ('blink_01', 'idle_01', 0, 'flash', False),       # blink = quick lens flash
        ('listen_01', 'listen_01', 0, None, False),
        ('listen_02', 'listen_02', 0, None, False),
        ('speak_02', 'speak_02', 0, None, False),
        ('speak_03', 'speak_03', 0, None, False),
        ('think_01', 'think_01', 0, None, False),
        ('done_01', 'done_01', 0, 'happy', False),          # spirals become happy ^ ^
        ('error_01', 'error_01', 0, 'angry', False),
    ]
    for q in (1, 2, 3):                                   # spin frames (quarter turns)
        jobs.append((f'listen_spin_0{q+1}', 'listen_01', q, None, False))
        jobs.append((f'think_spin_0{q+1}', 'think_01', q, None, False))
    for name, base, rot, gl, br in jobs:
        pb, lb = make(f'{src}/{base}.png', f'{out}/{name}.png', rot, gl, br)
        print(f'{name:16s} pin bad {pb}  lens off-head {lb}')
