package au.buzz.ryzewave.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import au.buzz.ryzewave.protocol.WatchFaceBuilder

/**
 * Turns an arbitrary picture (PNG/JPG/GIF, whatever [BitmapFactory] can decode) into a valid
 * 466×466 Ryze Wave watch face, so the user can "just pick a photo". The heavy lifting (RGB565,
 * RLE, header, CRC) is in [WatchFaceBuilder]; here we only decode the image, centre-crop it to the
 * round screen and draw simple analog hands so the face actually tells the time.
 *
 * Uses only static android.graphics calls (no Context), so it runs on the ViewModel's IO coroutine.
 */
object WatchFaceImage {

    private const val S = WatchFaceBuilder.SCREEN     // 466

    /** null when [bytes] is not a decodable image. Otherwise a ready-to-upload face `.bin`. */
    fun buildFromImageBytes(bytes: ByteArray, withHands: Boolean = true): ByteArray? {
        val src = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        val bg = centreCropScale(src, S)
        val argb = IntArray(S * S)
        bg.getPixels(argb, 0, S, 0, 0, S, S)
        val overlays = if (withHands) hands() else emptyList()
        return WatchFaceBuilder.photoFace(argb, overlays)
    }

    /** Scale [src] to cover an [size]×[size] square and centre-crop it. */
    private fun centreCropScale(src: Bitmap, size: Int): Bitmap {
        val scale = maxOf(size.toFloat() / src.width, size.toFloat() / src.height)
        val sw = (src.width * scale).toInt().coerceAtLeast(size)
        val sh = (src.height * scale).toInt().coerceAtLeast(size)
        val scaled = Bitmap.createScaledBitmap(src, sw, sh, true)
        val x = (sw - size) / 2
        val y = (sh - size) / 2
        return Bitmap.createBitmap(scaled, x, y, size, size)
    }

    /** White hour + minute hands (raw RGB565), rotated by the watch about the centre (233,233). */
    private fun hands(): List<WatchFaceBuilder.Element> = listOf(
        handElement(WatchFaceBuilder.TYPE_HAND_HOUR, 26, 176),
        handElement(WatchFaceBuilder.TYPE_HAND_MIN, 18, 224),
    )

    private fun handElement(type: Int, w: Int, len: Int): WatchFaceBuilder.Element {
        val bmp = Bitmap.createBitmap(w, len, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.BLACK)                              // black = transparent on the watch
        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
        val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(40, 40, 40); style = Paint.Style.STROKE; strokeWidth = 2f
        }
        val cx = w / 2f
        val pivotY = len - 24f
        val tip = maxOf(2f, w * 0.42f)
        val path = Path().apply {
            moveTo(1f, pivotY); lineTo(w - 1f, pivotY)
            lineTo(cx + tip / 2f, 2f); lineTo(cx - tip / 2f, 2f); close()
        }
        c.drawPath(path, fill); c.drawPath(path, edge)
        val argb = IntArray(w * len)
        bmp.getPixels(argb, 0, w, 0, 0, w, len)
        val px = WatchFaceBuilder.packRgb565(argb, w, len)
        return WatchFaceBuilder.Element(type, w, len, S / 2, S / 2, px)
    }
}
