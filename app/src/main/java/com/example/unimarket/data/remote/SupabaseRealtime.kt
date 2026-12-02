package com.example.unimarket.data.remote

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.UUID

/** Kejadian dari channel realtime pesan satu barang. */
sealed interface RealtimeMessageEvent {
    /** Channel siap menerima perubahan (juga dikirim ulang setiap kali tersambung kembali). */
    data object Subscribed : RealtimeMessageEvent

    /** Ada baris baru di tabel `messages` untuk barang yang didengarkan. */
    data class Inserted(val message: SupabaseMessageDto) : RealtimeMessageEvent
}

/** Subscriptions are closed automatically when the app leaves the foreground. */
class SupabaseRealtime(
    baseUrl: String,
    private val apiKey: String,
    private val client: OkHttpClient = OkHttpClient(),
    private val accessToken: () -> String? = { null }
) {
    private val gson = Gson()
    private val socketUrl: String =
        baseUrl.trimEnd('/')
            .replaceFirst("https://", "wss://")
            .replaceFirst("http://", "ws://") +
            "/realtime/v1/websocket?apikey=$apiKey&vsn=1.0.0"

    fun inboxMessageInserts(email: String, ownedProductIds: List<Int>): Flow<RealtimeMessageEvent> {
        val filters = buildList {
            add("buyer_email=eq.$email")
            ownedProductIds.chunked(100).forEach { add("product_id=in.(${it.joinToString(",")})") }
        }
        return messageChanges("realtime:inbox-${UUID.randomUUID()}", filters)
    }

    private fun messageChanges(topic: String, filters: List<String>): Flow<RealtimeMessageEvent> = callbackFlow {
        val ref = AtomicInteger(1)
        val token = withContext(Dispatchers.IO) { accessToken() }

        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(joinMessage(topic, filters, token))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val json = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return
                if (json.string("topic") != topic) return
                val payload = json.getAsJsonObject("payload")
                when (json.string("event")) {
                    "phx_reply" -> if (json.string("ref") == JOIN_REF && payload?.string("status") != "ok") {
                        close(IOException("Gagal bergabung ke channel realtime"))
                    }
                    "system" -> if (payload?.string("extension") == "postgres_changes") {
                        if (payload.string("status") == "ok") {
                            trySend(RealtimeMessageEvent.Subscribed)
                        } else {
                            close(IOException("Realtime menolak langganan: ${payload.string("message")}"))
                        }
                    }
                    "postgres_changes" -> {
                        val record = payload?.getAsJsonObject("data")?.getAsJsonObject("record") ?: return
                        runCatching { gson.fromJson(record, SupabaseMessageDto::class.java) }
                            .getOrNull()
                            ?.let {
                                if (trySend(RealtimeMessageEvent.Inserted(it)).isFailure) {
                                    close(IOException("Antrean pesan penuh, sinkronkan kembali"))
                                }
                            }
                    }
                    "phx_error", "phx_close" -> close(IOException("Channel realtime ditutup server"))
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                close(t)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                close(IOException("Koneksi realtime tertutup ($code)"))
            }
        }

        val socket = client.newWebSocket(Request.Builder().url(socketUrl).build(), listener)

        val heartbeat = heartbeat(socket, ref, token)

        awaitClose {
            heartbeat.cancel()
            socket.close(NORMAL_CLOSURE, null)
        }
    }.retryWhen { cause, attempt ->
        if (cause is CancellationException) return@retryWhen false
        // Sinyal hilang / server menutup koneksi: sambung lagi dengan jeda yang makin panjang.
        delay(minOf(MAX_RETRY_DELAY_MS, BASE_RETRY_DELAY_MS shl attempt.coerceAtMost(4).toInt()))
        true
    }

    /** Listens for any catalog change; caller refreshes a complete REST snapshot into Room. */
    fun productChanges(): Flow<Unit> = callbackFlow {
        val topic = "realtime:product-catalog"
        val ref = AtomicInteger(1)
        val token = withContext(Dispatchers.IO) { accessToken() }
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(joinProducts(topic, token))
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                val json = runCatching { JsonParser.parseString(text).asJsonObject }.getOrNull() ?: return
                if (json.string("topic") != topic) return
                val payload = json.getAsJsonObject("payload")
                when (json.string("event")) {
                    "phx_reply" -> if (json.string("ref") == JOIN_REF && payload?.string("status") != "ok") {
                        close(IOException("Gagal berlangganan perubahan produk"))
                    }
                    "system" -> if (payload?.string("extension") == "postgres_changes") {
                        if (payload.string("status") == "ok") trySend(Unit)
                        else close(IOException("Realtime produk menolak langganan"))
                    }
                    "postgres_changes" -> trySend(Unit)
                    "phx_error", "phx_close" -> close(IOException("Channel katalog realtime ditutup server"))
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                close(t)
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                close(IOException("Koneksi katalog realtime tertutup ($code)"))
            }
        }
        val socket = client.newWebSocket(Request.Builder().url(socketUrl).build(), listener)
        val heartbeat = heartbeat(socket, ref, token)
        awaitClose {
            heartbeat.cancel()
            socket.close(NORMAL_CLOSURE, null)
        }
    }.retryWhen { cause, attempt ->
        if (cause is CancellationException) return@retryWhen false
        delay(minOf(MAX_RETRY_DELAY_MS, BASE_RETRY_DELAY_MS shl attempt.coerceAtMost(4).toInt()))
        true
    }

    private fun CoroutineScope.heartbeat(socket: WebSocket, ref: AtomicInteger, joinedToken: String?) =
        launch(Dispatchers.IO) {
            while (isActive) {
                delay(HEARTBEAT_MS)
                // Rejoin with the rotated JWT and catch up on changes during the reconnect.
                val current = try {
                    accessToken()
                } catch (e: IOException) {
                    socket.cancel()
                    return@launch
                }
                if (current != joinedToken) {
                    socket.close(NORMAL_CLOSURE, "Session changed")
                    return@launch
                }
                socket.send("""{"topic":"phoenix","event":"heartbeat","payload":{},"ref":"${ref.incrementAndGet()}"}""")
            }
        }

    private fun joinMessage(topic: String, filters: List<String>, token: String?): String {
        val changes = filters.map { filter ->
            mapOf("event" to "INSERT", "schema" to "public", "table" to "messages", "filter" to filter)
        }
        return join(topic, changes, token)
    }

    private fun joinProducts(topic: String, token: String?) =
        join(topic, listOf(mapOf("event" to "*", "schema" to "public", "table" to "products")), token)

    private fun join(topic: String, changes: List<Map<String, String>>, token: String?): String {
        val payload = JsonObject().apply {
            add("config", gson.toJsonTree(mapOf("private" to false, "postgres_changes" to changes)))
            token?.let { addProperty("access_token", it) }
        }
        return gson.toJson(mapOf(
            "topic" to topic, "event" to "phx_join", "ref" to JOIN_REF,
            "join_ref" to JOIN_REF, "payload" to payload
        ))
    }

    private fun JsonObject.string(key: String): String? =
        get(key)?.takeIf { it.isJsonPrimitive }?.asString

    private companion object {
        const val JOIN_REF = "1"
        const val HEARTBEAT_MS = 25_000L
        const val BASE_RETRY_DELAY_MS = 2_000L
        const val MAX_RETRY_DELAY_MS = 30_000L
        const val NORMAL_CLOSURE = 1000
    }
}
