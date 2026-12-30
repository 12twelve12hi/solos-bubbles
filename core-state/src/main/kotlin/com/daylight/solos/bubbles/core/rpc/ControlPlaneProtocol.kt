package com.daylight.solos.bubbles.core.rpc

import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.model.ErrorCode
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

val BubblesJson: Json = Json {
    encodeDefaults = true
    ignoreUnknownKeys = true
    explicitNulls = false
}

/**
 * JSON-RPC 2.0 request/response ID supporting both string and integer representations
 * per `schema/bubbles-api.json` (`"type": ["string", "integer"]`), preserving original wire type.
 */
@Serializable(with = RpcIdSerializer::class)
sealed class RpcId {
    data class Str(val value: String) : RpcId() {
        override fun toString(): String = value
    }

    data class Num(val value: Long) : RpcId() {
        override fun toString(): String = value.toString()
    }

    fun asString(): String = toString()

    companion object {
        fun of(value: String): RpcId = Str(value)
        fun of(value: Long): RpcId = Num(value)
        fun of(value: Int): RpcId = Num(value.toLong())
        val INVALID: RpcId = Str("invalid")
    }
}

object RpcIdSerializer : KSerializer<RpcId> {
    override val descriptor: SerialDescriptor = PrimitiveSerialDescriptor("RpcId", PrimitiveKind.STRING)

    override fun serialize(encoder: Encoder, value: RpcId) {
        if (encoder is JsonEncoder) {
            val primitive = when (value) {
                is RpcId.Str -> JsonPrimitive(value.value)
                is RpcId.Num -> JsonPrimitive(value.value)
            }
            encoder.encodeJsonElement(primitive)
        } else {
            when (value) {
                is RpcId.Str -> encoder.encodeString(value.value)
                is RpcId.Num -> encoder.encodeLong(value.value)
            }
        }
    }

    override fun deserialize(decoder: Decoder): RpcId {
        if (decoder is JsonDecoder) {
            val element = decoder.decodeJsonElement()
            val primitive = element as? JsonPrimitive
                ?: throw SerializationException("JSON-RPC id must be a string or integer, got: $element")
            if (primitive.isString) {
                return RpcId.Str(primitive.content)
            }
            val longVal = primitive.longOrNull
                ?: throw SerializationException("JSON-RPC id must be a string or integer, got: ${primitive.content}")
            return RpcId.Num(longVal)
        }
        return RpcId.Str(decoder.decodeString())
    }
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
    val id: RpcId,
    val caller: RpcCallerContext = RpcCallerContext(),
    val method: String,
    val params: JsonObject = JsonObject(emptyMap()),
) {
    /** Backwards-compatible constructor accepting a plain String id. */
    constructor(
        jsonrpc: String = "2.0",
        id: String,
        caller: RpcCallerContext = RpcCallerContext(),
        method: String,
        params: JsonObject = JsonObject(emptyMap()),
    ) : this(jsonrpc, RpcId.Str(id), caller, method, params)
}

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
    val id: RpcId,
    val ok: Boolean,
    val result: JsonElement? = null,
    val warnings: List<RpcWarning> = emptyList(),
    val error: RpcError? = null,
) {
    /** Backwards-compatible constructor accepting a plain String id. */
    constructor(
        jsonrpc: String = "2.0",
        id: String,
        ok: Boolean,
        result: JsonElement? = null,
        warnings: List<RpcWarning> = emptyList(),
        error: RpcError? = null,
    ) : this(jsonrpc, RpcId.Str(id), ok, result, warnings, error)
}
