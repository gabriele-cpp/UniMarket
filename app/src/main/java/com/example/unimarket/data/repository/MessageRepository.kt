package com.example.unimarket.data.repository

import com.example.unimarket.data.model.Conversation
import com.example.unimarket.data.model.Message
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Chat antara pembeli dan penjual (simulasi lokal di satu perangkat).
 * Satu percakapan = (productId, buyerId).
 */
interface MessageRepository {
    fun getMessages(productId: Int, buyerId: Long): Flow<List<Message>>

    fun getConversations(userId: Long): Flow<List<Conversation>>

    fun observeUnreadCount(userId: Long): Flow<Int>

    fun markMessagesAsRead(userId: Long, throughTimestamp: Long)

    suspend fun syncInbox() = Unit

    /** Realtime inbox listener, active while the app is in foreground. */
    fun realtimeInboxUpdates(): Flow<Unit> = emptyFlow()

    /** Suppress incoming notifications for this conversation until the screen leaves STARTED. */
    suspend fun whileConversationVisible(productId: Int, buyerId: Long) = Unit

    /**
     * Mengirim pesan. Hanya pembeli percakapan atau penjual barang yang boleh mengirim,
     * dan penjual tidak bisa menjadi "pembeli" untuk barangnya sendiri.
     */
    suspend fun sendMessage(productId: Int, buyerId: Long, senderId: Long, text: String): SendMessageResult
}

sealed class SendMessageResult {
    data object Success : SendMessageResult()
    data class Error(val message: String) : SendMessageResult()
}

object ChatErrors {
    const val SEND_FAILED = "Server menolak pesan. Coba kirim lagi."
    const val AUTH_REQUIRED = "Sesi Supabase tidak valid. Keluar lalu masuk lagi di perangkat ini."
    const val CHAT_ACCESS_DENIED = "Supabase menolak akses chat. Jalankan supabase/enable_realtime.sql di SQL Editor."
    const val UNCONFIRMED = "Pengiriman belum terkonfirmasi. Periksa percakapan sebelum mengirim ulang."
    const val EMPTY = "Pesan tidak boleh kosong"
    const val TOO_LONG = "Pesan terlalu panjang (maksimal 1000 karakter)"
    const val PRODUCT_NOT_FOUND = "Barang tidak ditemukan"
    const val OWN_PRODUCT = "Anda tidak bisa chat untuk barang milik sendiri"
    const val NOT_PARTICIPANT = "Anda bukan bagian dari percakapan ini"
    const val MAX_LENGTH = 1000
}
