package com.example.momento.feature.moment.data.local

import android.content.Context
import android.graphics.Bitmap
import android.util.AtomicFile
import androidx.core.util.tryWrite
import androidx.core.net.toUri
import coil3.SingletonImageLoader
import coil3.network.HttpException
import coil3.request.CachePolicy
import coil3.request.ErrorResult
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.size.Precision
import coil3.size.Scale
import coil3.toBitmap
import com.example.momento.core.crypto.LocalFileCipher
import com.example.momento.core.media.MediaMemoryPolicy
import com.example.momento.core.media.MomentImageCoordinator
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okio.ByteString.Companion.encodeUtf8
import kotlin.math.roundToInt

enum class PreviewQuality(val edge: Int) { THUMBNAIL(1080), FEED(1080), DETAIL(1440) }

internal class PreviewFetchFailure(val status: Int, val retrySeconds: Long?) : IOException()

/** Only encrypted JPEGs are published. Room owns the pointer to the current version. */
@Singleton
class JournalPreviewStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val cipher: LocalFileCipher,
    private val images: MomentImageCoordinator,
) {
    internal val policy = MediaMemoryPolicy.device(context)
    private val root = File(context.noBackupFilesDir, ROOT_DIRECTORY)
    internal fun invalidate(url: String) = images.invalidate(url)

    internal suspend fun loadBitmap(url: String, quality: PreviewQuality): Bitmap =
        withContext(Dispatchers.IO) {
            val request = ImageRequest.Builder(context)
                .data(url)
                .size(quality.edge, quality.edge)
                .scale(Scale.FIT)
                .precision(Precision.EXACT)
                .allowHardware(false)
                .memoryCacheKeyExtra(MomentImageCoordinator.MEDIA, quality.name)
                // Deferred thumbnails may reuse a visible bitmap but must not evict the user's current screen.
                .memoryCachePolicy(if (quality == PreviewQuality.DETAIL) CachePolicy.ENABLED else CachePolicy.READ_ONLY)
                .diskCachePolicy(CachePolicy.DISABLED)
                .build()
            val loader = SingletonImageLoader.get(context)
            val result = withTimeoutOrNull(10_000) { loader.execute(request) }
                ?: throw IOException("Preview timeout")
            when (result) {
                is SuccessResult -> result.image.toBitmap()
                is ErrorResult -> {
                    val response = (result.throwable as? HttpException)?.response
                    if (response != null) throw PreviewFetchFailure(
                        response.code, response.headers["Retry-After"]?.toLongOrNull()
                    )
                    throw IOException("Preview unavailable", result.throwable)
                }
            }
        }

    private fun key(id: String): String = id.encodeUtf8().sha256().hex()
    private fun directory(accountId: String) = File(root, key(accountId))

    fun newPath(accountId: String, photoId: String, quality: PreviewQuality): String {
        val tier = if (quality == PreviewQuality.DETAIL) "detail" else "preview"
        return "${key(accountId)}/${key(photoId)}.$tier.${UUID.randomUUID()}.jpg"
    }

    private fun resolve(accountId: String, photoId: String, path: String): File? {
        val prefix = "${key(accountId)}/${key(photoId)}"
        if (path != "$prefix.jpg" && (!path.startsWith(prefix) ||
                !suffix.matches(path.removePrefix(prefix)))) return null
        return File(root, path)
    }

    suspend fun write(accountId: String, photoId: String, path: String, bitmap: Bitmap, quality: PreviewQuality) =
        withContext(Dispatchers.IO) {
            val file = checkNotNull(resolve(accountId, photoId, path))
            val longest = maxOf(bitmap.width, bitmap.height)
            val image = if (longest > quality.edge) {
                val scale = quality.edge.toDouble() / longest
                Bitmap.createScaledBitmap(bitmap, (bitmap.width * scale).roundToInt().coerceAtLeast(1),
                    (bitmap.height * scale).roundToInt().coerceAtLeast(1), true)
            } else bitmap
            try {
                val job = currentCoroutineContext()
                job.ensureActive()
                file.parentFile?.mkdirs()
                AtomicFile(file).tryWrite { out ->
                    cipher.encryptTo(out) { encrypted ->
                        if (!image.compress(Bitmap.CompressFormat.JPEG, 85, encrypted)) {
                            throw IOException("JPEG compression failed")
                        }
                        job.ensureActive()
                    }
                }
                if (file.length() !in 34L..MAX_SIZE) throw IOException("Invalid preview length")
            } finally {
                if (image !== bitmap) image.recycle()
            }
        }

    suspend fun find(accountId: String, photoId: String, path: String?, authenticate: Boolean = false): File? {
        val file = resolve(accountId, photoId, path ?: return null) ?: return null
        return withContext(Dispatchers.IO) {
            try {
                if (!file.isFile) return@withContext null
                if (file.length() !in 34L..MAX_SIZE) {
                    images.invalidate(file.toUri().toString())
                    file.delete()
                    return@withContext null
                }
                val header = ByteArray(5)
                if (file.inputStream().use { it.read(header) } != header.size || !cipher.isEncrypted(header)) {
                    images.invalidate(file.toUri().toString())
                    file.delete()
                    return@withContext null
                }
                if (authenticate && cipher.decryptOrNull(file.readBytes()) == null) {
                    images.invalidate(file.toUri().toString())
                    return@withContext null
                }
                file
            } catch (_: IOException) { null }
        }
    }

    suspend fun delete(accountId: String, photoId: String, path: String?) {
        val file = resolve(accountId, photoId, path ?: return) ?: return
        withContext(Dispatchers.IO) {
            images.invalidate(file.toUri().toString())
            AtomicFile(file).delete()
        }
    }

    // Called before the first writer for this account. Includes AtomicFile remnants after process death.
    suspend fun reconcile(accountId: String, live: Set<String>) = withContext(Dispatchers.IO) {
        directory(accountId).listFiles()?.forEach { file ->
            if (file.isFile && "${key(accountId)}/${file.name}" !in live) file.delete()
        }
    }

    suspend fun deleteAccount(accountId: String) {
        withContext(Dispatchers.IO) { directory(accountId).deleteRecursively() }
    }

    companion object {
        const val ROOT_DIRECTORY = "journal_previews"
        private const val MAX_SIZE = 20L * 1024 * 1024 + 33
        private val suffix = Regex("""\.(detail|preview)\.[a-f0-9-]{36}\.jpg""")
        fun detail(path: String?) = path?.contains(".detail.") == true
    }
}
