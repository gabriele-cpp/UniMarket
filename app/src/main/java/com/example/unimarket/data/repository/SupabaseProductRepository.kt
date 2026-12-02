package com.example.unimarket.data.repository

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import com.google.gson.JsonObject
import com.example.unimarket.data.local.UserPreferences
import com.example.unimarket.data.local.CategoryDao
import com.example.unimarket.data.local.ImageStorage
import com.example.unimarket.data.local.ProductDao
import com.example.unimarket.data.local.ProductEntity
import com.example.unimarket.data.local.UserDao
import com.example.unimarket.data.local.UserEntity
import com.example.unimarket.data.model.Product
import com.example.unimarket.data.model.ProductInput
import com.example.unimarket.data.model.ProductSort
import com.example.unimarket.data.model.ProductStatus
import com.example.unimarket.data.remote.SupabaseApi
import com.example.unimarket.data.remote.SupabaseProductDto
import com.example.unimarket.data.remote.SupabaseRealtime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.File
import okhttp3.RequestBody.Companion.asRequestBody
import java.time.OffsetDateTime
import java.util.UUID

class SupabaseProductRepository(
    private val supabaseApi: SupabaseApi,
    private val realtime: SupabaseRealtime,
    private val productDao: ProductDao,
    private val categoryDao: CategoryDao,
    private val userDao: UserDao,
    private val imageStorage: ImageStorage,
    private val context: Context,
    private val supabaseBaseUrl: String,
    private val coroutineScope: CoroutineScope,
    private val userPreferences: UserPreferences
) : ProductRepository {

    private val offlineRepo = OfflineProductRepository(productDao, imageStorage)
    private val syncMutex = Mutex()
    private var lastSyncStarted = -1L
    private var lastSyncFinished = -1L
    private var lastSyncAccount: Long? = null

    suspend fun syncWithSupabase(force: Boolean = false) {
        val requestedAt = SystemClock.elapsedRealtimeNanos()
        syncMutex.withLock {
            val account = userPreferences.getLoggedInUserId()
            val uuid = userPreferences.getUserUuid()
            if (account == lastSyncAccount && (lastSyncStarted >= requestedAt ||
                    (!force && lastSyncFinished >= 0 && requestedAt - lastSyncFinished < 30_000_000_000L))) return
            val startedAt = SystemClock.elapsedRealtimeNanos()
            try {
                // A server may cap page sizes below the requested limit. Stop only on an empty page.
                val entities = mutableListOf<ProductEntity>()
                val sellers = mutableMapOf<String, Long>()
                var cursor: Int? = null
                while (true) {
                    val page = supabaseApi.getProducts(beforeId = cursor?.let { "lt.$it" })
                    if (page.isEmpty()) break
                    for (dto in page) {
                        val entity = toEntity(dto, account, uuid, sellers)
                        check(cursor == null || entity.id < cursor) { "Urutan ID katalog tidak valid" }
                        entities += entity
                        cursor = entity.id
                    }
                }
                if (account != userPreferences.getLoggedInUserId() || uuid != userPreferences.getUserUuid()) return
                val sold = productDao.applyCatalogSnapshot(entities, account)
                lastSyncStarted = startedAt
                lastSyncFinished = SystemClock.elapsedRealtimeNanos()
                lastSyncAccount = account
                for (title in sold) {
                    com.example.unimarket.ui.util.NotificationHelper.showOrderNotification(
                        context, "Barang Terjual! 📦", "Ada yang membeli barang '$title'!"
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                android.util.Log.e("SupabaseProduct", "Gagal sinkron katalog", e)
            }
        }
    }

    private suspend fun toEntity(
        dto: SupabaseProductDto,
        account: Long?,
        uuid: String?,
        sellers: MutableMap<String, Long> = mutableMapOf()
    ): ProductEntity {
        val id = requireNotNull(dto.id)
        require(id in 1..Int.MAX_VALUE.toLong())
        val sellerName = dto.seller.trim().ifEmpty { "Penjual" }
        val sellerId = if (account != null && !uuid.isNullOrBlank() && uuid == dto.seller_id) {
            account
        } else {
            // These local identities cannot collide with a login email or another seller's name.
            val identity = dto.seller_id?.takeIf { it.isNotBlank() }?.let { "seller:$it" }
                ?: "legacy-seller:${sellerName.lowercase()}"
            sellers.getOrPut(identity) {
                userDao.getOrInsertUser(UserEntity(name = sellerName, email = identity, passwordHash = "", phone = ""))
            }
        }
        val stock = dto.stock ?: 1
        return ProductEntity(
            id = id.toInt(),
            title = dto.title,
            price = dto.price.filter(Char::isDigit).toLongOrNull() ?: 0,
            categoryId = when (dto.category) {
                "Elektronik" -> 2
                "Perlengkapan" -> 3
                "Alat Kuliah" -> 4
                else -> 1
            },
            condition = dto.condition,
            sellerId = sellerId,
            description = dto.description,
            imageUri = dto.image_uri,
            location = dto.location,
            deliveryMethod = dto.delivery_method,
            status = if (stock <= 0) ProductStatus.TERJUAL else
                ProductStatus.entries.firstOrNull { it.name.equals(dto.status, ignoreCase = true) } ?: ProductStatus.TERSEDIA,
            stock = stock,
            createdAt = dto.created_at?.let { runCatching { OffsetDateTime.parse(it).toInstant().toEpochMilli() }.getOrNull() } ?: 0L
        )
    }

    override fun getProductsByCategory(categoryId: Int?): Flow<List<Product>> {
        // Picu sinkronisasi hanya jika cooldown sudah lewat (tidak membebani jaringan di tiap tab filter)
        coroutineScope.launch(Dispatchers.IO) { syncWithSupabase(force = false) }
        return offlineRepo.getProductsByCategory(categoryId)
    }

    override fun searchProducts(
        query: String,
        categoryId: Int?,
        sort: ProductSort
    ): Flow<List<Product>> =
        offlineRepo.searchProducts(query, categoryId, sort)

    override fun getProductsBySeller(sellerId: Long): Flow<List<Product>> =
        offlineRepo.getProductsBySeller(sellerId)

    override fun countBySellerAndStatus(sellerId: Long, status: ProductStatus): Flow<Int> =
        offlineRepo.countBySellerAndStatus(sellerId, status)

    override fun observeProduct(id: Int): Flow<Product?> =
        offlineRepo.observeProduct(id)

    override suspend fun getProductById(id: Int): Product? =
        offlineRepo.getProductById(id)

    override suspend fun addProduct(input: ProductInput): Long = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            val uuid = requireNotNull(ownerUuid(input.sellerId)) { "Sesi penjual tidak tersedia" }
            val seller = requireNotNull(userDao.getUserById(input.sellerId))
            val dto = SupabaseProductDto(
                title = input.title, price = "Rp${input.price}", category = categoryName(input),
                condition = input.condition, seller = seller.name, seller_id = uuid, description = input.description,
                location = input.location, delivery_method = input.deliveryMethod,
                image_uri = uploadProductImage(input.imageUri), stock = input.stock
            )
            val saved = supabaseApi.insertProduct(dto).single()
            val entity = toEntity(saved, input.sellerId, uuid)
            productDao.upsertProduct(entity)
            entity.id.toLong()
        }
    }

    override suspend fun updateProduct(productId: Int, input: ProductInput): OwnershipResult = withContext(Dispatchers.IO) {
        syncMutex.withLock {
            val existing = productDao.getProductEntityById(productId) ?: return@withLock OwnershipResult.NOT_FOUND
            val uuid = ownerUuid(input.sellerId)
            if (existing.sellerId != input.sellerId || uuid == null) return@withLock OwnershipResult.NOT_OWNER
            val patch = JsonObject().apply {
                addProperty("title", input.title)
                addProperty("price", "Rp${input.price}")
                addProperty("category", categoryName(input))
                addProperty("condition", input.condition)
                addProperty("description", input.description)
                addProperty("location", input.location)
                addProperty("delivery_method", input.deliveryMethod)
                addProperty("stock", input.stock)
                addProperty("image_uri", uploadProductImage(input.imageUri))
            }
            val saved = supabaseApi.updateProduct("eq.$productId", patch.asBody(), sellerFilter = "eq.$uuid")
                .singleOrNull() ?: return@withLock OwnershipResult.NOT_FOUND
            productDao.upsertProduct(toEntity(saved, input.sellerId, uuid))
            if (existing.imageUri != saved.image_uri) imageStorage.deleteImage(existing.imageUri)
            OwnershipResult.SUCCESS
        }
    }

    override suspend fun updateStatus(productId: Int, requesterId: Long, status: ProductStatus): OwnershipResult =
        syncMutex.withLock {
            val existing = productDao.getProductEntityById(productId) ?: return@withLock OwnershipResult.NOT_FOUND
            val uuid = ownerUuid(requesterId)
            if (existing.sellerId != requesterId || uuid == null) return@withLock OwnershipResult.NOT_OWNER
            val patch = JsonObject().apply { addProperty("status", status.name) }
            val saved = supabaseApi.updateProduct("eq.$productId", patch.asBody(), sellerFilter = "eq.$uuid")
                .singleOrNull() ?: return@withLock OwnershipResult.NOT_FOUND
            productDao.upsertProduct(toEntity(saved, requesterId, uuid))
            OwnershipResult.SUCCESS
        }

    private fun ownerUuid(requesterId: Long): String? =
        userPreferences.getUserUuid()?.takeIf { it.isNotBlank() && userPreferences.getLoggedInUserId() == requesterId }

    private suspend fun categoryName(input: ProductInput): String =
        requireNotNull(categoryDao.getCategoryById(input.categoryId)).name

    private fun JsonObject.asBody() = toString().toRequestBody("application/json".toMediaTypeOrNull())

    private suspend fun uploadProductImage(source: String?): String? {
        if (source.isNullOrBlank() || source.startsWith("https://") || source.startsWith("http://")) return source
        val uri = Uri.parse(source)
        val temporary = uri.scheme == "content" || uri.scheme == "file"
        val file = File(if (temporary) imageStorage.importImage(source) else source)
        try {
            val mime = if (temporary) context.contentResolver.getType(uri) ?: "image/jpeg" else "image/jpeg"
            val ext = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "jpg"
            val key = "prod_${UUID.randomUUID()}.$ext"
            supabaseApi.uploadImage(key, file.asRequestBody(mime.toMediaTypeOrNull()))
            return "${supabaseBaseUrl.trimEnd('/')}/storage/v1/object/public/product-images/$key"
        } finally {
            if (temporary) file.delete()
        }
    }

    override suspend fun refresh() {
        syncWithSupabase(force = true)
    }

    override fun realtimeUpdates(): Flow<Unit> = realtime.productChanges()

    override suspend fun settleStock(productId: Int, markPaid: suspend () -> Boolean) {
        syncMutex.withLock {
            if (!markPaid()) return
            val current = requireNotNull(productDao.getProductEntityById(productId))
            val patch = JsonObject().apply {
                addProperty("stock", current.stock)
                addProperty("status", current.status.name)
            }
            check(supabaseApi.updateProduct("eq.$productId", patch.asBody()).size == 1)
        }
    }

    override suspend fun markProductSold(productId: Int) {
        withContext(Dispatchers.IO) {
            productDao.setStatus(productId, ProductStatus.TERJUAL)
            try {
                supabaseApi.updateProduct(
                    idFilter = "eq.$productId",
                    body = JsonObject().apply { addProperty("status", ProductStatus.TERJUAL.name) }.asBody()
                )
            } catch (e: Exception) {
                android.util.Log.e("SupabaseProduct", "Gagal sinkron status TERJUAL ke Supabase: ${e.message}")
            }
        }
    }

    override suspend fun deleteProduct(productId: Int, requesterId: Long): OwnershipResult =
        syncMutex.withLock {
            val existing = productDao.getProductEntityById(productId) ?: return@withLock OwnershipResult.NOT_FOUND
            val uuid = ownerUuid(requesterId)
            if (existing.sellerId != requesterId || uuid == null) return@withLock OwnershipResult.NOT_OWNER
            val removed = supabaseApi.deleteProduct("eq.$productId", "eq.$uuid")
            if (removed.none { it.id == productId.toLong() }) return@withLock OwnershipResult.NOT_FOUND
            offlineRepo.deleteProduct(productId, requesterId)
        }
}
