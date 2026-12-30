package com.daylight.solos.bubbles.core

import com.daylight.solos.bubbles.core.engine.BubbleStateEngine
import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.model.AvailableTarget
import com.daylight.solos.bubbles.core.model.BubbleKind
import com.daylight.solos.bubbles.core.model.BubbleTarget
import com.daylight.solos.bubbles.core.model.ErrorCode
import com.daylight.solos.bubbles.core.model.ForegroundAppMetadata
import com.daylight.solos.bubbles.core.model.PersistedWorkspaceState
import com.daylight.solos.bubbles.core.model.PinPolicy
import com.daylight.solos.bubbles.core.model.WorkspaceSnapshot
import com.daylight.solos.bubbles.core.rpc.AvailableTargetProvider
import com.daylight.solos.bubbles.core.rpc.BubblesJson
import com.daylight.solos.bubbles.core.rpc.RpcDispatcher
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Validates serialized `WorkspaceSnapshot`, `RpcResponse`, `AvailableTarget`, `PersistedWorkspaceState`,
 * `AuditPage`, and enum/method inventories directly against `schema/bubbles-api.json`.
 */
class SchemaContractConformanceTest {

    private fun loadSchema(): JsonObject {
        val candidates = listOf(
            File("schema/bubbles-api.json"),
            File("../schema/bubbles-api.json"),
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate schema/bubbles-api.json from ${File(".").absolutePath}")
        return Json.parseToJsonElement(file.readText()).jsonObject
    }

    @Test
    fun serializedCorePayloadsConformToBubblesApiJsonSchema() {
        val schema = loadSchema()
        val defs = schema["\$defs"]!!.jsonObject

        // 1. Validate fresh WorkspaceSnapshot (foregroundApp == null)
        val engine = BubbleStateEngine(clock = { 123_456L })
        val freshSnapJson = Json.parseToJsonElement(
            BubblesJson.encodeToString(WorkspaceSnapshot.serializer(), engine.snapshot()),
        )
        validateAgainstDef(freshSnapJson, "WorkspaceSnapshot", defs, "freshSnapshot")

        // 2. Validate populated WorkspaceSnapshot (with foregroundApp, link, app, persistent pin)
        engine.setForegroundApp(
            ForegroundAppMetadata(
                packageName = "md.obsidian",
                appLabel = "Obsidian",
                category = "notes",
                isPrivacyFiltered = true,
            ),
        )
        engine.openLink("https://daylightcomputer.com/livepaper", actor = ActorKind.HUMAN, pinPolicy = PinPolicy.PERSISTENT)
        val populatedSnapJson = Json.parseToJsonElement(
            BubblesJson.encodeToString(WorkspaceSnapshot.serializer(), engine.snapshot()),
        )
        validateAgainstDef(populatedSnapJson, "WorkspaceSnapshot", defs, "populatedSnapshot")

        // 3. Validate PersistedWorkspaceState
        val persistedJson = Json.parseToJsonElement(
            BubblesJson.encodeToString(PersistedWorkspaceState.serializer(), engine.exportPersistedState()),
        )
        validateAgainstDef(persistedJson, "PersistedWorkspaceState", defs, "persistedState")

        // 4. Validate AvailableTarget (nested target + resizeable, zero extraneous keys)
        val provider = AvailableTargetProvider { _, _, _, _ ->
            listOf(
                AvailableTarget(
                    kind = BubbleKind.APP,
                    target = BubbleTarget(packageName = "md.obsidian", component = "md.obsidian/.MainActivity"),
                    label = "Obsidian",
                    resizeable = true,
                    source = "installed_app",
                ),
            )
        }
        val dispatcher = RpcDispatcher(engine, provider)

        val targetsRaw = dispatcher.dispatchJson(
            """{"jsonrpc":"2.0","id":42,"caller":{"actor":"human"},"method":"bubbles.list_available_targets","params":{}}""",
        )
        val targetsRespJson = Json.parseToJsonElement(targetsRaw).jsonObject
        validateAgainstDef(targetsRespJson, "RpcResponse", defs, "targetsRpcResponse")
        assertEquals(42L, targetsRespJson["id"]!!.jsonPrimitive.longOrNull)
        val targetItems = targetsRespJson["result"]!!.jsonArray
        assertEquals(1, targetItems.size)
        validateAgainstDef(targetItems[0], "AvailableTarget", defs, "availableTarget[0]")

        // 5. Validate RpcResponse with string id and paginated AuditPage result
        val auditRaw = dispatcher.dispatchJson(
            """{"jsonrpc":"2.0","id":"audit-1","caller":{"actor":"human"},"method":"bubbles.get_audit_log","params":{"afterSeq":0,"limit":10,"paginated":true}}""",
        )
        val auditRespJson = Json.parseToJsonElement(auditRaw).jsonObject
        validateAgainstDef(auditRespJson, "RpcResponse", defs, "auditRpcResponse")
        assertEquals("audit-1", auditRespJson["id"]!!.jsonPrimitive.content)
        validateAgainstDef(auditRespJson["result"]!!, "AuditPage", defs, "auditPage")

        // 6. Verify ErrorCode enum parity between Kotlin and JSON Schema
        val schemaErrorCodes = defs["ErrorCode"]!!.jsonObject["enum"]!!.jsonArray
            .map { it.jsonPrimitive.content }
            .toSet()
        val kotlinErrorCodes = ErrorCode.entries.map { it.name }.toSet()
        assertEquals(schemaErrorCodes, kotlinErrorCodes, "ErrorCode enum drifted from schema/bubbles-api.json")

        // 7. Verify all 15 RPC methods declared in schema/bubbles-api.json are routed by RpcDispatcher
        val schemaMethods = defs["RpcRequest"]!!.jsonObject["properties"]!!.jsonObject["method"]!!.jsonObject["enum"]!!
            .jsonArray.map { it.jsonPrimitive.content }
        assertEquals(15, schemaMethods.size)
        for (method in schemaMethods) {
            val probe = dispatcher.dispatchJson(
                """{"jsonrpc":"2.0","id":"probe-$method","caller":{"actor":"human"},"method":"$method","params":{}}""",
            )
            val parsed = Json.parseToJsonElement(probe).jsonObject
            validateAgainstDef(parsed, "RpcResponse", defs, "probe($method)")
            val errMsg = parsed["error"]?.jsonObject?.get("message")?.jsonPrimitive?.content ?: ""
            assertTrue(
                !errMsg.startsWith("Unknown method"),
                "Method '$method' declared in schema/bubbles-api.json is not routed by RpcDispatcher!",
            )
        }
    }

    /** Minimal Draft 2020-12 subset validator (required, additionalProperties, type, enum, const, oneOf, $ref, array items). */
    private fun validateAgainstDef(
        element: JsonElement,
        defName: String,
        defs: JsonObject,
        path: String,
    ) {
        val schema = defs[defName]?.jsonObject ?: fail("Unknown schema \$def '$defName' at $path")
        validateAgainstSchema(element, schema, defs, path)
    }

    private fun validateAgainstSchema(
        element: JsonElement,
        schema: JsonObject,
        defs: JsonObject,
        path: String,
    ) {
        val ref = schema["\$ref"]?.jsonPrimitive?.content
        if (ref != null) {
            val targetDef = ref.removePrefix("#/\$defs/")
            validateAgainstDef(element, targetDef, defs, path)
            return
        }

        val oneOf = schema["oneOf"]?.jsonArray
        if (oneOf != null) {
            val matches = oneOf.count { branch ->
                runCatching { validateAgainstSchema(element, branch.jsonObject, defs, path) }.isSuccess
            }
            assertTrue(matches >= 1, "Value at $path failed oneOf validation: $element")
            return
        }

        schema["const"]?.let { expectedConst ->
            assertEquals(expectedConst, element, "Const mismatch at $path")
        }

        schema["enum"]?.jsonArray?.let { allowed ->
            assertTrue(element in allowed, "Value $element at $path not in enum $allowed")
        }

        val typeEl = schema["type"]
        if (typeEl != null) {
            val allowedTypes = when (typeEl) {
                is JsonPrimitive -> listOf(typeEl.content)
                is JsonArray -> typeEl.map { it.jsonPrimitive.content }
                else -> emptyList()
            }
            assertTrue(matchesJsonType(element, allowedTypes), "Type mismatch at $path: expected $allowedTypes, got $element")
        }

        if (element is JsonObject) {
            val props = schema["properties"]?.jsonObject ?: JsonObject(emptyMap())
            schema["required"]?.jsonArray?.forEach { req ->
                val key = req.jsonPrimitive.content
                assertNotNull(element[key], "Missing required property '$key' at $path in $element")
            }
            val additionalProps = schema["additionalProperties"]
            for ((k, v) in element) {
                val propSchema = props[k]?.jsonObject
                if (propSchema != null) {
                    validateAgainstSchema(v, propSchema, defs, "$path.$k")
                } else if (additionalProps is JsonPrimitive && additionalProps.booleanOrNull == false) {
                    fail("Unexpected additionalProperty '$k' at $path (schema forbids additionalProperties)")
                } else if (additionalProps is JsonObject) {
                    validateAgainstSchema(v, additionalProps, defs, "$path.$k")
                }
            }
        } else if (element is JsonArray) {
            val itemSchema = schema["items"]?.jsonObject
            if (itemSchema != null) {
                element.forEachIndexed { idx, item ->
                    validateAgainstSchema(item, itemSchema, defs, "$path[$idx]")
                }
            }
        }
    }

    private fun matchesJsonType(el: JsonElement, types: List<String>): Boolean {
        return types.any { t ->
            when (t) {
                "null" -> el is JsonNull
                "object" -> el is JsonObject
                "array" -> el is JsonArray
                "string" -> el is JsonPrimitive && el.isString
                "boolean" -> el is JsonPrimitive && !el.isString && el.booleanOrNull != null
                "integer" -> el is JsonPrimitive && !el.isString && el.longOrNull != null
                "number" -> el is JsonPrimitive && !el.isString && el.doubleOrNull != null
                else -> false
            }
        }
    }
}
