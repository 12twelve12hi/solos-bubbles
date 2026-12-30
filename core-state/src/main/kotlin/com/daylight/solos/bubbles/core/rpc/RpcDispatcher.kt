package com.daylight.solos.bubbles.core.rpc

import com.daylight.solos.bubbles.core.audit.AuditLogEntry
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
import com.daylight.solos.bubbles.core.model.LinkTarget
import com.daylight.solos.bubbles.core.model.MicroToolSpec
import com.daylight.solos.bubbles.core.model.MonochromeIcon
import com.daylight.solos.bubbles.core.model.MonochromeIconKind
import com.daylight.solos.bubbles.core.model.PinPolicy
import com.daylight.solos.bubbles.core.model.PresentationMode
import com.daylight.solos.bubbles.core.model.PresetApplyMode
import com.daylight.solos.bubbles.core.model.PresetBubbleSpec
import com.daylight.solos.bubbles.core.model.StatusGlyph
import com.daylight.solos.bubbles.core.model.WorkspacePresetCatalog
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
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
 * Pure-JVM JSON-RPC 2.0 dispatcher implementing all 15 methods in `schema/bubbles-api.json`.
 * - Supports both string and integer JSON-RPC `id` via [RpcId].
 * - Enforces strict privacy projection (`agentWorkspaceSnapshot`) for `ActorKind.AI`.
 * - Routes every mutation through [BubbleStateEngine] & [com.daylight.solos.bubbles.core.policy.AutonomyGatekeeper].
 * - Preserves full preset geometry, wires `update_status.linkUpdate` & `clearCaption`, and resolves
 *   omitted AI `autonomyTier` from server-level `defaultAutonomyTier`.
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
                        id = RpcId.INVALID,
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
                "bubbles.get_workspace" -> handleGetWorkspace(request.id, actor, p)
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
                "bubbles.get_audit_log" -> handleGetAuditLog(request.id, actor, p)
                "bubbles.set_focus_mode" -> handleSetFocusMode(request.id, actor, agentId, p)
                "bubbles.set_agent_permission" -> handleSetAgentPermission(request.id, actor, agentId, p)
                "bubbles.update_link_state" -> handleUpdateLinkState(request.id, actor, agentId, p)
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

    private fun handleGetWorkspace(id: RpcId, actor: ActorKind, p: JsonObject): RpcResponse {
        val includeOverflow = p.bool("includeOverflow", "include_overflow") ?: true
        val snapshot = if (actor == ActorKind.AI) {
            engine.agentWorkspaceSnapshot()
        } else {
            engine.snapshot()
        }
        val effective = if (includeOverflow) snapshot else snapshot.copy(overflowBubbles = emptyList())
        return RpcResponse(
            id = id,
            ok = true,
            result = BubblesJson.encodeToJsonElement(effective),
        )
    }

    private fun handleListAvailableTargets(id: RpcId, p: JsonObject): RpcResponse {
        val kinds = p["kinds"]?.jsonArray?.map { el ->
            val raw = el.jsonPrimitive.contentOrNull
                ?: throw IllegalArgumentException("Invalid kind entry in 'kinds'.")
            decodeEnum<BubbleKind>(raw) ?: throw IllegalArgumentException("Invalid BubbleKind '$raw'.")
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

    private fun handleOpenApp(id: RpcId, actor: ActorKind, agentId: String?, p: JsonObject): RpcResponse {
        val packageName = p.str("packageName", "package_name")
            ?: return invalidArg(id, "Missing required parameter 'packageName'.")
        val label = p.str("label") ?: packageName.substringAfterLast('.')
        val presentation = p.enumStrict("presentation", default = PresentationMode.COLLAPSED_DOCK)
        val autonomyTier = p.enumOrNullStrict<AutonomyTier>("autonomyTier", "autonomy_tier")
        val pinPolicy = p.enumStrict("pinPolicy", "pin_policy", default = PinPolicy.EPHEMERAL)
        val geometry = p.geometry()
        val res = engine.openOrStageBubble(
            id = p.str("id"),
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

    private fun handleOpenConversation(id: RpcId, actor: ActorKind, agentId: String?, p: JsonObject): RpcResponse {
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
            requestedPresentation = p.enumStrict("presentation", default = PresentationMode.COLLAPSED_DOCK),
            requestedAutonomyTier = p.enumOrNullStrict("autonomyTier", "autonomy_tier"),
            pinPolicy = p.enumStrict("pinPolicy", "pin_policy", default = PinPolicy.EPHEMERAL),
            geometry = p.geometry(),
        )
        return toRpcResponse(id, res)
    }

    private fun handleOpenLink(id: RpcId, actor: ActorKind, agentId: String?, p: JsonObject): RpcResponse {
        val url = p.str("url") ?: return invalidArg(id, "Missing required parameter 'url'.")
        val anchorEdge = p.enumStrict("anchorEdge", "anchor_edge", default = AnchorEdge.RIGHT)
        val geometry = p["geometry"]?.takeIf { it !is JsonNull }
            ?.let { BubblesJson.decodeFromJsonElement<BubbleGeometry>(it) }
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
            requestedPresentation = p.enumStrict("presentation", default = PresentationMode.COLLAPSED_DOCK),
            requestedAutonomyTier = p.enumOrNullStrict("autonomyTier", "autonomy_tier"),
            anchorEdge = anchorEdge,
            pinPolicy = p.enumStrict("pinPolicy", "pin_policy", default = PinPolicy.EPHEMERAL),
            geometry = geometry,
        )
        return toRpcResponse(id, res)
    }

    private fun handleOpenMicroTool(id: RpcId, actor: ActorKind, agentId: String?, p: JsonObject): RpcResponse {
        val specEl = p["microToolSpec"] ?: p["micro_tool_spec"]
            ?: return invalidArg(id, "Missing required parameter 'microToolSpec'.")
        val spec = BubblesJson.decodeFromJsonElement<MicroToolSpec>(specEl)
        val icon = p["monochromeIcon"]?.takeIf { it !is JsonNull }
            ?.let { BubblesJson.decodeFromJsonElement<MonochromeIcon>(it) }
            ?: MonochromeIcon(kind = MonochromeIconKind.GLYPH_NAME, value = spec.toolType.name.lowercase())
        val res = engine.openMicroTool(
            microToolSpec = spec,
            label = p.str("label") ?: spec.title,
            id = p.str("id"),
            monochromeIcon = icon,
            actor = actor,
            agentId = agentId,
            reason = p.str("reason"),
            requestedPresentation = p.enumStrict("presentation", default = PresentationMode.COLLAPSED_DOCK),
            requestedAutonomyTier = p.enumOrNullStrict("autonomyTier", "autonomy_tier"),
            pinPolicy = p.enumStrict("pinPolicy", "pin_policy", default = PinPolicy.EPHEMERAL),
            geometry = p.geometry(),
            statusGlyph = p.enumStrict("statusGlyph", "status_glyph", default = StatusGlyph.IDLE),
            shortCaption = p.str("shortCaption", "short_caption"),
        )
        return toRpcResponse(id, res)
    }

    private fun handleSetPresentation(id: RpcId, actor: ActorKind, agentId: String?, p: JsonObject): RpcResponse {
        val bubbleId = p.str("bubbleId", "bubble_id")
            ?: return invalidArg(id, "Missing required parameter 'bubbleId'.")
        val presStr = p.str("presentation")
            ?: return invalidArg(id, "Missing required parameter 'presentation'.")
        val presentation = decodeEnum<PresentationMode>(presStr)
            ?: return invalidArg(id, "Invalid presentation '$presStr'.")
        val geometry = p["geometry"]?.takeIf { it !is JsonNull }
            ?.let { BubblesJson.decodeFromJsonElement<BubbleGeometry>(it) }
        val res = engine.setPresentation(
            bubbleId = bubbleId,
            presentation = presentation,
            actor = actor,
            agentId = agentId,
            geometry = geometry,
            requestedAutonomyTier = p.enumStrict("autonomyTier", "autonomy_tier", default = AutonomyTier.ACTIVE_PRESENT),
            reason = p.str("reason"),
        )
        return toRpcResponse(id, res)
    }

    private fun handleUpdateStatus(id: RpcId, actor: ActorKind, agentId: String?, p: JsonObject): RpcResponse {
        val bubbleId = p.str("bubbleId", "bubble_id")
            ?: return invalidArg(id, "Missing required parameter 'bubbleId'.")
        val glyphStr = p.str("statusGlyph", "status_glyph")
            ?: return invalidArg(id, "Missing required parameter 'statusGlyph'.")
        val glyph = decodeEnum<StatusGlyph>(glyphStr)
            ?: return invalidArg(id, "Invalid statusGlyph '$glyphStr'.")
        val spec = (p["microToolSpec"] ?: p["micro_tool_spec"])?.takeIf { it !is JsonNull }?.let {
            BubblesJson.decodeFromJsonElement<MicroToolSpec>(it)
        }
        val linkUpdate = (p["linkUpdate"] ?: p["link_update"])?.takeIf { it !is JsonNull }?.let {
            BubblesJson.decodeFromJsonElement<LinkTarget>(it)
        }
        val clearCaption = p.bool("clearCaption", "clear_caption") ?: false
        val res = engine.updateStatus(
            bubbleId = bubbleId,
            statusGlyph = glyph,
            shortCaption = p.str("shortCaption", "short_caption"),
            unreadCount = p.int("unreadCount", "unread_count"),
            actor = actor,
            agentId = agentId,
            reason = p.str("reason"),
            microToolSpec = spec,
            linkUpdate = linkUpdate,
            clearCaption = clearCaption,
        )
        return toRpcResponse(id, res)
    }

    private fun handleDismiss(id: RpcId, actor: ActorKind, agentId: String?, p: JsonObject): RpcResponse {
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

    private fun handleClearAiStaged(id: RpcId, actor: ActorKind, agentId: String?, p: JsonObject): RpcResponse {
        val targetAgent = p.str("agentId", "agent_id")
        val includePinned = p.bool("includePinned", "include_pinned") ?: false
        val res = engine.clearAiStagedResult(
            actor = actor,
            callerAgentId = agentId,
            targetAgentId = targetAgent,
            includePinned = includePinned,
        )
        return if (res.ok && res.value != null) {
            RpcResponse(
                id = id,
                ok = true,
                result = buildJsonObject { put("clearedCount", res.value) },
            )
        } else {
            RpcResponse(
                id = id,
                ok = false,
                error = RpcError(
                    code = res.errorCode ?: ErrorCode.INTERNAL_ERROR,
                    message = res.errorMessage ?: "clear_ai_staged failed",
                ),
            )
        }
    }

    private fun handleApplyPreset(id: RpcId, actor: ActorKind, agentId: String?, p: JsonObject): RpcResponse {
        val presetName = p.str("presetName", "preset_name")
            ?: return invalidArg(id, "Missing required parameter 'presetName'.")
        val mode = p.enumStrict("mode", default = PresetApplyMode.ATOMIC)
        val autonomyTier = p.enumOrNullStrict<AutonomyTier>("autonomyTier", "autonomy_tier")
        val bubblesEl = p["bubbles"]
        if (bubblesEl == null || bubblesEl is JsonNull) {
            // Allow invoking built-in catalog presets by name without duplicating specs.
            if (WorkspacePresetCatalog.get(presetName) != null) {
                val res = engine.applyNamedPreset(
                    presetName = presetName,
                    actor = actor,
                    agentId = agentId,
                    requestedAutonomyTier = autonomyTier,
                    mode = mode,
                    reason = p.str("reason"),
                )
                return toRpcResponse(id, res)
            }
            return invalidArg(id, "Missing required parameter 'bubbles' for custom preset '$presetName'.")
        }
        val bubblesArr = bubblesEl.jsonArray
        val specs = bubblesArr.map { decodePresetSpec(it.jsonObject) }
        val replaceExisting = p.bool("replaceExistingEphemeral", "replace_existing_ephemeral", "clearExistingAi") ?: true
        val res = engine.applyWorkspacePreset(
            presetName = presetName,
            specs = specs,
            actor = actor,
            agentId = agentId,
            clearExistingAi = replaceExisting,
            requestedAutonomyTier = autonomyTier,
            reason = p.str("reason"),
            mode = mode,
        )
        return toRpcResponse(id, res)
    }

    private fun handleGetAuditLog(id: RpcId, actor: ActorKind, p: JsonObject): RpcResponse {
        val afterSeq = p.long("afterSeq", "after_seq", "sinceSeq", "since_seq") ?: 0L
        val limit = p.int("limit") ?: 50
        val paginated = p.bool("paginated", "includeCursor", "include_cursor") ?: false
        val page = engine.auditLog.list(afterSeq = afterSeq, limit = limit)
        val sanitizedEntries = if (actor == ActorKind.AI && engine.isStrictPrivacy()) {
            page.entries.map { sanitizeAuditEntryForAgent(it) }
        } else {
            page.entries
        }
        val resultEl: JsonElement = if (paginated) {
            BubblesJson.encodeToJsonElement(page.copy(entries = sanitizedEntries))
        } else {
            BubblesJson.encodeToJsonElement(sanitizedEntries)
        }
        return RpcResponse(
            id = id,
            ok = true,
            result = resultEl,
        )
    }

    private fun sanitizeAuditEntryForAgent(entry: AuditLogEntry): AuditLogEntry {
        if (entry.actor == ActorKind.HUMAN &&
            (entry.method == "bubbles.update_status" || entry.method == "bubbles.open_conversation")
        ) {
            return entry.copy(reason = null)
        }
        return entry
    }

    private fun handleSetFocusMode(id: RpcId, actor: ActorKind, agentId: String?, p: JsonObject): RpcResponse {
        val modeStr = p.str("focusMode", "focus_mode")
            ?: return invalidArg(id, "Missing required parameter 'focusMode'.")
        val mode = decodeEnum<FocusMode>(modeStr)
            ?: return invalidArg(id, "Invalid focusMode '$modeStr'.")
        val res = engine.setFocusMode(
            focusMode = mode,
            actor = actor,
            agentId = agentId,
            reason = p.str("reason"),
        )
        return toRpcResponse(id, res)
    }

    private fun handleSetAgentPermission(id: RpcId, actor: ActorKind, agentId: String?, p: JsonObject): RpcResponse {
        val targetAgentId = p.str("agentId", "agent_id")
            ?: return invalidArg(id, "Missing required parameter 'agentId'.")
        val levelStr = p.str("permissionLevel", "permission_level")
            ?: return invalidArg(id, "Missing required parameter 'permissionLevel'.")
        val level = decodeEnum<AgentPermissionLevel>(levelStr)
            ?: return invalidArg(id, "Invalid permissionLevel '$levelStr'.")
        val allowedPackages = (p["allowedPackages"] ?: p["allowed_packages"])?.takeIf { it !is JsonNull }?.jsonArray
            ?.mapNotNull { it.jsonPrimitive.contentOrNull }
            ?: emptyList()
        val maxStaged = (p.int("maxStagedBubbles", "max_staged_bubbles") ?: 3).coerceIn(0, 10)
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
        val res = engine.registerAgentProfile(profile = profile, actor = actor, callerAgentId = agentId)
        return toRpcResponse(id, res)
    }

    private fun handleUpdateLinkState(id: RpcId, actor: ActorKind, agentId: String?, p: JsonObject): RpcResponse {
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
            actor = actor,
            agentId = agentId,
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
        val edge = obj.enumOrNullStrict<AnchorEdge>("anchorEdge", "anchor_edge")
            ?: geometryObj?.enumOrNullStrict<AnchorEdge>("anchorEdge", "anchor_edge")
        val fullGeometry = if (geometryObj != null) {
            BubbleGeometry(
                anchorEdge = edge ?: AnchorEdge.RIGHT,
                widthDp = geometryObj.int("widthDp", "width_dp") ?: 420,
                heightDp = geometryObj.int("heightDp", "height_dp") ?: 540,
                offsetY = geometryObj.int("offsetY", "offset_y") ?: 96,
            )
        } else {
            null
        }
        val microSpec = (obj["microToolSpec"] ?: obj["micro_tool_spec"])?.takeIf { it !is JsonNull }?.let {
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
            presentation = obj.enumStrict("presentation", default = PresentationMode.COLLAPSED_DOCK),
            anchorEdge = edge,
            geometry = fullGeometry,
            pinPolicy = obj.enumStrict("pinPolicy", "pin_policy", default = PinPolicy.SESSION_PINNED),
            microToolSpec = microSpec,
            stableKey = obj.str("stableKey", "stable_key", "id"),
        )
    }

    private inline fun <reified T> toRpcResponse(id: RpcId, res: EngineResult<T>): RpcResponse {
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
                result = res.value?.let { BubblesJson.encodeToJsonElement(it) },
                error = RpcError(
                    code = res.errorCode ?: ErrorCode.INTERNAL_ERROR,
                    message = res.errorMessage ?: "Operation failed",
                    retryAfterMs = res.retryAfterMs,
                ),
            )
        }
    }

    private fun invalidArg(id: RpcId, msg: String): RpcResponse = RpcResponse(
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
        this["geometry"]?.takeIf { it !is JsonNull }?.let { BubblesJson.decodeFromJsonElement<BubbleGeometry>(it) }
            ?: BubbleGeometry()

    private inline fun <reified E : Enum<E>> decodeEnum(raw: String): E? = runCatching {
        BubblesJson.decodeFromJsonElement<E>(JsonPrimitive(raw))
    }.getOrNull() ?: enumValues<E>().firstOrNull { it.name.equals(raw, ignoreCase = true) }

    private inline fun <reified E : Enum<E>> JsonObject.enumOrNullStrict(vararg keys: String): E? {
        for (k in keys) {
            val el = this[k] ?: continue
            if (el is JsonNull) continue
            val raw = (el as? JsonPrimitive)?.contentOrNull
                ?: throw IllegalArgumentException("Parameter '$k' must be a string.")
            if (raw.isBlank()) continue
            return decodeEnum<E>(raw)
                ?: throw IllegalArgumentException("Invalid value '$raw' for '$k'.")
        }
        return null
    }

    private inline fun <reified E : Enum<E>> JsonObject.enumStrict(vararg keys: String, default: E): E =
        enumOrNullStrict<E>(*keys) ?: default
}
