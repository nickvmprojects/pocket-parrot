# Pocket Parrot art

Everything needed to rebuild and edit the bubble characters, without the chat that made them.

| Path | What |
|---|---|
| `base/` | The nine original 512×512 frames of the kid (from `pocket-parrot-bubble-frames-v0.2.zip`). Every character is built from these. |
| `layers.py` | Labels every pixel of the base frames with the part it belongs to → `layers/`. |
| `layers/` | `<frame>.labels.png` (8-bit, pixel value = part id), `parts.json` (part ids/colours; per frame: pixel count, box, centre, per-side boxes, tuque fold row), `legend.png` (colour-coded check sheet). |
| `parts.py` | Ask the layers where things are: masks, "is this on the hair in every frame?", safe spots, face edge. |
| `notetaker.py` | Claude note taker frames (see project doc `ART_claude-note-taker-frames_v0.1.md`). |
| `reviewer.py` | Idea reviewer frames (see `ART_idea-reviewer-frames_v0.1.md`). |
| `crew_v09.py` | v0.9: Journal companion **Sage** (`bubble_jnl_*`) and Quick questions **Big "?"** (`bubble_qa_*`). `python3 crew_v09.py base out` (see `ART_crew-v0.9_v0.1.md`). |

App frames are the 512 px outputs downscaled (Lanczos) to 264×264 as `app/src/main/res/drawable-nodpi/bubble_<id>_<frame>.png`.

## Parts (layers v0.1)
`outline`, `tuque_body`, `tuque_cuff` (split at the fold, ≈ y 142), `hair`, `face_skin`, `forehead_skin` (skin between the bangs, above y 280), `ear`, `eye_white`, `iris`, `eye_dark` (pupils, lashes, closed lids), `brow`, `mouth`, `blush`, `extra` (thought bubble in `think_01`, anger mark in `error_01`).

**The ears are not visible in any base frame** (hidden under the hair). An accessory "on the ear" has to sit on the hair at the face edge (`parts.side_edge`) or the art needs an ear drawn first.

## Rule for any new art edit
1. Place every added element with `parts.py`: say which parts it may sit on (`allowed`) and which it must never cover (`forbid`, usually the eye parts and brows), and run `check` over **all nine frames**. Anything above 0 is rejected.
2. Use `common` / `spot` to find positions that are right in every frame (expressions move the eyes, brows and mouth).
3. Then the usual art pipeline (project doc `HANDOFF_v0.5.md` §5): zoomed visual review, contact sheet, user approval, and save the generating script.

## Rebuild the layers
```bash
python3 layers.py base layers
```
Then look at `layers/legend.png`. Expected: no `ear` in any frame, `extra` only in `think_01` (bubble) and `error_01` (anger mark).
