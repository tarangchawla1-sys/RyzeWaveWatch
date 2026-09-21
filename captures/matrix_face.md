# Matrix watch face

`matrix_face_466x466.bin` (966,722 bytes) — a "The Matrix" themed face for the Ryze Wave: black
background with bright-green "digital rain", green analog hands and green digital time/date/battery.
**Confirmed rendering on real hardware, 2026-09-22** (see `matrix_face_v2_watch.gif`).

## Provenance — reads on the vendor face
This file is **derived from the vendor reference face** (`vendor_reference_watchface.md`): it clones
that face's full element set and swaps the two 466×466 background layers for the Matrix rain, then
recolours the digit, date and hand elements green. It therefore **reuses the vendor's element shapes**
(recoloured); it is not original art. It is committed here at the repo owner's explicit direction.
The from-scratch, no-vendor-art version is the next step (see Status).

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
- **Working & committed:** this template-derived Matrix face (vendor-derived shapes, recoloured green).
- **In progress:** a fully-original Matrix face (`png2face.py matrix`, currently type 10 + 17 + our own
  green analog hands, no vendor art). Whether type 17 + hands alone renders live — without vendor digit
  elements — is the open question being tested on hardware (`matrix_face_v3_original.bin` on the phone).
  If it renders, the app's photo→face feature and a clean committable face both follow from it.
