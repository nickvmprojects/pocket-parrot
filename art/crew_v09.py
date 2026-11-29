"""v0.9 crew frames: the Journal companion (Sage) and the Quick questions companion (Big "?").
Approved by Nicholas on 2026-11-29 (concepts v0.1 + Sage v0.2 with glasses). Built from art/base.
Python 3 + Pillow + numpy.  Usage: python3 crew_v09.py base out

Sage:    sage-green tuque, leaf pin, silver hair, cream knit scarf with a green stripe (sits below the
         chin, on purpose outside the head), thick black rounded-rectangle glasses.
Big "?": sunshine-yellow tuque with a big stitched cream "?", berry-red hair. In done_01 the "?"
         becomes "!" (answer found).
Placement checks (parts.py, all nine frames) must print 0 everywhere.
"""
from PIL import Image
import colorsys, math, os, sys
import parts

B = 4
EYES = [(187, 304), (313, 304)]
PIN_C = (256, 165)
FRAMES = ['idle_01', 'blink_01', 'listen_01', 'listen_02', 'speak_02', 'speak_03', 'think_01', 'done_01', 'error_01']


def hsv(p):
    r, g, b, a = p
    return colorsys.rgb_to_hsv(r / 255, g / 255, b / 255)


def put(px, x, y, h, s, v, a):
    px[x, y] = tuple(round(c * 255) for c in colorsys.hsv_to_rgb(h, max(0, min(1, s)), max(0, min(1, v)))) + (a,)


def in_eye(x, y):
    return 284 <= y <= 326 and any(abs(x - ex) <= 30 for ex, _ in EYES)


def recolor(im, tuque, hair, skin=None):
    """tuque=(hue, sat_mul, sat_add, val_mul, val_add); hair=(hue, sat_mul, sat_add, val_mul);
    skin=(val_mul, sat_mul) or None."""
    px = im.load()
    for y in range(im.height):
        for x in range(im.width):
            r, g, b, a = px[x, y]
            if a == 0: continue
            h, s, v = hsv((r, g, b, a)); hd = h * 360
            if 170 < hd < 220 and s > 0.3:
                th, sm, sa, vm, va = tuque
                put(px, x, y, th / 360, s * sm + sa, v * vm + va, a)
            elif 32.5 < hd <= 66 and s >= 0.12 and not in_eye(x, y):
                hh, sm, sa, vm = hair
                put(px, x, y, hh / 360, s * sm + sa, v * vm, a)
            elif 27 < hd <= 32.5 and s > 0.3 and not (v > 0.8 and s < 0.5) and not in_eye(x, y):
                hh, sm, sa, vm = hair
                put(px, x, y, hh / 360, s * sm + sa, v * vm * 0.92, a)
            elif skin and (hd < 38 or hd > 340) and 0.08 < s < 0.6 and v > 0.8:
                vm, smul = skin
                put(px, x, y, h, s * smul, v * vm, a)
    return im


def cells(im, pts, color, size=B):
    for x, y in pts:
        im.paste(color, (x, y, x + size, y + size))


def grid(im, rows, x0, y0, pal, size):
    for j, row in enumerate(rows):
        for i, ch in enumerate(row):
            if ch in pal:
                im.paste(pal[ch], (x0 + i * size, y0 + j * size, x0 + i * size + size, y0 + j * size + size))


# ---------------- Sage (journal) ----------------
LEAF = [
    "...ooo.",
    "..oLLLo",
    ".oLLlLo",
    "oLLlLLo",
    "oLlLLo.",
    "olLLo..",
    "oSoo...",
    "S......",
]


def scarf(im):
    """Soft knit scarf wrapped under the chin, following the jaw curve; tail on the left."""
    px = im.load()
    base = (228, 216, 192, 255); dark = (196, 182, 156, 255); stripe = (126, 158, 112, 255); out = (86, 72, 60, 255)
    def bottom(x):
        ys = [y for y in range(300, 512) if px[x, y][3] > 200]
        return ys[-1] if ys else None
    xs = list(range(150, 364, B))
    tops = {}
    for x in xs:
        b = bottom(x + 1)
        if b is not None: tops[x] = b - 14
    for x, t in tops.items():
        t -= t % B
        for k in range(9):
            y = t + k * B
            first = x == min(tops) or x == max(tops)
            if k == 0 or k == 8 or first: c = out
            elif k in (3, 4): c = stripe
            elif ((x // B) + k) % 3 == 0: c = dark
            else: c = base
            im.paste(c, (x, y, x + B, y + B))
    # tail hanging down on the left, slightly angled
    x0, y0 = 190, max(tops.values()) + 8
    for j in range(9):
        y = y0 + j * B
        sx = x0 - (j // 3) * B
        for i in range(8):
            x = sx + i * B
            c = out if (i in (0, 7) or j == 8) else (stripe if j in (3, 4) else base)
            im.paste(c, (x, y, x + B, y + B))
    for i in range(1, 7, 2):
        im.paste(out, (x0 - 2 * B + i * B, y0 + 9 * B, x0 - 2 * B + i * B + B, y0 + 11 * B))


def sage(src, dst):
    im = Image.open(src).convert('RGBA')
    recolor(im, tuque=(100, 0.45, 0.0, 1.55, 0.12), hair=(220, 0.12, 0.02, 1.05))   # sage tuque, silver hair
    scarf(im)
    w = len(LEAF[0]) * 5
    grid(im, LEAF, PIN_C[0] - w // 2, PIN_C[1] - 20,
         {'o': (54, 74, 44, 255), 'L': (150, 196, 120, 255), 'l': (230, 240, 210, 255), 'S': (98, 76, 54, 255)}, 5)
    im.save(dst)


# ---------------- Big ? (questions) ----------------
QMARK = [
    "..ooooo..",
    ".oYYYYYo.",
    "oYYoooYYo",
    "oYo...oYo",
    ".o....oYo",
    "......oYo",
    ".....oYYo",
    "....oYYo.",
    "...oYYo..",
    "...oYo...",
    "...oYo...",
    "...ooo...",
    "...ooo...",
    "...oYo...",
    "...ooo...",
]


def bigq(src, dst):
    im = Image.open(src).convert('RGBA')
    recolor(im, tuque=(46, 0.85, 0.15, 2.3, 0.1), hair=(345, 0.9, 0.2, 0.75))   # sunshine yellow tuque, berry-red hair
    # big stitched "?" across the dome and cuff, cream with a dark outline
    size = 6
    w = len(QMARK[0]) * size
    grid(im, QMARK, 256 - w // 2, 86, {'o': (120, 84, 20, 255), 'Y': (255, 250, 232, 255)}, size)
    im.save(dst)



BANG = [
    "..ooo..",
    "..oYo..",
    "..oYo..",
    "..oYo..",
    "..oYo..",
    "..oYo..",
    "..oYo..",
    "..oYo..",
    "..oYo..",
    "..ooo..",
    "..ooo..",
    "..oYo..",
    "..oYo..",
    "..ooo..",
]


def bigq_frame(src, dst, frame):
    bigq(src, dst)
    if frame == 'done_01':                    # "?" -> "!" when the answer arrives
        im = Image.open(dst).convert('RGBA')
        orig = Image.open(src).convert('RGBA')
        recolor(orig, tuque=(46, 0.85, 0.15, 2.3, 0.1), hair=(345, 0.9, 0.2, 0.75))
        size = 6; w = len(QMARK[0]) * size; x0 = 256 - w // 2
        im.paste(orig.crop((x0, 86, x0 + w, 86 + len(QMARK) * size)), (x0, 86))
        bw = len(BANG[0]) * size
        grid(im, BANG, 256 - bw // 2, 90, {'o': (120, 84, 20, 255), 'Y': (255, 250, 232, 255)}, size)
        im.save(dst)


RIM = (28, 26, 30, 255)
SHINE = (90, 88, 96, 255)
LENS = (220, 232, 246, 30)
GLINT = (255, 255, 255, 200)
W, H = 25, 17          # lens outer size in art pixels (100 x 68 px)
TOP = 304 - H * B // 2 - 2


def glasses(im):
    off = 0
    for cx, _ in EYES:
        x0 = cx - W * B // 2
        for j in range(H):
            for i in range(W):
                corner = min(i, W - 1 - i) + min(j, H - 1 - j)
                if corner < 2: continue                  # rounded corners
                X, Y = x0 + i * B, TOP + j * B
                if im.getpixel((X + 1, Y + 1))[3] < 200: off += 1
                rim = i < 2 or i >= W - 2 or j < 2 or j >= H - 2 or corner < 3
                if rim:
                    c = SHINE if (j == 0 and 3 < i < W - 4) else RIM
                    im.paste(c, (X, Y, X + B, Y + B))
                else:
                    im.alpha_composite(Image.new('RGBA', (B, B), LENS), (X, Y))
        for gx, gy in ((4, 3), (3, 4), (5, 3)):
            im.alpha_composite(Image.new('RGBA', (B, B), GLINT), (x0 + gx * B, TOP + gy * B))
    # thick bridge
    l = EYES[0][0] + W * B // 2
    r = EYES[1][0] - W * B // 2
    for X in range(l - B, r + B, B):
        for k in (3, 4):
            im.paste(RIM, (X, TOP + k * B, X + B, TOP + k * B + B))
    # arms toward the hair
    for side, cx in ((-1, EYES[0][0]), (1, EYES[1][0])):
        edge = cx + side * (W * B // 2)
        for k in range(0, 4):
            X = edge + k * B if side > 0 else edge - (k + 1) * B
            for yk in (3, 4):
                Y = TOP + yk * B
                if im.getpixel((X + 1, Y + 1))[3] >= 200:
                    im.paste(RIM, (X, Y, X + B, Y + B))
    return off




def cells_of(rows, x0, y0, size):
    return [(x0 + i * size, y0 + j * size, size, size) for j, r in enumerate(rows) for i, ch in enumerate(r) if ch != '.']


def checks(P):
    tuque = ['tuque_body', 'tuque_cuff', 'outline']
    q = P.check(cells_of(QMARK, 256 - len(QMARK[0]) * 3, 86, 6), allowed=tuque)
    bang = P.check(cells_of(BANG, 256 - len(BANG[0]) * 3, 90, 6), allowed=tuque)
    leaf = P.check(cells_of(LEAF, PIN_C[0] - len(LEAF[0]) * 5 // 2, PIN_C[1] - 20, 5), allowed=tuque)
    return q['off_allowed'], bang['off_allowed'], leaf['off_allowed']


if __name__ == '__main__':
    src, out = sys.argv[1], sys.argv[2]
    os.makedirs(out, exist_ok=True)
    P = parts.load(os.path.join(os.path.dirname(os.path.abspath(__file__)), 'layers'))
    print('checks  qmark/bang/leaf off-tuque:', checks(P))
    for f in FRAMES:
        sage(f'{src}/{f}.png', f'{out}/jnl_{f}.png')
        im = Image.open(f'{out}/jnl_{f}.png').convert('RGBA')
        off = glasses(im)
        im.save(f'{out}/jnl_{f}.png')
        bigq_frame(f'{src}/{f}.png', f'{out}/qa_{f}.png', f)
        print(f'{f:10s} glasses off-head {off}')
