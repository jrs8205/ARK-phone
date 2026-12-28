package org.jarsi.arkphone.looks

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ColorSpace
import android.graphics.Matrix
import androidx.core.graphics.scale
import androidx.exifinterface.media.ExifInterface
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Base64
import kotlin.math.max
import kotlin.math.roundToInt

/** A draft owns only the processed bytes. Closing the editor can drop it without a file operation. */
class LookPicture private constructor(internal val jpeg: ByteArray) {
    /** Decode off the main thread. The UI owns the resulting bitmap. */
    fun bitmap(): Bitmap? = safely { BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) }

    companion object {
        const val MAX_BYTES = 512 * 1024
        const val MAX_SIDE = 1920
        internal const val MAX_BASE64 = (MAX_BYTES + 2) / 3 * 4

        private inline fun <T> safely(block: () -> T?): T? = try {
            block()
        } catch (_: IOException) {
            null
        } catch (_: RuntimeException) {
            null
        } catch (_: OutOfMemoryError) {
            // An optional picture must not take down a call or a restore.
            null
        }

        internal fun fromFile(source: File): LookPicture? = safely {
            val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(source.path, options)
            val longSide = max(options.outWidth, options.outHeight)
            if (options.outWidth < 1 || options.outHeight < 1 || longSide > 100_000) return null
            var sample = 1
            while (longSide / sample > MAX_SIDE * 3 / 2) sample *= 2
            val exif = ExifInterface(source)
            val image = BitmapFactory.decodeFile(source.path, decodeOptions(sample)) ?: return null
            compress(image, exif)
        }

        private fun decodeOptions(sample: Int = 1) = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
            inPreferredColorSpace = ColorSpace.get(ColorSpace.Named.SRGB)
        }

        private fun compress(original: Bitmap, exif: ExifInterface): LookPicture? {
            var image = original
            try {
                val scale = minOf(1f, MAX_SIDE.toFloat() / max(image.width, image.height))
                val matrix = Matrix().apply {
                    // ExifInterface reports the rotation after the horizontal reflection.
                    setScale(if (exif.isFlipped) -scale else scale, scale)
                    postRotate(exif.rotationDegrees.toFloat())
                }
                val upright = Bitmap.createBitmap(image, 0, 0, image.width, image.height, matrix, true)
                if (upright !== image) image.recycle()
                image = upright
                val output = ByteArrayOutputStream()
                while (true) {
                    for (quality in intArrayOf(90, 80, 70, 60)) {
                        output.reset()
                        if (!image.compress(Bitmap.CompressFormat.JPEG, quality, output)) return null
                        if (output.size() <= MAX_BYTES) return LookPicture(output.toByteArray())
                    }
                    val smaller = image.scale(max(1, (image.width * 0.8).roundToInt()),
                        max(1, (image.height * 0.8).roundToInt()))
                    if (smaller === image) return null
                    image.recycle()
                    image = smaller
                }
            } finally {
                image.recycle()
            }
        }

        internal fun restore(encoded: String): LookPicture? = safely {
            if (encoded.length > MAX_BASE64) return null
            val bytes = Base64.getDecoder().decode(encoded)
            checked(bytes, reencode = true)
        }

        internal fun local(file: File): LookPicture? = safely {
            if (file.length() !in 1..MAX_BYTES.toLong()) return null
            checked(file.readBytes(), reencode = false)
        }

        private fun checked(bytes: ByteArray, reencode: Boolean): LookPicture? {
            if (bytes.size !in 4..MAX_BYTES || bytes[0].toInt() != -1 || bytes[1].toInt() != -40 ||
                bytes[bytes.lastIndex - 1].toInt() != -1 || bytes.last().toInt() != -39) return null
            val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, info)
            if (info.outMimeType != "image/jpeg" ||
                info.outWidth !in 1..MAX_SIDE || info.outHeight !in 1..MAX_SIDE) return null
            val exif = if (reencode) ExifInterface(bytes.inputStream()) else null
            val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions()) ?: return null
            if (exif != null) return compress(decoded, exif)
            decoded.recycle()
            return LookPicture(bytes)
        }
    }
}
