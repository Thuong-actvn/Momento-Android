package com.example.momento

import android.app.Application
import com.example.momento.feature.profile.data.local.AvatarImageStore
import dagger.hilt.android.HiltAndroidApp
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

@HiltAndroidApp
class MomentoApplication : Application() {
    @Inject
    lateinit var avatarImageStore: AvatarImageStore

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onCreate() {
        super.onCreate()
        appScope.launch {
            runCatching { avatarImageStore.cleanExpiredCache() }
        }
    }
}