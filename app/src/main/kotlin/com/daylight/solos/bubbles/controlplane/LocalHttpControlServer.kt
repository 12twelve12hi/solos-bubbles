package com.daylight.solos.bubbles.controlplane

import android.util.Log
import com.daylight.solos.bubbles.core.engine.BubbleStateEngine
import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.model.ErrorCode
import com.daylight.solos.bubbles.core.rpc.BubblesJson
import com.daylight.solos.bubbles.core.rpc.RpcCallerContext
import com.daylight.solos.bubbles.core.rpc.RpcDispatcher
import com.daylight.solos.bubbles.core.rpc.RpcError
import com.daylight.solos.bubbles.core.rpc.RpcId
import com.daylight.solos.bubbles.core.rpc.RpcRequest
import com.daylight.solos.bubbles.core.rpc.RpcResponse
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Hardened, loopback-only (`127.0.0.1:8765`, NEVER `0.0.0.0`) HTTP/1.1 + SSE server implementing
 * the Sol:OS Bubbles REST, SSE, and JSON-RPC 2.0 control plane.
 *
 * Security & Reliability Controls:
 * 1. Mandatory Bearer Token Auth (`Authorization: Bearer <token>`) on ALL `/v1/...` and `/rpc`
 *    endpoints using constant-time [ControlPlaneAuthManager] verification (`401` on missing/invalid).
 *    ONLY `GET /health` is unauthenticated and returns minimal status with zero private state.
 * 2. Server-side principal binding: standard agent bearer tokens (`controlplane_token`) are bound
 *    strictly to [ActorKind.AI] (requiring non-blank `X-Agent-Id` / `caller.agentId`); asserting
 *    `human` or `system` without `operator_token` is rejected with `403 Forbidden`.
 * 3. DNS rebinding & cross-origin protection: strictly validates `Host` (`127.0.0.1[:port]` or
 *    `localhost[:port]` -> `403`), rejects any browser `Origin` or `Sec-Fetch-Site` header (`403`,
 *    blocking untrusted WebViews in `LinkPreloadPool` from reaching localhost), requires
 *    `Content-Type: application/json` on `POST`/`PATCH` (`415`), and caps body size at 256 KB (`413`).
 * 4. Bounded worker thread pool + atomic SSE replay/subscribe with bounded per-client queues.
 */
class LocalHttpControlServer(
    private val engine: BubbleStateEngine,
    private val eventBus: WorkspaceEventBus = WorkspaceEventBus(engine),
    private val rpcExecutor: (RpcRequest) -> RpcResponse = RpcDispatcher(engine)::dispatch,
    val host: String = LOOPBACK_HOST,
    val port: Int = DEFAULT_PORT,
    private val authManager: ControlPlaneAuthManager = WorkspaceRepository.authManager,
) {
    init {
        require(host == LOOPBACK_HOST || host == "localhost") {
            "Security invariant violated: LocalHttpControlServer may only bind to loopback (127.0.0.1), never '$host'."
        }
    }

    private val running = AtomicBoolean(false)
    private val reqCounter = AtomicInteger(0)
    private val workerCounter = AtomicInteger(0)

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var acceptThread: Thread? = null

    @Volatile
    private var workerPool: ExecutorService? = null

    @Volatile
    private var lastStartError: String? = null

    fun start(): Boolean {
        if (!running.compareAndSet(false, true)) return serverSocket?.isBound == true
        lastStartError = null
        return try {
            val loopbackAddr = InetAddress.getByName(LOOPBACK_HOST)
            val ss = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(loopbackAddr, port), 32)
            }
            if (!ss.isBound || ss.isClosed) {
                runCatching { ss.close() }
                lastStartError = "ServerSocket did not report bound state on $LOOPBACK_HOST:$port"
                running.set(false)
                return false
            }
            serverSocket = ss
            val pool = ThreadPoolExecutor(
                CORE_WORKER_THREADS,
                MAX_WORKER_THREADS,
                30L,
                TimeUnit.SECONDS,
                ArrayBlockingQueue(MAX_QUEUED_CONNECTIONS),
                ThreadFactory { r ->
                    Thread(r, "solos-http-${workerCounter.incrementAndGet()}").apply { isDaemon = true }
                },
                ThreadPoolExecutor.AbortPolicy(),
            )
            workerPool = pool

            val thread = Thread({
                acceptLoop(ss, pool)
            }, "solos-http-accept").apply {
                isDaemon = true
                start()
            }
            acceptThread = thread
            runCatching {
                Log.i(TAG, "Loopback control plane listening on http://$LOOPBACK_HOST:${ss.localPort} (authRequired=true)")
            }
            true
        } catch (e: IOException) {
            lastStartError = e.message ?: e.javaClass.simpleName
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

    fun isRunning(): Boolean = running.get() && serverSocket?.isBound == true && serverSocket?.isClosed == false

    fun boundPort(): Int = serverSocket?.localPort ?: port

    fun lastStartError(): String? = lastStartError

    /**
     * Authenticates and executes a raw JSON-RPC 2.0 request.
     * Returns `(httpStatusCode, httpStatusText, jsonBody)`.
     */
    fun handleRpcWithStatus(
        rawRequest: String,
        bearerTokenFromHeader: String? = null,
        headerActor: ActorKind? = null,
        headerAgentId: String? = null,
        requireHeaderToken: Boolean = false,
    ): Triple<Int, String, String> {
        val parsedElem = runCatching { BubblesJson.parseToJsonElement(rawRequest).jsonObject }.getOrNull()
        val parsed = runCatching {
            BubblesJson.decodeFromString(RpcRequest.serializer(), rawRequest)
        }.getOrElse { err ->
            val resp = RpcResponse(
                id = RpcId.INVALID,
                ok = false,
                error = RpcError(
                    ErrorCode.INVALID_ARGUMENT,
                    "Malformed JSON-RPC request: ${err.message ?: "parse error"}",
                ),
            )
            return Triple(400, "Bad Request", BubblesJson.encodeToString(RpcResponse.serializer(), resp))
        }

        val effectiveToken = if (requireHeaderToken) {
            bearerTokenFromHeader
        } else {
            bearerTokenFromHeader ?: parsed.caller.authToken
        }

        // Detect explicit actor assertion in EITHER header (`X-Actor`) OR JSON body (`caller.actor`)
        // so an agent token cannot sneak `caller.actor = "human"` past header checks!
        val bodyCallerObj = parsedElem?.get("caller") as? JsonObject
        val bodyExplicitActor = (bodyCallerObj?.get("actor") as? JsonPrimitive)?.contentOrNull
            ?.let { parseActorKind(it) }
        val requestedActor = when {
            headerActor == ActorKind.HUMAN || bodyExplicitActor == ActorKind.HUMAN -> ActorKind.HUMAN
            headerActor == ActorKind.SYSTEM || bodyExplicitActor == ActorKind.SYSTEM -> ActorKind.SYSTEM
            else -> bodyExplicitActor ?: headerActor
        }
        val requestedAgentId = parsed.caller.agentId?.takeIf { it.isNotBlank() }
            ?: headerAgentId?.takeIf { it.isNotBlank() }

        when (val auth = authManager.authenticate(effectiveToken, requestedActor, requestedAgentId, requireAgentIdForAi = true)) {
            is ControlPlaneAuthManager.AuthOutcome.Unauthorized -> {
                val resp = RpcResponse(
                    id = parsed.id,
                    ok = false,
                    error = RpcError(ErrorCode.PERMISSION_DENIED, auth.message),
                )
                return Triple(401, "Unauthorized", BubblesJson.encodeToString(RpcResponse.serializer(), resp))
            }
            is ControlPlaneAuthManager.AuthOutcome.Forbidden -> {
                val resp = RpcResponse(
                    id = parsed.id,
                    ok = false,
                    error = RpcError(ErrorCode.PERMISSION_DENIED, auth.message),
                )
                return Triple(403, "Forbidden", BubblesJson.encodeToString(RpcResponse.serializer(), resp))
            }
            is ControlPlaneAuthManager.AuthOutcome.Authorized -> {
                // Server-bound caller principal: strip raw authToken and overwrite actor/agentId!
                val serverBoundCaller = RpcCallerContext(
                    actor = auth.actor,
                    agentId = auth.agentId,
                    authToken = null,
                )
                val response = runCatching {
                    rpcExecutor(parsed.copy(caller = serverBoundCaller))
                }.getOrElse { err ->
                    RpcResponse(
                        id = parsed.id,
                        ok = false,
                        error = RpcError(ErrorCode.INTERNAL_ERROR, err.message ?: "Internal RPC failure"),
                    )
                }
                return Triple(200, "OK", BubblesJson.encodeToString(RpcResponse.serializer(), response))
            }
        }
    }

    /** Convenience raw JSON-RPC entry point (used by ADB bridge & tests). */
    fun handleRpc(rawRequest: String, bearerToken: String? = null): String =
        handleRpcWithStatus(rawRequest, bearerTokenFromHeader = bearerToken, requireHeaderToken = false).third

    private fun acceptLoop(ss: ServerSocket, pool: ExecutorService) {
        while (running.get() && !ss.isClosed) {
            try {
                val client = ss.accept()
                try {
                    pool.execute { handleClient(client) }
                } catch (_: RejectedExecutionException) {
                    runCatching {
                        val out = BufferedOutputStream(client.getOutputStream())
                        val body = encodeErrorResponse(nextId(), ErrorCode.RATE_LIMITED, "Control plane busy; retry shortly.")
                        writeJsonResponse(out, 503, "Service Unavailable", body)
                    }
                    runCatching { client.close() }
                }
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

            val parsed = parseHttpRequest(input) ?: return
            if (parsed.parseError != null) {
                val (code, text, errCode, msg) = parsed.parseError
                writeJsonResponse(output, code, text, encodeErrorResponse(nextId(), errCode, msg))
                return
            }
            val httpReq = parsed.request ?: return

            // 1. DNS Rebinding protection: strictly validate Host header on EVERY request.
            if (!isValidLoopbackHostHeader(httpReq.headers["host"], boundPort())) {
                writeJsonResponse(
                    output,
                    403,
                    "Forbidden",
                    encodeErrorResponse(nextId(), ErrorCode.PERMISSION_DENIED, "Invalid Host header; loopback only."),
                )
                return
            }

            // 2. Cross-Origin / Browser / WebView protection: reject Origin, Sec-Fetch-Site, and OPTIONS.
            if (httpReq.headers.containsKey("origin")) {
                writeJsonResponse(
                    output,
                    403,
                    "Forbidden",
                    encodeErrorResponse(nextId(), ErrorCode.PERMISSION_DENIED, "Cross-origin browser requests are forbidden."),
                )
                return
            }
            val secFetchSite = httpReq.headers["sec-fetch-site"]?.trim()?.lowercase()
            if (secFetchSite != null && secFetchSite != "none") {
                writeJsonResponse(
                    output,
                    403,
                    "Forbidden",
                    encodeErrorResponse(nextId(), ErrorCode.PERMISSION_DENIED, "Browser Sec-Fetch-Site '$secFetchSite' is forbidden."),
                )
                return
            }
            if (httpReq.method == "OPTIONS") {
                writeJsonResponse(
                    output,
                    403,
                    "Forbidden",
                    encodeErrorResponse(nextId(), ErrorCode.PERMISSION_DENIED, "CORS preflight requests are not permitted."),
                )
                return
            }

            // 3. Minimal unauthenticated GET /health (zero private workspace state).
            if (httpReq.method == "GET" && httpReq.path == "/health") {
                val body = buildJsonObject {
                    put("ok", true)
                    put("status", "ready")
                    put("service", "solos-bubbles")
                    put("port", boundPort())
                    put("authRequired", true)
                }.toString()
                writeJsonResponse(output, 200, "OK", body)
                return
            }

            // 4. Enforce Content-Type: application/json on POST and PATCH (blocks form/text CSRF).
            if (httpReq.method == "POST" || httpReq.method == "PATCH") {
                val contentType = httpReq.headers["content-type"]?.substringBefore(';')?.trim()?.lowercase()
                if (contentType != "application/json") {
                    writeJsonResponse(
                        output,
                        415,
                        "Unsupported Media Type",
                        encodeErrorResponse(
                            nextId(),
                            ErrorCode.INVALID_ARGUMENT,
                            "Content-Type must be 'application/json' for ${httpReq.method} requests.",
                        ),
                    )
                    return
                }
            }

            // 5. Extract Authorization: Bearer <token>, X-Actor, X-Agent-Id.
            val bearerToken = extractBearerToken(httpReq.headers["authorization"])
            val headerActorRaw = httpReq.headers["x-actor"]?.trim()?.takeIf { it.isNotEmpty() }
            val headerActor = if (headerActorRaw != null) {
                parseActorKind(headerActorRaw) ?: run {
                    writeJsonResponse(
                        output,
                        400,
                        "Bad Request",
                        encodeErrorResponse(nextId(), ErrorCode.INVALID_ARGUMENT, "Invalid X-Actor header '$headerActorRaw'."),
                    )
                    return
                }
            } else {
                null
            }
            val headerAgentId = httpReq.headers["x-agent-id"]?.trim()?.takeIf { it.isNotEmpty() }

            // 6. JSON-RPC 2.0 endpoint (/v1/rpc and /rpc) — mandatory Authorization header + anti-spoofing.
            if (httpReq.method == "POST" && (httpReq.path == "/v1/rpc" || httpReq.path == "/rpc")) {
                val (statusCode, statusText, respJson) = handleRpcWithStatus(
                    rawRequest = httpReq.body,
                    bearerTokenFromHeader = bearerToken,
                    headerActor = headerActor,
                    headerAgentId = headerAgentId,
                    requireHeaderToken = true,
                )
                writeJsonResponse(output, statusCode, statusText, respJson)
                return
            }

            // 7. Authenticate ALL remaining /v1/* endpoints (REST + SSE).
            val isSseEndpoint = httpReq.method == "GET" && httpReq.path == "/v1/events"
            val authOutcome = authManager.authenticate(
                bearerToken = bearerToken,
                requestedActor = headerActor,
                requestedAgentId = headerAgentId,
                requireAgentIdForAi = !isSseEndpoint,
            )
            val boundCaller = when (authOutcome) {
                is ControlPlaneAuthManager.AuthOutcome.Unauthorized -> {
                    writeJsonResponse(
                        output,
                        401,
                        "Unauthorized",
                        encodeErrorResponse(nextId(), ErrorCode.PERMISSION_DENIED, authOutcome.message),
                    )
                    return
                }
                is ControlPlaneAuthManager.AuthOutcome.Forbidden -> {
                    writeJsonResponse(
                        output,
                        403,
                        "Forbidden",
                        encodeErrorResponse(nextId(), ErrorCode.PERMISSION_DENIED, authOutcome.message),
                    )
                    return
                }
                is ControlPlaneAuthManager.AuthOutcome.Authorized -> RpcCallerContext(
                    actor = authOutcome.actor,
                    agentId = authOutcome.agentId,
                    authToken = null,
                )
            }

            // 8. Authenticated SSE Stream (`GET /v1/events`) with atomic replay+subscribe.
            if (isSseEndpoint) {
                keepOpenForSse = true
                handleSseStream(socket, output, httpReq.headers["last-event-id"])
                return
            }

            // 9. Authenticated REST endpoints (`/v1/*`).
            val rpcResponse = routeRestRequest(httpReq, boundCaller)
            if (rpcResponse == null) {
                writeJsonResponse(
                    output,
                    404,
                    "Not Found",
                    encodeErrorResponse(nextId(), ErrorCode.INVALID_ARGUMENT, "Unknown endpoint: ${httpReq.method} ${httpReq.path}"),
                )
                return
            }

            val (statusCode, statusText) = httpStatusForRpc(rpcResponse)
            val body = BubblesJson.encodeToString(RpcResponse.serializer(), rpcResponse)
            writeJsonResponse(output, statusCode, statusText, body)
        } catch (_: IOException) {
            // Client closed connection or read timed out.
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
                    query["afterSeq"]?.toLongOrNull()?.let { put("afterSeq", it) }
                    query["limit"]?.toIntOrNull()?.let { put("limit", it) }
                    query["paginated"]?.toBooleanStrictOrNull()?.let { put("paginated", it) }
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
        val subId = "sse-${UUID.randomUUID().toString().take(8)}"
        val subscription = eventBus.subscribeSse(subId, lastEventId)
        if (subscription == null) {
            runCatching {
                writeJsonResponse(
                    output,
                    503,
                    "Service Unavailable",
                    encodeErrorResponse(nextId(), ErrorCode.RATE_LIMITED, "Maximum SSE subscriber limit reached."),
                )
            }
            runCatching { socket.close() }
            return
        }

        fun writeChunk(text: String): Boolean {
            if (socket.isClosed || subscription.isClosed()) return false
            return try {
                output.write(text.toByteArray(StandardCharsets.UTF_8))
                output.flush()
                true
            } catch (_: IOException) {
                false
            }
        }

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

            // Drain atomically captured replay frames BEFORE polling live queue (zero gap!).
            for (frame in subscription.initialFrames) {
                if (!writeChunk(frame)) return
            }

            while (running.get() && !subscription.isClosed() && !socket.isClosed) {
                val frame = try {
                    subscription.liveQueue.poll(SSE_KEEPALIVE_INTERVAL_MS, TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    break
                }
                if (frame != null) {
                    if (!writeChunk(frame)) break
                } else {
                    if (!writeChunk(": keepalive\n\n")) break
                }
            }
        } finally {
            eventBus.unsubscribeSse(subscription)
            runCatching { socket.close() }
        }
    }

    private fun parseHttpRequest(input: BufferedInputStream): ParsedHttpRequest? {
        val requestLine = readLineCrLf(input) ?: return null
        if (requestLine.isBlank()) return null
        val parts = requestLine.split(' ')
        if (parts.size < 2) {
            return ParsedHttpRequest(
                parseError = HttpParseError(400, "Bad Request", ErrorCode.INVALID_ARGUMENT, "Malformed HTTP request line."),
            )
        }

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

        if (headers["transfer-encoding"]?.lowercase()?.contains("chunked") == true) {
            return ParsedHttpRequest(
                parseError = HttpParseError(411, "Length Required", ErrorCode.INVALID_ARGUMENT, "Chunked transfer encoding is not supported."),
            )
        }

        val rawContentLength = headers["content-length"]
        val contentLength = if (rawContentLength != null) {
            val parsedLen = rawContentLength.toIntOrNull()
            if (parsedLen == null || parsedLen < 0) {
                return ParsedHttpRequest(
                    parseError = HttpParseError(400, "Bad Request", ErrorCode.INVALID_ARGUMENT, "Invalid Content-Length header."),
                )
            }
            if (parsedLen > MAX_BODY_BYTES) {
                return ParsedHttpRequest(
                    parseError = HttpParseError(
                        413,
                        "Payload Too Large",
                        ErrorCode.INVALID_ARGUMENT,
                        "Request body exceeds maximum size of $MAX_BODY_BYTES bytes.",
                    ),
                )
            }
            parsedLen
        } else {
            0
        }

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

        return ParsedHttpRequest(request = HttpRequest(method, path, queryParams, headers, body))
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
            append("Cache-Control: no-store\r\n")
            append("X-Content-Type-Options: nosniff\r\n")
            append("Connection: close\r\n")
            append("\r\n")
        }
        output.write(headers.toByteArray(StandardCharsets.UTF_8))
        output.write(bytes)
        output.flush()
    }

    private fun encodeErrorResponse(id: String, code: ErrorCode, message: String): String =
        BubblesJson.encodeToString(
            RpcResponse.serializer(),
            RpcResponse(id = id, ok = false, error = RpcError(code, message)),
        )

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

    private data class HttpParseError(
        val statusCode: Int,
        val statusText: String,
        val errorCode: ErrorCode,
        val message: String,
    )

    private data class ParsedHttpRequest(
        val request: HttpRequest? = null,
        val parseError: HttpParseError? = null,
    )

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
        const val MAX_BODY_BYTES: Int = 256 * 1024 // 256 KB strict cap

        private const val TAG: String = "SolOsBubblesHttp"
        private const val SOCKET_READ_TIMEOUT_MS: Int = 10_000
        private const val SSE_KEEPALIVE_INTERVAL_MS: Long = 15_000L
        private const val MAX_HEADERS: Int = 64
        private const val MAX_LINE_BYTES: Int = 8 * 1024
        private const val CORE_WORKER_THREADS: Int = 4
        private const val MAX_WORKER_THREADS: Int = 24
        private const val MAX_QUEUED_CONNECTIONS: Int = 64

        internal fun extractBearerToken(authHeader: String?): String? {
            if (authHeader.isNullOrBlank()) return null
            if (!authHeader.startsWith("Bearer ", ignoreCase = true)) return null
            return authHeader.substring(7).trim().takeIf { it.isNotEmpty() }
        }

        internal fun parseActorKind(raw: String?): ActorKind? = when (raw?.trim()?.lowercase()) {
            "human" -> ActorKind.HUMAN
            "ai" -> ActorKind.AI
            "system" -> ActorKind.SYSTEM
            else -> null
        }

        /**
         * Strictly validates HTTP `Host` header against DNS rebinding attacks.
         * Allows only `127.0.0.1`, `127.0.0.1:<port>`, `localhost`, `localhost:<port>`.
         * Accepts any valid port (1..65535) when forwarded across hostPort -> devicePort.
         */
        internal fun isValidLoopbackHostHeader(hostHeader: String?, @Suppress("UNUSED_PARAMETER") boundPort: Int): Boolean {
            val raw = hostHeader?.trim()?.lowercase() ?: return false
            if (raw.isEmpty() || raw.contains('/') || raw.contains('@') || raw.contains(' ')) return false
            val colonIdx = raw.lastIndexOf(':')
            val hostPart: String
            val portPart: Int?
            if (colonIdx > 0) {
                hostPart = raw.substring(0, colonIdx)
                portPart = raw.substring(colonIdx + 1).toIntOrNull() ?: return false
                if (portPart !in 1..65535) return false
            } else {
                hostPart = raw
                portPart = null
            }
            return hostPart == LOOPBACK_HOST || hostPart == "localhost"
        }
    }
}
