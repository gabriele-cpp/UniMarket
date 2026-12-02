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

    fun markMessagesAsRead()

    suspend fun syncInbox() = Unit

    /** Realtime inbox listener, active while the app is in foreground. */
    fun realtimeInboxUpdates(): Flow<Unit> = emptyFlow()

    /**
     * Mendengarkan pesan baru untuk barang [productId] secara realtime dan menyimpannya ke
     * database lokal (UI ikut ter-update lewat [getMessages]). Hanya aktif selama Flow
     * dikumpulkan, jadi koneksi cukup dibuka saat layar chat terlihat.
     * Implementasi lokal tidak punya server, jadi bawaannya tidak melakukan apa-apa.
     */
    fun realtimeUpdates(productId: Int): Flow<Unit> = emptyFlow()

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
    const val EMPTY = "Pesan tidak boleh kosong"
    const val TOO_LONG = "Pesan terlalu panjang (maksimal 1000 karakter)"
    const val PRODUCT_NOT_FOUND = "Barang tidak ditemukan"
    const val OWN_PRODUCT = "Anda tidak bisa chat untuk barang milik sendiri"
    const val NOT_PARTICIPANT = "Anda bukan bagian dari percakapan ini"
    const val MAX_LENGTH = 1000
}
