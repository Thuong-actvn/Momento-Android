package com.example.momento.core.network

import okhttp3.Authenticator
import okhttp3.Request
import okhttp3.Response
import okhttp3.Route
import retrofit2.Invocation

class TokenRefreshAuthenticator(
    private val forceRefreshIdToken: () -> String,
) : Authenticator {
    override fun authenticate(route: Route?, response: Response): Request? {
        val method = response.request.tag(Invocation::class.java)?.method()
        if (method?.isAnnotationPresent(NoAuth::class.java) == true) {
            return null
        }
        if (responseCount(response) >= 2) {
            return null
        }

        val freshToken = runCatching { forceRefreshIdToken() }.getOrNull()
        if (freshToken.isNullOrBlank()) {
            return null
        }

        return response.request.newBuilder()
            .header("Authorization", "Bearer $freshToken")
            .build()
    }

    private fun responseCount(response: Response): Int {
        var count = 1
        var prior = response.priorResponse
        while (prior != null) {
            count++
            prior = prior.priorResponse
        }
        return count
    }
}
