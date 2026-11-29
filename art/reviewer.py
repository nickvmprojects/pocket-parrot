"""Idea reviewer frames: dark-brown hair, deep purple tuque, white check pin,
TWO pairs of glasses worn at once ("two views" = review): round coral-framed glasses at eye
level behind, navy half-moon reading glasses lower in front. Freckles across nose and cheeks.
Built from the original v0.2 frames. Python 3 + Pillow.
Usage: python3 reviewer.py frames out
"""
from PIL import Image
import colorsys, math, os, sys

PIN_C = (256, 165)        # tuque cuff centre (same spot as the Quebec patch / note taker pin)
PB = 3                    # pin art-pixel size
B = 4                     # art-pixel size for glasses and freckles
EYES = [(187, 304), (313, 304)]
LENS_R = 9                # half-moon radius in art pixels (36 px)
LENS_TOP = 324            # y of the flat top edge (low, so it overlaps the round pair's lower half)

OUT = (40, 36, 52, 255)
RIM = (58, 50, 72, 255)       # glasses frame
LENS = (220, 232, 246, 90)    # very light tint, mostly see-through
GLINT = (255, 255, 255, 200)


def hsv(p):
    r, g, b, a = p
    return colorsys.rgb_to_hsv(r / 255, g / 255, b / 255)


def is_teal(p):
    if p[3] < 200: return False
    h, s, v = hsv(p); return 170 < h * 360 < 220 and s > 0.3


def is_skin(p):
    """Bare skin, including the light highlights and the pink blush."""
    if p[3] < 200: return False
    h, s, v = hsv(p); hd = h * 360
    return (hd < 38 or hd > 350) and 0.1 < s < 0.55 and v > 0.88


def recolor(im):
    """Blond hair -> dark brown, teal tuque -> deep purple."""
    px = im.load()
    for y in range(im.height):
        for x in range(im.width):
            r, g, b, a = px[x, y]
            if a == 0: continue
            h, s, v = hsv((r, g, b, a)); hd = h * 360
            if 170 < hd < 220 and s > 0.3:                    # tuque -> deep purple
                h = 272 / 360; s = min(1, s * 0.9 + 0.1); v = min(1, v * 1.25 + 0.05)
            elif 32.5 < hd <= 66 and s >= 0.12:                 # hair -> dark brown
                h = 24 / 360; s = min(1, s * 1.1 + 0.15); v = v * 0.55
            elif 27 < hd <= 32.5 and s > 0.3 and not (v > 0.8 and s < 0.5):  # hair edge tones
                h = 22 / 360; s = min(1, s * 1.1); v = v * 0.5
            else: continue
            px[x, y] = tuple(round(c * 255) for c in colorsys.hsv_to_rgb(h, s, v)) + (a,)
    return im


def pin_grid():
    """11x11: 1 rim, 2 fill, 3 check mark."""
    n = 11; c = 5
    g = [[0] * n for _ in range(n)]
    for y in range(n):
        for x in range(n):
            d = math.hypot(x - c, y - c)
            if d <= 5.4: g[y][x] = 1 if d > 4.4 else 2
    for x, y in [(2, 5), (3, 6), (4, 7), (5, 6), (6, 5), (7, 4), (8, 3),
                 (2, 6), (3, 7), (4, 8), (5, 7), (6, 6), (7, 5), (8, 4)]:
        g[y][x] = 3
    return g


def paint_grid(im, grid, x0, y0, colors, size):
    for y, row in enumerate(grid):
        for x, v in enumerate(row):
            if v: im.paste(colors[v], (x0 + x * size, y0 + y * size, x0 + x * size + size, y0 + y * size + size))


def blend(im, box, color):
    """Alpha-composite a translucent colour over a box (for the lens tint)."""
    tile = Image.new('RGBA', (box[2] - box[0], box[3] - box[1]), color)
    im.alpha_composite(tile, (box[0], box[1]))


def glasses_pixels():
    """Art-pixel cells for the half-moon glasses: (x, y, kind) with kind rim/lens/glint."""
    cells = []
    for cx, _ in EYES:
        x0 = cx - LENS_R * B
        for j in range(LENS_R + 1):            # rows below the flat top
            for i in range(2 * LENS_R + 1):
                dx = i - LENS_R; dy = j
                d = math.hypot(dx, dy)
                if d > LENS_R + 0.3: continue
                X, Y = x0 + i * B, LENS_TOP + j * B
                if j == 0 or d > LENS_R - 1.9: cells.append((X, Y, 'rim'))
                else: cells.append((X, Y, 'lens'))
        cells.append((cx - 4 * B, LENS_TOP + 2 * B, 'glint'))
        cells.append((cx - 3 * B, LENS_TOP + 3 * B, 'glint'))
    # bridge: a small arch over the nose, 2 cells above the lens tops
    left_end = EYES[0][0] + LENS_R * B
    right_start = EYES[1][0] - LENS_R * B
    xs = list(range(left_end, right_start, B))
    for i, X in enumerate(xs):
        edge = min(i, len(xs) - 1 - i)
        lift = 0 if edge == 0 else (1 if edge == 1 else 2)
        cells.append((X, LENS_TOP - lift * B, 'rim'))
    return cells


# Freckles: one art pixel (4 px) each, across the nose and the upper cheeks (drawn before the
# lens tint, so the ones under the half-moons show through softly).
# Positions chosen so each one is bare skin (blush included) in all nine frames.
FRECKLES = [(162, 332), (174, 340), (184, 334), (320, 334), (328, 340), (340, 332),
            (244, 324), (256, 318), (268, 324)]
FRECKLE = (184, 108, 80, 255)

# Back pair: round glasses at eye level (same size and spot as the note taker's lenses).
ROUND = 21                     # diameter in art pixels (84 px)
ROUND_RIM = (214, 84, 70, 255)  # coral, so it reads as a different pair from the navy half-moons
ROUND_LENS = (225, 236, 248, 60)


def round_glasses_pixels():
    cells = []
    n = ROUND; c = (n - 1) / 2; R = n / 2
    for cx, cy in EYES:
        x0, y0 = cx - n * B // 2, cy - n * B // 2
        for y in range(n):
            for x in range(n):
                d = math.hypot(x - c, y - c)
                if d > R - 0.2: continue
                cells.append((x0 + x * B, y0 + y * B, 'rim' if d > R - 2.0 else 'lens'))
        cells.append((x0 + 5 * B, y0 + 4 * B, 'glint'))
        cells.append((x0 + 4 * B, y0 + 5 * B, 'glint'))
    # bridge at the upper third of the lenses, slightly arched
    l = EYES[0][0] + n * B // 2 - 2
    r = EYES[1][0] - n * B // 2 + 2
    xs = list(range(l, r, B))
    for i, X in enumerate(xs):
        edge = min(i, len(xs) - 1 - i)
        cells.append((X, EYES[0][1] - 10 - (B if edge > 1 else 0), 'rim'))
    return cells


def make(src, dst):
    im = Image.open(src).convert('RGBA')
    opx = im.copy().load()
    # --- placement checks on the ORIGINAL frame ---
    pg = pin_grid(); pw = len(pg) * PB
    px0, py0 = PIN_C[0] - pw // 2, PIN_C[1] - pw // 2
    m = 4
    pin_bad = sum(1 for y in range(py0 - m, py0 + pw + m) for x in range(px0 - m, px0 + pw + m) if not is_teal(opx[x, y]))
    gl = glasses_pixels()
    glass_off = sum(1 for X, Y, k in gl if opx[X + 1, Y + 1][3] < 200)
    rg = round_glasses_pixels()
    round_off = sum(1 for X, Y, k in rg if opx[X + 1, Y + 1][3] < 200)
    # every freckle pixel (plus a 1 px margin) must be bare skin in the original frame
    freckle_bad = sum(1 for fx, fy in FRECKLES for y in range(fy - 1, fy + B + 1)
                      for x in range(fx - 1, fx + B + 1) if not is_skin(opx[x, y]))
    # --- draw ---
    recolor(im)
    for fx, fy in FRECKLES:
        im.paste(FRECKLE, (fx, fy, fx + B, fy + B))
    paint_grid(im, pg, px0, py0, {1: (250, 246, 236, 255), 2: (52, 40, 78, 255), 3: (255, 255, 255, 255)}, PB)
    for X, Y, k in rg:                      # back pair
        if k == 'lens': blend(im, (X, Y, X + B, Y + B), ROUND_LENS)
        elif k == 'glint': blend(im, (X, Y, X + B, Y + B), GLINT)
        else: im.paste(ROUND_RIM, (X, Y, X + B, Y + B))
    for side, cx in ((-1, EYES[0][0]), (1, EYES[1][0])):   # back pair's arms, toward the hair
        edge = cx + side * (ROUND * B // 2 - 2)
        for k in range(1, 4):
            X = edge + side * k * B if side > 0 else edge - k * B
            Y = EYES[0][1] - 10
            if im.getpixel((X + 1, Y + 1))[3] >= 200:
                im.paste(ROUND_RIM, (X, Y, X + B, Y + B))
    for X, Y, k in gl:                      # front pair
        if k == 'lens': blend(im, (X, Y, X + B, Y + B), LENS)
        elif k == 'glint': blend(im, (X, Y, X + B, Y + B), GLINT)
        else: im.paste(RIM, (X, Y, X + B, Y + B))
    # arms from the outer lens corners toward the hair
    for side, cx in ((-1, EYES[0][0]), (1, EYES[1][0])):
        edge = cx + side * LENS_R * B
        for k in range(1, 4):  # short straight arms toward the hair
            X = edge + side * k * B if side > 0 else edge - k * B
            Y = LENS_TOP
            if im.getpixel((X + 1, Y + 1))[3] >= 200:
                im.paste(RIM, (X, Y, X + B, Y + B))
    im.save(dst)
    return pin_bad, glass_off, freckle_bad, round_off


if __name__ == '__main__':
    src, out = sys.argv[1], sys.argv[2]
    os.makedirs(out, exist_ok=True)
    for name in ['idle_01', 'blink_01', 'listen_01', 'listen_02', 'speak_02', 'speak_03', 'think_01', 'done_01', 'error_01']:
        r = make(f'{src}/{name}.png', f'{out}/{name}.png')
        print(f'{name:10s} pin bad {r[0]}  glasses off-head {r[1]}  freckles off-skin {r[2]}  round pair off-head {r[3]}')
