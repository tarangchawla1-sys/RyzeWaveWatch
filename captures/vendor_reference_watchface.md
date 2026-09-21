# Vendor reference watch face

`vendor_reference_watchface_466x466.bin` (1,012,186 bytes, sha256
`59c3d1e364868ea67b0f1396875c930b5b0029e1dd35bee1e766dbb1a5984dfd`).

## What it is
A market watch face for the Ryze Wave, kept as a **format reference** for building watch-face upload in this app.
Captured 2026-09-21: Buzz opened the vendor Ryze Fit app's "Watch face market" on the Pixel and applied a face
(analog hands, digits offset to the right, predominantly orange). The vendor app downloaded it to
`/sdcard/Android/data/com.yc.ryzefit/files/D21094001.bin` and uploaded it to the watch; this is a byte copy of that
download.

**Copyright:** this face is the vendor's / the face designer's asset, not ours. It is here only as an
interoperability reference. Review before making this repo public; do not redistribute it as our own.

## Format (decoded from the header, unverified beyond the header)
Not encrypted or compressed (whole-file entropy ~5.5; raw bitmap data). Little-endian header:

| Offset | Bytes | Meaning |
|---|---|---|
| 0x00 | `71 DE 41 01` | version / magic (unconfirmed) |
| 0x04 | `C2 71 0F 00` | data size = 0x000F71C2 (≈ file size) |
| 0x08 | `3D DB E5 B6` | CRC32 of the payload (matches `com.yc.pedometer.onlinedial.Rgb` crc32 table) |
| 0x0C | `D2 01 D2 01` | width × height = 466 × 466 (this watch's screen) |
| 0x10 | … | flags / palette, then a list of element records |

Element records begin with a `26 00` marker and carry a position and an offset into the bitmap data; the
analog-hand elements carry `E9 00 E9 00` = 233, 233, the centre of a 466 px screen (the hand rotation point).

## Upload protocol (opcode 0x26 control, 0x27 data) — from the same capture
Control channel writes are `26 xx`; bulk data is `27 <section#16> <chunk>` (a separate write characteristic).

1. `26 01` — read the device dial config.
2. `26 02` — prepare; watch acks `26 02`.
3. `27 <section 0x0000..0x1067> <chunk>` — the ~4200 sections of the file.
4. The watch returns `26 03 04` every ~17 sections as "send more"; the app waits for it between batches.
5. `26 03 00` — finish; watch acks `26 03 00` ("send complete, success"), then the market `addWatch` bookkeeping.

Market list/download API is on `https://www.ute-tech.com.cn/ci-yc/index.php/api/client/` (`getOnlineDial…`,
`addWatch`, `issetWatch`). These commands are on the protected list ([[CLAUDE.md]] §safety): never sent to the watch
without Buzz's explicit go-ahead.
