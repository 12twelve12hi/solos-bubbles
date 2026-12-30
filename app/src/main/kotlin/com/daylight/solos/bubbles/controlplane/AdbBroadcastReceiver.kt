package com.daylight.solos.bubbles.controlplane

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.rpc.BubblesJson
import com.daylight.solos.bubbles.core.rpc.RpcCallerContext
import com.daylight.solos.bubbles.core.rpc.RpcRequest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import java.io.File
import java.util.UUID

/**
 * Receives JSON-RPC payloads dispatched over ADB without requiring `adb forward`:
 *
 * Full payload:
 *   `adb shell am broadcast -a com.daylight.solos.bubbles.ACTION_RPC --es payload '<json>'`
 *
 * Convenience extras:
 *   `adb shell am broadcast -a com.daylight.solos.bubbles.ACTION_RPC \
 *      --es method 'bubbles.open_link' \
 *      --es params '{"url":"https://daylightcomputer.com"}' \
 *      --es agent_id 'cli-agent' --es actor 'ai'`
 *
 * Emits response JSON via ordered broadcast result data, logcat marker
 * (`SolOsBubblesRpc: RPC_RESPONSE:<id>:<json>`), and app-external result files so
 * `sol-bubble --transport adb` receives structured responses reliably.
 */
class AdbBroadcastReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_RPC) return

        // Handle exported control commands (keeps BubblesControlPlaneService non-exported while
        // allowing `scripts/setup_dc1_adb.sh` and `sol-bubble setup-adb` to start/toggle overlay).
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
                persistAndLogResponse(context, "control", resp)
                if (isOrderedBroadcast) {
                    resultData = resp
                }
                return
            }
        }

        val (reqId, payloadJson) = extractOrBuildPayload(intent) ?: return

        if (BubblesRuntime.rpcExecutor != null) {
            val responseJson = BubblesRuntime.dispatchRpcRaw(payloadJson)
            persistAndLogResponse(context, reqId, responseJson)
            if (isOrderedBroadcast) {
                resultData = responseJson
            }
            return
        }

        // Service not running yet — boot foreground service and delegate execution.
        val serviceIntent = Intent(context, BubblesControlPlaneService::class.java).apply {
            action = ACTION_RPC
            putExtra(EXTRA_PAYLOAD, payloadJson)
            putExtra(EXTRA_REQUEST_ID, reqId)
        }
        runCatching {
            context.startForegroundService(serviceIntent)
        }.onFailure {
            runCatching { context.startService(serviceIntent) }
        }
    }

    private fun extractOrBuildPayload(intent: Intent): Pair<String, String>? {
        val rawPayload = intent.getStringExtra(EXTRA_PAYLOAD)
        if (!rawPayload.isNullOrBlank()) {
            val parsedId = runCatching {
                BubblesJson.decodeFromString(RpcRequest.serializer(), rawPayload).id
            }.getOrElse {
                intent.getStringExtra(EXTRA_REQUEST_ID) ?: "adb-${UUID.randomUUID().toString().take(8)}"
            }
            return parsedId to rawPayload
        }

        val method = intent.getStringExtra(EXTRA_METHOD)?.takeIf { it.isNotBlank() } ?: return null
        val reqId = intent.getStringExtra(EXTRA_REQUEST_ID)?.takeIf { it.isNotBlank() }
            ?: "adb-${UUID.randomUUID().toString().take(8)}"
        val actor = when (intent.getStringExtra(EXTRA_ACTOR)?.lowercase()) {
            "human" -> ActorKind.HUMAN
            "system" -> ActorKind.SYSTEM
            else -> ActorKind.AI
        }
        val agentId = intent.getStringExtra(EXTRA_AGENT_ID)?.takeIf { it.isNotBlank() } ?: "adb-broadcast"
        val token = intent.getStringExtra(EXTRA_TOKEN)?.takeIf { it.isNotBlank() }
        val paramsJson = intent.getStringExtra(EXTRA_PARAMS)
        val paramsObj = if (paramsJson.isNullOrBlank()) {
            JsonObject(emptyMap())
        } else {
            runCatching { BubblesJson.parseToJsonElement(paramsJson).jsonObject }
                .getOrElse { JsonObject(emptyMap()) }
        }

        val request = RpcRequest(
            id = reqId,
            caller = RpcCallerContext(actor = actor, agentId = agentId, authToken = token),
            method = method,
            params = paramsObj,
        )
        return reqId to BubblesJson.encodeToString(RpcRequest.serializer(), request)
    }

    companion object {
        const val ACTION_RPC: String = "com.daylight.solos.bubbles.ACTION_RPC"
        const val EXTRA_PAYLOAD: String = "payload"
        const val EXTRA_METHOD: String = "method"
        const val EXTRA_PARAMS: String = "params"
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
        const val RPC_LOGCAT_PREFIX: String = "RPC_RESPONSE:"

        fun persistAndLogResponse(context: Context, reqId: String, responseJson: String) {
            runCatching { Log.i(RPC_LOGCAT_TAG, "$RPC_LOGCAT_PREFIX$reqId:$responseJson") }
            val safeId = reqId.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val dirs = listOfNotNull(context.getExternalFilesDir(null), context.cacheDir)
            for (dir in dirs) {
                runCatching {
                    File(dir, "last_rpc_response.json").writeText(responseJson)
                    File(dir, "rpc_response_$safeId.json").writeText(responseJson)
                }
            }
        }
    }
}
