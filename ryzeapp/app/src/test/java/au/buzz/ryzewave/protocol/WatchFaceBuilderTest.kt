package au.buzz.ryzewave.protocol

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The Kotlin face builder is the on-phone port of the byte-exact-validated tools/png2face.py. These
 * tests prove it produces faces this watch accepts: the row-RLE round-trips, and every assembled
 * face passes [Protocol.watchFaceError] (the guard that stops a stray file hanging the watch at 0%).
 */
class WatchFaceBuilderTest {

    /** Local RLE decoder mirroring tools/png2face.py, used to check the encoder round-trips. */
    private fun decompress(blob: ByteArray, w: Int, h: Int): ByteArray {
        fun u32(a: ByteArray, i: Int) = (a[i].toInt() and 0xFF) or ((a[i + 1].toInt() and 0xFF) shl 8) or
            ((a[i + 2].toInt() and 0xFF) shl 16) or ((a[i + 3].toInt() and 0xFF) shl 24)
        val total = u32(blob, 0)
        val body = blob.copyOfRange(4, 4 + total)
        val offs = IntArray(h) { u32(body, it * 4) }
        val out = ByteArray(w * h * 2)
        var o = 0
        for (row in 0 until h) {
            val end = if (row + 1 < h) offs[row + 1] else body.size
            var pos = offs[row]
            var produced = 0
            while (produced < w && pos + 2 <= end) {
                val nRuns = body[pos].toInt() and 0xFF
                val runLen = body[pos + 1].toInt() and 0xFF
                pos += 2
                repeat(nRuns) {
                    repeat(runLen) {
                        out[o++] = body[pos]; out[o++] = body[pos + 1]
                    }
                    pos += 2
                    produced += runLen
                }
            }
        }
        return out
    }

    private fun sampleArgb(w: Int, h: Int): IntArray = IntArray(w * h) { i ->
        val x = i % w; val y = i / w
        // some runs of equal colour plus gradients, so the RLE exercises both token paths
        val r = (x / 8) * 8 and 0xFF
        val g = (y / 4) * 4 and 0xFF
        val b = ((x + y) / 16) * 16 and 0xFF
        (0xFF shl 24) or (r shl 16) or (g shl 8) or b
    }

    @Test
    fun rleRoundTripsAtSeveralSizes() {
        for ((w, h) in listOf(8 to 4, 32 to 20, 240 to 240, 466 to 466)) {
            val px = WatchFaceBuilder.packRgb565(sampleArgb(w, h), w, h)
            val comp = WatchFaceBuilder.rleCompressFrame(px, w, h)
            assertArrayEquals("round-trip $w x $h", px, decompress(comp, w, h))
        }
    }

    @Test
    fun packRgb565IsBigEndian565() {
        // pure red, green, blue, black, white
        val argb = intArrayOf(
            0xFFFF0000.toInt(), 0xFF00FF00.toInt(), 0xFF0000FF.toInt(),
            0xFF000000.toInt(), 0xFFFFFFFF.toInt(),
        )
        val px = WatchFaceBuilder.packRgb565(argb, 5, 1)
        fun v(i: Int) = ((px[i * 2].toInt() and 0xFF) shl 8) or (px[i * 2 + 1].toInt() and 0xFF)
        assertEquals(0xF800, v(0))   // red   11111 000000 00000
        assertEquals(0x07E0, v(1))   // green 00000 111111 00000
        assertEquals(0x001F, v(2))   // blue  00000 000000 11111
        assertEquals(0x0000, v(3))
        assertEquals(0xFFFF, v(4))
    }

    @Test
    fun photoFaceIsAValidUploadableFace() {
        // hands are rendered in the Android layer (Bitmap/Canvas), so exercise the multi-element
        // assemble here with raw overlay blobs built directly.
        val overlays = listOf(
            WatchFaceBuilder.Element(WatchFaceBuilder.TYPE_HAND_HOUR, 12, 40, 233, 233, ByteArray(12 * 40 * 2)),
            WatchFaceBuilder.Element(WatchFaceBuilder.TYPE_HAND_MIN, 10, 60, 233, 233, ByteArray(10 * 60 * 2)),
        )
        val face = WatchFaceBuilder.photoFace(sampleArgb(466, 466), overlays)
        Protocol.watchFaceError(face)?.let { org.junit.Assert.fail("guard rejected the built face: $it") }
        assertEquals(0x71, face[0].toInt() and 0xFF)
        val w = (face[12].toInt() and 0xFF) or ((face[13].toInt() and 0xFF) shl 8)
        assertEquals(466, w)
        val f = parseTypes(face)
        assertTrue(f.contains(WatchFaceBuilder.TYPE_BACKGROUND))
        assertTrue(f.contains(WatchFaceBuilder.TYPE_HAND_HOUR))
        assertTrue(f.contains(WatchFaceBuilder.TYPE_HAND_MIN))
    }

    @Test
    fun backgroundOnlyFaceHasBothLayers() {
        // even with no overlays, the image goes in as both the chooser thumbnail (10) and the live
        // background (17), so the active face is not black.
        val face = WatchFaceBuilder.photoFace(sampleArgb(466, 466))
        Protocol.watchFaceError(face)?.let { org.junit.Assert.fail("guard rejected the built face: $it") }
        assertEquals(listOf(WatchFaceBuilder.TYPE_BACKGROUND, WatchFaceBuilder.TYPE_AOD), parseTypes(face))
    }

    @Test
    fun photoFaceBackgroundDecodesBackToTheImage() {
        val argb = sampleArgb(466, 466)
        val expected = WatchFaceBuilder.packRgb565(argb, 466, 466)
        val face = WatchFaceBuilder.photoFace(argb, overlays = emptyList())
        val bg = backgroundBlob(face)
        assertArrayEquals(expected, decompress(bg, 466, 466))
    }

    // ---- tiny face parser for assertions --------------------------------------------------------
    private fun u16(a: ByteArray, i: Int) = (a[i].toInt() and 0xFF) or ((a[i + 1].toInt() and 0xFF) shl 8)
    private fun u32(a: ByteArray, i: Int) = (a[i].toInt() and 0xFF) or ((a[i + 1].toInt() and 0xFF) shl 8) or
        ((a[i + 2].toInt() and 0xFF) shl 16) or ((a[i + 3].toInt() and 0xFF) shl 24)

    private fun records(face: ByteArray): List<IntArray> {
        val recs = ArrayList<IntArray>()
        var i = 1
        while (true) {
            val off = i * 24
            if (off + 24 > face.size) break
            val typeBe = ((face[off].toInt() and 0xFF) shl 8) or (face[off + 1].toInt() and 0xFF)
            if (typeBe == 0 && i > 1) break
            recs.add(intArrayOf(u16(face, off), u16(face, off + 2), u32(face, off + 4)))  // type,w,start
            i++
        }
        return recs
    }

    private fun parseTypes(face: ByteArray) = records(face).map { it[0] }

    private fun backgroundBlob(face: ByteArray): ByteArray {
        val recs = records(face)
        val starts = recs.map { it[2] }.distinct().sorted()
        val bg = recs.first { it[0] == WatchFaceBuilder.TYPE_BACKGROUND }
        val start = bg[2]
        val next = starts.firstOrNull { it > start } ?: face.size
        return face.copyOfRange(start, next)
    }
}
