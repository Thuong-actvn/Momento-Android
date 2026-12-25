package com.example.momento.core.di

import com.example.momento.BuildConfig
import com.example.momento.core.network.AuthInterceptor
import com.example.momento.core.network.BackendOnlyAuthInterceptor
import com.example.momento.core.network.TokenRefreshAuthenticator
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import javax.inject.Qualifier
import javax.inject.Singleton
import okhttp3.ConnectionSpec
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient

@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class ImageHttpClient

@Module
@InstallIn(SingletonComponent::class)
object ImageModule {

    /**
     * HTTP client for Coil. Encrypted moments are decrypted by the API at
     * /photos/{id}/image, which requires the user's token; other image hosts get no token.
     */
    @Provides
    @Singleton
    @ImageHttpClient
    fun imageHttpClient(
        authInterceptor: AuthInterceptor,
        tokenRefreshAuthenticator: TokenRefreshAuthenticator,
    ): OkHttpClient {
        val backendBaseUrl = BuildConfig.BACKEND_BASE_URL.toHttpUrl()
        return OkHttpClient.Builder()
            .addInterceptor(BackendOnlyAuthInterceptor(backendBaseUrl, authInterceptor))
            .authenticator(tokenRefreshAuthenticator)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .apply {
                if (!BuildConfig.DEBUG) {
                    connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
                }
            }
            .build()
    }
}
