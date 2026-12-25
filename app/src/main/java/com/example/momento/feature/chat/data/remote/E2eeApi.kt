package com.example.momento.feature.chat.data.remote

import com.example.momento.core.network.ApiResponse
import kotlinx.serialization.Serializable
import retrofit2.http.Body
import retrofit2.http.GET
import retrofit2.http.PUT
import retrofit2.http.Path

/** Public-key directory for end-to-end encrypted chat. Private keys never leave the device. */
interface E2eeApi {
    @PUT("users/me/e2ee-key")
    suspend fun registerKey(@Body body: E2eeKeyRequest)

    @GET("users/{userId}/e2ee-key")
    suspend fun getKey(@Path("userId") userId: String): ApiResponse<E2eeKeyDto>
}

@Serializable
data class E2eeKeyRequest(val publicKey: String)

@Serializable
data class E2eeKeyDto(val userId: String? = null, val publicKey: String? = null)
