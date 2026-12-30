package com.daylight.solos.bubbles.core.rpc

import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.model.ErrorCode
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject

val BubblesJson: Json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
    explicitNulls = false
}

@Serializable
data class RpcCallerContext(
    val actor: ActorKind = ActorKind.AI,
    val agentId: String? = null,
    val authToken: String? = null,
)

@Serializable
data class RpcRequest(
    val jsonrpc: String = "2.0",
    val id: String,
    val caller: RpcCallerContext = RpcCallerContext(),
    val method: String,
    val params: JsonObject = JsonObject(emptyMap()),
)

@Serializable
data class RpcWarning(
    val code: ErrorCode,
    val message: String,
)

@Serializable
data class RpcError(
    val code: ErrorCode,
    val message: String,
    val retryAfterMs: Long? = null,
)

@Serializable
data class RpcResponse(
    val jsonrpc: String = "2.0",
    val id: String,
    val ok: Boolean,
    val result: JsonElement? = null,
    val warnings: List<RpcWarning> = emptyList(),
    val error: RpcError? = null,
)
