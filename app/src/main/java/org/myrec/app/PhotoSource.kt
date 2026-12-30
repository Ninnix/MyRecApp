package org.myrec.app

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import java.io.File
import kotlin.math.roundToInt

object PhotoSource {
    // ImageDecoder applies the same EXIF transform as frame(). Stop after the header
    // because probing a photo must not decode its full pixel buffer.
    private object HeaderRead : RuntimeException(null, null, false, false)

    fun shape(path: String, oriented: Boolean = true): Pair<Int, Int>? {
        if (oriented) {
            var size: Pair<Int, Int>? = null
            try {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(File(path))) { _, info, _ ->
                    size = info.size.width to info.size.height
                    throw HeaderRead
                }.recycle()
            } catch (_: HeaderRead) {
                return size
            } catch (_: java.io.IOException) {
                return null
            }
            return null
        }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) return null
        return options.outWidth to options.outHeight
    }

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
