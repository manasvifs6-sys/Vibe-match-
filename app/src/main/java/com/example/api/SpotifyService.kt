package com.example.api

import android.util.Base64
import com.squareup.moshi.Json
import com.squareup.moshi.JsonClass
import okhttp3.OkHttpClient
import retrofit2.Retrofit
import retrofit2.converter.moshi.MoshiConverterFactory
import retrofit2.http.*
import java.util.concurrent.TimeUnit

@JsonClass(generateAdapter = true)
data class SpotifyTokenResponse(
    @Json(name = "access_token") val accessToken: String,
    @Json(name = "token_type") val tokenType: String,
    @Json(name = "expires_in") val expiresIn: Int
)

@JsonClass(generateAdapter = true)
data class SpotifySearchResponse(
    @Json(name = "tracks") val tracks: SpotifyTracksContainer?
)

@JsonClass(generateAdapter = true)
data class SpotifyTracksContainer(
    @Json(name = "items") val items: List<SpotifyTrack>?
)

@JsonClass(generateAdapter = true)
data class SpotifyTrack(
    @Json(name = "name") val name: String,
    @Json(name = "artists") val artists: List<SpotifyArtist>?,
    @Json(name = "album") val album: SpotifyAlbum?,
    @Json(name = "duration_ms") val durationMs: Long,
    @Json(name = "external_urls") val externalUrls: Map<String, String>?
)

@JsonClass(generateAdapter = true)
data class SpotifyArtist(
    @Json(name = "name") val name: String
)

@JsonClass(generateAdapter = true)
data class SpotifyAlbum(
    @Json(name = "name") val name: String,
    @Json(name = "images") val images: List<SpotifyImage>?
)

@JsonClass(generateAdapter = true)
data class SpotifyImage(
    @Json(name = "url") val url: String,
    @Json(name = "height") val height: Int?,
    @Json(name = "width") val width: Int?
)

interface SpotifyApiService {
    @POST("https://accounts.spotify.com/api/token")
    @FormUrlEncoded
    suspend fun getAccessToken(
        @Header("Authorization") basicAuthHeader: String,
        @Field("grant_type") grantType: String = "client_credentials"
    ): SpotifyTokenResponse

    @GET("v1/search")
    suspend fun searchTracks(
        @Header("Authorization") bearerTokenHeader: String,
        @Query("q") query: String,
        @Query("type") type: String = "track",
        @Query("limit") limit: Int = 10
    ): SpotifySearchResponse
}

object SpotifyRetrofitClient {
    private const val BASE_URL = "https://api.spotify.com/"

    private val okHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    val service: SpotifyApiService by lazy {
        val retrofit = Retrofit.Builder()
            .baseUrl(BASE_URL)
            .client(okHttpClient)
            .addConverterFactory(MoshiConverterFactory.create(GeminiRetrofitClient.moshiInstance))
            .build()
        retrofit.create(SpotifyApiService::class.java)
    }

    /**
     * Helper to encode Client ID and Client Secret for Basic Authentication
     */
    fun getBasicAuthHeader(clientId: String, clientSecret: String): String {
        val raw = "$clientId:$clientSecret"
        val base64 = Base64.encodeToString(raw.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        return "Basic $base64"
    }
}
