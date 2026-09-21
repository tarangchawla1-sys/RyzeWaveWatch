package au.buzz.ryzewave.protocol

import java.io.ByteArrayOutputStream
import java.util.zip.CRC32

/**
 * Builds a valid Ryze Wave watch-face `.bin` in memory from pixel data, so the app can turn a
 * plain photo (PNG/JPG/GIF) into a dial the watch accepts. This is a straight port of the
 * reverse-engineered, byte-exact-validated builder in `tools/png2face.py`; see that file and
 * `captures/vendor_reference_watchface.md` for the format. The output always passes
 * [Protocol.watchFaceError], which is what keeps a bad file from hanging the watch at "0% Updating…".
 *
 * Pure JVM (no Android types) so it is unit-tested directly; the Android layer decodes the image to
 * an ARGB `IntArray` and renders any overlay (clock hands) with a Canvas, then calls in here.
 */
object WatchFaceBuilder {

    const val SCREEN = 466

    // element type codes (see the reference face)
    const val TYPE_BACKGROUND = 10       // theme-chooser thumbnail layer
    const val TYPE_AOD = 17              // live background layer (what the active face draws)
    const val TYPE_HAND_HOUR = 1
    const val TYPE_HAND_MIN = 2
    const val TYPE_HAND_SEC = 3

    /** One element: its role, geometry and on-disk blob (raw RGB565, or RLE for the background). */
    class Element(
        val type: Int,
        val width: Int,
        val height: Int,
        val x: Int,
        val y: Int,
        val data: ByteArray,
        val animCnt: Int = 1,
    )

    /** ARGB pixels (row-major, length w*h) -> big-endian RGB565 bytes, matching Rgb.bmpToRgb565Byte. */
    fun packRgb565(argb: IntArray, width: Int, height: Int): ByteArray {
        val out = ByteArray(width * height * 2)
        var j = 0
        for (i in 0 until width * height) {
            val p = argb[i]
            val r = (p ushr 19) and 0x1F      // top 5 bits of red
            val g = (p ushr 10) and 0x3F      // top 6 bits of green
            val b = (p ushr 3) and 0x1F       // top 5 bits of blue
            val v = (r shl 11) or (g shl 5) or b
            out[j++] = ((v ushr 8) and 0xFF).toByte()
            out[j++] = (v and 0xFF).toByte()
        }
        return out
    }

    private fun le4(n: Int): ByteArray = byteArrayOf(
        (n and 0xFF).toByte(), ((n ushr 8) and 0xFF).toByte(),
        ((n ushr 16) and 0xFF).toByte(), ((n ushr 24) and 0xFF).toByte(),
    )

    /**
     * Compress one frame of RGB565 pixels with the vendor row-RLE (Rgb.picDataCompress): the watch
     * expects the background element compressed. Output is `[u32 len][h*u32 row offsets][tokens]`,
     * a token being `[nRuns][runLen]` then nRuns pixels, each repeated runLen times. Little-endian.
     */
    fun rleCompressFrame(px: ByteArray, width: Int, height: Int): ByteArray {
        val b = ByteArray(8 + px.size)             // 8-byte head + pixels (head carries w/h only)
        b[0] = 0x30; b[1] = 0x10
        b[2] = ((width ushr 8) and 0xFF).toByte(); b[3] = (width and 0xFF).toByte()
        b[4] = ((height ushr 8) and 0xFF).toByte(); b[5] = (height and 0xFF).toByte()
        b[6] = 1; b[7] = 0x1B
        System.arraycopy(px, 0, b, 8, px.size)
        var i6 = height * 4
        val rowTable = ByteArrayOutputStream()
        val comp = ByteArrayOutputStream()
        for (row in 0 until height) {
            val i9 = row * width * 2 + 8
            var i10 = 0; var i11 = 0; var i12 = 0; var i13 = 0; var length = 0
            var prev = ByteArray(0)
            while (i12 < width) {
                val i14 = i9 + i13 * 2
                val i15 = i9 + i12 * 2
                if (b[i14] == b[i15] && b[i14 + 1] == b[i15 + 1] && i10 != 255) {
                    i10++; i12++
                }
                val tok: ByteArray
                if (i11 == 0) {
                    tok = byteArrayOf(1, i10.toByte(), b[i14], b[i14 + 1])
                } else if (i11 == i10 && (prev[0].toInt() and 0xFF) < 255) {
                    tok = ByteArray(prev.size + 2)
                    System.arraycopy(prev, 0, tok, 0, prev.size)
                    tok[0] = ((prev[0].toInt() and 0xFF) + 1).toByte()
                    tok[prev.size] = b[i14]; tok[prev.size + 1] = b[i14 + 1]
                } else {
                    comp.write(prev); length += prev.size
                    tok = byteArrayOf(1, i10.toByte(), b[i14], b[i14 + 1])
                }
                if (i12 == width) {
                    comp.write(tok)
                    rowTable.write(le4(i6))
                    length += tok.size
                    i6 += length
                }
                i11 = i10; prev = tok; i13 = i12; i10 = 0
            }
        }
        val body = rowTable.toByteArray() + comp.toByteArray()
        return le4(body.size) + body
    }

    /** Assemble a face file from [elements]: 24-byte header, 24-byte directory records, 0x0000, data. */
    fun assemble(width: Int, height: Int, elements: List<Element>): ByteArray {
        var offset = (elements.size + 1) * 24 + 2
        val at = HashMap<String, Int>()
        val blobs = ArrayList<ByteArray>()
        val starts = IntArray(elements.size)
        elements.forEachIndexed { i, e ->
            val key = e.data.contentToString()
            val shared = at[key]
            if (shared != null) {
                starts[i] = shared
            } else {
                starts[i] = offset
                at[key] = offset
                blobs.add(e.data)
                offset += e.data.size
            }
        }
        val dir = ByteArrayOutputStream()
        elements.forEachIndexed { i, e ->
            dir.write(le2(e.type)); dir.write(le2(e.width)); dir.write(le4(starts[i]))
            dir.write(le2(e.height)); dir.write(le2(e.x)); dir.write(le2(e.y))
            dir.write(le2(0)); dir.write(e.animCnt and 0xFF); dir.write(ByteArray(7))
        }
        dir.write(byteArrayOf(0, 0))                         // directory terminator
        val payload = ByteArrayOutputStream()
        payload.write(dir.toByteArray())
        blobs.forEach { payload.write(it) }
        val payloadBytes = payload.toByteArray()
        val crc = CRC32().apply { update(payloadBytes) }.value

        val hasBg = if (elements.any { it.type == TYPE_BACKGROUND }) 1 else 0
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x71, 0xDE.toByte(), 0x41, 0x01))     // magic / snNo
        out.write(le4(payloadBytes.size))                          // fileSize = len - 24
        out.write(le4(crc.toInt()))                               // fileCrc
        out.write(le2(width)); out.write(le2(height))
        out.write(0)                                             // screenType
        out.write(hasBg)
        out.write(0xFF)                                         // isWatchValid
        out.write(byteArrayOf(0x02, 0x0E, 0xFF.toByte(), 0xFF.toByte(), 0xFF.toByte()))
        out.write(payloadBytes)
        return out.toByteArray()
    }

    private fun le2(n: Int): ByteArray =
        byteArrayOf((n and 0xFF).toByte(), ((n ushr 8) and 0xFF).toByte())

    /**
     * Build a photo dial: [bgArgb] (466x466 ARGB, row-major) becomes the compressed background, plus
     * any pre-rendered raw-RGB565 [overlays] (e.g. clock hands from the Android layer). The result is
     * a ready-to-upload face that satisfies [Protocol.watchFaceError].
     */
    fun photoFace(bgArgb: IntArray, overlays: List<Element> = emptyList()): ByteArray {
        val bgPx = packRgb565(bgArgb, SCREEN, SCREEN)
        val bg = rleCompressFrame(bgPx, SCREEN, SCREEN)
        val elems = ArrayList<Element>()
        // The image is both the theme-chooser thumbnail (type 10) and the live background (type 17):
        // a face with only type 10 shows in the chooser but renders black when set active.
        elems.add(Element(TYPE_BACKGROUND, SCREEN, SCREEN, 0, 0, bg))
        elems.add(Element(TYPE_AOD, SCREEN, SCREEN, 0, 0, bg))
        elems.addAll(overlays)
        return assemble(SCREEN, SCREEN, elems)
    }
}
