package com.daylight.solos.bubbles.controlplane

import android.util.Log
import com.daylight.solos.bubbles.core.engine.BubbleStateEngine
import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.model.ErrorCode
import com.daylight.solos.bubbles.core.rpc.BubblesJson
import com.daylight.solos.bubbles.core.rpc.RpcCallerContext
import com.daylight.solos.bubbles.core.rpc.RpcDispatcher
import com.daylight.solos.bubbles.core.rpc.RpcError
import com.daylight.solos.bubbles.core.rpc.RpcRequest
import com.daylight.solos.bubbles.core.rpc.RpcResponse
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Lightweight, zero-heavy-deps loopback-only (`127.0.0.1:8765`, NEVER `0.0.0.0`) HTTP/1.1 + SSE
 * server implementing every Sol:OS Bubbles REST, SSE, and JSON-RPC 2.0 endpoint.
 *
 * Host AI agents and `cli/sol-bubble` reach DC-1 cleanly via `adb forward tcp:8765 tcp:8765`.
 */
class LocalHttpControlServer(
    private val engine: BubbleStateEngine,
    private val eventBus: WorkspaceEventBus = WorkspaceEventBus(engine),
    private val rpcExecutor: (RpcRequest) -> RpcResponse = RpcDispatcher(engine)::dispatch,
    val host: String = LOOPBACK_HOST,
    val port: Int = DEFAULT_PORT,
    private val requiredAuthToken: String? = null,
) {
    init {
        require(host == LOOPBACK_HOST || host == "localhost") {
            "Security invariant violated: LocalHttpControlServer may only bind to loopback (127.0.0.1), never '$host'."
        }
    }

    private val running = AtomicBoolean(false)
    private val reqCounter = AtomicInteger(0)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var workerPool: ExecutorService? = null

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return true
        return try {
            val loopbackAddr = InetAddress.getByName(LOOPBACK_HOST)
            val ss = ServerSocket().apply {
                reuseAddress = true
                bind(java.net.InetSocketAddress(loopbackAddr, port), 32)
            }
            serverSocket = ss
            val pool = Executors.newCachedThreadPool { r ->
                Thread(r, "solos-http-worker").apply { isDaemon = true }
            }
            workerPool = pool

            val thread = Thread({
                acceptLoop(ss, pool)
            }, "solos-http-accept").apply {
                isDaemon = true
                start()
            }
            acceptThread = thread
            runCatching { Log.i(TAG, "Loopback control plane listening on http://$LOOPBACK_HOST:${ss.localPort}") }
            true
        } catch (e: IOException) {
            running.set(false)
            runCatching { Log.e(TAG, "Failed to bind loopback HTTP server on $LOOPBACK_HOST:$port", e) }
            false
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        runCatching { serverSocket?.close() }
        serverSocket = null
        workerPool?.shutdownNow()
        workerPool = null
        acceptThread = null
    }

    fun isRunning(): Boolean = running.get()

    fun boundPort(): Int = serverSocket?.localPort ?: port

    /** Direct raw JSON-RPC 2.0 entry point (also used by ADB broadcast bridge & tests). */
    fun handleRpc(rawRequest: String, headerCaller: RpcCallerContext? = null): String {
        val parsed = runCatching {
            BubblesJson.decodeFromString(RpcRequest.serializer(), rawRequest)
        }.getOrElse { err ->
            val resp = RpcResponse(
                id = "invalid",
                ok = false,
                error = RpcError(
                    ErrorCode.INVALID_ARGUMENT,
                    "Malformed JSON-RPC request: ${err.message ?: "parse error"}",
                ),
            )
            return BubblesJson.encodeToString(RpcResponse.serializer(), resp)
        }

        val mergedCaller = mergeCaller(parsed.caller, headerCaller)
        if (!isTokenAuthorized(mergedCaller.authToken)) {
            val resp = RpcResponse(
                id = parsed.id,
                ok = false,
                error = RpcError(ErrorCode.PERMISSION_DENIED, "Invalid or missing bearer token."),
            )
            return BubblesJson.encodeToString(RpcResponse.serializer(), resp)
        }

        val response = runCatching {
            rpcExecutor(parsed.copy(caller = mergedCaller))
        }.getOrElse { err ->
            RpcResponse(
                id = parsed.id,
                ok = false,
                error = RpcError(ErrorCode.INTERNAL_ERROR, err.message ?: "Internal RPC failure"),
            )
        }
        return BubblesJson.encodeToString(RpcResponse.serializer(), response)
    }

    private fun acceptLoop(ss: ServerSocket, pool: ExecutorService) {
        while (running.get() && !ss.isClosed) {
            try {
                val client = ss.accept()
                pool.execute { handleClient(client) }
            } catch (_: SocketException) {
                break
            } catch (e: IOException) {
                if (running.get()) {
                    runCatching { Log.w(TAG, "Accept error: ${e.message}") }
                }
            }
        }
    }

    private fun handleClient(socket: Socket) {
        var keepOpenForSse = false
        try {
            socket.soTimeout = SOCKET_READ_TIMEOUT_MS
            val input = BufferedInputStream(socket.getInputStream())
            val output = BufferedOutputStream(socket.getOutputStream())

            val httpReq = parseHttpRequest(input) ?: return
            val headerCaller = extractCallerFromHeaders(httpReq.headers)

            if (httpReq.method == "GET" && httpReq.path == "/health") {
                val body = buildJsonObject {
                    put("ok", true)
                    put("service", "solos-bubbles")
                    put("host", LOOPBACK_HOST)
                    put("port", boundPort())
                    put("version", "0.1.0")
                    put("sseClients", eventBus.sseSubscriberCount())
                }.toString()
                writeJsonResponse(output, 200, "OK", body)
                return
            }

            if (!isTokenAuthorized(headerCaller.authToken) && httpReq.path != "/v1/rpc" && httpReq.path != "/rpc") {
                val errBody = BubblesJson.encodeToString(
                    RpcResponse.serializer(),
                    RpcResponse(
                        id = nextId(),
                        ok = false,
                        error = RpcError(ErrorCode.PERMISSION_DENIED, "Invalid or missing bearer token."),
                    ),
                )
                writeJsonResponse(output, 401, "Unauthorized", errBody)
                return
            }

            if (httpReq.method == "GET" && httpReq.path == "/v1/events") {
                keepOpenForSse = true
                handleSseStream(socket, output, httpReq.headers["last-event-id"])
                return
            }

            if (httpReq.method == "POST" && (httpReq.path == "/v1/rpc" || httpReq.path == "/rpc")) {
                val respJson = handleRpc(httpReq.body, headerCaller)
                writeJsonResponse(output, 200, "OK", respJson)
                return
            }

            val rpcResponse = routeRestRequest(httpReq, headerCaller)
            if (rpcResponse == null) {
                val notFound = BubblesJson.encodeToString(
                    RpcResponse.serializer(),
                    RpcResponse(
                        id = nextId(),
                        ok = false,
                        error = RpcError(ErrorCode.INVALID_ARGUMENT, "Unknown endpoint: ${httpReq.method} ${httpReq.path}"),
                    ),
                )
                writeJsonResponse(output, 404, "Not Found", notFound)
                return
            }

            val (statusCode, statusText) = httpStatusForRpc(rpcResponse)
            val body = BubblesJson.encodeToString(RpcResponse.serializer(), rpcResponse)
            writeJsonResponse(output, statusCode, statusText, body)
        } catch (_: IOException) {
            // Client closed connection or timed out.
        } finally {
            if (!keepOpenForSse) {
                runCatching { socket.close() }
            }
        }
    }

    private fun routeRestRequest(req: HttpRequest, caller: RpcCallerContext): RpcResponse? {
        val path = req.path
        val method = req.method
        val query = req.queryParams

        return when {
            method == "GET" && path == "/v1/workspace" -> {
                val params = buildJsonObject {
                    query["includeOverflow"]?.toBooleanStrictOrNull()?.let { put("includeOverflow", it) }
                }
                dispatchRest("bubbles.get_workspace", params, caller)
            }

            method == "GET" && path == "/v1/targets" -> {
                val params = buildJsonObject {
                    query["query"]?.let { put("query", it) }
                    query["packageFilter"]?.let { put("packageFilter", it) }
                    query["limit"]?.toIntOrNull()?.let { put("limit", it) }
                    query["kinds"]?.takeIf { it.isNotBlank() }?.let { raw ->
                        val items = raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                        put("kinds", JsonArray(items.map { JsonPrimitive(it) }))
                    }
                }
                dispatchRest("bubbles.list_available_targets", params, caller)
            }

            method == "POST" && path == "/v1/bubbles/app" ->
                dispatchJsonBody("bubbles.open_app", req.body, caller)

            method == "POST" && path == "/v1/bubbles/conversation" ->
                dispatchJsonBody("bubbles.open_conversation", req.body, caller)

            method == "POST" && path == "/v1/bubbles/link" ->
                dispatchJsonBody("bubbles.open_link", req.body, caller)

            method == "POST" && path == "/v1/bubbles/micro-tool" ->
                dispatchJsonBody("bubbles.open_micro_tool", req.body, caller)

            method == "POST" && path == "/v1/bubbles/clear-ai" ->
                dispatchJsonBody("bubbles.clear_ai_staged", req.body, caller, allowEmptyBody = true)

            method == "POST" && path == "/v1/presets/apply" ->
                dispatchJsonBody("bubbles.apply_workspace_preset", req.body, caller)

            method == "GET" && path == "/v1/audit" -> {
                val params = buildJsonObject {
                    query["sinceSeq"]?.toLongOrNull()?.let { put("sinceSeq", it) }
                    query["limit"]?.toIntOrNull()?.let { put("limit", it) }
                }
                dispatchRest("bubbles.get_audit_log", params, caller)
            }

            method == "POST" && path == "/v1/focus" ->
                dispatchJsonBody("bubbles.set_focus_mode", req.body, caller)

            method == "POST" && path == "/v1/permissions" ->
                dispatchJsonBody("bubbles.set_agent_permission", req.body, caller)

            method == "PATCH" && path.startsWith("/v1/bubbles/") && path.endsWith("/presentation") -> {
                val bubbleId = extractBubbleId(path, "/presentation") ?: return null
                dispatchJsonBodyWithBubbleId("bubbles.set_presentation", bubbleId, req.body, caller)
            }

            method == "PATCH" && path.startsWith("/v1/bubbles/") && path.endsWith("/status") -> {
                val bubbleId = extractBubbleId(path, "/status") ?: return null
                dispatchJsonBodyWithBubbleId("bubbles.update_status", bubbleId, req.body, caller)
            }

            method == "DELETE" && path.startsWith("/v1/bubbles/") -> {
                val bubbleId = path.removePrefix("/v1/bubbles/").takeIf { it.isNotBlank() && !it.contains('/') }
                    ?.let { urlDecode(it) } ?: return null
                val bodyMap = parseOptionalJsonObject(req.body)?.toMutableMap() ?: mutableMapOf()
                bodyMap["bubbleId"] = JsonPrimitive(bubbleId)
                query["recordUserVeto"]?.toBooleanStrictOrNull()?.let {
                    bodyMap.putIfAbsent("recordUserVeto", JsonPrimitive(it))
                }
                query["reason"]?.let {
                    bodyMap.putIfAbsent("reason", JsonPrimitive(it))
                }
                dispatchRest("bubbles.dismiss", JsonObject(bodyMap), caller)
            }

            else -> null
        }
    }

    private fun extractBubbleId(path: String, suffix: String): String? {
        val raw = path.removePrefix("/v1/bubbles/").removeSuffix(suffix)
        if (raw.isBlank() || raw.contains('/')) return null
        return urlDecode(raw)
    }

    private fun dispatchJsonBody(
        method: String,
        body: String,
        caller: RpcCallerContext,
        allowEmptyBody: Boolean = false,
    ): RpcResponse {
        val jsonObj = if (body.isBlank() && allowEmptyBody) {
            JsonObject(emptyMap())
        } else {
            parseOptionalJsonObject(body) ?: return RpcResponse(
                id = nextId(),
                ok = false,
                error = RpcError(ErrorCode.INVALID_ARGUMENT, "Request body must be a JSON object."),
            )
        }
        return dispatchRest(method, jsonObj, caller)
    }

    private fun dispatchJsonBodyWithBubbleId(
        method: String,
        bubbleId: String,
        body: String,
        caller: RpcCallerContext,
    ): RpcResponse {
        val parsed = parseOptionalJsonObject(body) ?: return RpcResponse(
            id = nextId(),
            ok = false,
            error = RpcError(ErrorCode.INVALID_ARGUMENT, "Request body must be a JSON object."),
        )
        val merged = parsed.toMutableMap().apply {
            put("bubbleId", JsonPrimitive(bubbleId))
        }
        return dispatchRest(method, JsonObject(merged), caller)
    }

    private fun dispatchRest(
        method: String,
        params: JsonObject,
        caller: RpcCallerContext,
    ): RpcResponse {
        val req = RpcRequest(
            id = nextId(),
            caller = caller,
            method = method,
            params = params,
        )
        return runCatching { rpcExecutor(req) }.getOrElse { err ->
            RpcResponse(
                id = req.id,
                ok = false,
                error = RpcError(ErrorCode.INTERNAL_ERROR, err.message ?: "Internal RPC failure"),
            )
        }
    }

    private fun handleSseStream(
        socket: Socket,
        output: BufferedOutputStream,
        lastEventId: String?,
    ) {
        val writeLock = Any()
        val alive = AtomicBoolean(true)
        val subId = "sse-${UUID.randomUUID().toString().take(8)}"

        fun writeChunk(text: String): Boolean {
            if (!alive.get() || socket.isClosed) return false
            return synchronized(writeLock) {
                try {
                    output.write(text.toByteArray(StandardCharsets.UTF_8))
                    output.flush()
                    true
                } catch (_: IOException) {
                    alive.set(false)
                    false
                }
            }
        }

        val subscriber = WorkspaceEventBus.SseSubscriber(subId) { frame -> writeChunk(frame) }
        try {
            socket.soTimeout = 0
            val headerBlock = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: text/event-stream; charset=utf-8\r\n")
                append("Cache-Control: no-cache\r\n")
                append("Connection: keep-alive\r\n")
                append("X-Accel-Buffering: no\r\n")
                append("\r\n")
                append(": connected\n\n")
            }
            if (!writeChunk(headerBlock)) return

            for (missed in eventBus.recentEventsSince(lastEventId)) {
                if (!writeChunk(eventBus.formatSseFrame(missed))) return
            }

            eventBus.addSseSubscriber(subscriber)
            while (running.get() && alive.get() && !socket.isClosed) {
                try {
                    Thread.sleep(SSE_KEEPALIVE_INTERVAL_MS)
                } catch (_: InterruptedException) {
                    break
                }
                if (!writeChunk(": keepalive\n\n")) {
                    break
                }
            }
        } finally {
            alive.set(false)
            eventBus.removeSseSubscriber(subscriber)
            runCatching { socket.close() }
        }
    }

    private fun parseHttpRequest(input: BufferedInputStream): HttpRequest? {
        val requestLine = readLineCrLf(input) ?: return null
        if (requestLine.isBlank()) return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) return null

        val method = parts[0].uppercase()
        val rawTarget = parts[1]
        val path = rawTarget.substringBefore('?')
        val queryString = rawTarget.substringAfter('?', "")
        val queryParams = parseQueryParams(queryString)

        val headers = LinkedHashMap<String, String>()
        var headerCount = 0
        while (headerCount < MAX_HEADERS) {
            val line = readLineCrLf(input) ?: break
            if (line.isEmpty()) break
            val colonIdx = line.indexOf(':')
            if (colonIdx > 0) {
                val name = line.substring(0, colonIdx).trim().lowercase()
                val value = line.substring(colonIdx + 1).trim()
                headers[name] = value
            }
            headerCount++
        }

        val contentLength = headers["content-length"]?.toIntOrNull()?.coerceIn(0, MAX_BODY_BYTES) ?: 0
        val body = if (contentLength > 0) {
            val buf = ByteArray(contentLength)
            var offset = 0
            while (offset < contentLength) {
                val read = input.read(buf, offset, contentLength - offset)
                if (read < 0) break
                offset += read
            }
            String(buf, 0, offset, StandardCharsets.UTF_8)
        } else {
            ""
        }

        return HttpRequest(method, path, queryParams, headers, body)
    }

    private fun readLineCrLf(input: BufferedInputStream): String? {
        val out = ByteArrayOutputStream(128)
        var prev = -1
        while (true) {
            val b = input.read()
            if (b == -1) {
                return if (out.size() == 0) null else out.toString(StandardCharsets.UTF_8.name())
            }
            if (b == '\n'.code) {
                val bytes = out.toByteArray()
                val len = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, len, StandardCharsets.UTF_8)
            }
            if (out.size() < MAX_LINE_BYTES) {
                out.write(b)
            }
            prev = b
        }
    }

    private fun writeJsonResponse(
        output: BufferedOutputStream,
        statusCode: Int,
        statusText: String,
        body: String,
    ) {
        val bytes = body.toByteArray(StandardCharsets.UTF_8)
        val headers = buildString {
            append("HTTP/1.1 ").append(statusCode).append(' ').append(statusText).append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(bytes.size).append("\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(headers.toByteArray(StandardCharsets.UTF_8))
        output.write(bytes)
        output.flush()
    }

    private fun extractCallerFromHeaders(headers: Map<String, String>): RpcCallerContext {
        val actor = when (headers["x-actor"]?.lowercase()) {
            "human" -> ActorKind.HUMAN
            "system" -> ActorKind.SYSTEM
            else -> ActorKind.AI
        }
        val agentId = headers["x-agent-id"]?.takeIf { it.isNotBlank() }
        val authHeader = headers["authorization"]
        val token = if (authHeader != null && authHeader.startsWith("Bearer ", ignoreCase = true)) {
            authHeader.substring(7).trim().takeIf { it.isNotEmpty() }
        } else {
            null
        }
        return RpcCallerContext(actor = actor, agentId = agentId, authToken = token)
    }

    private fun mergeCaller(bodyCaller: RpcCallerContext, headerCaller: RpcCallerContext?): RpcCallerContext {
        if (headerCaller == null) return bodyCaller
        return RpcCallerContext(
            actor = bodyCaller.actor,
            agentId = bodyCaller.agentId ?: headerCaller.agentId,
            authToken = bodyCaller.authToken ?: headerCaller.authToken,
        )
    }

    private fun isTokenAuthorized(token: String?): Boolean {
        val required = requiredAuthToken ?: return true
        return token == required
    }

    private fun parseOptionalJsonObject(raw: String): JsonObject? {
        if (raw.isBlank()) return null
        return runCatching {
            val elem: JsonElement = BubblesJson.parseToJsonElement(raw)
            elem.jsonObject
        }.getOrNull()
    }

    private fun parseQueryParams(query: String): Map<String, String> {
        if (query.isBlank()) return emptyMap()
        val result = LinkedHashMap<String, String>()
        for (pair in query.split('&')) {
            if (pair.isBlank()) continue
            val eq = pair.indexOf('=')
            if (eq >= 0) {
                val key = urlDecode(pair.substring(0, eq))
                val value = urlDecode(pair.substring(eq + 1))
                result[key] = value
            } else {
                result[urlDecode(pair)] = ""
            }
        }
        return result
    }

    private fun urlDecode(value: String): String =
        runCatching { URLDecoder.decode(value, StandardCharsets.UTF_8.name()) }.getOrDefault(value)

    private fun httpStatusForRpc(response: RpcResponse): Pair<Int, String> {
        if (response.ok) return 200 to "OK"
        return when (response.error?.code) {
            ErrorCode.PERMISSION_DENIED -> 403 to "Forbidden"
            ErrorCode.DISMISSED_BY_USER -> 409 to "Conflict"
            ErrorCode.BUBBLE_NOT_FOUND, ErrorCode.TARGET_NOT_FOUND -> 404 to "Not Found"
            ErrorCode.INVALID_ARGUMENT -> 400 to "Bad Request"
            ErrorCode.RATE_LIMITED -> 429 to "Too Many Requests"
            else -> 500 to "Internal Server Error"
        }
    }

    private fun nextId(): String = "http-${reqCounter.incrementAndGet()}"

    private data class HttpRequest(
        val method: String,
        val path: String,
        val queryParams: Map<String, String>,
        val headers: Map<String, String>,
        val body: String,
    )

    companion object {
        const val LOOPBACK_HOST: String = "127.0.0.1"
        const val DEFAULT_PORT: Int = 8765
        private const val TAG: String = "SolOsBubblesHttp"
        private const val SOCKET_READ_TIMEOUT_MS: Int = 10_000
        private const val SSE_KEEPALIVE_INTERVAL_MS: Long = 15_000L
        private const val MAX_HEADERS: Int = 64
        private const val MAX_LINE_BYTES: Int = 8 * 1024
        private const val MAX_BODY_BYTES: Int = 1024 * 1024
    }
}
