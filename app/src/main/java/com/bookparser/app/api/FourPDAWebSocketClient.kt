package com.bookparser.app.api

import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class FourPDAWebSocketClient(
    private val memberId: String,
    private val passHash: String,
    private val userAgent: String = "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/138.0.0.0 Mobile Safari/537.36"
) {
    companion object {
        private const val WS_URL = "wss://4pda.to/ws"
        private const val COMMAND_TIMEOUT_MS = 10_000L
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(10, TimeUnit.SECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .build()

    @Volatile
    private var webSocket: WebSocket? = null
    private val messageIdCounter = AtomicInteger(1)

    // Commands mapped by message ID (thread-safe across IO coroutine & OkHttp callback thread)
    private val pendingCommands = ConcurrentHashMap<Int, (Result<JSONArray>) -> Unit>()
    private val handshakeCompletion = AtomicReference<((Boolean) -> Unit)?>(null)

    private fun failAllPending(error: Throwable) {
        handshakeCompletion.getAndSet(null)?.invoke(false)
        val keys = pendingCommands.keys.toList()
        for (key in keys) {
            pendingCommands.remove(key)?.invoke(Result.failure(error))
        }
    }

    /**
     * Connects to the WebSocket and performs the "ah" handshake
     */
    suspend fun connect(): Boolean = try {
        withTimeout(COMMAND_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val cookieHeader = "member_id=$memberId; pass_hash=$passHash"
                val request = Request.Builder()
                    .url(WS_URL)
                    .addHeader("Cookie", cookieHeader)
                    .addHeader("User-Agent", userAgent)
                    .addHeader("Origin", "https://4pda.to")
                    .build()

                handshakeCompletion.set { success ->
                    if (continuation.isActive) {
                        continuation.resume(success)
                    }
                }

                continuation.invokeOnCancellation {
                    handshakeCompletion.set(null)
                }

                webSocket = client.newWebSocket(request, object : WebSocketListener() {
                    override fun onOpen(webSocket: WebSocket, response: Response) {
                        val handshakeId = messageIdCounter.getAndIncrement()
                        val handshakeContent = JSONArray().apply {
                            put(handshakeId)
                            put("ah")
                            put(147)
                            put("ru.fourpda.client-1.4.7")
                            put(userAgent)
                            put(0)
                            put(0)
                        }

                        pendingCommands[handshakeId] = { result ->
                            handshakeCompletion.getAndSet(null)?.invoke(result.isSuccess)
                        }

                        webSocket.send(handshakeContent.toString())
                    }

                    override fun onMessage(webSocket: WebSocket, text: String) {
                        handleMessageText(text)
                    }

                    override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) {
                        val text = bytes.string(java.nio.charset.Charset.forName("windows-1251"))
                        handleMessageText(text)
                    }

                    private fun handleMessageText(text: String) {
                        try {
                            val jsonArray = JSONArray(text)
                            val id = jsonArray.getInt(0)
                            pendingCommands.remove(id)?.invoke(Result.success(jsonArray))
                        } catch (_: Exception) {
                        }
                    }

                    override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                        failAllPending(Exception("WebSocket closed ($code): $reason"))
                    }

                    override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                        failAllPending(t)
                    }
                })
            }
        }
    } catch (_: Exception) {
        false
    }

    /**
     * Sends a command and waits for its response with timeout
     */
    private suspend fun sendCommand(command: String, args: List<Any>): JSONArray =
        withTimeout(COMMAND_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                val id = messageIdCounter.getAndIncrement()
                val jsonArray = JSONArray().apply {
                    put(id)
                    put(command)
                    args.forEach { put(it) }
                }

                pendingCommands[id] = { res ->
                    if (continuation.isActive) {
                        res.onSuccess { result ->
                            val status = result.optInt(1, -1)
                            if (status == 0 || command == "ah") {
                                continuation.resume(result)
                            } else {
                                continuation.resumeWithException(Exception("API returned error status: $status"))
                            }
                        }.onFailure { err ->
                            continuation.resumeWithException(err)
                        }
                    }
                }

                continuation.invokeOnCancellation {
                    pendingCommands.remove(id)
                }

                val sent = webSocket?.send(jsonArray.toString()) ?: false
                if (!sent) {
                    pendingCommands.remove(id)
                    if (continuation.isActive) {
                        continuation.resumeWithException(Exception("WebSocket is not connected"))
                    }
                }
            }
        }

    suspend fun forumJump(topicId: Int): JSONArray = sendCommand("fj", listOf(3, topicId))

    suspend fun forumRead(forumId: Int, topicId: Int): JSONArray = sendCommand("fr", listOf(forumId, topicId, 1))

    fun close() {
        failAllPending(Exception("WebSocket closed by client"))
        try { webSocket?.close(1000, "Done") } catch (_: Exception) {}
        webSocket = null
        try { client.dispatcher.executorService.shutdown() } catch (_: Exception) {}
    }

    suspend fun getPostData(postId: Int): JSONObject? {
        val fjResult = forumJump(postId)
        if (fjResult.optInt(1) != 0) return null

        val forumId = fjResult.getInt(2)
        val topicId = fjResult.getInt(3)

        val frResult = forumRead(forumId, topicId)
        if (frResult.optInt(1) != 0) return null

        val topicTitle = frResult.optJSONArray(3)?.optString(0) ?: "Unknown Title"
        val postsArray = frResult.optJSONArray(14) ?: return null

        var targetPost: JSONArray? = null
        var firstPost: JSONArray? = null

        for (i in 0 until postsArray.length()) {
            val post = postsArray.optJSONArray(i) ?: continue
            val pId = post.getInt(0)
            if (i == 0) firstPost = post
            if (pId == postId) {
                targetPost = post
                break
            }
        }

        if (targetPost == null) return null

        val authorId = targetPost.optString(2)
        val authorName = targetPost.optString(3)

        var totalDownloads = 0
        val bookAttachments = mutableListOf<JSONObject>()

        fun extractAttachments(post: JSONArray) {
            val attachments = post.optJSONArray(11) ?: return
            for (j in 0 until attachments.length()) {
                val att = attachments.optJSONArray(j) ?: continue
                val attId = att.optInt(0)
                val attFilename = att.optString(2)
                val attDownloads = att.optInt(4)
                val isBookFile = attFilename.endsWith(".fb2", true) ||
                    attFilename.endsWith(".epub", true) ||
                    attFilename.endsWith(".zip", true) ||
                    attFilename.endsWith(".pdf", true)

                if (isBookFile) {
                    totalDownloads += attDownloads
                    val encodedName = java.net.URLEncoder.encode(attFilename, "UTF-8").replace("+", "%20")
                    val url = "https://4pda.to/forum/dl/post/$attId/$encodedName"
                    if (bookAttachments.none { it.getString("url") == url }) {
                        bookAttachments.add(JSONObject().apply {
                            put("url", url)
                            put("name", attFilename)
                        })
                    }
                }
            }
        }

        extractAttachments(targetPost)
        if (bookAttachments.isEmpty() && firstPost != null && firstPost != targetPost) {
            extractAttachments(firstPost)
        }

        return JSONObject().apply {
            put("postId", postId)
            put("topicId", topicId)
            put("topicTitle", topicTitle)
            put("authorId", authorId)
            put("authorName", authorName)
            put("totalDownloads", totalDownloads)

            val filesArray = JSONArray()
            bookAttachments.forEach { filesArray.put(it) }
            put("bookAttachments", filesArray)
        }
    }
}
