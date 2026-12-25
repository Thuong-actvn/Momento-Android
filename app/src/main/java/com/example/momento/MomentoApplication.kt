package com.example.momento

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.SingletonImageLoader
import coil3.network.okhttp.OkHttpNetworkFetcherFactory
import com.example.momento.core.crypto.LocalFileCipher
import com.example.momento.core.di.ImageHttpClient
import com.example.momento.core.media.BackendImageCachePolicy
import com.example.momento.core.media.EncryptedFileFetcher
import com.example.momento.feature.moment.data.local.JournalPreviewStore
import com.example.momento.feature.profile.data.local.AvatarImageStore
import dagger.hilt.android.HiltAndroidApp
import java.io.File
import javax.inject.Inject
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

@HiltAndroidApp
class MomentoApplication : Application(), Configuration.Provider, SingletonImageLoader.Factory {
    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var avatarImageStore: AvatarImageStore
    @Inject @ImageHttpClient lateinit var imageHttpClient: OkHttpClient
    @Inject lateinit var localFileCipher: LocalFileCipher

    // Every Coil request (feed, journal, widget) loads through the client that authenticates
    // encrypted-moment requests to the API and sends no token to other hosts. Decrypted moments
    // never reach Coil's disk cache, and Journal previews are decrypted in memory.
    override fun newImageLoader(context: PlatformContext): ImageLoader =
        ImageLoader.Builder(context)
            .components {
                add(BackendImageCachePolicy(BuildConfig.BACKEND_BASE_URL.toHttpUrl()))
                add(EncryptedFileFetcher.Factory(File(noBackupFilesDir, JournalPreviewStore.ROOT_DIRECTORY), localFileCipher))
                add(OkHttpNetworkFetcherFactory(callFactory = { imageHttpClient }))
            }
            .build()

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workerFactory).build()

    override fun onCreate() {
        super.onCreate()
        appScope.launch {
            runCatching { avatarImageStore.cleanExpiredCache() }
            runCatching { purgePlaintextImageCacheOnce() }
        }
    }

    /** Versions before encrypted storage left decrypted moments in Coil's disk cache. */
    private fun purgePlaintextImageCacheOnce() {
        val marker = File(noBackupFilesDir, "image_cache_purged_v1")
        if (marker.exists()) return
        SingletonImageLoader.get(this).diskCache?.clear()
        marker.createNewFile()
    }
}
