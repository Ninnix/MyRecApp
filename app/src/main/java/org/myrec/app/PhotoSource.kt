package org.myrec.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.media.ExifInterface
import java.io.File
import kotlin.math.roundToInt

object PhotoSource {
    fun shape(path: String, oriented: Boolean = true): Pair<Int, Int>? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        val turn = oriented && orientation(path) in 5..8
        return if (turn) options.outHeight to options.outWidth else options.outWidth to options.outHeight
    }

    private fun orientation(path: String): Int = try {
        ExifInterface(path).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    } catch (_: Exception) { ExifInterface.ORIENTATION_NORMAL }

    fun frame(path: String, width: Int, height: Int): Bitmap {
        require(width > 0 && height > 0)
        return ImageDecoder.decodeBitmap(ImageDecoder.createSource(File(path))) { decoder, info, _ ->
            // Header dimensions include EXIF rotation. The compositor needs CPU-readable pixels.
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val size = info.size
            val scale = minOf(width.toDouble() / size.width, height.toDouble() / size.height)
            if (scale < 1.0) decoder.setTargetSize(
                (size.width * scale).roundToInt().coerceAtLeast(1),
                (size.height * scale).roundToInt().coerceAtLeast(1))
        }
    }
}
