package com.example.momento.core.media

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.media.ExifInterface
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.File
import kotlin.math.roundToInt

/** Only owns the bitmaps created here. CameraX, Coil and the UI retain their own images. */
internal object MomentImageProcessor {
    private fun target(width: Int, height: Int, edge: Int): Pair<Int, Int> {
        val ratio = minOf(1.0, edge.toDouble() / maxOf(width, height))
        return maxOf(1, (width * ratio).roundToInt()) to maxOf(1, (height * ratio).roundToInt())
    }

    @RequiresApi(28)
    private fun decodeSized(source: File, edge: Int): Bitmap =
        ImageDecoder.decodeBitmap(ImageDecoder.createSource(source)) { decoder, info, _ ->
            val (w, h) = target(info.size.width, info.size.height, edge)
            decoder.setTargetSize(w, h)
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            decoder.setOnPartialImageListener { false }
        }

    private fun orientation(source: File): Matrix {
        val exif = ExifInterface(source.absolutePath)
        return Matrix().apply {
            when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
                2 -> setScale(-1f, 1f)
                3 -> setRotate(180f)
                4 -> setScale(1f, -1f)
                5 -> { setRotate(90f); postScale(-1f, 1f) }
                6 -> setRotate(90f)
                7 -> { setRotate(270f); postScale(-1f, 1f) }
                8 -> setRotate(270f)
            }
        }
    }

    fun encode(source: File, width: Int, height: Int, edge: Int, output: File) {
        val transform = Matrix()
        val input = if (Build.VERSION.SDK_INT >= 28) {
            // ImageDecoder already accounts for EXIF, including mirrored selfies.
            decodeSized(source, edge)
        } else {
            transform.set(orientation(source))
            val options = BitmapFactory.Options().apply {
                inSampleSize = 1
                while (maxOf(width, height) / (inSampleSize * 2) >= edge) inSampleSize *= 2
            }
            BitmapFactory.decodeFile(source.path, options) ?: throw InvalidImageException()
        }
        var flattened: Bitmap? = null
        try {
            val bounds = RectF(0f, 0f, input.width.toFloat(), input.height.toFloat())
            transform.mapRect(bounds)
            val (w, h) = target(bounds.width().roundToInt(), bounds.height().roundToInt(), edge)
            if (input.hasAlpha() || !transform.isIdentity || input.width != w || input.height != h) {
                val dst = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                flattened = dst
                transform.postTranslate(-bounds.left, -bounds.top)
                transform.postScale(w / bounds.width(), h / bounds.height())
                Canvas(dst).apply {
                    drawColor(Color.WHITE)
                    drawBitmap(input, transform, Paint(Paint.FILTER_BITMAP_FLAG))
                }
                input.recycle()
            }
            output.outputStream().use {
                if (!(flattened ?: input).compress(Bitmap.CompressFormat.JPEG, 85, it)) throw InvalidImageException()
            }
        } finally {
            flattened?.recycle()
            if (!input.isRecycled) input.recycle()
        }
    }
}
