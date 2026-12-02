package com.example.unimarket.data.repository

import android.content.Context
import com.example.unimarket.data.local.MessageDao
import com.example.unimarket.data.local.MessageEntity
import com.example.unimarket.data.local.ProductDao
import com.example.unimarket.data.local.UserDao
import com.example.unimarket.data.local.UserEntity
import com.example.unimarket.data.local.UserPreferences
import com.example.unimarket.data.model.Conversation
import com.example.unimarket.data.model.Message
import com.example.unimarket.data.remote.RealtimeMessageEvent
import com.example.unimarket.data.remote.SupabaseApi
import com.example.unimarket.data.remote.SupabaseMessageDto
import com.example.unimarket.data.remote.SupabaseRealtime
import com.example.unimarket.ui.util.NotificationHelper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.OffsetDateTime

class SupabaseMessageRepository(
    private val supabaseApi: SupabaseApi,
    private val messageDao: MessageDao,
    private val productDao: ProductDao,
    private val userDao: UserDao,
    private val coroutineScope: CoroutineScope,
    private val context: Context,
    private val userPreferences: UserPreferences,
    /** Null = tanpa realtime (pesan baru hanya diambil saat layar dibuka). */
    private val realtime: SupabaseRealtime? = null
) : MessageRepository {

    private val offlineRepo = OfflineMessageRepository(messageDao, productDao, userPreferences)
    private val saveMutex = Mutex()
    @Volatile private var visibleConversation: Pair<Int, String>? = null

    override fun getMessages(productId: Int, buyerId: Long): Flow<List<Message>> {
        // Ambil pesan terbaru dari Supabase di background
        coroutineScope.launch(Dispatchers.IO) {
            syncMessages(productId)
        }
        return offlineRepo.getMessages(productId, buyerId)
    }

    override fun getConversations(userId: Long): Flow<List<Conversation>> {
        // Ambil semua pesan percakapan dari Supabase di background
        coroutineScope.launch(Dispatchers.IO) {
            syncMessages(null)
        }
        return offlineRepo.getConversations(userId)
    }

    override fun observeUnreadCount(userId: Long): Flow<Int> =
        offlineRepo.observeUnreadCount(userId)

    override fun markMessagesAsRead(userId: Long, throughTimestamp: Long) {
        offlineRepo.markMessagesAsRead(userId, throughTimestamp)
    }

    override suspend fun syncInbox() = syncMessages(productId = null)

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun realtimeInboxUpdates(): Flow<Unit> {
        val realtimeClient = realtime ?: return emptyFlow()
        return flow {
            val userId = userPreferences.getLoggedInUserId() ?: return@flow
            val email = userDao.getUserById(userId)?.email?.takeIf { it.isNotBlank() } ?: return@flow
            // Rejoin and catch up when a product is first cached or changes owner.
            // Ordinary stock/price updates do not change this projection.
            emitAll(productDao.observeInboxProducts().distinctUntilChanged().flatMapLatest { products ->
                val owned = products.filter { it.sellerId == userId }.map { it.id }
                realtimeClient.inboxMessageInserts(email, owned).map { event ->
                    when (event) {
                        RealtimeMessageEvent.Subscribed -> syncMessages(productId = null)
                        is RealtimeMessageEvent.Inserted -> try {
                            saveForParticipant(event.message, userId, email)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            android.util.Log.e("SupabaseMessage", "Gagal menyimpan pesan realtime", e)
                            Unit
                        }
                    }
                }
            })
        }.flowOn(Dispatchers.IO)
    }

    override suspend fun sendMessage(
        productId: Int,
        buyerId: Long,
        senderId: Long,
        text: String
    ): SendMessageResult = withContext(Dispatchers.IO) {
        val trimmed = text.trim()
        if (userPreferences.getLoggedInUserId() != senderId) {
            return@withContext SendMessageResult.Error(ChatErrors.NOT_PARTICIPANT)
        }
        offlineRepo.validateMessage(productId, buyerId, senderId, trimmed)?.let { return@withContext it }
        val buyer = userDao.getUserById(buyerId)
            ?: return@withContext SendMessageResult.Error(ChatErrors.NOT_PARTICIPANT)
        val sender = userDao.getUserById(senderId)
            ?: return@withContext SendMessageResult.Error(ChatErrors.NOT_PARTICIPANT)
        val outgoing = SupabaseMessageDto(
            product_id = productId, buyer_email = buyer.email, sender_email = sender.email,
            buyer_name = buyer.name, sender_name = sender.name, text = trimmed
        )
        val saved = try {
            supabaseApi.insertMessage(outgoing).singleOrNull()
        } catch (e: CancellationException) {
            throw e
        } catch (e: java.io.IOException) {
            return@withContext SendMessageResult.Error(ChatErrors.UNCONFIRMED)
        } catch (e: retrofit2.HttpException) {
            val reason = when {
                e.code() == 401 -> ChatErrors.AUTH_REQUIRED
                e.code() == 403 -> ChatErrors.CHAT_ACCESS_DENIED
                e.code() >= 500 || e.code() == 408 -> ChatErrors.UNCONFIRMED
                else -> ChatErrors.SEND_FAILED
            }
            android.util.Log.e("SupabaseMessage", "Ditolak Supabase saat mengirim pesan (HTTP ${e.code()})", e)
            return@withContext SendMessageResult.Error(reason)
        }
        if (saved?.id == null) return@withContext SendMessageResult.Error(ChatErrors.UNCONFIRMED)
        // Respons REST dan Realtime bisa tiba dalam urutan apa pun, keduanya merujuk ID server yang sama.
        try {
            saveMutex.withLock { saveRemoteMessage(saved, currentUserEmail = null, notify = false) }
        } catch (e: android.database.sqlite.SQLiteException) {
            // Server sudah mengonfirmasi; sinkronisasi berikutnya dapat mengisi cache kembali.
            android.util.Log.e("SupabaseMessage", "Gagal menyimpan pesan terkonfirmasi ke Room", e)
        }
        SendMessageResult.Success
    }

    override suspend fun whileConversationVisible(productId: Int, buyerId: Long) {
        val email = userDao.getUserById(buyerId)?.email ?: return
        val conversation = productId to email
        visibleConversation = conversation
        try {
            awaitCancellation()
        } finally {
            if (visibleConversation === conversation) visibleConversation = null
        }
    }

    private suspend fun syncMessages(productId: Int?) {
        try {
            val filter = if (productId != null) "eq.$productId" else null
            val currentUserId = userPreferences.getLoggedInUserId() ?: return
            val currentUserEmail = userDao.getUserById(currentUserId)?.email
                ?.takeIf { it.isNotBlank() } ?: return
            val owned = productDao.observeInboxProducts().first()
                .filter { it.sellerId == currentUserId && (productId == null || productId == it.id) }
                .map { it.id }
            // Quote PostgREST logical-filter values, including punctuation in email addresses.
            val quotedEmail = currentUserEmail.replace("\\", "\\\\").replace("\"", "\\\"")
            val batches = owned.chunked(100).ifEmpty { listOf(emptyList()) }
            for ((index, ids) in batches.withIndex()) {
                val terms = buildList {
                    if (index == 0) add("buyer_email.eq.\"$quotedEmail\"")
                    if (ids.isNotEmpty()) add("product_id.in.(${ids.joinToString(",")})")
                }
                val participantFilter = terms.joinToString(",", "(", ")")
                var offset = 0
                do {
                    if (userPreferences.getLoggedInUserId() != currentUserId) return
                    val page = supabaseApi.getMessages(filter, participantFilter, offset, 100)
                    if (page.isEmpty()) break
                    val cached = messageDao.existingRemoteIds(page.mapNotNull { it.id }).toHashSet()
                    for (dto in page) {
                        if (dto.id !in cached) saveForParticipant(dto, currentUserId, currentUserEmail)
                    }
                    offset += page.size
                } while (true)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            android.util.Log.e("SupabaseMessage", "Gagal sinkron pesan: ${e.message}")
        }
    }

    private suspend fun saveForParticipant(dto: SupabaseMessageDto, userId: Long, email: String) {
        saveMutex.withLock {
            if (userPreferences.getLoggedInUserId() != userId) return
            if (!email.equals(dto.buyer_email, ignoreCase = true) &&
                productDao.getProductEntityById(dto.product_id)?.sellerId != userId) return
            val visible = visibleConversation
            val inOpenConversation = visible?.first == dto.product_id &&
                visible.second.equals(dto.buyer_email, ignoreCase = true)
            saveRemoteMessage(dto, currentUserEmail = email, notify = !inOpenConversation)
        }
    }

    /**
     * Menyimpan satu pesan dari Supabase ke Room jika belum ada.
     * Harus dipanggil di dalam [saveMutex] agar sinkronisasi penuh dan realtime tidak
     * menyimpan pesan yang sama dua kali.
     */
    private suspend fun saveRemoteMessage(dto: SupabaseMessageDto, currentUserEmail: String?, notify: Boolean) {
        val remoteId = dto.id ?: return
        if (messageDao.containsRemoteId(remoteId) || productDao.getProductEntityById(dto.product_id) == null) return

        val timestamp = parseCreatedAt(dto.created_at)
        val localBuyerId = getOrCreateUserId(dto.buyer_name ?: "Pembeli", dto.buyer_email)
        val localSenderId = getOrCreateUserId(dto.sender_name ?: "Pengirim", dto.sender_email)
        val legacy = messageDao.findLegacyMessage(dto.product_id, localBuyerId, localSenderId, dto.text, timestamp)
        if (legacy != null) {
            messageDao.linkRemoteId(legacy, remoteId)
            return
        }
        messageDao.insert(
            MessageEntity(
                remoteId = remoteId, productId = dto.product_id, buyerId = localBuyerId,
                senderId = localSenderId, text = dto.text, timestamp = timestamp
            )
        )

        // Kirim notifikasi jika pesan baru BUKAN dari user saat ini
        if (notify && currentUserEmail != null && !dto.sender_email.equals(currentUserEmail, ignoreCase = true)) {
            NotificationHelper.showChatNotification(
                context = context,
                senderName = dto.sender_name ?: "Seseorang",
                messageText = dto.text,
                productId = dto.product_id,
                buyerId = localBuyerId
            )
        }
    }

    private suspend fun getOrCreateUserId(name: String, email: String): Long {
        return userDao.getOrInsertUser(
            UserEntity(name = name, email = email.trim().lowercase(), passwordHash = "", phone = "")
        )
    }

    private fun parseCreatedAt(dateStr: String?): Long {
        if (dateStr.isNullOrBlank()) return System.currentTimeMillis()
        // Supabase mengirim "2026-11-26T01:56:30.743916+00:00". Instant.parse di Android lama
        // tidak menerima offset "+00:00", jadi coba OffsetDateTime dulu.
        return try {
            OffsetDateTime.parse(dateStr).toInstant().toEpochMilli()
        } catch (e: Exception) {
            try {
                Instant.parse(dateStr).toEpochMilli()
            } catch (e: Exception) {
                System.currentTimeMillis()
            }
        }
    }

}
