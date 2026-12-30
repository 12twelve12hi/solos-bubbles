package com.daylight.solos.bubbles.core.rpc

import com.daylight.solos.bubbles.core.engine.BubbleStateEngine
import com.daylight.solos.bubbles.core.engine.EngineResult
import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.model.AgentPermissionLevel
import com.daylight.solos.bubbles.core.model.AgentPermissionProfile
import com.daylight.solos.bubbles.core.model.AnchorEdge
import com.daylight.solos.bubbles.core.model.AutonomyTier
import com.daylight.solos.bubbles.core.model.AvailableTarget
import com.daylight.solos.bubbles.core.model.BubbleGeometry
import com.daylight.solos.bubbles.core.model.BubbleKind
import com.daylight.solos.bubbles.core.model.BubbleTarget
import com.daylight.solos.bubbles.core.model.ErrorCode
import com.daylight.solos.bubbles.core.model.FocusMode
import com.daylight.solos.bubbles.core.model.LinkLoadState
import com.daylight.solos.bubbles.core.model.MicroToolSpec
import com.daylight.solos.bubbles.core.model.MonochromeIcon
import com.daylight.solos.bubbles.core.model.MonochromeIconKind
import com.daylight.solos.bubbles.core.model.PinPolicy
import com.daylight.solos.bubbles.core.model.PresentationMode
import com.daylight.solos.bubbles.core.model.PresetBubbleSpec
import com.daylight.solos.bubbles.core.model.StatusGlyph
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

fun interface AvailableTargetProvider {
    fun listTargets(
        kinds: Set<BubbleKind>?,
        packageFilter: String?,
        query: String?,
        limit: Int,
    ): List<AvailableTarget>
}

/**
 * Pure-JVM JSON-RPC 2.0 dispatcher implementing every method from `schema/bubbles-api.json`
 * plus workspace/policy control helpers (`set_focus_mode`, `set_agent_permission`, `update_link_state`).
 */
class RpcDispatcher(
    private val engine: BubbleStateEngine,
    private val targetProvider: AvailableTargetProvider = AvailableTargetProvider { _, _, _, _ -> emptyList() },
) {
    fun dispatchJson(rawRequest: String): String {
        val request = runCatching { BubblesJson.decodeFromString(RpcRequest.serializer(), rawRequest) }
            .getOrElse { ex ->
                return BubblesJson.encodeToString(
                    RpcResponse.serializer(),
                    RpcResponse(
                        id = "invalid",
                        ok = false,
                        error = RpcError(ErrorCode.INVALID_ARGUMENT, "Malformed JSON-RPC request: ${ex.message}"),
                    ),
                )
            }
        return BubblesJson.encodeToString(RpcResponse.serializer(), dispatch(request))
    }

    fun dispatch(request: RpcRequest): RpcResponse {
        val p = request.params
        val actor = request.caller.actor
        val agentId = request.caller.agentId

        return try {
            when (request.method) {
                "bubbles.get_workspace" -> handleGetWorkspace(request.id, p)
                "bubbles.list_available_targets" -> handleListAvailableTargets(request.id, p)
                "bubbles.open_app" -> handleOpenApp(request.id, actor, agentId, p)
                "bubbles.open_conversation" -> handleOpenConversation(request.id, actor, agentId, p)
                "bubbles.open_link" -> handleOpenLink(request.id, actor, agentId, p)
                "bubbles.open_micro_tool" -> handleOpenMicroTool(request.id, actor, agentId, p)
                "bubbles.set_presentation" -> handleSetPresentation(request.id, actor, agentId, p)
                "bubbles.update_status" -> handleUpdateStatus(request.id, actor, agentId, p)
                "bubbles.dismiss" -> handleDismiss(request.id, actor, agentId, p)
                "bubbles.clear_ai_staged" -> handleClearAiStaged(request.id, actor, agentId, p)
                "bubbles.apply_workspace_preset" -> handleApplyPreset(request.id, actor, agentId, p)
                "bubbles.get_audit_log" -> handleGetAuditLog(request.id, p)
                "bubbles.set_focus_mode" -> handleSetFocusMode(request.id, actor, p)
                "bubbles.set_agent_permission" -> handleSetAgentPermission(request.id, actor, p)
                "bubbles.update_link_state" -> handleUpdateLinkState(request.id, p)
                else -> RpcResponse(
                    id = request.id,
                    ok = false,
                    error = RpcError(ErrorCode.INVALID_ARGUMENT, "Unknown method '${request.method}'."),
                )
            }
        } catch (ex: IllegalArgumentException) {
            RpcResponse(
                id = request.id,
                ok = false,
                error = RpcError(ErrorCode.INVALID_ARGUMENT, ex.message ?: "Invalid parameter"),
            )
        } catch (ex: Throwable) {
            RpcResponse(
                id = request.id,
                ok = false,
                error = RpcError(ErrorCode.INTERNAL_ERROR, ex.message ?: "Internal dispatcher error"),
            )
        }
    }

    private fun handleGetWorkspace(id: String, p: JsonObject): RpcResponse {
        val includeOverflow = p.bool("includeOverflow", "include_overflow") ?: true
        val snapshot = engine.snapshot()
        val effective = if (includeOverflow) snapshot else snapshot.copy(overflowBubbles = emptyList())
        return RpcResponse(
            id = id,
            ok = true,
            result = BubblesJson.encodeToJsonElement(effective),
        )
    }

    private fun handleListAvailableTargets(id: String, p: JsonObject): RpcResponse {
        val kinds = p["kinds"]?.jsonArray?.mapNotNull { el ->
            el.jsonPrimitive.contentOrNull?.let { decodeEnum<BubbleKind>(it) }
        }?.toSet()?.takeIf { it.isNotEmpty() }
        val pkgFilter = p.str("packageFilter", "package_filter")
        val query = p.str("query")
        val limit = (p.int("limit") ?: 40).coerceIn(1, 100)
        val targets = targetProvider.listTargets(kinds, pkgFilter, query, limit).take(limit)
        return RpcResponse(
            id = id,
            ok = true,
            result = BubblesJson.encodeToJsonElement(targets),
        )
    }

    private fun handleOpenApp(id: String, actor: ActorKind, agentId: String?, p: JsonObject): RpcResponse {
        val packageName = p.str("packageName", "package_name")
            ?: return invalidArg(id, "Missing required parameter 'packageName'.")
        val label = p.str("label") ?: packageName.substringAfterLast('.')
        val presentation = p.enum("presentation", PresentationMode.COLLAPSED_DOCK)
        val autonomyTier = p.enum("autonomyTier", "autonomy_tier", AutonomyTier.SILENT_STAGE)
        val pinPolicy = p.enum("pinPolicy", "pin_policy", PinPolicy.EPHEMERAL)
        val geometry = p.geometry()
        val res = engine.openOrStageBubble(
            id = p.str("id") ?: "app:${packageName.lowercase()}",
            kind = BubbleKind.APP,
            target = BubbleTarget(
                packageName = packageName,
                component = p.str("component"),
                intentUri = p.str("intentUri", "intent_uri"),
            ),
            label = label.take(48),
            monochromeIcon = MonochromeIcon(kind = MonochromeIconKind.APP_MONOCHROME, value = packageName),
            actor = actor,
            agentId = agentId,
            reason = p.str("reason"),
            requestedPresentation = presentation,
            requestedAutonomyTier = autonomyTier,
            pinPolicy = pinPolicy,
            geometry = geometry,
            methodName = "bubbles.open_app",
        )
        return toRpcResponse(id, res)
    }

    private fun handleOpenConversation(id: String, actor: ActorKind, agentId: String?, p: JsonObject): RpcResponse {
        val packageName = p.str("packageName", "package_name")
            ?: return invalidArg(id, "Missing required parameter 'packageName'.")
        val res = engine.openConversation(
            packageName = packageName,
            shortcutId = p.str("shortcutId", "shortcut_id"),
            locusId = p.str("locusId", "locus_id"),
            conversationKey = p.str("conversationKey", "conversation_key"),
            intentUri = p.str("intentUri", "intent_uri"),
            contactName = p.str("contactName", "contact_name"),
            label = p.str("label"),
            actor = actor,
            agentId = agentId,
            reason = p.str("reason"),
            requestedPresentation = p.enum("presentation", PresentationMode.COLLAPSED_DOCK),
            requestedAutonomyTier = p.enum("autonomyTier", "autonomy_tier", AutonomyTier.SILENT_STAGE),
            pinPolicy = p.enum("pinPolicy", "pin_policy", PinPolicy.EPHEMERAL),
            geometry = p.geometry(),
        )
        return toRpcResponse(id, res)
    }

    private fun handleOpenLink(id: String, actor: ActorKind, agentId: String?, p: JsonObject): RpcResponse {
        val url = p.str("url") ?: return invalidArg(id, "Missing required parameter 'url'.")
        val anchorEdge = p.enum("anchorEdge", "anchor_edge", AnchorEdge.RIGHT)
        val geometry = p["geometry"]?.let { BubblesJson.decodeFromJsonElement<BubbleGeometry>(it) }
            ?: BubbleGeometry(anchorEdge = anchorEdge)
        val res = engine.openLink(
            url = url,
            readerMode = p.bool("readerMode", "reader_mode") ?: true,
            label = p.str("label"),
            title = p.str("title"),
            domain = p.str("domain"),
            actor = actor,
            agentId = agentId,
            reason = p.str("reason"),
            requestedPresentation = p.enum("presentation", PresentationMode.COLLAPSED_DOCK),
            requestedAutonomyTier = p.enum("autonomyTier", "autonomy_tier", AutonomyTier.SILENT_STAGE),
            anchorEdge = anchorEdge,
            pinPolicy = p.enum("pinPolicy", "pin_policy", PinPolicy.EPHEMERAL),
            geometry = geometry,
        )
        return toRpcResponse(id, res)
    }

    private fun handleOpenMicroTool(id: String, actor: ActorKind, agentId: String?, p: JsonObject): RpcResponse {
        val specEl = p["microToolSpec"] ?: p["micro_tool_spec"]
            ?: return invalidArg(id, "Missing required parameter 'microToolSpec'.")
        val spec = BubblesJson.decodeFromJsonElement<MicroToolSpec>(specEl)
        val icon = p["monochromeIcon"]?.let { BubblesJson.decodeFromJsonElement<MonochromeIcon>(it) }
            ?: MonochromeIcon(kind = MonochromeIconKind.GLYPH_NAME, value = spec.toolType.name.lowercase())
        val res = engine.openMicroTool(
            microToolSpec = spec,
            label = p.str("label") ?: spec.title,
            id = p.str("id"),
            monochromeIcon = icon,
            actor = actor,
            agentId = agentId,
            reason = p.str("reason"),
            requestedPresentation = p.enum("presentation", PresentationMode.COLLAPSED_DOCK),
            requestedAutonomyTier = p.enum("autonomyTier", "autonomy_tier", AutonomyTier.SILENT_STAGE),
            pinPolicy = p.enum("pinPolicy", "pin_policy", PinPolicy.EPHEMERAL),
            geometry = p.geometry(),
            statusGlyph = p.enum("statusGlyph", "status_glyph", StatusGlyph.IDLE),
            shortCaption = p.str("shortCaption", "short_caption"),
        )
        return toRpcResponse(id, res)
    }

    private fun handleSetPresentation(id: String, actor: ActorKind, agentId: String?, p: JsonObject): RpcResponse {
        val bubbleId = p.str("bubbleId", "bubble_id")
            ?: return invalidArg(id, "Missing required parameter 'bubbleId'.")
        val presStr = p.str("presentation")
            ?: return invalidArg(id, "Missing required parameter 'presentation'.")
        val presentation = decodeEnum<PresentationMode>(presStr)
            ?: return invalidArg(id, "Invalid presentation '$presStr'.")
        val geometry = p["geometry"]?.let { BubblesJson.decodeFromJsonElement<BubbleGeometry>(it) }
        val res = engine.setPresentation(
            bubbleId = bubbleId,
            presentation = presentation,
            actor = actor,
            agentId = agentId,
            geometry = geometry,
            requestedAutonomyTier = p.enum("autonomyTier", "autonomy_tier", AutonomyTier.ACTIVE_PRESENT),
            reason = p.str("reason"),
        )
        return toRpcResponse(id, res)
    }

    private fun handleUpdateStatus(id: String, actor: ActorKind, agentId: String?, p: JsonObject): RpcResponse {
        val bubbleId = p.str("bubbleId", "bubble_id")
            ?: return invalidArg(id, "Missing required parameter 'bubbleId'.")
        val glyphStr = p.str("statusGlyph", "status_glyph")
            ?: return invalidArg(id, "Missing required parameter 'statusGlyph'.")
        val glyph = decodeEnum<StatusGlyph>(glyphStr)
            ?: return invalidArg(id, "Invalid statusGlyph '$glyphStr'.")
        val spec = (p["microToolSpec"] ?: p["micro_tool_spec"])?.let {
            BubblesJson.decodeFromJsonElement<MicroToolSpec>(it)
        }
        val res = engine.updateStatus(
            bubbleId = bubbleId,
            statusGlyph = glyph,
            shortCaption = p.str("shortCaption", "short_caption"),
            unreadCount = p.int("unreadCount", "unread_count"),
            actor = actor,
            agentId = agentId,
            reason = p.str("reason"),
            microToolSpec = spec,
        )
        return toRpcResponse(id, res)
    }

    private fun handleDismiss(id: String, actor: ActorKind, agentId: String?, p: JsonObject): RpcResponse {
        val bubbleId = p.str("bubbleId", "bubble_id")
            ?: return invalidArg(id, "Missing required parameter 'bubbleId'.")
        val recordVeto = p.bool("recordUserVeto", "record_user_veto") ?: (actor == ActorKind.HUMAN)
        val res = engine.dismissBubble(
            bubbleId = bubbleId,
            actor = actor,
            agentId = agentId,
            recordUserVeto = recordVeto,
            reason = p.str("reason"),
        )
        return toRpcResponse(id, res)
    }

    private fun handleClearAiStaged(id: String, actor: ActorKind, agentId: String?, p: JsonObject): RpcResponse {
        // Respect READ_ONLY permission if an AI agent invokes clear_ai_staged.
        if (actor == ActorKind.AI && agentId != null) {
            val profile = engine.getAgentProfiles().firstOrNull { it.agentId == agentId }
            if (profile?.permissionLevel == AgentPermissionLevel.READ_ONLY) {
                return RpcResponse(
                    id = id,
                    ok = false,
                    error = RpcError(ErrorCode.PERMISSION_DENIED, "Agent '$agentId' has read_only permission."),
                )
            }
        }
        val targetAgent = p.str("agentId", "agent_id")
        val includePinned = p.bool("includePinned", "include_pinned") ?: false
        val cleared = engine.clearAiStaged(agentId = targetAgent, includePinned = includePinned)
        return RpcResponse(
            id = id,
            ok = true,
            result = buildJsonObject { put("clearedCount", cleared) },
        )
    }

    private fun handleApplyPreset(id: String, actor: ActorKind, agentId: String?, p: JsonObject): RpcResponse {
        val presetName = p.str("presetName", "preset_name")
            ?: return invalidArg(id, "Missing required parameter 'presetName'.")
        val bubblesArr = p["bubbles"]?.jsonArray
            ?: return invalidArg(id, "Missing required parameter 'bubbles'.")
        val specs = bubblesArr.map { decodePresetSpec(it.jsonObject) }
        val replaceExisting = p.bool("replaceExistingEphemeral", "replace_existing_ephemeral", "clearExistingAi") ?: true
        val autonomyTier = p.enum("autonomyTier", "autonomy_tier", AutonomyTier.SILENT_STAGE)
        val res = engine.applyWorkspacePreset(
            presetName = presetName,
            specs = specs,
            actor = actor,
            agentId = agentId,
            clearExistingAi = replaceExisting,
            requestedAutonomyTier = autonomyTier,
            reason = p.str("reason"),
        )
        return toRpcResponse(id, res)
    }

    private fun handleGetAuditLog(id: String, p: JsonObject): RpcResponse {
        val sinceSeq = p.long("sinceSeq", "since_seq") ?: 0L
        val limit = p.int("limit") ?: 50
        val entries = engine.auditLog.query(sinceSeq = sinceSeq, limit = limit)
        return RpcResponse(
            id = id,
            ok = true,
            result = BubblesJson.encodeToJsonElement(entries),
        )
    }

    private fun handleSetFocusMode(id: String, actor: ActorKind, p: JsonObject): RpcResponse {
        if (actor == ActorKind.AI) {
            return RpcResponse(
                id = id,
                ok = false,
                error = RpcError(ErrorCode.PERMISSION_DENIED, "Only human or system callers may change focusMode."),
            )
        }
        val modeStr = p.str("focusMode", "focus_mode")
            ?: return invalidArg(id, "Missing required parameter 'focusMode'.")
        val mode = decodeEnum<FocusMode>(modeStr)
            ?: return invalidArg(id, "Invalid focusMode '$modeStr'.")
        engine.setFocusMode(mode)
        return RpcResponse(
            id = id,
            ok = true,
            result = BubblesJson.encodeToJsonElement(engine.snapshot()),
        )
    }

    private fun handleSetAgentPermission(id: String, actor: ActorKind, p: JsonObject): RpcResponse {
        if (actor == ActorKind.AI) {
            return RpcResponse(
                id = id,
                ok = false,
                error = RpcError(ErrorCode.PERMISSION_DENIED, "AI agents cannot modify permission profiles."),
            )
        }
        val targetAgentId = p.str("agentId", "agent_id")
            ?: return invalidArg(id, "Missing required parameter 'agentId'.")
        val levelStr = p.str("permissionLevel", "permission_level")
            ?: return invalidArg(id, "Missing required parameter 'permissionLevel'.")
        val level = decodeEnum<AgentPermissionLevel>(levelStr)
            ?: return invalidArg(id, "Invalid permissionLevel '$levelStr'.")
        val allowedPackages = (p["allowedPackages"] ?: p["allowed_packages"])?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            ?: emptyList()
        val maxStaged = p.int("maxStagedBubbles", "max_staged_bubbles") ?: 3
        val allowActive = p.bool("allowActivePresent", "allow_active_present")
            ?: (level == AgentPermissionLevel.FULL_CONTROL)

        val profile = AgentPermissionProfile(
            agentId = targetAgentId,
            displayName = p.str("displayName", "display_name") ?: targetAgentId,
            permissionLevel = level,
            allowedPackages = allowedPackages,
            maxStagedBubbles = maxStaged,
            allowActivePresent = allowActive,
        )
        engine.registerAgentProfile(profile)
        return RpcResponse(
            id = id,
            ok = true,
            result = BubblesJson.encodeToJsonElement(profile),
        )
    }

    private fun handleUpdateLinkState(id: String, p: JsonObject): RpcResponse {
        val bubbleId = p.str("bubbleId", "bubble_id")
            ?: return invalidArg(id, "Missing required parameter 'bubbleId'.")
        val stateStr = p.str("loadState", "load_state")
            ?: return invalidArg(id, "Missing required parameter 'loadState'.")
        val loadState = decodeEnum<LinkLoadState>(stateStr)
            ?: return invalidArg(id, "Invalid loadState '$stateStr'.")
        val res = engine.updateLinkLoadState(
            bubbleId = bubbleId,
            loadState = loadState,
            loadProgress = p.int("loadProgress", "load_progress"),
            title = p.str("title"),
            domain = p.str("domain"),
            finalUrl = p.str("finalUrl", "final_url"),
            readingTimeMin = p.int("readingTimeMin", "reading_time_min"),
            readerMode = p.bool("readerMode", "reader_mode"),
        )
        return toRpcResponse(id, res)
    }

    private fun decodePresetSpec(obj: JsonObject): PresetBubbleSpec {
        // Supports both flat PresetBubbleSpec JSON and nested `target` objects from schema/bubbles-api.json.
        val nestedTarget = obj["target"] as? JsonObject
        val nestedLink = nestedTarget?.get("link") as? JsonObject
        val kindStr = obj.str("kind") ?: throw IllegalArgumentException("Preset entry missing 'kind'.")
        val kind = decodeEnum<BubbleKind>(kindStr) ?: throw IllegalArgumentException("Invalid preset kind '$kindStr'.")
        val geometryObj = obj["geometry"] as? JsonObject
        val edge = obj.enumOrNull<AnchorEdge>("anchorEdge", "anchor_edge")
            ?: geometryObj?.enumOrNull<AnchorEdge>("anchorEdge", "anchor_edge")
        val microSpec = (obj["microToolSpec"] ?: obj["micro_tool_spec"])?.let {
            BubblesJson.decodeFromJsonElement<MicroToolSpec>(it)
        }
        return PresetBubbleSpec(
            kind = kind,
            packageName = obj.str("packageName", "package_name") ?: nestedTarget?.str("packageName", "package_name"),
            component = obj.str("component") ?: nestedTarget?.str("component"),
            intentUri = obj.str("intentUri", "intent_uri") ?: nestedTarget?.str("intentUri", "intent_uri"),
            shortcutId = obj.str("shortcutId", "shortcut_id") ?: nestedTarget?.str("shortcutId", "shortcut_id"),
            locusId = obj.str("locusId", "locus_id") ?: nestedTarget?.str("locusId", "locus_id"),
            conversationKey = obj.str("conversationKey", "conversation_key") ?: nestedTarget?.str("conversationKey", "conversation_key"),
            url = obj.str("url") ?: nestedLink?.str("url"),
            readerMode = obj.bool("readerMode", "reader_mode") ?: nestedLink?.bool("readerMode", "reader_mode") ?: true,
            label = obj.str("label") ?: nestedLink?.str("title"),
            presentation = obj.enum("presentation", PresentationMode.COLLAPSED_DOCK),
            anchorEdge = edge,
            pinPolicy = obj.enum("pinPolicy", "pin_policy", PinPolicy.SESSION_PINNED),
            microToolSpec = microSpec,
        )
    }

    private inline fun <reified T> toRpcResponse(id: String, res: EngineResult<T>): RpcResponse {
        val warnings = if (res.warningCode != null) {
            listOf(RpcWarning(res.warningCode, res.warningMessage ?: res.warningCode.name))
        } else {
            emptyList()
        }
        return if (res.ok && res.value != null) {
            RpcResponse(
                id = id,
                ok = true,
                result = BubblesJson.encodeToJsonElement(res.value),
                warnings = warnings,
            )
        } else {
            RpcResponse(
                id = id,
                ok = false,
                error = RpcError(
                    code = res.errorCode ?: ErrorCode.INTERNAL_ERROR,
                    message = res.errorMessage ?: "Operation failed",
                    retryAfterMs = res.retryAfterMs,
                ),
            )
        }
    }

    private fun invalidArg(id: String, msg: String): RpcResponse = RpcResponse(
        id = id,
        ok = false,
        error = RpcError(ErrorCode.INVALID_ARGUMENT, msg),
    )

    private fun JsonObject.str(vararg keys: String): String? =
        keys.firstNotNullOfOrNull { k -> (this[k] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() } }

    private fun JsonObject.bool(vararg keys: String): Boolean? =
        keys.firstNotNullOfOrNull { k -> (this[k] as? JsonPrimitive)?.booleanOrNull }

    private fun JsonObject.int(vararg keys: String): Int? =
        keys.firstNotNullOfOrNull { k -> (this[k] as? JsonPrimitive)?.intOrNull }

    private fun JsonObject.long(vararg keys: String): Long? =
        keys.firstNotNullOfOrNull { k -> (this[k] as? JsonPrimitive)?.longOrNull }

    private fun JsonObject.geometry(): BubbleGeometry =
        this["geometry"]?.let { BubblesJson.decodeFromJsonElement<BubbleGeometry>(it) } ?: BubbleGeometry()

    private inline fun <reified E : Enum<E>> decodeEnum(raw: String): E? = runCatching {
        BubblesJson.decodeFromJsonElement<E>(JsonPrimitive(raw))
    }.getOrNull() ?: enumValues<E>().firstOrNull { it.name.equals(raw, ignoreCase = true) }

    private inline fun <reified E : Enum<E>> JsonObject.enum(key: String, default: E): E =
        str(key)?.let { decodeEnum<E>(it) } ?: default

    private inline fun <reified E : Enum<E>> JsonObject.enum(k1: String, k2: String, default: E): E =
        str(k1, k2)?.let { decodeEnum<E>(it) } ?: default

    private inline fun <reified E : Enum<E>> JsonObject.enumOrNull(vararg keys: String): E? =
        str(*keys)?.let { decodeEnum<E>(it) }
}
