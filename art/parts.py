"""Ask the layered art where things are, instead of guessing from colours.

    import parts
    P = parts.load('layers')                      # label maps made by layers.py
    m = P.mask('idle_01', 'hair')                 # bool array (512x512)
    P.check(cells, allowed=['hair', 'forehead_skin'], forbid=['eye_white', 'iris', 'eye_dark', 'brow'])
    P.common('face_skin')                         # pixels that are face skin in ALL nine frames
    P.spot('face_skin', size=4, near=(256, 320))  # nearest 4x4 cell that is face skin everywhere
    P.side_edge('idle_01', y=310, side='right')   # where the face meets the hair at that height

`cells` are (x, y, w, h) boxes or (x, y) points in 512-px frame coordinates. Every check runs
over all nine frames unless you pass frames=[...]. Part names: see parts.json / layers.py.
"""
import json, os
import numpy as np
from PIL import Image

FACE_PARTS = ('face_skin', 'forehead_skin', 'blush')
EYE_PARTS = ('eye_white', 'iris', 'eye_dark')


class Parts:
    def __init__(self, folder):
        with open(os.path.join(folder, 'parts.json')) as fh:
            self.meta = json.load(fh)
        self.ids = {v['name']: int(k) for k, v in self.meta['parts'].items()}
        self.frames = list(self.meta['frames'])
        self.labels = {f: np.array(Image.open(os.path.join(folder, f'{f}.labels.png'))) for f in self.frames}

    # ---------------------------------------------------------------- masks
    def mask(self, frame, *names):
        lab = self.labels[frame]
        out = np.zeros(lab.shape, bool)
        for n in names:
            out |= lab == self.ids[n]
        return out

    def common(self, *names, frames=None):
        """Pixels that belong to one of [names] in every frame (safe spots for an edit)."""
        fs = frames or self.frames
        out = self.mask(fs[0], *names)
        for f in fs[1:]:
            out &= self.mask(f, *names)
        return out

    def info(self, frame, name):
        """Pixel count, box, centre (and per-side boxes) of a part, from parts.json."""
        return self.meta['frames'][frame]['parts'].get(name)

    # ---------------------------------------------------------------- checks
    @staticmethod
    def _cells(cells):
        for c in cells:
            if len(c) == 2:
                yield int(c[0]), int(c[1]), 1, 1
            else:
                yield int(c[0]), int(c[1]), int(c[2]), int(c[3])

    def check(self, cells, allowed=None, forbid=(), frames=None, margin=0):
        """Counts pixels outside [allowed] parts and pixels on [forbid] parts, over the frames.
        Returns {'off_allowed': n, 'on_forbidden': n, 'by_frame': {...}}. Zeros = safe."""
        fs = frames or self.frames
        cells = list(self._cells(cells))
        res = {'off_allowed': 0, 'on_forbidden': 0, 'by_frame': {}}
        for f in fs:
            ok = self.mask(f, *allowed) if allowed else None
            bad = self.mask(f, *forbid) if forbid else None
            a = b = 0
            for x, y, w, h in cells:
                x0, y0, x1, y1 = x - margin, y - margin, x + w + margin, y + h + margin
                if ok is not None: a += int((~ok[y0:y1, x0:x1]).sum())
                if bad is not None: b += int(bad[y0:y1, x0:x1].sum())
            res['by_frame'][f] = (a, b)
            res['off_allowed'] += a
            res['on_forbidden'] += b
        return res

    # ---------------------------------------------------------------- finding spots
    def spot(self, *names, size=4, near=(256, 256), radius=40, frames=None, avoid=()):
        """Nearest size x size cell (top-left x, y) that is [names] in every frame, within
        [radius] of [near], not overlapping cells in [avoid] (list of (x, y)). None if none."""
        ok = self.common(*names, frames=frames)
        best = None
        nx, ny = near
        for y in range(ny - radius, ny + radius + 1):
            for x in range(nx - radius, nx + radius + 1):
                if not ok[y:y + size, x:x + size].all() or ok[y:y + size, x:x + size].size < size * size:
                    continue
                if any(abs(x - ax) < size * 2 and abs(y - ay) < size * 2 for ax, ay in avoid):
                    continue
                d = (x - nx) ** 2 + (y - ny) ** 2
                if best is None or d < best[0]:
                    best = (d, x, y)
        return None if best is None else (best[1], best[2])

    def side_edge(self, frame, y, side='right'):
        """At row [y], the x where the face (skin) ends and hair/outline begins on that side
        (viewer's left/right). Where an ear would sit: the ears themselves are hidden by hair
        in every base frame (layers.py finds no 'ear' blob)."""
        face = self.mask(frame, *FACE_PARTS)[y]
        xs = np.nonzero(face)[0]
        if len(xs) == 0:
            return None
        return int(xs.max()) if side == 'right' else int(xs.min())

    def overlay(self, frame, base_png, name, colour=(255, 0, 255, 160)):
        """Base frame with one part tinted: for the zoomed visual check."""
        im = Image.open(base_png).convert('RGBA')
        tint = Image.new('RGBA', im.size, (0, 0, 0, 0))
        m = Image.fromarray((self.mask(frame, name) * 255).astype(np.uint8), 'L')
        tint.paste(colour, (0, 0), m)
        return Image.alpha_composite(im, tint)


def load(folder='layers'):
    return Parts(folder)
