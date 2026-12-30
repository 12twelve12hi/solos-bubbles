package com.daylight.solos.bubbles.controlplane

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Base64
import android.util.Log
import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.model.ErrorCode
import com.daylight.solos.bubbles.core.rpc.BubblesJson
import com.daylight.solos.bubbles.core.rpc.RpcCallerContext
import com.daylight.solos.bubbles.core.rpc.RpcError
import com.daylight.solos.bubbles.core.rpc.RpcId
import com.daylight.solos.bubbles.core.rpc.RpcRequest
import com.daylight.solos.bubbles.core.rpc.RpcResponse
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.UUID
import java.util.concurrent.Executors

/**
 * Hardened, non-blocking ADB JSON-RPC broadcast bridge (permission-gated by `android.permission.DUMP`
 * in `AndroidManifest.xml`).
 *
 * Security & Reliability Controls:
 * 1. Never blocks the Android Main thread: delegates all execution to a bounded IO executor via [goAsync].
 * 2. Supports base64-encoded JSON (`--es payload_b64 <base64>`) to avoid Android shell quoting loss.
 * 3. Enforces bearer token authentication and server-side principal binding via [ControlPlaneAuthManager]
 *    — `controlplane_token` is strictly bound to [ActorKind.AI] and NEVER bypasses `AutonomyGatekeeper`;
 *    [ActorKind.HUMAN] requires the distinct `operator_token`.
 * 4. Writes correlated RPC responses ONLY to app-private `context.filesDir/rpc_responses/<id>.json`
 *    (mode 0600, never world-readable external storage) and NEVER dumps full private payloads to logcat.
 */
class AdbBroadcastReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_RPC) return

        val appCtx = context.applicationContext ?: context
        val ordered = isOrderedBroadcast
        val pendingResult = goAsync()

        ioExecutor.execute {
            try {
                WorkspaceRepository.initialize(appCtx)
                handleBroadcastAsync(appCtx, intent, ordered, pendingResult)
            } catch (t: Throwable) {
                runCatching { Log.e(TAG, "Unhandled error in AdbBroadcastReceiver", t) }
                if (ordered) {
                    val errResp = BubblesJson.encodeToString(
                        RpcResponse.serializer(),
                        RpcResponse(
                            id = RpcId.INVALID,
                            ok = false,
                            error = RpcError(ErrorCode.INTERNAL_ERROR, t.message ?: "ADB RPC failure"),
                        ),
                    )
                    runCatching { pendingResult.resultData = errResp }
                }
            } finally {
                runCatching { pendingResult.finish() }
            }
        }
    }

    private fun handleBroadcastAsync(
        context: Context,
        intent: Intent,
        ordered: Boolean,
        pendingResult: PendingResult,
    ) {
        // 1. Exported lifecycle control commands (protected by DUMP permission in manifest).
        val controlCmd = (intent.getStringExtra(EXTRA_CONTROL) ?: intent.getStringExtra(EXTRA_ACTION))
            ?.trim()?.lowercase()
        if (!controlCmd.isNullOrEmpty()) {
            val handled = when (controlCmd) {
                CONTROL_START_OVERLAY -> {
                    BubblesRuntime.startOverlay(context)
                    true
                }
                CONTROL_STOP_OVERLAY -> {
                    BubblesRuntime.stopOverlay(context)
                    true
                }
                CONTROL_TOGGLE_RAIL -> {
                    BubblesRuntime.toggleRail(context)
                    true
                }
                else -> false
            }
            if (handled) {
                val resp = """{"jsonrpc":"2.0","id":"control","ok":true,"result":{"control":"$controlCmd"}}"""
                persistPrivateResponse(context, "control", resp, ok = true)
                if (ordered) {
                    pendingResult.resultData = resp
                }
                return
            }
        }

        // 2. Extract JSON-RPC payload (preferring base64 `payload_b64` to avoid shell quoting corruption).
        val extracted = extractOrBuildPayload(intent) ?: run {
            val resp = BubblesJson.encodeToString(
                RpcResponse.serializer(),
                RpcResponse(
                    id = RpcId.INVALID,
                    ok = false,
                    error = RpcError(
                        ErrorCode.INVALID_ARGUMENT,
                        "Missing payload_b64, payload, or method extra on ACTION_RPC broadcast.",
                    ),
                ),
            )
            if (ordered) pendingResult.resultData = resp
            return
        }

        val (reqId, payloadJson, extraToken, extraActor, extraAgentId) = extracted

        // 3. Parse request and authenticate principal via ControlPlaneAuthManager.
        val parsedElem = runCatching { BubblesJson.parseToJsonElement(payloadJson).jsonObject }.getOrNull()
        val parsedReq = runCatching {
            BubblesJson.decodeFromString(RpcRequest.serializer(), payloadJson)
        }.getOrElse { err ->
            val errResp = BubblesJson.encodeToString(
                RpcResponse.serializer(),
                RpcResponse(
                    id = reqId,
                    ok = false,
                    error = RpcError(
                        ErrorCode.INVALID_ARGUMENT,
                        "Malformed JSON-RPC payload: ${err.message ?: "parse error"}",
                    ),
                ),
            )
            persistPrivateResponse(context, reqId, errResp, ok = false)
            if (ordered) pendingResult.resultData = errResp
            return
        }

        val effectiveToken = extraToken ?: parsedReq.caller.authToken
        val bodyCallerObj = parsedElem?.get("caller") as? JsonObject
        val bodyActor = (bodyCallerObj?.get("actor") as? JsonPrimitive)?.contentOrNull
            ?.let { LocalHttpControlServer.parseActorKind(it) }
        val requestedActor = when {
            extraActor == ActorKind.HUMAN || bodyActor == ActorKind.HUMAN -> ActorKind.HUMAN
            extraActor == ActorKind.SYSTEM || bodyActor == ActorKind.SYSTEM -> ActorKind.SYSTEM
            else -> bodyActor ?: extraActor
        }
        val requestedAgentId = parsedReq.caller.agentId?.takeIf { it.isNotBlank() }
            ?: extraAgentId?.takeIf { it.isNotBlank() }

        val auth = WorkspaceRepository.authManager.authenticate(
            bearerToken = effectiveToken,
            requestedActor = requestedActor,
            requestedAgentId = requestedAgentId,
            requireAgentIdForAi = true,
        )

        val responseObj: RpcResponse = when (auth) {
            is ControlPlaneAuthManager.AuthOutcome.Unauthorized -> RpcResponse(
                id = parsedReq.id,
                ok = false,
                error = RpcError(ErrorCode.PERMISSION_DENIED, auth.message),
            )
            is ControlPlaneAuthManager.AuthOutcome.Forbidden -> RpcResponse(
                id = parsedReq.id,
                ok = false,
                error = RpcError(ErrorCode.PERMISSION_DENIED, auth.message),
            )
            is ControlPlaneAuthManager.AuthOutcome.Authorized -> {
                val boundCaller = RpcCallerContext(
                    actor = auth.actor,
                    agentId = auth.agentId,
                    authToken = null,
                )
                val boundReq = parsedReq.copy(caller = boundCaller)
                // Execute directly against the single authoritative WorkspaceRepository / BubblesRuntime
                // so response is guaranteed correlated and immediate even on cold start.
                val resp = BubblesRuntime.executeRpc(boundReq)
                // Ensure the foreground service boots if not already running so overlays/HTTP come online.
                if (!BubblesRuntime.isServiceRunning.value) {
                    runCatching {
                        val bootIntent = Intent(context, BubblesControlPlaneService::class.java)
                        context.startForegroundService(bootIntent)
                    }
                }
                resp
            }
        }

        val responseJson = BubblesJson.encodeToString(RpcResponse.serializer(), responseObj)
        val effectiveId = parsedReq.id.asString()
        persistPrivateResponse(context, effectiveId, responseJson, ok = responseObj.ok)
        if (ordered) {
            pendingResult.resultData = responseJson
        }
    }

    private data class ExtractedAdbRequest(
        val reqId: String,
        val payloadJson: String,
        val token: String?,
        val actor: ActorKind?,
        val agentId: String?,
    )

    private fun extractOrBuildPayload(intent: Intent): ExtractedAdbRequest? {
        val extraToken = intent.getStringExtra(EXTRA_TOKEN)?.trim()?.takeIf { it.isNotEmpty() }
        val extraActor = LocalHttpControlServer.parseActorKind(intent.getStringExtra(EXTRA_ACTOR))
        val extraAgentId = intent.getStringExtra(EXTRA_AGENT_ID)?.trim()?.takeIf { it.isNotEmpty() }

        // 1. Prefer base64-encoded JSON (`payload_b64`) to eliminate Android shell quoting corruption.
        val payloadB64 = intent.getStringExtra(EXTRA_PAYLOAD_B64)?.trim()
        if (!payloadB64.isNullOrEmpty()) {
            val decoded = runCatching {
                String(Base64.decode(payloadB64, Base64.DEFAULT), StandardCharsets.UTF_8)
            }.getOrNull()
            if (decoded != null && decoded.isNotBlank()) {
                val parsedId = extractIdFromJson(decoded)
                    ?: intent.getStringExtra(EXTRA_REQUEST_ID)?.takeIf { it.isNotBlank() }
                    ?: "adb-${UUID.randomUUID().toString().take(8)}"
                return ExtractedAdbRequest(parsedId, decoded, extraToken, extraActor, extraAgentId)
            }
        }

        // 2. Fallback to plain string JSON (`payload`).
        val rawPayload = intent.getStringExtra(EXTRA_PAYLOAD)
        if (!rawPayload.isNullOrBlank()) {
            val parsedId = extractIdFromJson(rawPayload)
                ?: intent.getStringExtra(EXTRA_REQUEST_ID)?.takeIf { it.isNotBlank() }
                ?: "adb-${UUID.randomUUID().toString().take(8)}"
            return ExtractedAdbRequest(parsedId, rawPayload, extraToken, extraActor, extraAgentId)
        }

        // 3. Convenience extras (`method`, `params` / `params_b64`).
        val method = intent.getStringExtra(EXTRA_METHOD)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val reqId = intent.getStringExtra(EXTRA_REQUEST_ID)?.trim()?.takeIf { it.isNotEmpty() }
            ?: "adb-${UUID.randomUUID().toString().take(8)}"
        val paramsJson = intent.getStringExtra(EXTRA_PARAMS_B64)?.trim()?.takeIf { it.isNotEmpty() }?.let { b64 ->
            runCatching { String(Base64.decode(b64, Base64.DEFAULT), StandardCharsets.UTF_8) }.getOrNull()
        } ?: intent.getStringExtra(EXTRA_PARAMS)

        val paramsObj = if (paramsJson.isNullOrBlank()) {
            JsonObject(emptyMap())
        } else {
            runCatching { BubblesJson.parseToJsonElement(paramsJson).jsonObject }
                .getOrElse { JsonObject(emptyMap()) }
        }

        val request = RpcRequest(
            id = reqId,
            caller = RpcCallerContext(
                actor = extraActor ?: ActorKind.AI,
                agentId = extraAgentId ?: "adb-broadcast",
                authToken = extraToken,
            ),
            method = method,
            params = paramsObj,
        )
        return ExtractedAdbRequest(
            reqId = reqId,
            payloadJson = BubblesJson.encodeToString(RpcRequest.serializer(), request),
            token = extraToken,
            actor = extraActor,
            agentId = extraAgentId,
        )
    }

    private fun extractIdFromJson(rawJson: String): String? = runCatching {
        BubblesJson.decodeFromString(RpcRequest.serializer(), rawJson).id.asString()
    }.getOrNull()

    companion object {
        const val ACTION_RPC: String = "com.daylight.solos.bubbles.ACTION_RPC"
        const val EXTRA_PAYLOAD_B64: String = "payload_b64"
        const val EXTRA_PAYLOAD: String = "payload"
        const val EXTRA_METHOD: String = "method"
        const val EXTRA_PARAMS: String = "params"
        const val EXTRA_PARAMS_B64: String = "params_b64"
        const val EXTRA_AGENT_ID: String = "agent_id"
        const val EXTRA_ACTOR: String = "actor"
        const val EXTRA_TOKEN: String = "token"
        const val EXTRA_REQUEST_ID: String = "id"
        const val EXTRA_CONTROL: String = "control"
        const val EXTRA_ACTION: String = "action"

        const val CONTROL_START_OVERLAY: String = "start_overlay"
        const val CONTROL_STOP_OVERLAY: String = "stop_overlay"
        const val CONTROL_TOGGLE_RAIL: String = "toggle_rail"

        const val RPC_LOGCAT_TAG: String = "SolOsBubblesRpc"
        const val RPC_STATUS_PREFIX: String = "RPC_DONE:"
        const val PRIVATE_RESPONSES_DIR: String = "rpc_responses"

        private const val TAG: String = "SolOsAdbReceiver"
        private const val MAX_RETAINED_RESPONSE_FILES: Int = 32

        private val ioExecutor = Executors.newFixedThreadPool(2) { r ->
            Thread(r, "solos-adb-rpc").apply { isDaemon = true }
        }

        /**
         * Persists RPC response strictly inside app-private `filesDir/rpc_responses/<safeId>.json`
         * with mode 0600 (NEVER external storage) and logs ONLY a compact status marker to logcat
         * (NEVER full private response bodies).
         */
        fun persistPrivateResponse(context: Context, reqId: String, responseJson: String, ok: Boolean) {
            runCatching { Log.i(RPC_LOGCAT_TAG, "$RPC_STATUS_PREFIX$reqId:ok=$ok") }
            val safeId = sanitizeId(reqId)
            val dir = File(context.filesDir, PRIVATE_RESPONSES_DIR)
            runCatching {
                dir.mkdirs()
                val target = File(dir, "$safeId.json")
                val tmp = File(dir, "$safeId.json.tmp.${System.nanoTime()}")
                FileOutputStream(tmp).use { fos ->
                    fos.write(responseJson.toByteArray(StandardCharsets.UTF_8))
                    fos.flush()
                }
                ControlPlaneAuthManager.applyOwnerOnlyPermissions(tmp)
                if (!tmp.renameTo(target)) {
                    target.writeText(responseJson, StandardCharsets.UTF_8)
                    tmp.delete()
                }
                ControlPlaneAuthManager.applyOwnerOnlyPermissions(target)
                pruneOldResponses(dir)
            }.onFailure { err ->
                runCatching { Log.w(TAG, "Failed writing app-private RPC response: ${err.message}") }
            }
        }

        fun sanitizeId(reqId: String): String =
            reqId.replace(Regex("[^a-zA-Z0-9._-]"), "_").ifBlank { "rpc" }

        private fun pruneOldResponses(dir: File) {
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return
            if (files.size <= MAX_RETAINED_RESPONSE_FILES) return
            files.sortedBy { it.lastModified() }
                .take(files.size - MAX_RETAINED_RESPONSE_FILES)
                .forEach { runCatching { it.delete() } }
        }
    }
}
