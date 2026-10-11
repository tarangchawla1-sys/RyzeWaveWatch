# Exercise watch face (heart rate first)

`exercise_face_466x466.bin` (127,122 bytes): a face for use while exercising, asked for by Buzz on
2026-10-11 ("primary goal is just HEARTRATE for exercising"). The heart rate is the one big number, with the
digital time and the step count small, and nothing else. `exercise_face_preview.png` is the chooser thumbnail
(type 10), shown with sample values.

**Rendered on the watch, 2026-10-11 18:33.** Uploaded from the app (Settings → Watch face → picked the `.bin`
from Downloads); 528 sections in about 18 s, the watch acknowledged with `26 03 00`. Buzz: "it looks good".
Still to check on the wrist: whether the heart-rate number updates live, where a 2-digit reading sits (the row is
centred for 3 digits, steps for 5), and whether the watch keeps this face during a workout or switches to its own
workout screen.

## Original art only
Black background; glyphs drawn from Noto Sans Display Condensed ExtraBold (SIL OFL); the heart is drawn
geometrically. No vendor shapes, unlike the derived Matrix face.

## Elements (`tools/png2face.py parse captures/exercise_face_466x466.bin`)

| type | role | size | position | colour |
|---|---|---|---|---|
| 4, 5 | hour / minute number (shared strip) | 34x60 x14 | (156,62), (242,62) | light grey |
| 10 | chooser thumbnail (sample values 10:08, 142, 10456) | 466x466 | (0,0) | |
| 17 | live background: black, the colon, the heart + BPM, the STEPS label | 466x466 | (0,0) | |
| 19 | heart-rate number | 96x168 x14 | (89,138) | white |
| 25 | steps number | 28x46 x14 | (163,364) | light blue |

Each number element is a 14-frame glyph strip `- . / 0-9 :` (the order of the reference face's types 4 and 33
and of every vendor DialCustom template). All blobs use the run-length encoder (`rle_real`, run length up to
255, single-run tokens), the same token layout as the reference face's own digit strips.

## What this settles
- A face built **without any vendor element** renders live: types 4, 5, 10, 17, 19 and 25 only. The open
  question in `matrix_face.md` (does a face need the vendor's full element set?) is answered: no. It needs the
  type-17 live background.
- Heart rate (19) and steps (25) number elements render on this firmware; they had never been tried before.

## Rebuild
```
.venv/bin/python tools/png2face.py exercise --out captures/exercise_face_466x466.bin \
    --preview captures/exercise_face_preview.png
```
The build is deterministic: the rebuilt file is byte-identical to the one uploaded.
