package com.example.unimarket.data.repository

import com.example.unimarket.data.local.MessageDao
import com.example.unimarket.data.local.MessageEntity
import com.example.unimarket.data.local.ProductDao
import com.example.unimarket.data.local.UserPreferences
import com.example.unimarket.data.model.Conversation
import com.example.unimarket.data.model.Message
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged

class OfflineMessageRepository(
    private val messageDao: MessageDao,
    private val productDao: ProductDao,
    private val userPreferences: UserPreferences? = null
) : MessageRepository {

    private val readTimestamps = MutableStateFlow(emptyMap<Long, Long>())

    override fun getMessages(productId: Int, buyerId: Long): Flow<List<Message>> =
        messageDao.getMessages(productId, buyerId).map { list -> list.map { it.toMessage() } }

    override fun getConversations(userId: Long): Flow<List<Conversation>> =
        messageDao.getConversations(userId)

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun observeUnreadCount(userId: Long): Flow<Int> =
        readTimestamps.map { it[userId] ?: userPreferences?.getLastReadChatTimestamp(userId) ?: 0L }
            .distinctUntilChanged()
            .flatMapLatest { timestamp -> messageDao.observeUnreadCount(userId, timestamp) }

    @Synchronized
    override fun markMessagesAsRead(userId: Long, throughTimestamp: Long) {
        val previous = readTimestamps.value[userId] ?: userPreferences?.getLastReadChatTimestamp(userId) ?: 0L
        if (throughTimestamp <= previous) return
        userPreferences?.setLastReadChatTimestamp(userId, throughTimestamp)
        readTimestamps.value += userId to throughTimestamp
    }

    override suspend fun sendMessage(
        productId: Int,
        buyerId: Long,
        senderId: Long,
        text: String
    ): SendMessageResult {
        val trimmed = text.trim()
        validateMessage(productId, buyerId, senderId, trimmed)?.let { return it }
        messageDao.insert(MessageEntity(productId = productId, buyerId = buyerId, senderId = senderId, text = trimmed))
        return SendMessageResult.Success
    }

    internal suspend fun validateMessage(
        productId: Int, buyerId: Long, senderId: Long, trimmed: String
    ): SendMessageResult.Error? {
        if (trimmed.isEmpty()) return SendMessageResult.Error(ChatErrors.EMPTY)
        if (trimmed.length > ChatErrors.MAX_LENGTH) return SendMessageResult.Error(ChatErrors.TOO_LONG)
        val product = productDao.getProductEntityById(productId)
            ?: return SendMessageResult.Error(ChatErrors.PRODUCT_NOT_FOUND)
        if (buyerId == product.sellerId) return SendMessageResult.Error(ChatErrors.OWN_PRODUCT)
        if (senderId != buyerId && senderId != product.sellerId) return SendMessageResult.Error(ChatErrors.NOT_PARTICIPANT)
        return null
    }
}
