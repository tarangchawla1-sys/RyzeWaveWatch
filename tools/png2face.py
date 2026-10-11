#!/usr/bin/env python3
"""png2face.py -- build and inspect Ryze Wave (GloryFit/UTE) watch-face .bin files.

The point of this tool is that the face build is *repeatable*: a PNG (or a
procedural design) in, a byte-exact .bin out, with the header, element
directory, per-element RLE and CRC laid out exactly the way the watch firmware
expects. It is the open-source counterpart to the vendor app's online-dial /
custom-dial builder, reverse-engineered from
``apk/jadx-out/sources/com/yc/pedometer/onlinedial/Rgb.java``
(``byteToRgbAarrayInfo`` = layout, ``picDataCompress``/``addHeadBeForeCompress``
= the row RLE, ``bmpToRgb565Byte``/``RGB888ToRGB565`` = pixel packing,
``uteDataCrc32`` = the CRC). Every claim below is verified byte-exact against
the captured vendor reference face (``captures/vendor_reference_watchface.md``):
the reference re-encodes byte-identically, its background RLE decodes to a clean
image, and the RLE round-trips at every size.

FILE FORMAT (little-endian):

  Header record (24 bytes, "WatchConfigInfo"):
    off len  field
    0   4    snNo         magic / SN (reference: 71 de 41 01)
    4   4    fileSize     = len(file) - 24   (everything after this record)
    8   4    fileCrc      = CRC32 of file[24:]   (standard poly; == zlib.crc32)
    12  2    pixelWidth
    14  2    pixelHeight
    16  1    screenType
    17  1    hasBg        1 if a full-screen background element is present
    18  1    isWatchValid reference: 0xFF
    19  5    reserved     reference: 02 0e ff ff ff

  Element directory: N x 24-byte records ("PicTypeConfigInfo"):
    off len  field
    0   2    type            element role (see TYPE_* / roles below)
    2   2    picWidth
    4   4    picStartAddress absolute file offset of this element's data blob
    8   2    picHeight
    10  2    x               placement / pivot X on the canvas
    12  2    y               placement / pivot Y
    14  2    animationTime
    16  1    animationCnt    frame count (1 = static)
    17  7    reserved
  Then a 2-byte 0x0000 terminator, then the data area. Each element's blob runs
  from its picStartAddress to the next distinct picStartAddress (blobs with the
  same address are shared, e.g. hour+minute digit strips). A blob is either raw
  RGB565 (w*h*2*cnt bytes) or row-RLE compressed.

  Element roles by type code (from the reference face):
    1,2,3    analog hour/minute/second hands (raw; firmware rotates about x,y;
             black = transparent)
    4,5      hour / minute number: 42x104 x14 glyph strips (compressed)
    10       466x466 theme-chooser thumbnail (compressed)
    15       256x40 x14 weekday strip (compressed)
    17       466x466 LIVE background, what the active face draws (compressed;
             verified on the wrist 2026-09-22, captures/matrix_face.md)
    19       heart-rate number, 25 steps number (vendor ConfigType; used by the
             'exercise' face, not in the reference)
    33,34    battery / percent digits (compressed)
    63..66   60x24 x14 date/day text (raw, shared)
  A number element is a 14-frame glyph strip "-./0123456789:" (reference types
  4 and 33, and every vendor DialCustom template): the firmware draws frame
  digit+3 for each digit, one glyph width apart, from the element's x,y.
  Raw vs compressed follows the firmware rule: raw when type in
  {1..3, 35..46, 52..70}, else RLE. This tool auto-detects on parse (blob size
  vs w*h*2*cnt) and, when building, RLE-compresses the background as the vendor
  does for THIS watch.

  Row RLE (per frame): [u32 bodyLen][h x u32 rowOffset][token data], all
  little-endian. rowOffset[k] is the byte offset (from the start of the row
  table) of row k's tokens. A token is [nRuns:u8][runLen:u8] then nRuns RGB565
  pixels; it expands to each of those pixels repeated runLen times. A frame's
  bytes are exactly w pixels per row. Multi-frame elements concatenate frames.

USAGE
    tools/png2face.py parse    FACE.bin
    tools/png2face.py verify   FACE.bin                  # re-encode == input?
    tools/png2face.py decodebg FACE.bin  OUT.png         # extract background
    tools/png2face.py build    --bg BG.png --out OUT.bin [--hands RRGGBB] [--raw]
    tools/png2face.py matrix   --out OUT.bin [--template REF.bin] [--seconds]
    tools/png2face.py fromtemplate --template REF.bin --bg BG.png --out OUT.bin \
                                   [--tint RRGGBB]
    tools/png2face.py exercise --out OUT.bin [--preview OUT.png]   # heart-rate face

Needs Pillow + numpy (present in the repo .venv): run as
    .venv/bin/python tools/png2face.py ...
"""
from __future__ import annotations

import argparse
import struct
import sys
import zlib
from dataclasses import dataclass, field
from typing import Dict, List, Optional

import numpy as np

try:
    from PIL import Image, ImageDraw, ImageFont
except ImportError:  # pragma: no cover - Pillow is in the repo venv
    Image = None  # type: ignore

CANVAS = 466
HEADER_MAGIC = bytes.fromhex("71de4101")
HEADER_RESERVED = bytes.fromhex("020effffff")
HEADER_SCREEN_TYPE = 0
HEADER_VALID = 0xFF

TYPE_HAND_HOUR, TYPE_HAND_MIN, TYPE_HAND_SEC = 1, 2, 3
TYPE_BACKGROUND = 10
TYPE_AOD = 17


def type_is_raw(t: int) -> bool:
    """Firmware rule: these type codes are stored raw, the rest are RLE."""
    return (1 <= t <= 3) or (35 <= t <= 46) or (52 <= t <= 70)


# --------------------------------------------------------------------------- #
# RGB565 packing (Rgb.bmpToRgb565Byte: big-endian pixel, standard 5-6-5)
# --------------------------------------------------------------------------- #
def rgb_to_565(rgb: np.ndarray) -> bytes:
    rgb = rgb.astype(np.uint16)
    v = ((rgb[:, :, 0] >> 3) << 11) | ((rgb[:, :, 1] >> 2) << 5) | (rgb[:, :, 2] >> 3)
    out = np.empty(v.shape + (2,), dtype=np.uint8)
    out[:, :, 0] = (v >> 8) & 0xFF
    out[:, :, 1] = v & 0xFF
    return out.tobytes()


def px565_to_rgb(px: bytes, w: int, h: int) -> np.ndarray:
    a = np.frombuffer(px[:w * h * 2], dtype=np.uint8).reshape(h, w, 2)
    v = (a[:, :, 0].astype(np.uint16) << 8) | a[:, :, 1]
    r = (((v >> 11) & 0x1F) * 255 // 31).astype(np.uint8)
    g = (((v >> 5) & 0x3F) * 255 // 63).astype(np.uint8)
    b = ((v & 0x1F) * 255 // 31).astype(np.uint8)
    return np.dstack([r, g, b])


def image_to_565(img, w: int, h: int) -> bytes:
    if img.size != (w, h):
        img = img.resize((w, h), Image.LANCZOS)
    return rgb_to_565(np.asarray(img.convert("RGB")))


# --------------------------------------------------------------------------- #
# row RLE -- faithful little-endian port of Rgb.picDataCompress and its inverse
# --------------------------------------------------------------------------- #
def _le4(n: int) -> bytes:
    return struct.pack("<I", n & 0xFFFFFFFF)


def rle_compress_frame(px: bytes, w: int, h: int) -> bytes:
    """One frame of RGB565 pixels -> [u32 len][row table][tokens]."""
    b = bytes([0x30, 0x10, (w >> 8) & 0xFF, w & 0xFF,
               (h >> 8) & 0xFF, h & 0xFF, 1, 0x1B]) + px      # addHeadBeForeCompress
    i6 = h * 4
    row_table = bytearray()
    comp = bytearray()
    for row in range(h):
        i9 = row * w * 2 + 8
        i10 = i11 = i12 = i13 = length = 0
        prev = b""
        while i12 < w:
            i14 = i9 + i13 * 2
            i15 = i9 + i12 * 2
            if b[i14] == b[i15] and b[i14 + 1] == b[i15 + 1] and i10 != 255:
                i10 += 1
                i12 += 1
            if i11 == 0:
                tok = bytes([1, i10, b[i14], b[i14 + 1]])
            elif i11 == i10 and (prev[0] & 255) < 255:
                tok = bytearray(prev)
                tok[0] = (tok[0] & 255) + 1
                tok += bytes([b[i14], b[i14 + 1]])
                tok = bytes(tok)
            else:
                comp += prev
                length += len(prev)
                tok = bytes([1, i10, b[i14], b[i14 + 1]])
            if i12 == w:
                comp += tok
                row_table += _le4(i6)
                length += len(tok)
                i6 += length
            i11 = i10
            prev = tok
            i13 = i12
            i10 = 0
    body = bytes(row_table) + bytes(comp)
    return _le4(len(body)) + body


def rle_decompress_frame(frame: bytes, w: int, h: int) -> tuple[bytes, int]:
    """[u32 len][row table][tokens] -> (RGB565 pixels, bytes consumed)."""
    total = struct.unpack("<I", frame[0:4])[0]
    body = frame[4:4 + total]
    offs = [struct.unpack("<I", body[i * 4:i * 4 + 4])[0] for i in range(h)]
    px = bytearray()
    for row in range(h):
        end = offs[row + 1] if row + 1 < h else len(body)
        pos = offs[row]
        produced = 0
        while produced < w and pos + 2 <= end:
            nruns, runlen = body[pos], body[pos + 1]
            pos += 2
            for _ in range(nruns):
                px += body[pos:pos + 2] * runlen
                pos += 2
                produced += runlen
        while produced < w:                       # defensive pad
            px += b"\x00\x00"
            produced += 1
    return bytes(px), 4 + total


def rle_compress(px: bytes, w: int, h: int, cnt: int = 1) -> bytes:
    """cnt frames of pixels (concatenated) -> concatenated compressed frames."""
    fsz = w * h * 2
    return b"".join(rle_compress_frame(px[i * fsz:(i + 1) * fsz], w, h)
                    for i in range(cnt))


def rle_decompress(blob: bytes, w: int, h: int, cnt: int = 1) -> bytes:
    out = bytearray()
    off = 0
    for _ in range(cnt):
        frame_px, used = rle_decompress_frame(blob[off:], w, h)
        out += frame_px
        off += used
    return bytes(out)


def rle_real_frame(px: bytes, w: int, h: int) -> bytes:
    """Proper run-length encoder (run length up to 255) in the same token grammar the firmware
    decodes (the market faces use it). Unlike the vendor app's picDataCompress — which always emits
    run length 1 and so bloats — this collapses long identical runs, so a mostly-black frame becomes
    a few KB. Needed for multi-frame elements (an animation) that would otherwise blow the size limit.
    Token: [nRuns=1][runLen][pixel]; frame: [u32 len][h*u32 row offsets][tokens], little-endian."""
    rows: List[bytes] = []
    for row in range(h):
        base = row * w * 2
        rd = bytearray()
        x = 0
        while x < w:
            pix = px[base + x * 2:base + x * 2 + 2]
            run = 1
            while x + run < w and run < 255 and px[base + (x + run) * 2:base + (x + run) * 2 + 2] == pix:
                run += 1
            rd += bytes([1, run]) + pix
            x += run
        rows.append(bytes(rd))
    table = bytearray()
    off = h * 4
    for rd in rows:
        table += struct.pack("<I", off)
        off += len(rd)
    body = bytes(table) + b"".join(rows)
    return struct.pack("<I", len(body)) + body


def rle_real(px: bytes, w: int, h: int, cnt: int = 1) -> bytes:
    fsz = w * h * 2
    return b"".join(rle_real_frame(px[i * fsz:(i + 1) * fsz], w, h) for i in range(cnt))


# --------------------------------------------------------------------------- #
# model
# --------------------------------------------------------------------------- #
@dataclass
class Element:
    type: int
    width: int
    height: int
    x: int
    y: int
    data: bytes                       # on-disk blob (raw or RLE), opaque
    anim_time: int = 0
    anim_cnt: int = 1
    reserved: bytes = b"\x00" * 7
    start: int = 0

    def raw_size(self) -> int:
        return self.width * self.height * 2 * self.anim_cnt

    def is_raw(self) -> bool:
        return len(self.data) == self.raw_size()


@dataclass
class Face:
    width: int = CANVAS
    height: int = CANVAS
    magic: bytes = HEADER_MAGIC
    screen_type: int = HEADER_SCREEN_TYPE
    valid: int = HEADER_VALID
    reserved: bytes = HEADER_RESERVED
    elements: List[Element] = field(default_factory=list)

    def has_bg(self) -> int:
        return 1 if any(e.type == TYPE_BACKGROUND for e in self.elements) else 0

    def encode(self) -> bytes:
        n = len(self.elements)
        offset = (n + 1) * 24 + 2                  # header + N records + 0x0000
        at: Dict[bytes, int] = {}
        blobs: List[bytes] = []
        for e in self.elements:
            if e.data in at:                       # share identical blobs
                e.start = at[e.data]
            else:
                e.start = offset
                at[e.data] = offset
                blobs.append(e.data)
                offset += len(e.data)
        directory = bytearray()
        for e in self.elements:
            rec = struct.pack("<HHIHHHHB", e.type, e.width, e.start, e.height,
                              e.x, e.y, e.anim_time, e.anim_cnt)
            rec += e.reserved[:7].ljust(7, b"\x00")
            directory += rec
        directory += b"\x00\x00"
        payload = bytes(directory) + b"".join(blobs)
        crc = zlib.crc32(payload) & 0xFFFFFFFF
        header = (self.magic[:4].ljust(4, b"\x00")
                  + struct.pack("<II", len(payload), crc)
                  + struct.pack("<HH", self.width, self.height)
                  + bytes([self.screen_type, self.has_bg(), self.valid])
                  + self.reserved[:5].ljust(5, b"\x00"))
        return header + payload


def parse(data: bytes) -> Face:
    h = data[:24]
    w, ht = struct.unpack("<HH", h[12:16])
    count = 1
    while True:
        off = count * 24
        rec = data[off:off + 24]
        if len(rec) < 24:
            break
        if ((rec[0] << 8) | rec[1]) == 0 and count > 1:
            break
        count += 1
        if count > 4096:
            raise ValueError("no directory terminator")
    dirs = []
    for i in range(1, count):
        r = data[i * 24:i * 24 + 24]
        typ, pw, ps, ph, x, y, at = struct.unpack("<HHIHHHH", r[0:16])
        dirs.append((typ, pw, ps, ph, x, y, at, r[16], r[17:24]))
    starts = sorted({d[2] for d in dirs})
    nxt = {a: b for a, b in zip(starts, starts[1:] + [len(data)])}
    els = [Element(typ, pw, ph, x, y, data[ps:nxt[ps]], anim_time=at,
                   anim_cnt=cnt, reserved=res, start=ps)
           for (typ, pw, ps, ph, x, y, at, cnt, res) in dirs]
    f = Face(width=w, height=ht, magic=h[0:4], screen_type=h[16],
             valid=h[18], reserved=h[19:24], elements=els)
    f._stored_crc = struct.unpack("<I", h[8:12])[0]      # type: ignore[attr-defined]
    f._stored_size = struct.unpack("<I", h[4:8])[0]      # type: ignore[attr-defined]
    return f


# --------------------------------------------------------------------------- #
# procedural art (original)
# --------------------------------------------------------------------------- #
GREEN_HEAD = (200, 255, 200)
GREEN_BRIGHT = (0, 255, 70)
GREEN_MID = (0, 200, 60)
GREEN_DIM = (0, 90, 30)


def _mono_font(size: int):
    for name in ("DejaVuSansMono-Bold.ttf", "DejaVuSansMono.ttf"):
        try:
            return ImageFont.truetype(name, size)
        except Exception:
            pass
    return ImageFont.load_default()


def matrix_background(seed: int = 1):
    rng = np.random.default_rng(seed)
    img = Image.new("RGB", (CANVAS, CANVAS), (0, 0, 0))
    draw = ImageDraw.Draw(img)
    glyphs = "0123456789ABCDEF<>|/\\#*+=:."
    cell = 15
    font = _mono_font(cell + 3)
    for c in range(CANVAS // cell):
        x = c * cell + 1
        head = int(rng.integers(-CANVAS // cell, CANVAS // cell))
        length = int(rng.integers(6, 22))
        for r in range(CANVAS // cell + 1):
            d = head - r
            if d < 0 or d > length:
                continue
            if d == 0:
                col = GREEN_HEAD
            elif d < 3:
                col = GREEN_BRIGHT
            elif d < length * 0.6:
                col = GREEN_MID
            else:
                col = GREEN_DIM
            draw.text((x, r * cell), glyphs[int(rng.integers(0, len(glyphs)))],
                      font=font, fill=col)
    yy, xx = np.mgrid[0:CANVAS, 0:CANVAS]
    rad = np.sqrt((xx - CANVAS / 2) ** 2 + (yy - CANVAS / 2) ** 2)
    mask = np.clip(1.0 - np.maximum(0, rad - CANVAS * 0.44) / (CANVAS * 0.10), 0, 1)
    return Image.fromarray((np.asarray(img).astype(np.float32)
                            * mask[:, :, None]).astype(np.uint8), "RGB")


def hand_bitmap(width: int, length: int, colour, taper: float = 0.4, tail: int = 26):
    img = Image.new("RGB", (width, length), (0, 0, 0))
    draw = ImageDraw.Draw(img)
    cx = width / 2.0
    pivot_y = length - tail
    tip_w = max(1.0, width * taper)
    draw.polygon([(1, pivot_y), (width - 1, pivot_y),
                  (cx + tip_w / 2, 2), (cx - tip_w / 2, 2)], fill=colour)
    draw.line([(cx, pivot_y), (cx, length - 2)], fill=colour, width=max(2, width // 5))
    return rgb_to_565(np.asarray(img))


def tint_565(data: bytes, colour) -> bytes:
    """Recolour opaque RGB565 toward `colour` keeping luminance; black stays black."""
    a = np.frombuffer(data, dtype=np.uint8).reshape(-1, 2)
    v = (a[:, 0].astype(np.uint16) << 8) | a[:, 1]
    r = ((v >> 11) & 0x1F) / 31.0
    g = ((v >> 5) & 0x3F) / 63.0
    b = (v & 0x1F) / 31.0
    lum = 0.299 * r + 0.587 * g + 0.114 * b
    cr, cg, cb = (c / 255.0 for c in colour)
    R = np.clip(lum * cr * 31, 0, 31).astype(np.uint16)
    G = np.clip(lum * cg * 63, 0, 63).astype(np.uint16)
    B = np.clip(lum * cb * 31, 0, 31).astype(np.uint16)
    nv = np.where(v != 0, (R << 11) | (G << 5) | B, 0).astype(np.uint16)
    out = np.empty((nv.size, 2), dtype=np.uint8)
    out[:, 0] = (nv >> 8) & 0xFF
    out[:, 1] = nv & 0xFF
    return out.tobytes()


def recolour_element(e: Element, colour) -> bytes:
    """Return a green-tinted blob for an element, matching its raw/compressed form."""
    if e.is_raw():
        return tint_565(e.data, colour)
    px = rle_decompress(e.data, e.width, e.height, e.anim_cnt)
    return rle_compress(tint_565(px, colour), e.width, e.height, e.anim_cnt)


# --------------------------------------------------------------------------- #
# builders
# --------------------------------------------------------------------------- #
def background_element(img, compress: bool) -> Element:
    px = image_to_565(img, CANVAS, CANVAS)
    data = rle_compress(px, CANVAS, CANVAS, 1) if compress else px
    return Element(TYPE_BACKGROUND, CANVAS, CANVAS, 0, 0, data)


def build_matrix_face(seconds: bool, template: Optional[Face]) -> Face:
    bg_img = matrix_background()
    if template is not None:
        els: List[Element] = []
        for e in template.elements:
            if e.type in (TYPE_BACKGROUND, TYPE_AOD):
                els.append(background_element(bg_img, compress=not e.is_raw())
                           ._replace_type(e.type))
            else:
                els.append(Element(e.type, e.width, e.height, e.x, e.y,
                                   recolour_element(e, GREEN_BRIGHT),
                                   anim_time=e.anim_time, anim_cnt=e.anim_cnt,
                                   reserved=e.reserved))
        return Face(width=template.width, height=template.height, elements=els)
    # original: matrix background as BOTH the chooser thumbnail (type 10) and the live background
    # (type 17), plus original green analog hands (lengths ~ the reference face, kept within the
    # 233 px radius so they don't overshoot the round screen).
    c = CANVAS // 2
    els = [background_element(bg_img, compress=True),
           background_element(bg_img, compress=True)._replace_type(TYPE_AOD),
           Element(TYPE_HAND_HOUR, 24, 176, c, c, hand_bitmap(24, 176, GREEN_MID)),
           Element(TYPE_HAND_MIN, 18, 218, c, c, hand_bitmap(18, 218, GREEN_BRIGHT))]
    if seconds:
        els.append(Element(TYPE_HAND_SEC, 6, 250, c, c,
                           hand_bitmap(6, 250, GREEN_HEAD, taper=0.9)))
    return Face(elements=els)


# small helper so background_element can be reused for the AOD slot
def _replace_type(self: Element, t: int) -> Element:
    self.type = t
    return self
Element._replace_type = _replace_type      # type: ignore[attr-defined]


def build_anim_test(template: Face, frames: int, ms: int, square: int) -> Face:
    """A probe face for the 'do element frames auto-play on animationTime?' question. Clones
    [template] so it renders, and replaces the live background (type 17) with an N-frame element whose
    frames step a bright-green square around the screen (a DVD-bounce path); type 10 becomes frame 0.
    animationTime is set to [ms]. If the firmware auto-plays frames, the square moves; if not, it sits
    at frame 0. Uses the proper run-length encoder so N full-screen frames stay small."""
    x, y, vx, vy = 40.0, 70.0, 13.0, 9.0
    frame_blobs: List[bytes] = []
    for _ in range(frames):
        img = np.zeros((CANVAS, CANVAS, 3), dtype=np.uint8)
        xi, yi = int(round(x)), int(round(y))
        img[yi:yi + square, xi:xi + square] = (0, 255, 70)
        frame_blobs.append(rle_real_frame(rgb_to_565(img), CANVAS, CANVAS))
        x += vx; y += vy
        if x < 0 or x + square > CANVAS:
            vx = -vx; x += 2 * vx
        if y < 0 or y + square > CANVAS:
            vy = -vy; y += 2 * vy
    anim = b"".join(frame_blobs)
    els: List[Element] = []
    for e in template.elements:
        if e.type == TYPE_AOD:
            els.append(Element(TYPE_AOD, CANVAS, CANVAS, 0, 0, anim, anim_time=ms, anim_cnt=frames))
        elif e.type == TYPE_BACKGROUND:
            els.append(Element(TYPE_BACKGROUND, CANVAS, CANVAS, 0, 0, frame_blobs[0]))
        else:
            els.append(e)
    return Face(width=template.width, height=template.height, elements=els)


# --------------------------------------------------------------------------- #
# exercise face: heart rate first (Buzz, 2026-10-11)
# --------------------------------------------------------------------------- #
# For use while exercising: the heart rate as the one big number, the digital time and the step
# count small, nothing else. Original art only (no vendor shapes): black background, glyphs drawn
# from Noto Sans Display Condensed ExtraBold (SIL OFL). The firmware fills in the values itself.
TYPE_HOUR_NUM, TYPE_MIN_NUM = 4, 5
TYPE_HR_NUM = 19
TYPE_STEPS_NUM = 25
GLYPHS = "-./0123456789:"
EX_FONT = "/usr/share/fonts/truetype/noto/NotoSansDisplay-CondensedExtraBold.ttf"
EX_LABEL_FONT = "/usr/share/fonts/truetype/noto/NotoSansDisplay-CondensedBold.ttf"
EX_WHITE, EX_TIME_COLOUR, EX_STEPS, EX_LABEL, EX_HEART = (255, 255, 255), (205, 205, 205), (90, 200, 255), (150, 150, 150), (255, 45, 45)
# glyph cell (w, h), top y, and how many digits the row is centred for
EX_TIME = dict(cell=(34, 60), y=62, digits=4)
EX_HR = dict(cell=(96, 168), y=138, digits=3)
EX_STEPS_ROW = dict(cell=(28, 46), y=364, digits=5)
EX_COLON_W = 18


def _fit_font(path: str, cell_w: int, cell_h: int, pad: int):
    """The largest size at which every digit fits the cell with [pad] to spare."""
    size = cell_h * 2
    while size > 6:
        f = ImageFont.truetype(path, size)
        boxes = [f.getbbox(c) for c in "0123456789"]
        if max(b[2] - b[0] for b in boxes) <= cell_w - 2 * pad and max(b[3] - b[1] for b in boxes) <= cell_h - 2 * pad:
            return f
        size -= 1
    return ImageFont.truetype(path, 6)


def glyph_strip(cell_w: int, cell_h: int, colour, path: str = EX_FONT, pad: int = 2):
    """The 14 frames of a number element, each glyph centred in its cell on a shared baseline."""
    f = _fit_font(path, cell_w, cell_h, pad)
    b0 = f.getbbox("0")
    dy = (cell_h - (b0[3] - b0[1])) // 2 - b0[1]
    frames = []
    for ch in GLYPHS:
        im = Image.new("RGB", (cell_w, cell_h), (0, 0, 0))
        bb = f.getbbox(ch)
        ImageDraw.Draw(im).text(((cell_w - (bb[2] - bb[0])) // 2 - bb[0], dy), ch, font=f, fill=colour)
        frames.append(im)
    return frames


def strip_element(t: int, x: int, y: int, frames) -> Element:
    w, h = frames[0].size
    px = b"".join(rgb_to_565(np.asarray(im)) for im in frames)
    return Element(t, w, h, x, y, rle_real(px, w, h, len(frames)), anim_cnt=len(frames))


def _row_x(row: dict, extra: int = 0) -> int:
    return CANVAS // 2 - (row["cell"][0] * row["digits"] + extra) // 2


def _heart(draw, cx: int, cy: int, size: int, colour) -> None:
    r = size // 4
    draw.ellipse((cx - 2 * r, cy - r, cx, cy + r), fill=colour)
    draw.ellipse((cx, cy - r, cx + 2 * r, cy + r), fill=colour)
    draw.polygon([(cx - 2 * r + 1, cy + r // 3), (cx + 2 * r - 1, cy + r // 3), (cx, cy + 2 * r + r // 2)], fill=colour)


def build_exercise_face():
    """Returns (face, preview image). Elements in type order, like the reference face."""
    tw, th = EX_TIME["cell"]
    hour_x = _row_x(EX_TIME, EX_COLON_W)
    min_x = hour_x + 2 * tw + EX_COLON_W
    hr_x, steps_x = _row_x(EX_HR), _row_x(EX_STEPS_ROW)

    time_frames = glyph_strip(tw, th, EX_TIME_COLOUR)
    hr_frames = glyph_strip(*EX_HR["cell"], EX_WHITE)
    steps_frames = glyph_strip(*EX_STEPS_ROW["cell"], EX_STEPS)

    # live background: black, plus the static parts (the colon, the heart + BPM, the STEPS label)
    bg = Image.new("RGB", (CANVAS, CANVAS), (0, 0, 0))
    d = ImageDraw.Draw(bg)
    colon = time_frames[GLYPHS.index(":")]
    bg.paste(colon.crop(((tw - EX_COLON_W) // 2, 0, (tw + EX_COLON_W) // 2, th)), (hour_x + 2 * tw, EX_TIME["y"]))
    label = ImageFont.truetype(EX_LABEL_FONT, 28)
    lb = label.getbbox("BPM")
    heart, gap = 26, 10
    total = heart + gap + (lb[2] - lb[0])
    lx = CANVAS // 2 - total // 2
    ly = EX_HR["y"] + EX_HR["cell"][1] + 14
    _heart(d, lx + heart // 2, ly + heart // 3, heart, EX_HEART)
    d.text((lx + heart + gap - lb[0], ly - lb[1]), "BPM", font=label, fill=EX_LABEL)
    small = ImageFont.truetype(EX_LABEL_FONT, 20)
    sb = small.getbbox("STEPS")
    d.text((CANVAS // 2 - (sb[2] - sb[0]) // 2 - sb[0], EX_STEPS_ROW["y"] + EX_STEPS_ROW["cell"][1] + 6 - sb[1]),
           "STEPS", font=small, fill=EX_LABEL)

    # chooser thumbnail: the same face with sample values drawn in
    preview = bg.copy()
    def put(frames, x, y, text):
        for i, ch in enumerate(text):
            preview.paste(frames[GLYPHS.index(ch)], (x + i * frames[0].width, y))
    put(time_frames, hour_x, EX_TIME["y"], "10")
    put(time_frames, min_x, EX_TIME["y"], "08")
    put(hr_frames, hr_x, EX_HR["y"], "142")
    put(steps_frames, steps_x, EX_STEPS_ROW["y"], "10456")

    els = [
        strip_element(TYPE_HOUR_NUM, hour_x, EX_TIME["y"], time_frames),
        strip_element(TYPE_MIN_NUM, min_x, EX_TIME["y"], time_frames),
        Element(TYPE_BACKGROUND, CANVAS, CANVAS, 0, 0, rle_real(image_to_565(preview, CANVAS, CANVAS), CANVAS, CANVAS)),
        Element(TYPE_AOD, CANVAS, CANVAS, 0, 0, rle_real(image_to_565(bg, CANVAS, CANVAS), CANVAS, CANVAS)),
        strip_element(TYPE_HR_NUM, hr_x, EX_HR["y"], hr_frames),
        strip_element(TYPE_STEPS_NUM, steps_x, EX_STEPS_ROW["y"], steps_frames),
    ]
    return Face(elements=els), preview


# --------------------------------------------------------------------------- #
# CLI
# --------------------------------------------------------------------------- #
def cmd_parse(args) -> int:
    data = open(args.face, "rb").read()
    f = parse(data)
    calc = zlib.crc32(data[24:]) & 0xFFFFFFFF
    stored = getattr(f, "_stored_crc", 0)
    print(f"file        {args.face}  ({len(data)} bytes)")
    print(f"magic       {f.magic.hex()}   canvas {f.width}x{f.height}   "
          f"screenType={f.screen_type} hasBg={f.has_bg()} valid=0x{f.valid:02X}")
    print(f"fileSize    {getattr(f, '_stored_size', 0)}  (len-24={len(data) - 24})")
    print(f"fileCrc     0x{stored:08X}  (calc 0x{calc:08X} "
          f"{'OK' if stored == calc else 'MISMATCH'})")
    print(f"elements    {len(f.elements)}")
    for i, e in enumerate(f.elements, 1):
        kind = "raw" if e.is_raw() else f"rle({e.raw_size()}->{len(e.data)})"
        print(f"  {i:2d} type={e.type:5d}  {e.width:3d}x{e.height:3d}  "
              f"pos=({e.x},{e.y})  start=0x{e.start:06X}  cnt={e.anim_cnt:2d}  "
              f"{len(e.data):7d}B {kind}")
    return 0


def cmd_verify(args) -> int:
    data = open(args.face, "rb").read()
    re = parse(data).encode()
    ok = re == data
    print(f"round-trip re-encode: {'BYTE-EXACT' if ok else 'DIFFERS'} "
          f"({len(re)} vs {len(data)} bytes)")
    if not ok:
        n = min(len(re), len(data))
        d = next((i for i in range(n) if re[i] != data[i]), n)
        print(f"  first difference at offset {d} (0x{d:X})")
    return 0 if ok else 1


def cmd_decodebg(args) -> int:
    f = parse(open(args.face, "rb").read())
    bg = next((e for e in f.elements if e.type == TYPE_BACKGROUND), None)
    if bg is None:
        print("no type-10 background element", file=sys.stderr)
        return 1
    px = bg.data if bg.is_raw() else rle_decompress(bg.data, bg.width, bg.height, bg.anim_cnt)
    Image.fromarray(px565_to_rgb(px, bg.width, bg.height), "RGB").save(args.out)
    print(f"wrote {args.out}  ({bg.width}x{bg.height})")
    return 0


def _write(face: Face, out: str) -> int:
    blob = face.encode()
    open(out, "wb").write(blob)
    stored = struct.unpack("<I", blob[8:12])[0]
    calc = zlib.crc32(blob[24:]) & 0xFFFFFFFF
    parse(blob)                                    # self-check parses
    print(f"wrote {out}  ({len(blob)} bytes, {len(face.elements)} elements, "
          f"crc 0x{calc:08X} {'OK' if calc == stored else 'BAD'})")
    return 0


def _rgb(s: Optional[str], default):
    if not s:
        return default
    s = s.lstrip("#")
    return tuple(int(s[i:i + 2], 16) for i in (0, 2, 4))


def cmd_build(args) -> int:
    img = Image.open(args.bg)
    els = [background_element(img, compress=not args.raw)]
    if args.hands is not None:
        c = CANVAS // 2
        col = _rgb(args.hands, GREEN_BRIGHT)
        els.append(Element(TYPE_HAND_HOUR, 24, 300, c, c, hand_bitmap(24, 300, col)))
        els.append(Element(TYPE_HAND_MIN, 18, 420, c, c, hand_bitmap(18, 420, col)))
    return _write(Face(elements=els), args.out)


def cmd_matrix(args) -> int:
    tmpl = parse(open(args.template, "rb").read()) if args.template else None
    return _write(build_matrix_face(args.seconds, tmpl), args.out)


def cmd_fromtemplate(args) -> int:
    tmpl = parse(open(args.template, "rb").read())
    img = Image.open(args.bg)
    tint = _rgb(args.tint, None)
    els: List[Element] = []
    for e in tmpl.elements:
        if e.type in (TYPE_BACKGROUND, TYPE_AOD):
            els.append(background_element(img, compress=not e.is_raw())._replace_type(e.type))
        elif tint:
            els.append(Element(e.type, e.width, e.height, e.x, e.y,
                               recolour_element(e, tint), anim_time=e.anim_time,
                               anim_cnt=e.anim_cnt, reserved=e.reserved))
        else:
            els.append(e)
    return _write(Face(width=tmpl.width, height=tmpl.height, elements=els), args.out)


def cmd_testanim(args) -> int:
    tmpl = parse(open(args.template, "rb").read())
    face = build_anim_test(tmpl, args.frames, args.ms, args.square)
    rc = _write(face, args.out)
    # sanity: frame 0 must round-trip through the decoder
    bg = next(e for e in face.elements if e.type == TYPE_BACKGROUND)
    rle_decompress(bg.data, CANVAS, CANVAS, 1)
    print(f"  animation: {args.frames} frames, animationTime={args.ms}, {args.square}px square")
    return rc


def cmd_exercise(args) -> int:
    face, preview = build_exercise_face()
    rc = _write(face, args.out)
    for e in face.elements:                        # every blob must decode back
        rle_decompress(e.data, e.width, e.height, e.anim_cnt)
    if args.preview:
        preview.save(args.preview)
        print(f"preview  {args.preview}")
    return rc


def main(argv: List[str]) -> int:
    ap = argparse.ArgumentParser(
        description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    sub = ap.add_subparsers(dest="cmd", required=True)

    p = sub.add_parser("parse", help="dump a face's structure")
    p.add_argument("face"); p.set_defaults(fn=cmd_parse)

    p = sub.add_parser("verify", help="check round-trip re-encode is byte-exact")
    p.add_argument("face"); p.set_defaults(fn=cmd_verify)

    p = sub.add_parser("decodebg", help="extract the background to a PNG")
    p.add_argument("face"); p.add_argument("out"); p.set_defaults(fn=cmd_decodebg)

    p = sub.add_parser("build", help="background PNG -> photo dial")
    p.add_argument("--bg", required=True); p.add_argument("--out", required=True)
    p.add_argument("--hands", nargs="?", const="00ff46",
                   help="add green analog hands (optional RRGGBB)")
    p.add_argument("--raw", action="store_true", help="store background uncompressed")
    p.set_defaults(fn=cmd_build)

    p = sub.add_parser("matrix", help="generate a Matrix-themed face (original art)")
    p.add_argument("--out", required=True)
    p.add_argument("--seconds", action="store_true", help="add a second hand")
    p.add_argument("--template", help="clone a known-good face's overlays and recolour"
                                       " them green (output embeds its art; keep out of git)")
    p.set_defaults(fn=cmd_matrix)

    p = sub.add_parser("fromtemplate",
                       help="clone a face, swap background PNG, optionally recolour")
    p.add_argument("--template", required=True); p.add_argument("--bg", required=True)
    p.add_argument("--out", required=True); p.add_argument("--tint", help="recolour overlays -> RRGGBB")
    p.set_defaults(fn=cmd_fromtemplate)

    p = sub.add_parser("testanim",
                       help="probe face: bouncing square on the type-17 layer to test animationTime")
    p.add_argument("--template", required=True, help="a known-good face to clone so it renders")
    p.add_argument("--out", required=True)
    p.add_argument("--frames", type=int, default=48)
    p.add_argument("--ms", type=int, default=100, help="animationTime value (unit unknown; tune later)")
    p.add_argument("--square", type=int, default=56)
    p.set_defaults(fn=cmd_testanim)

    p = sub.add_parser("exercise", help="heart-rate face for exercising: big HR, small time + steps")
    p.add_argument("--out", required=True); p.add_argument("--preview", help="also save a PNG preview")
    p.set_defaults(fn=cmd_exercise)

    args = ap.parse_args(argv)
    if Image is None:
        print("Pillow is required: run with .venv/bin/python", file=sys.stderr)
        return 2
    return args.fn(args)


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
