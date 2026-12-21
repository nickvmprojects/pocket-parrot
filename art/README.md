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
| `hatless.py` | Parts library step 1 (approved 2026-11-29): the kid with **no tuque** (new crown of hair), the **tuque alone**, and `cuff_hair` (the hair strip under the cuff: a **hair** layer, recoloured with the hair). `dress()` rebuilds a frame from them and applies a hair recolour to both hair layers. `python3 hatless.py base layers out` (needs scipy; see `ART_hatless-base_v0.1.md`). |
| `screenshots.py` | v0.10: Screenshots companion (`bubble_shot_*`): hatless kid, chestnut hair, boxy camera on a neck strap (behind the hair), lens glare + flash on done_01. `python3 screenshots.py base layers out chestnut` (see `ART_screenshots-frames_v0.1.md`). |
| `clicker.py` | v0.13: Auto-clicker (`bubble_clk_*`): ash-silver hair, the tuque in charcoal, big red crosshair on it; extra `fire_01` frame flashed on each click. `python3 clicker.py base layers out`. |

**Rule for hats and accessories:** a hat layer holds only the hat. Hair drawn around it (strands under a cuff, locks over a band) goes in a separate hair layer, so a hair colour change never leaves old-colour strands behind.

**Label fix (layers v0.2, 2026-11-29):** `layers.py` now relabels the chin outline and small face creases (error_01) that the colour rules called `hair` as `outline` (`fix_hair_on_face`). notetaker, reviewer, crew_v09 and hatless outputs are unchanged; `hatless.py` keeps its own copy of the fix as a safety net.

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
