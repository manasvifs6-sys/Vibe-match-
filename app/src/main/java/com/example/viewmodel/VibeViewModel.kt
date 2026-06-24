package com.example.viewmodel

import android.graphics.Bitmap
import android.util.Base64
import android.util.Log
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.example.BuildConfig
import com.example.api.*
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream

sealed class VibeUiState {
    object Idle : VibeUiState()
    object AnalyzingImage : VibeUiState()
    object FetchingSpotify : VibeUiState()
    data class Success(
        val vibeProfile: VibeProfile,
        val isRealSpotify: Boolean,
        val spotifyErrorMsg: String? = null
    ) : VibeUiState()
    data class Error(val message: String) : VibeUiState()
}

class VibeViewModel : ViewModel() {

    private val _uiState = MutableStateFlow<VibeUiState>(VibeUiState.Idle)
    val uiState: StateFlow<VibeUiState> = _uiState.asStateFlow()

    private val _selectedBitmap = MutableStateFlow<Bitmap?>(null)
    val selectedBitmap: StateFlow<Bitmap?> = _selectedBitmap.asStateFlow()

    private val _preferredLanguage = MutableStateFlow("English")
    val preferredLanguage: StateFlow<String> = _preferredLanguage.asStateFlow()

    val availableLanguages = listOf(
        "English", "Hindi", "Spanish", "Korean", "Japanese", "French", "German", "Punjabi", "Tamil", "Latin"
    )

    fun selectBitmap(bitmap: Bitmap?) {
        _selectedBitmap.value = bitmap
        // Reset state back to Idle when a new image is selected to allow fresh matching
        if (_uiState.value is VibeUiState.Success || _uiState.value is VibeUiState.Error) {
            _uiState.value = VibeUiState.Idle
        }
    }

    fun setPreferredLanguage(language: String) {
        _preferredLanguage.value = language
    }

    fun matchVibe() {
        val bitmap = _selectedBitmap.value
        if (bitmap == null) {
            _uiState.value = VibeUiState.Error("Please select or take an image first.")
            return
        }

        val geminiKey = BuildConfig.GEMINI_API_KEY
        if (geminiKey.isEmpty() || geminiKey == "MY_GEMINI_API_KEY") {
            _uiState.value = VibeUiState.Error("Gemini API Key is missing. Please add GEMINI_API_KEY to your Secrets panel.")
            return
        }

        val language = _preferredLanguage.value

        viewModelScope.launch(Dispatchers.IO) {
            _uiState.value = VibeUiState.AnalyzingImage
            try {
                // 1. Convert bitmap to Base64
                val base64Image = bitmap.toBase64()

                // 2. Construct the Gemini Prompt
                val prompt = """
                    Analyze the visual context of this image (its subjects, actions, lighting, colors, textures, and overall atmospheric vibe) and return a JSON object describing the perfect musical vibe and a custom playlist of real songs for it.
                    
                    Crucially, the user prefers songs in the language: "$language". The recommended mood, vibe, genres, artists, and track list MUST align with this language preference (for example, if language is 'Hindi', return popular and fitting Bollywood or Indian indie tracks; if 'Korean', return Korean indie or K-pop; if 'Spanish', Latin/Reggaeton or Spanish pop/rock).
                    
                    Strictly return ONLY a raw JSON object matching the following structure. Do NOT wrap the JSON in markdown code blocks like ```json ... ```, and do NOT write any additional text, markdown, or explanation.
                    
                    Structure:
                    {
                      "mood": "Short descriptive mood title (e.g., 'Rainy Mumbai Café', 'Summer Neon Highway')",
                      "vibe": "3-5 mood adjectives separated by commas (e.g., 'melancholic, cozy, introspective, warm')",
                      "genres": ["2-4 matching music genres"],
                      "artists": ["3-5 matching real artists appropriate for this vibe and language"],
                      "tracks": [
                        {
                          "title": "Real song title (by a real artist matching the style)",
                          "artist": "Artist name",
                          "album": "Album name",
                          "duration": "Estimated duration (e.g. '3:45')"
                        }
                      ]
                    }
                """.trimIndent()

                val request = GeminiRequest(
                    contents = listOf(
                        GeminiContent(
                            parts = listOf(
                                GeminiPart(text = prompt),
                                GeminiPart(inlineData = GeminiInlineData(mimeType = "image/jpeg", data = base64Image))
                            )
                        )
                    ),
                    generationConfig = GeminiGenerationConfig(
                        responseMimeType = "application/json",
                        temperature = 0.7f
                    )
                )

                // 3. Request from Gemini
                val response = GeminiRetrofitClient.service.generateContent(geminiKey, request)
                val rawText = response.candidates?.firstOrNull()?.content?.parts?.firstOrNull()?.text
                    ?: throw Exception("No response returned from Gemini Vision API.")

                // Parse the VibeProfile from Gemini JSON
                val cleanedText = cleanJson(rawText)
                val adapter = GeminiRetrofitClient.moshiInstance.adapter(VibeProfile::class.java)
                val initialVibeProfile = adapter.fromJson(cleanedText)
                    ?: throw Exception("Failed to parse Gemini analysis. Please try again.")

                // 4. Try to enrich playlist with real Spotify data if credentials are configured
                _uiState.value = VibeUiState.FetchingSpotify
                val (enrichedVibeProfile, isRealSpotify, spotifyError) = enrichWithSpotify(initialVibeProfile)

                _uiState.value = VibeUiState.Success(
                    vibeProfile = enrichedVibeProfile,
                    isRealSpotify = isRealSpotify,
                    spotifyErrorMsg = spotifyError
                )

            } catch (e: Exception) {
                Log.e("VibeViewModel", "Error matching vibe", e)
                _uiState.value = VibeUiState.Error(e.message ?: "An unexpected error occurred during analysis.")
            }
        }
    }

    /**
     * Enriches the Gemini-generated playlist with live data from the Spotify API.
     * Uses parallel coroutines to resolve multiple tracks concurrently.
     */
    private suspend fun enrichWithSpotify(profile: VibeProfile): Triple<VibeProfile, Boolean, String?> {
        val clientId = BuildConfig.SPOTIFY_CLIENT_ID
        val clientSecret = BuildConfig.SPOTIFY_CLIENT_SECRET

        // If Spotify credentials are not set, return the original profile as fallback immediately
        if (clientId.isEmpty() || clientSecret.isEmpty() ||
            clientId == "YOUR_SPOTIFY_CLIENT_ID" || clientSecret == "YOUR_SPOTIFY_CLIENT_SECRET"
        ) {
            return Triple(profile, false, "Spotify credentials not set. Showing AI recommended tracks.")
        }

        try {
            // Get Spotify Auth Token
            val authHeader = SpotifyRetrofitClient.getBasicAuthHeader(clientId, clientSecret)
            val tokenResponse = SpotifyRetrofitClient.service.getAccessToken(authHeader)
            val bearerToken = "Bearer ${tokenResponse.accessToken}"

            // Resolve each track in parallel using async
            val deferredTracks: List<Deferred<VibeTrack>> = profile.tracks.map { track ->
                viewModelScope.async(Dispatchers.IO) {
                    try {
                        val query = "${track.title} ${track.artist}"
                        val searchResponse = SpotifyRetrofitClient.service.searchTracks(bearerToken, query, limit = 1)
                        val realTrack = searchResponse.tracks?.items?.firstOrNull()

                        if (realTrack != null) {
                            val durationMin = (realTrack.durationMs / 1000) / 60
                            val durationSec = (realTrack.durationMs / 1000) % 60
                            val formattedDuration = String.format("%d:%02d", durationMin, durationSec)

                            VibeTrack(
                                title = realTrack.name,
                                artist = realTrack.artists?.joinToString(", ") { it.name } ?: track.artist,
                                album = realTrack.album?.name ?: track.album,
                                duration = formattedDuration,
                                spotifyUrl = realTrack.externalUrls?.get("spotify"),
                                albumArtUrl = realTrack.album?.images?.firstOrNull()?.url
                            )
                        } else {
                            // If no exact match found, keep original track
                            track
                        }
                    } catch (e: Exception) {
                        Log.e("VibeViewModel", "Error searching track: ${track.title}", e)
                        track // Fallback to original track
                    }
                }
            }

            val enrichedTracks = deferredTracks.awaitAll()
            return Triple(
                profile.copy(tracks = enrichedTracks),
                true,
                null
            )
        } catch (e: Exception) {
            Log.e("VibeViewModel", "Spotify API error", e)
            return Triple(profile, false, "Spotify connection failed: ${e.message}. Showing AI recommendations.")
        }
    }

    private fun Bitmap.toBase64(): String {
        val outputStream = ByteArrayOutputStream()
        compress(Bitmap.CompressFormat.JPEG, 85, outputStream)
        return Base64.encodeToString(outputStream.toByteArray(), Base64.NO_WRAP)
    }

    private fun cleanJson(raw: String): String {
        var clean = raw.trim()
        if (clean.startsWith("```")) {
            clean = clean.substringAfter("```")
            if (clean.startsWith("json")) {
                clean = clean.substringAfter("json")
            }
            clean = clean.substringBeforeLast("```")
        }
        return clean.trim()
    }
}
