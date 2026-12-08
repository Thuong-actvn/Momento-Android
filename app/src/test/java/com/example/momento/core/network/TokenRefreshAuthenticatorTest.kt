package com.example.momento.core.network

import java.util.concurrent.atomic.AtomicInteger
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import retrofit2.Invocation

class TokenRefreshAuthenticatorTest {

    private interface FakeApi {
        @NoAuth
        fun publicEndpoint()
    }

    private fun unauthorizedResponse(
        token: String,
        priorResponse: Response? = null,
        invocation: Invocation? = null,
    ): Response {
        val requestBuilder = Request.Builder()
            .url("https://api.example.com/api/v1/users/me")
            .header("Authorization", "Bearer $token")
        if (invocation != null) {
            requestBuilder.tag(Invocation::class.java, invocation)
        }
        return Response.Builder()
            .request(requestBuilder.build())
            .protocol(Protocol.HTTP_1_1)
            .code(401)
            .message("Unauthorized")
            .priorResponse(priorResponse)
            .build()
    }

    @Test
    fun authenticate_whenTokenExpired_refreshesAndRetriesRequest() {
        val forceRefreshCalls = AtomicInteger(0)
        val authenticator = TokenRefreshAuthenticator(
            getCurrentIdToken = { "expired-token" },
            forceRefreshIdToken = {
                forceRefreshCalls.incrementAndGet()
                "fresh-token"
            },
        )

        val retried = authenticator.authenticate(null, unauthorizedResponse("expired-token"))

        assertNotNull(retried)
        assertEquals("Bearer fresh-token", retried?.header("Authorization"))
        assertEquals(1, forceRefreshCalls.get())
    }

    @Test
    fun authenticate_whenAnotherThreadAlreadyRefreshed_reusesCurrentTokenWithoutForceRefresh() {
        val forceRefreshCalls = AtomicInteger(0)
        val authenticator = TokenRefreshAuthenticator(
            getCurrentIdToken = { "already-refreshed-token" },
            forceRefreshIdToken = {
                forceRefreshCalls.incrementAndGet()
                "should-not-be-called"
            },
        )

        val retried = authenticator.authenticate(null, unauthorizedResponse("stale-token"))

        assertNotNull(retried)
        assertEquals("Bearer already-refreshed-token", retried?.header("Authorization"))
        assertEquals(0, forceRefreshCalls.get())
    }

    @Test
    fun authenticate_secondRetry_returnsNullToPreventInfiniteLoop() {
        val forceRefreshCalls = AtomicInteger(0)
        val authenticator = TokenRefreshAuthenticator(
            getCurrentIdToken = { "expired-token" },
            forceRefreshIdToken = {
                forceRefreshCalls.incrementAndGet()
                "fresh-token"
            },
        )

        val first = unauthorizedResponse("expired-token")
        val second = unauthorizedResponse("fresh-token", priorResponse = first)

        assertNull(authenticator.authenticate(null, second))
        assertEquals(0, forceRefreshCalls.get())
    }

    @Test
    fun authenticate_noAuthEndpoint_returnsNull() {
        val forceRefreshCalls = AtomicInteger(0)
        val authenticator = TokenRefreshAuthenticator(
            getCurrentIdToken = { "token" },
            forceRefreshIdToken = {
                forceRefreshCalls.incrementAndGet()
                "fresh-token"
            },
        )
        val fakeApi = object : FakeApi {
            override fun publicEndpoint() = Unit
        }
        val method = FakeApi::class.java.getMethod("publicEndpoint")
        val invocation = Invocation.of(FakeApi::class.java, fakeApi, method, emptyList<Any>())

        val retried = authenticator.authenticate(null, unauthorizedResponse("token", invocation = invocation))

        assertNull(retried)
        assertEquals(0, forceRefreshCalls.get())
    }
}
