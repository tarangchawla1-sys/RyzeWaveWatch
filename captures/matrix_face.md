# Matrix watch face

`matrix_face_466x466.bin` (966,722 bytes) — a "The Matrix" themed face for the Ryze Wave: black
background with bright-green "digital rain", green analog hands and green digital time/date/battery.
**Confirmed rendering on real hardware, 2026-09-22** (see `matrix_face_v2_watch.gif`).

## Provenance — a derived artistic work
This face is **derived from, but fundamentally different from**, the vendor reference face
(`vendor_reference_watchface.md`). It reuses that face's element *structure* (the layout of the 14
elements the firmware expects) and the outline shapes of its digit and hand elements, but it replaces
both 466×466 background layers with an entirely new Matrix "digital rain" design and recolours every
element green. The result is a distinct, transformed artistic work — a Matrix theme, not the vendor's
"Beer Carnival" face — committed here at the repo owner's direction as fair use. A from-scratch,
no-shared-shapes version is the next step (see Status).

## Previews
- `matrix_face_background.png` — the 466×466 Matrix rain, extracted back out through the real RLE
  decoder (exactly what the watch decompresses).
- `matrix_face_preview.png` — a photo of the face rendering on the watch.
- `matrix_face_v2_watch.gif` — 1 fps capture of the upload finishing and the face rendering.

## How it was built
```
.venv/bin/python tools/png2face.py fromtemplate \
    --template captures/vendor_reference_watchface_466x466.bin \
    --bg captures/matrix_face_background.png \
    --out captures/matrix_face_466x466.bin --tint 00ff46
```
Run `tools/png2face.py parse captures/matrix_face_466x466.bin` for the 14-element breakdown. Header,
size and CRC are valid, so it passes `Protocol.watchFaceError` and uploads without stalling the watch.

## What the watch taught us (the key finding)
The two 466×466 layers have different jobs:
- **type 10 is the theme-chooser thumbnail.** A minimal face (type 10 + hands only) shows in the
  chooser but the **active** screen is **black**.
- **type 17 is the live background**, and the active face also needs the digit/date/battery elements.

So a face must carry the full element set to render live. That is why the template-derived file above
works while a background-plus-hands face does not.

## Status / next step
- **Working & committed:** this Matrix face — a derived artistic work built on the vendor face's
  element structure (see Provenance).
- **In progress:** a fully-original Matrix face (`png2face.py matrix`, currently type 10 + 17 + our own
  green analog hands, no vendor art). Whether type 17 + hands alone renders live — without vendor digit
  elements — is the open question being tested on hardware (`matrix_face_v3_original.bin` on the phone).
  If it renders, the app's photo→face feature and a clean committable face both follow from it.
- **Answered 2026-10-11:** an original face with no vendor elements renders live as long as it carries the
  type-17 live background: `exercise_face.md` (types 4, 5, 10, 17, 19, 25 only) shows on the watch.
