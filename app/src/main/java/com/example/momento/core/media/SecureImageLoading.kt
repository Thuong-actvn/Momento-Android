package com.example.momento.core.media

import coil3.ImageLoader
import coil3.Uri
import coil3.decode.DataSource
import coil3.decode.ImageSource
import coil3.fetch.FetchResult
import coil3.fetch.Fetcher
import coil3.fetch.SourceFetchResult
import coil3.intercept.Interceptor
import coil3.request.CachePolicy
import coil3.request.ImageResult
import coil3.request.Options
import com.example.momento.core.crypto.LocalFileCipher
import java.io.File
import java.io.IOException
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okio.buffer
import okio.source
import okio.FileSystem

/**
 * Loads the AES-256-GCM encrypted Journal previews: reads the file, decrypts it in memory and
 * hands the plain JPEG to the decoder. Nothing decrypted is written back to disk.
 */
class EncryptedFileFetcher(
    private val file: File,
    private val cipher: LocalFileCipher,
) : Fetcher {

    override suspend fun fetch(): FetchResult {
        if (file.length() !in 33L..(20L * 1024 * 1024 + 33)) throw IOException("Invalid preview size")
        val plain = cipher.decryptOrNull(file.readBytes()) ?: throw IOException("Unreadable encrypted preview")
        return SourceFetchResult(
            source = ImageSource(plain.inputStream().source().buffer(), FileSystem.SYSTEM),
            mimeType = "image/jpeg",
            dataSource = DataSource.DISK,
        )
    }

    /** Handles `file://` URIs inside [directory] only; every other image keeps Coil's fetchers. */
    class Factory(
        private val directory: File,
        private val cipher: LocalFileCipher,
    ) : Fetcher.Factory<Uri> {
        private val root = directory.canonicalPath + File.separator

        override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
            if (data.scheme != "file") return null
            val path = data.path ?: return null
            val file = File(path)
            if (!file.canonicalPath.startsWith(root)) return null
            return EncryptedFileFetcher(file, cipher)
        }
    }
}

/**
 * Moments served by the API are decrypted by the server; Coil would otherwise persist that
 * plaintext in its disk cache. Requests to the backend therefore skip the disk cache and stay in
 * the memory cache only. Public images (Google, Cloudinary avatars) keep the disk cache.
 */
class BackendImageCachePolicy(private val backendBaseUrl: HttpUrl) : Interceptor {

    override suspend fun intercept(chain: Interceptor.Chain): ImageResult {
        val request = chain.request
        val url = request.data.toString().toHttpUrlOrNull()
        if (url != null && url.host == backendBaseUrl.host && url.port == backendBaseUrl.port &&
            url.encodedPath.startsWith(backendBaseUrl.encodedPath)
        ) {
            return chain.withRequest(request.newBuilder().diskCachePolicy(CachePolicy.DISABLED).build()).proceed()
        }
        return chain.proceed()
    }
}
