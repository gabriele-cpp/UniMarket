package com.example.unimarket.data.repository

import androidx.test.ext.junit.runners.AndroidJUnit4
import android.content.ContextWrapper
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import com.example.unimarket.data.local.MessageEntity
import com.example.unimarket.data.local.UniMarketDatabase
import com.example.unimarket.data.local.UserPreferences
import com.example.unimarket.data.remote.SupabaseApi
import com.example.unimarket.data.remote.SupabaseAuthResponse
import com.example.unimarket.data.remote.SupabaseLoginRequest
import com.example.unimarket.data.remote.SupabaseMessageDto
import com.example.unimarket.data.remote.SupabaseProductDto
import com.example.unimarket.data.remote.SupabaseProfileDto
import com.example.unimarket.data.remote.SupabaseSignUpRequest
import com.example.unimarket.data.remote.SupabaseStorageUploadResponse
import com.example.unimarket.data.remote.SupabaseUpdateProfileRequest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import okhttp3.RequestBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/**
 * Respons REST dan sinkronisasi inbox harus menampilkan satu baris per ID pesan server.
 *
 * Memakai Room in-memory dan SupabaseApi palsu, jadi tidak menyentuh Supabase sungguhan.
 */
@RunWith(AndroidJUnit4::class)
class SupabaseMessageRepositoryTest {

    private lateinit var db: UniMarketDatabase
    private lateinit var api: FakeSupabaseApi
    private lateinit var scope: CoroutineScope
    private lateinit var repository: SupabaseMessageRepository
    private lateinit var seed: Seed
    private lateinit var prefs: UserPreferences
    private var productId = 0
    private var migrationDatabaseName: String? = null

    @Before
    fun setUp() = runBlocking {
        db = inMemoryDatabase()
        seed = db.seedBasics()
        productId = db.insertProduct(seed.sellerId, "Kalkulator")
        api = FakeSupabaseApi()
        val isolated = object : ContextWrapper(targetContext) {
            override fun getSharedPreferences(name: String, mode: Int) =
                baseContext.getSharedPreferences("chat_repository_test_$name", mode)
        }
        prefs = UserPreferences(isolated)
        prefs.setLoggedInUserId(seed.buyerId)
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        bindRepository()
    }

    private fun bindRepository() {
        repository = SupabaseMessageRepository(
            supabaseApi = api,
            messageDao = db.messageDao(),
            productDao = db.productDao(),
            userDao = db.userDao(),
            coroutineScope = scope,
            context = targetContext,
            userPreferences = prefs,
            realtime = null
        )
    }

    @After
    fun tearDown() {
        scope.cancel()
        prefs.clearSession()
        db.close()
        migrationDatabaseName?.let { targetContext.deleteDatabase(it) }
    }

    private suspend fun localMessages() = db.messageDao().getMessages(productId, seed.buyerId).first()

    @Test
    fun ownMessage_withServerClockFarAhead_isStoredOnce_withServerTime() = runBlocking {
        api.serverClockOffsetMs = 10 * 60 * 1000L   // jam server 10 menit lebih cepat dari HP

        repository.sendMessage(productId, seed.buyerId, seed.buyerId, "p")

        val messages = localMessages()
        assertEquals(1, messages.size)
        assertEquals("p", messages.single().text)
        assertEquals(api.lastCreatedAtMillis, messages.single().timestamp)
    }

    @Test
    fun ownMessage_stillSingle_afterLaterFullSync() = runBlocking {
        api.serverClockOffsetMs = 10 * 60 * 1000L
        repository.sendMessage(productId, seed.buyerId, seed.buyerId, "p")

        repository.syncInbox()

        assertEquals(1, localMessages().size)
    }

    @Test
    fun ownMessage_syncArrivingBeforeRestResponse_isNotDuplicated() = runBlocking {
        api.serverClockOffsetMs = 10 * 60 * 1000L
        // Sinkronisasi berjalan saat request kirim pesan belum selesai (kondisi balapan
        // yang sama dengan event realtime yang tiba sebelum respons REST).
        api.beforeInsertReturns = {
            repository.syncInbox()
            assertEquals(api.lastCreatedAtMillis, localMessages().single().timestamp)
        }

        repository.sendMessage(productId, seed.buyerId, seed.buyerId, "p")

        val messages = localMessages()
        assertEquals(1, messages.size)
        assertEquals(api.lastCreatedAtMillis, messages.single().timestamp)
    }

    @Test
    fun sameTextSentTwice_keepsBothMessages() = runBlocking {
        api.fixedServerTime = 1_750_000_000_000L
        repository.sendMessage(productId, seed.buyerId, seed.buyerId, "p")
        repository.sendMessage(productId, seed.buyerId, seed.buyerId, "p")

        assertEquals(listOf("p", "p"), localMessages().map { it.text })
    }

    @Test
    fun firstBuyerMessageAppearsInSellerInbox_butNotUnrelatedAccount() = runBlocking {
        api.addServerMessage("bima@kampus.ac.id", "Bima Pembeli", "Masih tersedia?")
        prefs.setLoggedInUserId(seed.otherUserId)
        repository.syncInbox()
        assertEquals(emptyList<MessageEntity>(), localMessages())
        prefs.setLoggedInUserId(seed.sellerId)
        repository.syncInbox()
        assertEquals("Masih tersedia?", db.messageDao().getConversations(seed.sellerId).first().single().lastMessage)
    }

    @Test
    fun migrationFromV7_preservesMessageAndLinksItOnceWhenSynced() = runBlocking {
        val time = 1_750_000_000_000L
        api.fixedServerTime = time
        val name = "chat-migration-${java.util.UUID.randomUUID()}.db"
        migrationDatabaseName = name
        db.close()
        // Semua tabel selain messages mempunyai skema yang sama pada v7 dan v8.
        db = Room.databaseBuilder(targetContext, UniMarketDatabase::class.java, name).build()
        seed = db.seedBasics()
        productId = db.insertProduct(seed.sellerId, "Kalkulator")
        prefs.setLoggedInUserId(seed.buyerId)
        db.close()
        SQLiteDatabase.openDatabase(targetContext.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READWRITE).use { old ->
            old.execSQL("DROP TABLE messages")
            old.execSQL("""
                CREATE TABLE messages(id INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                    productId INTEGER NOT NULL REFERENCES products(id) ON DELETE CASCADE,
                    buyerId INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                    senderId INTEGER NOT NULL REFERENCES users(id) ON DELETE CASCADE,
                    text TEXT NOT NULL, timestamp INTEGER NOT NULL)
            """.trimIndent())
            old.execSQL("CREATE INDEX index_messages_productId_buyerId_timestamp ON messages(productId,buyerId,timestamp)")
            old.execSQL("CREATE INDEX index_messages_buyerId ON messages(buyerId)")
            old.execSQL("CREATE INDEX index_messages_senderId ON messages(senderId)")
            old.execSQL("INSERT INTO messages VALUES(41,?,?,?,?,?)",
                arrayOf<Any>(productId, seed.buyerId, seed.sellerId, "Ya", time))
            old.version = 7
        }
        db = Room.databaseBuilder(targetContext, UniMarketDatabase::class.java, name)
            .addMigrations(UniMarketDatabase.MIGRATION_7_8).build()
        bindRepository()
        assertEquals(41L, localMessages().single().id)
        assertEquals(null, localMessages().single().remoteId)
        repeat(2) { api.addServerMessage("sari@kampus.ac.id", "Sari Penjual", "Ya") }
        repeat(2) { repository.syncInbox() }
        assertEquals(listOf(1L, 2L), localMessages().map { it.remoteId })
        assertEquals(41L, localMessages().first().id)
    }

    @Test
    fun messageFromOtherSide_isSavedOnce_evenWhenSyncedTwice() = runBlocking {
        api.addServerMessage(senderEmail = "sari@kampus.ac.id", senderName = "Sari Penjual", text = "Masih ada, kak")

        repository.syncInbox()
        val afterFirstSync = localMessages()
        repository.syncInbox()

        assertEquals(1, afterFirstSync.size)
        assertEquals(listOf("Masih ada, kak"), localMessages().map { it.text })
        assertEquals(seed.sellerId, localMessages().single().senderId)
    }

    @Test
    fun serverFailure_keepsFailedMessageOutOfInbox_andRetrySucceeds() = runBlocking {
        api.failInsert = true

        val result = repository.sendMessage(productId, seed.buyerId, seed.buyerId, "halo")

        assertEquals(SendMessageResult.Error(ChatErrors.UNCONFIRMED), result)
        assertEquals(emptyList<MessageEntity>(), localMessages())
        api.failInsert = false
        assertEquals(SendMessageResult.Success, repository.sendMessage(productId, seed.buyerId, seed.buyerId, "halo"))
        assertEquals(listOf("halo"), localMessages().map { it.text })
    }

    @Test
    fun lostResponse_isUnconfirmed_thenInboxRecoversServerMessage() = runBlocking {
        api.beforeInsertReturns = { throw IOException("Respons terputus setelah transaksi tersimpan") }
        assertEquals(SendMessageResult.Error(ChatErrors.UNCONFIRMED),
            repository.sendMessage(productId, seed.buyerId, seed.buyerId, "Halo"))
        repository.syncInbox()
        assertEquals(listOf("Halo"), localMessages().map { it.text })
        assertEquals(1, api.insertCalls)
    }

    @Test
    fun invalidMessage_isNotSentToServer() = runBlocking {
        val result = repository.sendMessage(productId, seed.buyerId, seed.otherUserId, "nimbrung")

        assertEquals(SendMessageResult.Error(ChatErrors.NOT_PARTICIPANT), result)
        assertEquals(0, api.insertCalls)
    }

    /** Server Supabase palsu untuk tabel messages. Endpoint lain tidak dipakai repository ini. */
    private inner class FakeSupabaseApi : SupabaseApi {
        private val serverMessages = mutableListOf<SupabaseMessageDto>()
        var serverClockOffsetMs = 0L
        var fixedServerTime: Long? = null
        var failInsert = false
        var insertCalls = 0
        var lastCreatedAtMillis = 0L
        var beforeInsertReturns: (suspend () -> Unit)? = null

        fun addServerMessage(senderEmail: String, senderName: String, text: String) {
            serverMessages += dto(senderEmail, senderName, text)
        }

        private fun dto(senderEmail: String, senderName: String, text: String): SupabaseMessageDto {
            val createdAt = fixedServerTime ?: (System.currentTimeMillis() + serverClockOffsetMs)
            lastCreatedAtMillis = createdAt
            return SupabaseMessageDto(
                id = serverMessages.size + 1L,
                product_id = productId,
                buyer_email = "bima@kampus.ac.id",
                sender_email = senderEmail,
                buyer_name = "Bima Pembeli",
                sender_name = senderName,
                text = text,
                // Format asli Supabase: mikrodetik + offset "+00:00"
                created_at = Instant.ofEpochMilli(createdAt).atOffset(ZoneOffset.UTC)
                    .format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSS'000'xxx"))
            )
        }

        override suspend fun getMessages(
            productIdFilter: String?, participantFilter: String?, offset: Int, limit: Int
        ): List<SupabaseMessageDto> = synchronized(serverMessages) {
            serverMessages.filter { message ->
                val buyerMatch = participantFilter?.contains(message.buyer_email) == true
                val ownedIds = participantFilter?.substringAfter("product_id.in.(", "")
                    ?.substringBefore(')')?.split(',').orEmpty()
                (productIdFilter == null || productIdFilter == "eq.${message.product_id}") &&
                    (buyerMatch || message.product_id.toString() in ownedIds)
            }.drop(offset).take(limit)
        }

        override suspend fun insertMessage(message: SupabaseMessageDto, prefer: String): List<SupabaseMessageDto> {
            insertCalls++
            if (failInsert) throw IOException("Tidak ada koneksi")
            val saved = dto(message.sender_email, message.sender_name.orEmpty(), message.text)
            synchronized(serverMessages) { serverMessages += saved }
            beforeInsertReturns?.invoke()
            return listOf(saved)
        }

        override suspend fun signUp(request: SupabaseSignUpRequest): SupabaseAuthResponse = unused()
        override suspend fun login(request: SupabaseLoginRequest): SupabaseAuthResponse = unused()
        override suspend fun getProfile(idFilter: String): List<SupabaseProfileDto> = unused()
        override suspend fun updateProfile(idFilter: String, body: SupabaseUpdateProfileRequest, prefer: String): List<SupabaseProfileDto> = unused()
        override suspend fun getProducts(categoryFilter: String?, beforeId: String?, limit: Int): List<SupabaseProductDto> = unused()
        override suspend fun searchProducts(orFilter: String): List<SupabaseProductDto> = unused()
        override suspend fun getProductById(idFilter: String): List<SupabaseProductDto> = unused()
        override suspend fun insertProduct(product: SupabaseProductDto, prefer: String): List<SupabaseProductDto> = unused()
        override suspend fun updateProduct(idFilter: String, body: RequestBody, prefer: String, sellerFilter: String?): List<SupabaseProductDto> = unused()
        override suspend fun deleteProduct(idFilter: String, sellerFilter: String, prefer: String): List<SupabaseProductDto> = unused()
        override suspend fun uploadImage(path: String, imageBytes: RequestBody, upsert: String): SupabaseStorageUploadResponse = unused()

        private fun unused(): Nothing = throw UnsupportedOperationException("Tidak dipakai di test chat")
    }
}
