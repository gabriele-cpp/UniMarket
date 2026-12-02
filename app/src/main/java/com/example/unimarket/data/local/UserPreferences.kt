package com.example.unimarket.data.local

import android.content.Context
import android.content.SharedPreferences

/**
 * Penyimpanan sesi login. Hanya menyimpan id user yang sedang login;
 * data profil (nama, email, HP) selalu dibaca dari tabel users.
 */
class UserPreferences(context: Context) {
    private val prefs: SharedPreferences =
        context.getSharedPreferences("unimarket_prefs", Context.MODE_PRIVATE)

    init {
        // Bersihkan key dari versi lama (sebelum ada tabel users).
        if (prefs.contains(LEGACY_IS_LOGGED_IN)) {
            prefs.edit()
                .remove(LEGACY_IS_LOGGED_IN)
                .remove(LEGACY_USER_EMAIL)
                .remove(LEGACY_USER_NAME)
                .apply()
        }
        if (prefs.contains(KEY_LAST_READ_CHAT)) {
            val edit = prefs.edit()
            getLoggedInUserId()?.let { id ->
                edit.putLong("${KEY_LAST_READ_CHAT}_$id", prefs.getLong(KEY_LAST_READ_CHAT, 0L))
            }
            edit.remove(KEY_LAST_READ_CHAT).apply()
        }
    }

    /** null jika belum login. */
    fun getLoggedInUserId(): Long? =
        prefs.getLong(KEY_LOGGED_IN_USER_ID, NO_USER).takeIf { it != NO_USER }

    fun setLoggedInUserId(userId: Long) {
        prefs.edit().putLong(KEY_LOGGED_IN_USER_ID, userId).apply()
    }

    fun getAccessToken(): String? =
        prefs.getString(KEY_ACCESS_TOKEN, null)

    fun getRefreshToken(): String? = prefs.getString(KEY_REFRESH_TOKEN, null)

    fun getUserUuid(): String? =
        prefs.getString(KEY_USER_UUID, null)

    @Synchronized
    fun saveAuthenticatedSession(userId: Long, uuid: String?, access: String?, refresh: String?) {
        prefs.edit().putLong(KEY_LOGGED_IN_USER_ID, userId).putString(KEY_USER_UUID, uuid)
            .putString(KEY_ACCESS_TOKEN, access).putString(KEY_REFRESH_TOKEN, refresh).apply()
    }

    @Synchronized
    fun rotateTokens(previous: String, access: String, refresh: String): Boolean {
        if (getRefreshToken() != previous) return false
        prefs.edit().putString(KEY_ACCESS_TOKEN, access).putString(KEY_REFRESH_TOKEN, refresh).apply()
        return true
    }

    fun getLastReadChatTimestamp(userId: Long): Long =
        prefs.getLong("${KEY_LAST_READ_CHAT}_$userId", 0L)

    fun setLastReadChatTimestamp(userId: Long, timestamp: Long) {
        prefs.edit().putLong("${KEY_LAST_READ_CHAT}_$userId", timestamp).apply()
    }

    @Synchronized
    fun clearSession() {
        prefs.edit()
            .remove(KEY_LOGGED_IN_USER_ID)
            .remove(KEY_ACCESS_TOKEN)
            .remove(KEY_REFRESH_TOKEN)
            .remove(KEY_USER_UUID)
            .remove(KEY_LAST_READ_CHAT)
            .apply()
    }

    companion object {
        private const val KEY_LOGGED_IN_USER_ID = "logged_in_user_id"
        private const val KEY_ACCESS_TOKEN = "access_token"
        private const val KEY_REFRESH_TOKEN = "refresh_token"
        private const val KEY_USER_UUID = "user_uuid"
        private const val KEY_LAST_READ_CHAT = "last_read_chat"
        private const val NO_USER = -1L

        private const val LEGACY_IS_LOGGED_IN = "is_logged_in"
        private const val LEGACY_USER_EMAIL = "user_email"
        private const val LEGACY_USER_NAME = "user_name"
    }
}
