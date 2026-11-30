"""Hatless base kid + separate tuque layer (concept v0.1, 2026-11-29).

Nicholas asked for a mix-and-match parts library (option A). Step 1: a base kid with no tuque,
his hair crown drawn where the tuque was (a mix of his own blond hair and reference image 5's
messier crown), and the tuque cut out as its own layer.

    python3 hatless.py base layers out

Writes, for each of the nine frames:
    out/hatless/<frame>.png   the kid with no hat (the new crown only replaces tuque pixels)
    out/hatless/<frame>.labels.png  part labels for the hatless frame (crown = hair, tuque gone)
    out/tuque/<frame>.png     the tuque alone: tuque pixels only, no hair
    out/cuff_hair/<frame>.png the strip of the original bangs that shows just under the cuff when the
                              tuque is on (the hatless front locks redraw it). It is HAIR, not hat: any hair
                              recolour must be applied to it too (use dress() below).
    out/check/<frame>.png     hatless + cuff_hair + tuque (must equal base/<frame>.png exactly)
and prints the per-frame mismatch count (must be 0) and how many crown pixels sit on face parts (must be 0).

Python 3 + Pillow + numpy. Needs parts.py and layers/ (made by layers.py).
"""
import colorsys, math, os, sys
import numpy as np
from PIL import Image
import parts

HAIR_ID = 4
B = 4                                   # art pixel size in the 512 frames
CX, CY, RX, RY = 260, 266, 170, 150     # crown dome (ellipse) -> top of hair about y 116
WHORL = (286, 150)                      # where the strands start (crown swirl, slightly right)

# hair palette sampled from the base kid's hair
LIGHT = (242, 204, 132)
MID = (220, 172, 104)
SHADE = (190, 140, 76)
LINE = (158, 108, 46)
SHINE = (250, 232, 172)
OUT = (88, 48, 8)

def dilate(m, r):
    out = m.copy()
    for dy in range(-r, r + 1):
        for dx in range(-r, r + 1):
            if dx * dx + dy * dy <= r * r:
                out |= np.roll(np.roll(m, dy, 0), dx, 1)
    return out


def tuque_region(P, f):
    """Tuque pixels plus the dark outline that belongs to it (its rim and the line over the hair)."""
    t = P.mask(f, 'tuque_body', 'tuque_cuff')
    soft = dilate(t, 8) & (P.labels[f] == 0) & (P.alpha[f] > 0)      # faint anti-aliased rim
    return t | (dilate(t, 5) & P.mask(f, 'outline')) | soft


# Locks of hair, drawn back to front: (root, bend, tip, width px). Back locks make the silhouette
# (pointing outward, like reference image 5); front locks fall forward onto the existing bangs.
BACK_LOCKS = [
    ((236, 170), (150, 160), (112, 214), 46),
    ((240, 150), (160, 128), (128, 160), 44),
    ((262, 140), (200, 112), (164, 124), 44),
    ((280, 140), (250, 104), (224, 104), 40),
    ((292, 146), (312, 112), (334, 88), 34),    # cowlick, flicking right
    ((300, 146), (350, 116), (370, 122), 44),
    ((300, 156), (380, 130), (396, 150), 44),
    ((300, 176), (390, 170), (414, 212), 46),
]
FRONT_LOCKS = [
    ((250, 150), (170, 170), (150, 250), 44),
    ((268, 150), (214, 180), (200, 258), 44),
    ((284, 152), (260, 190), (246, 262), 42),
    ((294, 154), (300, 196), (292, 260), 42),
    ((304, 154), (342, 190), (338, 256), 44),
    ((312, 160), (380, 186), (382, 248), 44),
]
BAND = 18          # how far below the tuque the front locks may reach (those pixels go in the tuque layer too)


def edit_zone(P, f):
    region = tuque_region(P, f)
    band = dilate(region, BAND) & P.mask(f, 'hair', 'outline') & ~region
    band &= np.roll(region, BAND, 0) | np.roll(region, BAND // 2, 0) | np.roll(region, 4, 0)   # only below it
    return region, band


def lock_cells(root, bend, tip, width, steps=80):
    pts = []
    for i in range(steps + 1):
        t = i / steps
        x = (1 - t) ** 2 * root[0] + 2 * (1 - t) * t * bend[0] + t * t * tip[0]
        y = (1 - t) ** 2 * root[1] + 2 * (1 - t) * t * bend[1] + t * t * tip[1]
        pts.append((x, y, t))
    x0 = int(min(p[0] for p in pts) - width) // B * B; x1 = int(max(p[0] for p in pts) + width)
    y0 = int(min(p[1] for p in pts) - width) // B * B; y1 = int(max(p[1] for p in pts) + width)
    cells = []
    for y in range(max(0, y0), min(512, y1), B):
        for x in range(max(0, x0), min(512, x1), B):
            cx, cy = x + B / 2, y + B / 2
            best = None
            for i, (px, py, t) in enumerate(pts):
                d = (cx - px) ** 2 + (cy - py) ** 2
                if best is None or d < best[0]: best = (d, i)
            d, i = best
            px, py, t = pts[i]
            j = min(i + 1, steps); k = max(i - 1, 0)
            tx, ty = pts[j][0] - pts[k][0], pts[j][1] - pts[k][1]
            side = tx * (cy - py) - ty * (cx - px)              # >0: one side of the lock
            half = width / 2 * (min(1.0, (t + 0.15) * 2.2)) * (1 - t) ** 0.7
            dist = math.sqrt(d)
            if dist <= half + 1:
                cells.append((x, y, t, dist / max(half, 1), side))
    return cells


def paint(img, P, f):
    region, band = edit_zone(P, f)
    face = P.mask(f, 'face_skin', 'forehead_skin', 'eye_white', 'iris', 'eye_dark', 'brow', 'mouth', 'blush')
    zone = (region | band) & ~face
    out = img.copy()
    out[region] = 0                                     # tuque gone
    layer = np.zeros_like(img)                          # the new hair, painted here then clipped
    mass = crown_mask_plain()
    layer[mass] = MID + (255,)
    for i, lock in enumerate(BACK_LOCKS + FRONT_LOCKS):
        front = i >= len(BACK_LOCKS)
        for x, y, t, r, side in lock_cells(*lock):
            lit = side < 0                               # the side facing the light (top left)
            if r > 0.78 and not lit: c = LINE
            elif r > 0.5 and not lit: c = SHADE if t > 0.3 else MID
            elif lit and 0.25 < t < 0.55 and r < 0.45 and not front: c = SHINE
            elif lit or r < 0.3: c = LIGHT
            else: c = MID
            layer[y:y + B, x:x + B] = c + (255,)
    # swirl
    wx, wy = WHORL
    for dx, dy in ((-4, 0), (0, -4), (4, 0), (0, 0)):
        layer[wy + dy:wy + dy + B, wx + dx:wx + dx + B] = SHADE + (255,)
    has = layer[..., 3] > 0
    # in the band (old hair under the cuff) only the front lock pixels replace what was there
    put = has & zone
    out[put] = layer[put]
    # outline: new hair cells next to empty space
    full = out[..., 3] > 0
    for y in range(0, 512, B):
        for x in range(0, 512, B):
            if not put[y + 1, x + 1]: continue
            nb = [(x, y - B), (x - B, y), (x + B, y), (x - B, y - B), (x + B, y - B), (x, y + B)]
            if any(not (0 <= nx < 512 and 0 <= ny < 512) or not full[ny + 1, nx + 1] for nx, ny in nb):
                out[y:y + B, x:x + B][put[y:y + B, x:x + B]] = OUT + (255,)
    return out, put, region, band, face


def crown_mask_plain():
    """The dome under the locks (no tufts), so no gaps show between them."""
    m = np.zeros((512, 512), bool)
    yy, xx = np.mgrid[0:512, 0:512]
    m |= (((xx - CX) / (RX - 14)) ** 2 + ((yy - CY) / (RY - 8)) ** 2 <= 1) & (yy < CY + 20)
    return m


def jaw_line(P, f):
    """Pixels labelled hair that are really the chin outline: right under the face skin."""
    face = P.mask(f, 'face_skin', 'blush', 'mouth')
    hair = P.mask(f, 'hair')
    below = np.zeros_like(face)
    for x in range(512):
        ys = np.nonzero(face[:, x])[0]
        if len(ys): below[ys.max() + 1:, x] = True
    return hair & below & dilate(face, 10)


def face_lines(P, f):
    """Small blobs labelled hair that sit inside the face (frown lines, creases): mostly skin around them."""
    from scipy import ndimage
    hair = P.mask(f, 'hair')
    face = P.mask(f, 'face_skin', 'forehead_skin', 'blush', 'brow', 'eye_white', 'iris', 'eye_dark', 'mouth', 'extra')
    lab, n = ndimage.label(hair)
    out = np.zeros_like(hair)
    for i in range(1, n + 1):
        blob = lab == i
        if blob.sum() > 400: continue
        ring = dilate(blob, 2) & ~blob
        if ring.sum() and (ring & face).sum() / ring.sum() > 0.6:
            out |= blob
    return out


def recolor_hair(img, hair, hue, sat_mul=1.0, sat_add=0.0, val_mul=1.0):
    """Recolour the pixels in [hair] (bool mask) to [hue] degrees, keeping their light and shade."""
    out = img.copy()
    px = out[hair][:, :3].astype(float) / 255
    for i, (r, g, b) in enumerate(px):
        h, s, v = colorsys.rgb_to_hsv(r, g, b)
        r2, g2, b2 = colorsys.hsv_to_rgb(hue / 360, min(1, s * sat_mul + sat_add), min(1, v * val_mul))
        px[i] = (r2, g2, b2)
    rgb = out[..., :3]
    rgb[hair] = np.round(px * 255).astype(np.uint8)
    return out


def dress(hatless, labels, cuff_hair, hat=None, hair_fn=None):
    """Build a frame from the layers. hair_fn(img, mask) recolours hair; it is applied to the
    hatless hair AND to the cuff strip, so the hair under a hat always matches.
    hat: an RGBA array (e.g. the tuque layer) or None for no hat."""
    hair = labels == HAIR_ID
    body = hatless if hair_fn is None else hair_fn(hatless, hair)
    if hat is None:
        return body
    strip = cuff_hair if hair_fn is None else hair_fn(cuff_hair, cuff_hair[..., 3] > 0)
    im = Image.alpha_composite(Image.fromarray(body), Image.fromarray(strip))
    return np.array(Image.alpha_composite(im, Image.fromarray(hat)))


def main(base, layers, outdir):
    global HAIR_ID
    P = parts.load(layers)
    HAIR_ID = P.ids['hair']
    P.alpha = {f: np.array(Image.open(f'{base}/{f}.png').convert('RGBA'))[..., 3] for f in P.frames}
    for sub in ('hatless', 'tuque', 'cuff_hair', 'check'):
        os.makedirs(os.path.join(outdir, sub), exist_ok=True)
    for f in P.frames:
        img = np.array(Image.open(f'{base}/{f}.png').convert('RGBA'))
        hl, new, region, band, face = paint(img, P, f)
        changed = np.any(hl != img, 2)
        strip = band & changed                       # original bangs pixels the front locks replaced
        tq = np.zeros_like(img); tq[region] = img[region]
        cuff = np.zeros_like(img); cuff[strip] = img[strip]
        lab = P.labels[f].copy()
        lab[region] = 0
        lab[new] = HAIR_ID                           # the crown (and its outline) count as hair
        lab[jaw_line(P, f)] = P.ids['outline']       # layers v0.1 labels the chin outline as hair: fix it here
        lab[face_lines(P, f)] = P.ids['outline']     # ...and some face lines (frowns, creases) too
        Image.fromarray(hl).save(f'{outdir}/hatless/{f}.png')
        Image.fromarray(lab).save(f'{outdir}/hatless/{f}.labels.png')
        Image.fromarray(tq).save(f'{outdir}/tuque/{f}.png')
        Image.fromarray(cuff).save(f'{outdir}/cuff_hair/{f}.png')
        comp = dress(hl, lab, cuff, hat=tq)
        Image.fromarray(comp).save(f'{outdir}/check/{f}.png')
        diff = np.abs(comp.astype(int) - img.astype(int)).max(2) > 0
        soft = (region | strip) & (img[..., 3] < 255)  # soft (half-transparent) edges: tiny blend differences only
        hair_in_tuque = int((tq[..., 3] > 0)[P.mask(f, 'hair')].sum())
        print(f'{f:10s} composite mismatch {int((diff & ~soft).sum())}  hair px in tuque layer {hair_in_tuque}'
              f'  changed outside tuque+strip {int((changed & ~region & ~strip).sum())}  on face {int((new & face).sum())}')


if __name__ == '__main__':
    main(*sys.argv[1:4])
