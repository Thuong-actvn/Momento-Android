package com.example.momento.core.di

import com.example.momento.BuildConfig
import com.example.momento.core.network.AuthInterceptor
import com.example.momento.core.network.TokenRefreshAuthenticator
import com.example.momento.core.user.data.CurrentUserStore
import com.google.android.gms.tasks.Tasks
import com.google.firebase.auth.FirebaseAuth
import dagger.Lazy
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import java.util.concurrent.TimeUnit
import javax.inject.Singleton
import kotlinx.serialization.json.Json
import okhttp3.ConnectionSpec
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.kotlinx.serialization.asConverterFactory

@Module
@InstallIn(SingletonComponent::class)
object NetworkModule {
    private val json = Json { ignoreUnknownKeys = true }

    @Provides
    @Singleton
    fun authInterceptor(auth: Lazy<FirebaseAuth>, users: CurrentUserStore): AuthInterceptor {
        return AuthInterceptor(isUsingCachedSession = users::isUsingCachedSession) {
            val user = checkNotNull(auth.get().currentUser) { "Sign in first" }
            checkNotNull(Tasks.await(user.getIdToken(false), 30, TimeUnit.SECONDS).token) {
                "Firebase ID token is missing"
            }
        }
    }

    @Provides
    @Singleton
    fun tokenRefreshAuthenticator(auth: Lazy<FirebaseAuth>): TokenRefreshAuthenticator =
        TokenRefreshAuthenticator(
            getCurrentIdToken = {
                auth.get().currentUser?.let { user ->
                    Tasks.await(user.getIdToken(false), 30, TimeUnit.SECONDS).token
                }
            },
            forceRefreshIdToken = {
                val user = checkNotNull(auth.get().currentUser) { "Sign in first" }
                checkNotNull(Tasks.await(user.getIdToken(true), 30, TimeUnit.SECONDS).token) {
                    "Firebase ID token is missing"
                }
            },
        )

    @Provides
    @Singleton
    fun retrofit(
        authInterceptor: AuthInterceptor,
        tokenRefreshAuthenticator: TokenRefreshAuthenticator,
    ): Retrofit {
        val clientBuilder = OkHttpClient.Builder()
            .addInterceptor(authInterceptor)
            .authenticator(tokenRefreshAuthenticator)
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .followRedirects(false)
            .followSslRedirects(false)
        if (!BuildConfig.DEBUG) {
            clientBuilder.connectionSpecs(listOf(ConnectionSpec.MODERN_TLS))
        }
        return Retrofit.Builder()
            .baseUrl(BuildConfig.BACKEND_BASE_URL)
            .client(clientBuilder.build())
            .addConverterFactory(json.asConverterFactory("application/json".toMediaType()))
            .build()
    }
}
