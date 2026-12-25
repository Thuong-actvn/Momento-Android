package com.example.momento.core.network

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BackendOnlyAuthInterceptorTest {

    private val interceptor = BackendOnlyAuthInterceptor(
        backendBaseUrl = "https://api.momento.app/api/v1/".toHttpUrl(),
        authInterceptor = AuthInterceptor { "token" },
    )

    @Test
    fun encryptedMomentImage_onBackend_getsTheToken() {
        assertTrue(interceptor.isBackendRequest("https://api.momento.app/api/v1/photos/1/image".toHttpUrl()))
    }

    @Test
    fun thirdPartyImageHosts_getNoToken() {
        assertFalse(interceptor.isBackendRequest("https://res.cloudinary.com/demo/image/upload/a.jpg".toHttpUrl()))
        assertFalse(interceptor.isBackendRequest("https://lh3.googleusercontent.com/a/photo".toHttpUrl()))
    }

    @Test
    fun sameHost_withDifferentSchemePortOrPath_getsNoToken() {
        assertFalse(interceptor.isBackendRequest("http://api.momento.app/api/v1/photos/1/image".toHttpUrl()))
        assertFalse(interceptor.isBackendRequest("https://api.momento.app:8443/api/v1/photos/1/image".toHttpUrl()))
        assertFalse(interceptor.isBackendRequest("https://api.momento.app/static/a.jpg".toHttpUrl()))
    }

    @Test
    fun lookalikeHost_getsNoToken() {
        assertFalse(interceptor.isBackendRequest("https://api.momento.app.evil.example/api/v1/x".toHttpUrl()))
    }
}
