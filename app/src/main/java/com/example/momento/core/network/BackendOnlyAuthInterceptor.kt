package com.example.momento.core.network

import okhttp3.HttpUrl
import okhttp3.Interceptor
import okhttp3.Response

/**
 * Adds the Firebase ID token only to requests for the Momento API.
 *
 * The image loader also fetches third-party URLs (Google and Cloudinary avatars, legacy photos).
 * Sending the user's token there would leak it, so any other scheme, host, port or path proceeds
 * without credentials.
 */
class BackendOnlyAuthInterceptor(
    private val backendBaseUrl: HttpUrl,
    private val authInterceptor: AuthInterceptor,
) : Interceptor {

    override fun intercept(chain: Interceptor.Chain): Response {
        return if (isBackendRequest(chain.request().url)) {
            authInterceptor.intercept(chain)
        } else {
            chain.proceed(chain.request())
        }
    }

    internal fun isBackendRequest(url: HttpUrl): Boolean =
        url.scheme == backendBaseUrl.scheme &&
            url.host == backendBaseUrl.host &&
            url.port == backendBaseUrl.port &&
            url.encodedPath.startsWith(backendBaseUrl.encodedPath)
}
