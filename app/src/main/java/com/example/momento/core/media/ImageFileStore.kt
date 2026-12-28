package com.example.momento.core.media

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

internal data class StoredImage(val file: File, val mimeType: String)

internal class InvalidImageException(val tooLarge: Boolean = false) : IOException()

/**
 * Copies camera/library images into owned cache files, then re-encodes them for upload: the
 * longest edge is limited to [maxUploadEdge] pixels, EXIF orientation is applied to the pixels,
 * and the result is a fresh JPEG without any EXIF metadata (no GPS location, device or time).
 */
internal class ImageFileStore(
    private val context: Context,
    directoryPrefix: String,
    private val maxBytes: Long,
    private val maxUploadEdge: Int,
    private val forMoments: Boolean = false,
) {
    private val drafts = File(context.cacheDir, "${directoryPrefix}_drafts")
    private val camera = File(context.cacheDir, "${directoryPrefix}_camera")
    private val authority = "${context.packageName}.fileprovider"

    fun createCameraFile(): File {
        camera.mkdirs()
        return File.createTempFile("camera_", ".jpg", camera)
    }

    fun createCameraUri(): Uri {
        val file = createCameraFile()
        return try {
            FileProvider.getUriForFile(context, authority, file)
        } catch (error: Exception) {
            file.delete()
            throw error
        }
    }

    suspend fun prepare(uri: Uri, cameraInput: File? = null): StoredImage {
        var prepared: StoredImage? = null
        try {
            return withContext(Dispatchers.IO) {
                drafts.mkdirs()
                if (cameraInput != null) {
                    require(cameraInput.parentFile?.canonicalFile == camera.canonicalFile &&
                        cameraInput.canonicalFile.parentFile == camera.canonicalFile && uri == Uri.fromFile(cameraInput))
                }
                val file = cameraInput ?: File.createTempFile("image_", ".image", drafts)
                try {
                    if (cameraInput == null) {
                        val input = context.contentResolver.openInputStream(uri) ?: throw InvalidImageException()
                        input.use { source ->
                            file.outputStream().use { target ->
                                val buffer = ByteArray(8192)
                                var total = 0L
                                while (true) {
                                    ensureActive()
                                    val count = source.read(buffer)
                                    if (count < 0) break
                                    total += count
                                    if (total > maxBytes) throw InvalidImageException(tooLarge = true)
                                    target.write(buffer, 0, count)
                                }
                            }
                        }
                    }
                    ensureActive()
                    if (file.length() > maxBytes) throw InvalidImageException(tooLarge = true)
                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(file.absolutePath, bounds)
                    if (bounds.outWidth !in 1..MAX_IMAGE_DIMENSION ||
                        bounds.outHeight !in 1..MAX_IMAGE_DIMENSION ||
                        bounds.outMimeType !in setOf("image/jpeg", "image/png", "image/webp")
                    ) throw InvalidImageException()
                    ensureActive()
                    val result = if (forMoments) {
                        val output = File.createTempFile("image_", ".jpg", drafts)
                        try {
                            MomentImageProcessor.encode(file, bounds.outWidth, bounds.outHeight, maxUploadEdge, output)
                            if (output.length() > maxBytes) throw InvalidImageException(tooLarge = true)
                            StoredImage(output, "image/jpeg")
                        } catch (error: Throwable) {
                            output.delete()
                            throw error
                        }
                    } else normalizeForUpload(file, bounds.outWidth, bounds.outHeight)
                    prepared = result
                    result
                } finally {
                    if (cameraInput == null) file.delete()
                }
            }
        } catch (error: Throwable) {
            // withContext can discard a successful result on cancellation during dispatch.
            prepared?.file?.delete()
            throw error
        }
    }

    private fun normalizeForUpload(source: File, width: Int, height: Int): StoredImage {
        val orientation = ExifInterface(source.absolutePath)
            .getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
        // Decode at the smallest power-of-two scale that still covers the target size.
        var sampleSize = 1
        while (maxOf(width, height) / (sampleSize * 2) >= maxUploadEdge) sampleSize *= 2
        val decoded = BitmapFactory.decodeFile(
            source.absolutePath,
            BitmapFactory.Options().apply { inSampleSize = sampleSize },
        ) ?: throw InvalidImageException()

        val scale = minOf(1f, maxUploadEdge.toFloat() / maxOf(decoded.width, decoded.height))
        val matrix = Matrix().apply {
            postScale(scale, scale)
            applyExifOrientation(orientation)
        }
        val transformed = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
        // JPEG has no alpha channel: flatten transparent PNG/WebP pixels onto white.
        val opaque = if (transformed.hasAlpha()) {
            Bitmap.createBitmap(transformed.width, transformed.height, Bitmap.Config.ARGB_8888).also { target ->
                Canvas(target).apply {
                    drawColor(Color.WHITE)
                    drawBitmap(transformed, 0f, 0f, null)
                }
            }
        } else {
            transformed
        }

        val output = File.createTempFile("image_", ".jpg", drafts)
        try {
            output.outputStream().use { stream ->
                if (!opaque.compress(Bitmap.CompressFormat.JPEG, UPLOAD_JPEG_QUALITY, stream)) {
                    throw InvalidImageException()
                }
            }
            if (output.length() > maxBytes) throw InvalidImageException(tooLarge = true)
            return StoredImage(output, "image/jpeg")
        } catch (error: Exception) {
            output.delete()
            throw error
        } finally {
            listOf(decoded, transformed, opaque).distinct().forEach(Bitmap::recycle)
        }
    }

    private fun Matrix.applyExifOrientation(orientation: Int) {
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                postRotate(90f)
                postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                postRotate(270f)
                postScale(-1f, 1f)
            }
        }
    }

    fun deleteDraft(path: String?) {
        path?.let { deleteOwnedFile(File(it), drafts) }
    }

    fun deleteCameraFile(file: File?) {
        file?.let { deleteOwnedFile(it, camera) }
    }

    fun deleteCamera(uri: Uri?) {
        if (uri?.scheme != "content" || uri.authority != authority) return
        val segments = uri.pathSegments
        if (segments.size != 2 || segments.first() != camera.name) return
        deleteOwnedFile(File(camera, segments.last()), camera)
    }

    fun clearAll() {
        drafts.listFiles()?.forEach { it.delete() }
        camera.listFiles()?.forEach { it.delete() }
    }

    fun cleanExpiredCache(maxAgeMillis: Long = 24L * 60 * 60 * 1000, activeDraft: String? = null) {
        val cutoff = System.currentTimeMillis() - maxAgeMillis
        drafts.listFiles()?.filter { it.isFile && it.absolutePath != activeDraft && it.lastModified() < cutoff }?.forEach { it.delete() }
        camera.listFiles()?.filter { it.isFile && it.lastModified() < cutoff }?.forEach { it.delete() }
    }

    private fun deleteOwnedFile(file: File, directory: File) {
        if (file.parentFile?.canonicalFile == directory.canonicalFile) file.delete()
    }

    companion object {
        private const val MAX_IMAGE_DIMENSION = 8192
        private const val UPLOAD_JPEG_QUALITY = 85
    }
}
