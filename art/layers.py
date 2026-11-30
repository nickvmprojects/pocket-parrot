"""Layered art: label every pixel of the original kid frames with the body part it belongs to.

The original frames are smoothed pixel art (~27k slightly different colours, no clean palette),
so each part is found from its colour family plus where it sits on the face, then checked by
eye on the legend sheet. Run once per base frame set; edits then use parts.py to place things
on named parts ("on the hair", "on the right ear", "never on the eyes") instead of guessing.

Usage:  python3 layers.py base out
  base/: the nine 512x512 frames (idle_01.png …)
  out/:  <frame>.labels.png (8-bit, value = part id), parts.json (ids, colours, per-frame
         boxes/centres/pixel counts), legend.png (colour-coded sheet for the visual check)
Python 3 + Pillow + numpy + scipy.
"""
import colorsys, json, os, sys
import numpy as np
from PIL import Image, ImageDraw
from scipy import ndimage

FRAMES = ['idle_01', 'blink_01', 'listen_01', 'listen_02', 'speak_02', 'speak_03', 'think_01', 'done_01', 'error_01']

# id: (name, legend colour)
PARTS = {
    0: ('background', (0, 0, 0)),
    1: ('outline', (40, 40, 40)),
    2: ('tuque_body', (40, 110, 200)),
    3: ('tuque_cuff', (110, 170, 255)),
    4: ('hair', (230, 190, 40)),
    5: ('face_skin', (255, 205, 170)),
    6: ('forehead_skin', (255, 150, 110)),   # skin showing between the bangs, above the brows
    7: ('ear', (200, 80, 200)),
    8: ('eye_white', (255, 255, 255)),
    9: ('iris', (60, 200, 120)),
    10: ('eye_dark', (20, 90, 50)),          # pupils, lashes, eye outline
    11: ('brow', (150, 60, 20)),
    12: ('mouth', (220, 30, 60)),
    13: ('blush', (255, 120, 170)),
    14: ('extra', (150, 150, 150)),           # thought bubble, anger mark, anything off the head
}
ID = {name: i for i, (name, _) in PARTS.items()}

# Face regions measured on the base frames (512 px). Generous on purpose; colour decides inside.
EYE_BOXES = [(140, 278, 236, 330), (264, 278, 362, 330)]       # x0, y0, x1, y1
EYE_CENTRES = [(187, 304), (313, 304)]
EYE_RX, EYE_RY = 36, 25    # eyes = ellipses around the measured eye centres (boxes leaked onto hair)
BROW_BOXES = [(140, 252, 236, 292), (264, 252, 362, 292)]
MOUTH_BOX = (205, 334, 312, 392)
CHEEK_BOXES = [(140, 318, 215, 360), (290, 318, 365, 360)]
FACE_X = (138, 374)        # skin outside this band at face height can only be an ear
BROW_LINE = 280            # skin above this (between the bangs) is forehead


def hsv_arrays(rgba):
    rgb = rgba[..., :3] / 255.0
    mx = rgb.max(-1); mn = rgb.min(-1); d = mx - mn
    v = mx
    s = np.where(mx > 0, d / np.maximum(mx, 1e-6), 0)
    r, g, b = rgb[..., 0], rgb[..., 1], rgb[..., 2]
    h = np.zeros_like(mx)
    m = d > 1e-6
    hr = ((g - b) / np.maximum(d, 1e-6)) % 6
    hg = (b - r) / np.maximum(d, 1e-6) + 2
    hb = (r - g) / np.maximum(d, 1e-6) + 4
    h = np.where(m & (mx == r), hr, h)
    h = np.where(m & (mx == g) & (mx != r), hg, h)
    h = np.where(m & (mx == b) & (mx != r) & (mx != g), hb, h)
    return h * 60, s, v


def box_mask(shape, box):
    x0, y0, x1, y1 = box
    m = np.zeros(shape, bool)
    m[y0:y1, x0:x1] = True
    return m


def segment(path):
    rgba = np.array(Image.open(path).convert('RGBA')).astype(float)
    a = rgba[..., 3]
    h, s, v = hsv_arrays(rgba)
    H, W = a.shape
    lab = np.zeros((H, W), np.uint8)
    solid = a > 200
    yy, xx = np.mgrid[0:H, 0:W]

    teal = solid & (h > 165) & (h < 225) & (s > 0.25)
    skin = solid & ((h < 36) | (h > 345)) & (s < 0.42) & (v > 0.86)
    blond = solid & (h >= 25) & (h < 70) & (s >= 0.38) & (v >= 0.45)
    dark = solid & (v < 0.30)
    pinkish = solid & ((h < 18) | (h > 340)) & (s > 0.22) & (v > 0.80)
    white = solid & (s < 0.14) & (v > 0.86)

    # The head: the biggest solid blob. Anything solid that isn't connected to it is "extra".
    comp, n = ndimage.label(solid)
    sizes = ndimage.sum(solid, comp, range(1, n + 1))
    head = comp == (1 + int(np.argmax(sizes))) if n else solid

    # Tuque, split at the fold: the darkest tuque row between y 125 and 165.
    rows = [(y, v[y][teal[y]].mean()) for y in range(125, 166) if teal[y].sum() > 20]
    fold = min(rows, key=lambda r: r[1])[0] if rows else 142
    lab[teal & (yy < fold)] = ID['tuque_body']
    lab[teal & (yy >= fold)] = ID['tuque_cuff']

    lab[blond & (lab == 0)] = ID['hair']
    lab[skin & (lab == 0)] = ID['face_skin']

    eyes = np.zeros(a.shape, bool)
    for cx, cy in EYE_CENTRES:
        eyes |= ((xx - cx) / EYE_RX) ** 2 + ((yy - cy) / EYE_RY) ** 2 <= 1
    brows = box_mask(a.shape, BROW_BOXES[0]) | box_mask(a.shape, BROW_BOXES[1])
    mouth = box_mask(a.shape, MOUTH_BOX)
    cheeks = box_mask(a.shape, CHEEK_BOXES[0]) | box_mask(a.shape, CHEEK_BOXES[1])

    # Eyes: inside the eye boxes, anything that isn't skin or hair-blond.
    in_eye = eyes & solid & ~skin & ~(blond & (s < 0.6) & (v > 0.9))
    lab[in_eye & white] = ID['eye_white']
    lab[in_eye & dark] = ID['eye_dark']
    cand = in_eye & ~white & ~dark & (h >= 10) & (h < 45) & (s > 0.45)
    # An iris touches the eye white; brown strokes that don't (closed lids, lashes) are eye_dark.
    near_white = ndimage.binary_dilation(lab == ID['eye_white'], iterations=6)
    cl, cn = ndimage.label(cand)
    for k in range(1, cn + 1):
        comp_k = cl == k
        lab[comp_k] = ID['iris'] if (comp_k & near_white).any() else ID['eye_dark']
    lab[in_eye & (lab == 0)] = ID['eye_dark']
    # Hair inside the eye ellipses stays hair (the ellipse edge reaches the side locks).
    lab[in_eye & blond & (s < 0.75) & (v > 0.8) & (lab == ID['eye_dark'])] = ID['hair']

    # Brows: dark/brown strokes above the eyes that aren't hair-coloured.
    lab[brows & solid & ~skin & (v < 0.62) & ~((lab == ID['hair']) & (v > 0.55)) & (lab != ID['eye_white'])
        & (yy < EYE_BOXES[0][1] + 8)] = ID['brow']

    # Mouth and blush.
    lab[mouth & solid & ~skin & (lab != ID['hair'])] = ID['mouth']
    lab[cheeks & pinkish & (lab == ID['face_skin'])] = ID['blush']
    lab[cheeks & pinkish & (lab == 0)] = ID['blush']
    # Strong red/pink marks anywhere else on the face (the error frame's anger mark) are extra.
    redmark = solid & ((h < 20) | (h > 340)) & (s > 0.45) & (v > 0.7) & (yy < 278) & ~mouth & ~cheeks & ~eyes
    lab[redmark & ((lab == 0) | (lab == ID['face_skin']))] = ID['extra']

    # Forehead skin (between the bangs) and ears (skin at face height outside the face band).
    lab[(lab == ID['face_skin']) & (yy < BROW_LINE)] = ID['forehead_skin']
    side = (xx < FACE_X[0]) | (xx >= FACE_X[1])
    side_skin = (lab == ID['face_skin']) & side & (yy > 270) & (yy < 380)
    cl, cn = ndimage.label(side_skin)
    for k in range(1, cn + 1):   # a real ear is a blob; stray skin specks at the sides aren't
        if (cl == k).sum() >= 40: lab[cl == k] = ID['ear']

    # Small marks drawn on bare forehead skin (the error frame's anger mark): orange-brown shapes
    # whose whole surrounding ring is skin. Hair edges always touch hair, so they never qualify.
    skinlike = (lab == ID['face_skin']) | (lab == ID['forehead_skin'])
    cand = head & ~skinlike & (lab != ID['hair']) & (h < 30) & (s > 0.25) & (yy > 236) & (yy < 278) & ~eyes
    cl, cn = ndimage.label(cand)
    for k in range(1, cn + 1):
        comp_k = cl == k
        if comp_k.sum() > 200: continue
        ring = ndimage.binary_dilation(comp_k, iterations=3) & ~comp_k
        if ring.any() and (ring & skinlike).sum() >= 0.85 * ring.sum():
            lab[comp_k] = ID['extra']

    # Remaining solid head pixels: dark ones are outline, the rest go to the nearest labelled part.
    rest = head & (lab == 0)
    lab[rest & (v < 0.42)] = ID['outline']
    rest = head & (lab == 0)
    if rest.any():
        known = lab > 0
        _, (iy, ix) = ndimage.distance_transform_edt(~known, return_indices=True)
        lab[rest] = lab[iy[rest], ix[rest]]
    lab[solid & ~head] = ID['extra']
    return lab, fold



def fix_hair_on_face(lab):
    """v0.2 (2026-11-29): the colour rules call some dark brown face lines 'hair'. Relabel as outline:
    (1) the chin outline: hair right under the lowest face skin in its column, within 10 px of the face;
    (2) small hair blobs (<= 400 px) whose 2 px ring is mostly face parts (frown creases in error_01).
    Found when hatless.py recoloured hair by label and the chin and creases turned pink."""
    hair = lab == ID['hair']
    face = np.isin(lab, [ID['face_skin'], ID['blush'], ID['mouth']])
    near = ndimage.binary_dilation(face, iterations=10)
    below = np.zeros_like(face)
    for x in range(lab.shape[1]):
        ys = np.nonzero(face[:, x])[0]
        if len(ys): below[ys.max() + 1:, x] = True
    lab[hair & below & near] = ID['outline']
    hair = lab == ID['hair']
    facey = np.isin(lab, [ID[n] for n in ('face_skin', 'forehead_skin', 'blush', 'brow', 'eye_white',
                                          'iris', 'eye_dark', 'mouth', 'extra')])
    blobs, n = ndimage.label(hair)
    for i in range(1, n + 1):
        blob = blobs == i
        if blob.sum() > 400: continue
        ring = ndimage.binary_dilation(blob, iterations=2) & ~blob
        if ring.sum() and (ring & facey).sum() / ring.sum() > 0.6:
            lab[blob] = ID['outline']
    return lab


def stats(lab):
    out = {}
    for i, (name, _) in PARTS.items():
        if i == 0: continue
        ys, xs = np.nonzero(lab == i)
        if len(xs) == 0:
            out[name] = None
            continue
        entry = {'pixels': int(len(xs)), 'box': [int(xs.min()), int(ys.min()), int(xs.max()) + 1, int(ys.max()) + 1],
                 'centre': [round(float(xs.mean()), 1), round(float(ys.mean()), 1)]}
        # left/right halves (the kid's right is on the viewer's left)
        for side, sel in (('viewer_left', xs < 256), ('viewer_right', xs >= 256)):
            if sel.any():
                entry[side] = {'pixels': int(sel.sum()), 'box': [int(xs[sel].min()), int(ys[sel].min()),
                               int(xs[sel].max()) + 1, int(ys[sel].max()) + 1]}
        out[name] = entry
    return out


def colourise(lab):
    pal = np.zeros((256, 3), np.uint8)
    for i, (_, c) in PARTS.items(): pal[i] = c
    return Image.fromarray(pal[lab], 'RGB')


if __name__ == '__main__':
    base, out = sys.argv[1], sys.argv[2]
    os.makedirs(out, exist_ok=True)
    meta = {'parts': {str(i): {'name': n, 'colour': list(c)} for i, (n, c) in PARTS.items()},
            'size': 512, 'frames': {}}
    sheet = Image.new('RGB', (5 * 260, 2 * 280 + 200), (30, 30, 30))
    d = ImageDraw.Draw(sheet)
    for k, f in enumerate(FRAMES):
        lab, fold = segment(f'{base}/{f}.png')
        lab = fix_hair_on_face(lab)
        Image.fromarray(lab, 'L').save(f'{out}/{f}.labels.png')
        meta['frames'][f] = {'tuque_fold_y': int(fold), 'parts': stats(lab)}
        x, y = (k % 5) * 260 + 5, (k // 5) * 280 + 5
        sheet.paste(colourise(lab).resize((250, 250), Image.NEAREST), (x, y))
        d.text((x + 90, y + 255), f, fill=(220, 220, 220))
    ly = 2 * 280 + 10
    for j, (i, (name, c)) in enumerate(PARTS.items()):
        if i == 0: continue
        x, y = 10 + ((j - 1) % 5) * 255, ly + ((j - 1) // 5) * 40
        d.rectangle([x, y, x + 26, y + 26], fill=c, outline=(200, 200, 200))
        d.text((x + 34, y + 8), f'{i} {name}', fill=(230, 230, 230))
    sheet.save(f'{out}/legend.png')
    with open(f'{out}/parts.json', 'w') as fh:
        json.dump(meta, fh, indent=1)
    for f in FRAMES:
        p = meta['frames'][f]['parts']
        print(f, ' '.join(f"{n}:{(p[n] or {}).get('pixels', 0)}" for n in ('hair', 'ear', 'iris', 'eye_white', 'brow', 'mouth', 'blush', 'extra')))
