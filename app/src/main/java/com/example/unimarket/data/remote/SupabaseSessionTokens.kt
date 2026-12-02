package com.example.unimarket.data.remote

import com.example.unimarket.data.local.UserPreferences
import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.JsonParseException
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.Base64

/** Shared by REST and Realtime so only one caller rotates a single-use refresh token. */
class SupabaseSessionTokens(
    private val preferences: UserPreferences,
    baseUrl: String,
    private val apiKey: String,
    private val client: OkHttpClient = OkHttpClient()
) {
    private val refreshUrl = "${baseUrl.trimEnd('/')}/auth/v1/token?grant_type=refresh_token"
    private val gson = Gson()
    private var rotatedFrom: String? = null
    private var rotatedTo: String? = null

    @Synchronized
    fun accessToken(): String? {
        val access = preferences.getAccessToken() ?: return null
        val expiresAt = runCatching {
            val payload = Base64.getUrlDecoder().decode(access.split('.')[1]).decodeToString()
            JsonParser.parseString(payload).asJsonObject["exp"].asLong
        }.getOrNull()
        if (expiresAt != null && expiresAt <= System.currentTimeMillis() / 1000 + 60) {
            return renew(access) ?: access
        }
        return access
    }

    @Synchronized
    fun renew(rejectedAccess: String): String? {
        val refresh = synchronized(preferences) {
            val current = preferences.getAccessToken()
            // Another request may already have renewed this specific token.
            if (current != rejectedAccess) return current?.takeIf {
                rejectedAccess == rotatedFrom && it == rotatedTo
            }
            preferences.getRefreshToken()
        } ?: return null
        val json = gson.toJson(mapOf("refresh_token" to refresh))
        val request = Request.Builder().url(refreshUrl).header("apikey", apiKey)
            .post(json.toRequestBody("application/json".toMediaType())).build()
        client.newCall(request).execute().use { response ->
            if (!response.isSuccessful) return null
            val session = try {
                gson.fromJson(response.body?.charStream(), SupabaseAuthResponse::class.java)
            } catch (e: JsonParseException) {
                throw IOException("Respons sesi Supabase tidak valid", e)
            }
            val access = session?.access_token ?: throw IOException("Respons sesi Supabase tidak lengkap")
            val nextRefresh = session.refresh_token ?: throw IOException("Respons sesi Supabase tidak lengkap")
            if (!preferences.rotateTokens(refresh, access, nextRefresh)) {
                throw IOException("Akun sudah berganti")
            }
            rotatedFrom = rejectedAccess
            rotatedTo = access
            return access
        }
    }
}
