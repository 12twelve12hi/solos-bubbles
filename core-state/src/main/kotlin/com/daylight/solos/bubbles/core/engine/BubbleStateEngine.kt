package com.daylight.solos.bubbles.core.engine

import com.daylight.solos.bubbles.core.audit.AuditOutcome
import com.daylight.solos.bubbles.core.audit.AuditRingBuffer
import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.model.AgentPermissionProfile
import com.daylight.solos.bubbles.core.model.AgentWorkspaceView
import com.daylight.solos.bubbles.core.model.AnchorEdge
import com.daylight.solos.bubbles.core.model.AutonomyTier
import com.daylight.solos.bubbles.core.model.BubbleGeometry
import com.daylight.solos.bubbles.core.model.BubbleKind
import com.daylight.solos.bubbles.core.model.BubbleOrigin
import com.daylight.solos.bubbles.core.model.BubbleState
import com.daylight.solos.bubbles.core.model.BubbleTarget
import com.daylight.solos.bubbles.core.model.DismissalMemory
import com.daylight.solos.bubbles.core.model.EnvironmentState
import com.daylight.solos.bubbles.core.model.ErrorCode
import com.daylight.solos.bubbles.core.model.FocusMode
import com.daylight.solos.bubbles.core.model.ForegroundAppMetadata
import com.daylight.solos.bubbles.core.model.LinkLoadState
import com.daylight.solos.bubbles.core.model.LinkTarget
import com.daylight.solos.bubbles.core.model.MicroToolSpec
import com.daylight.solos.bubbles.core.model.MicroToolType
import com.daylight.solos.bubbles.core.model.MonochromeIcon
import com.daylight.solos.bubbles.core.model.MonochromeIconKind
import com.daylight.solos.bubbles.core.model.Orientation
import com.daylight.solos.bubbles.core.model.PersistedWorkspaceState
import com.daylight.solos.bubbles.core.model.PinPolicy
import com.daylight.solos.bubbles.core.model.PresentationMode
import com.daylight.solos.bubbles.core.model.PresetApplyMode
import com.daylight.solos.bubbles.core.model.PresetApplyResult
import com.daylight.solos.bubbles.core.model.PresetBlockedEntry
import com.daylight.solos.bubbles.core.model.PresetBubbleSpec
import com.daylight.solos.bubbles.core.model.RailLayout
import com.daylight.solos.bubbles.core.model.RailState
import com.daylight.solos.bubbles.core.model.ReactiveEvent
import com.daylight.solos.bubbles.core.model.ReactiveEventPayload
import com.daylight.solos.bubbles.core.model.ReactiveEventType
import com.daylight.solos.bubbles.core.model.StatusGlyph
import com.daylight.solos.bubbles.core.model.ViewportMetrics
import com.daylight.solos.bubbles.core.model.WorkspacePreferences
import com.daylight.solos.bubbles.core.model.WorkspacePresetCatalog
import com.daylight.solos.bubbles.core.model.WorkspaceSnapshot
import com.daylight.solos.bubbles.core.model.computeRailLayout
import com.daylight.solos.bubbles.core.policy.AutonomyGatekeeper
import com.daylight.solos.bubbles.core.policy.CallerPrincipal
import com.daylight.solos.bubbles.core.policy.ControlPlaneOperation
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow

data class EngineResult<T>(
    val ok: Boolean,
    val value: T? = null,
    val warningCode: ErrorCode? = null,
    val warningMessage: String? = null,
    val errorCode: ErrorCode? = null,
    val errorMessage: String? = null,
    val retryAfterMs: Long? = null,
)

/**
 * Pure-JVM Unified Bubble State Engine (single source of truth for UI, Bridge, and AI Control Plane).
 * Enforces:
 * - Atomic immutable [EnvironmentState] mutations inside `@Synchronized`.
 * - Centralized `operation × principal × owner × quota` permission enforcement via [AutonomyGatekeeper].
 * - Transactional workspace presets (atomic commit/rollback or explicit best-effort).
 * - Strict privacy projection ([agentWorkspaceSnapshot] / [agentWorkspaceView]) & caption scrubbing.
 * - Durable persistence round-trip ([exportPersistedState] / [restorePersistedState]).
 * - Unified [RailLayout] projection, redirect-safe URL canonicalization, and bounded forward-paginated audit logging.
 */
class BubbleStateEngine(
    private val gatekeeper: AutonomyGatekeeper = AutonomyGatekeeper(),
    val auditLog: AuditRingBuffer = AuditRingBuffer(),
    private val clock: () -> Long = { System.currentTimeMillis() },
    val maxDockedSlots: Int = 5,
    val maxActiveExpanded: Int = 2,
) {
    private val bubbles = LinkedHashMap<String, BubbleState>()
    private val vetoMemoryByTarget = mutableMapOf<String, DismissalMemory>()
    private val agentProfiles = mutableMapOf<String, AgentPermissionProfile>()
    private var eventCounter: Long = 0L
    private var idCounter: Long = 0L

    private var environment: EnvironmentState = EnvironmentState()
    private var preferences: WorkspacePreferences = WorkspacePreferences()

    private val _workspace = MutableStateFlow(buildSnapshot())
    val workspace: StateFlow<WorkspaceSnapshot> = _workspace.asStateFlow()

    private val _events = MutableSharedFlow<ReactiveEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<ReactiveEvent> = _events.asSharedFlow()

    // -------------------------------------------------------------------------
    // Agent Permission Profiles & Workspace Preferences
    // -------------------------------------------------------------------------

    @Synchronized
    fun registerAgentProfile(
        profile: AgentPermissionProfile,
        actor: ActorKind = ActorKind.HUMAN,
        callerAgentId: String? = null,
    ): EngineResult<AgentPermissionProfile> {
        val now = clock()
        val callerProfile = callerAgentId?.let { agentProfiles[it] }
        val decision = gatekeeper.evaluateOperation(
            operation = ControlPlaneOperation.SET_AGENT_PERMISSION,
            principal = CallerPrincipal(actor, callerAgentId),
            profile = callerProfile,
        )
        if (!decision.allowed) {
            auditLog.record(
                timestampEpochMs = now,
                actor = actor,
                agentId = callerAgentId,
                permissionLevel = callerProfile?.permissionLevel,
                method = "bubbles.set_agent_permission",
                targetSummary = profile.agentId,
                outcome = AuditOutcome.DENIED,
                errorCode = decision.errorCode,
                reason = decision.reason,
            )
            return EngineResult(
                ok = false,
                errorCode = decision.errorCode,
                errorMessage = decision.reason,
            )
        }
        agentProfiles[profile.agentId] = profile
        auditLog.record(
            timestampEpochMs = now,
            actor = actor,
            agentId = callerAgentId ?: profile.agentId,
            permissionLevel = profile.permissionLevel,
            method = "bubbles.set_agent_permission",
            targetSummary = profile.agentId,
            outcome = AuditOutcome.ALLOWED,
            reason = "Set permission profile '${profile.agentId}' to ${profile.permissionLevel} (max=${profile.maxStagedBubbles}, activePresent=${profile.allowActivePresent}).",
        )
        return EngineResult(ok = true, value = profile)
    }

    @Synchronized
    fun getAgentProfiles(): List<AgentPermissionProfile> = agentProfiles.values.toList()

    @Synchronized
    fun getAgentProfile(agentId: String): AgentPermissionProfile? = agentProfiles[agentId]

    @Synchronized
    fun getPreferences(): WorkspacePreferences = preferences

    @Synchronized
    fun updatePreferences(transform: WorkspacePreferences.() -> WorkspacePreferences): WorkspacePreferences {
        val previous = preferences
        val next = previous.transform()
        preferences = next
        if (!previous.strictPrivacy && next.strictPrivacy) {
            scrubPrivateCaptionsLocked()
        }
        return next
    }

    @Synchronized
    fun getDefaultAutonomyTier(): AutonomyTier = preferences.defaultAutonomyTier

    @Synchronized
    fun setDefaultAutonomyTier(
        tier: AutonomyTier,
        actor: ActorKind = ActorKind.HUMAN,
        agentId: String? = null,
    ): EngineResult<AutonomyTier> {
        val now = clock()
        if (actor == ActorKind.AI) {
            auditLog.record(
                timestampEpochMs = now,
                actor = actor,
                agentId = agentId,
                permissionLevel = agentId?.let { agentProfiles[it]?.permissionLevel },
                method = "bubbles.set_default_autonomy_tier",
                outcome = AuditOutcome.DENIED,
                errorCode = ErrorCode.PERMISSION_DENIED,
                reason = "Only human or system callers may change defaultAutonomyTier.",
            )
            return EngineResult(
                ok = false,
                errorCode = ErrorCode.PERMISSION_DENIED,
                errorMessage = "Only human or system callers may change defaultAutonomyTier.",
            )
        }
        preferences = preferences.copy(defaultAutonomyTier = tier)
        auditLog.record(
            timestampEpochMs = now,
            actor = actor,
            method = "bubbles.set_default_autonomy_tier",
            effectiveAutonomyTier = tier,
            outcome = AuditOutcome.ALLOWED,
            reason = "Default AI autonomy tier set to $tier.",
        )
        return EngineResult(ok = true, value = tier)
    }

    @Synchronized
    fun getGlobalAutonomyCap(): AutonomyTier? = preferences.globalAutonomyCap

    @Synchronized
    fun setGlobalAutonomyCap(
        cap: AutonomyTier?,
        actor: ActorKind = ActorKind.HUMAN,
        agentId: String? = null,
    ): EngineResult<AutonomyTier?> {
        val now = clock()
        if (actor == ActorKind.AI) {
            return EngineResult(
                ok = false,
                errorCode = ErrorCode.PERMISSION_DENIED,
                errorMessage = "Only human or system callers may change globalAutonomyCap.",
            )
        }
        preferences = preferences.copy(globalAutonomyCap = cap)
        auditLog.record(
            timestampEpochMs = now,
            actor = actor,
            method = "bubbles.set_global_autonomy_cap",
            effectiveAutonomyTier = cap,
            outcome = AuditOutcome.ALLOWED,
            reason = "Global AI autonomy cap set to ${cap ?: "none"}.",
        )
        return EngineResult(ok = true, value = cap)
    }

    @Synchronized
    fun isStrictPrivacy(): Boolean = preferences.strictPrivacy

    @Synchronized
    fun setStrictPrivacy(strict: Boolean): WorkspacePreferences =
        updatePreferences { copy(strictPrivacy = strict) }

    @Synchronized
    fun setHighContrast(enabled: Boolean): WorkspacePreferences =
        updatePreferences { copy(highContrast = enabled) }

    @Synchronized
    fun setRailAnchorEdge(edge: AnchorEdge): WorkspacePreferences =
        updatePreferences { copy(railAnchorEdge = edge) }

    @Synchronized
    fun setAutoTuckRail(enabled: Boolean): WorkspacePreferences =
        updatePreferences { copy(autoTuckRail = enabled) }

    /**
     * Scrubs stale private notification captions (conversations) and sensitive note captions
     * (scratchpad / quick capture) from live workspace state — invoked automatically when
     * toggling from Relaxed -> Strict privacy mode.
     */
    @Synchronized
    fun scrubPrivateCaptions(): Int = scrubPrivateCaptionsLocked()

    private fun scrubPrivateCaptionsLocked(): Int {
        var scrubbed = 0
        val now = clock()
        val ids = bubbles.keys.toList()
        for (id in ids) {
            val existing = bubbles[id] ?: continue
            val isPrivateCaptionBubble = existing.kind == BubbleKind.CONVERSATION ||
                existing.microToolSpec?.toolType == MicroToolType.SCRATCHPAD ||
                existing.microToolSpec?.toolType == MicroToolType.QUICK_CAPTURE
            if (isPrivateCaptionBubble && existing.shortCaption != null) {
                bubbles[id] = existing.copy(shortCaption = null, updatedAtEpochMs = now)
                scrubbed++
            }
        }
        if (scrubbed > 0) {
            publishSnapshot()
        }
        return scrubbed
    }

    // -------------------------------------------------------------------------
    // Queries, Privacy Projection, RailLayout & Durable Persistence
    // -------------------------------------------------------------------------

    @Synchronized
    fun getBubble(id: String): BubbleState? = bubbles[id]

    @Synchronized
    fun listBubbles(): List<BubbleState> = bubbles.values.toList()

    @Synchronized
    fun getVetoMemories(): Map<String, DismissalMemory> {
        pruneExpiredVetos(clock())
        return vetoMemoryByTarget.toMap()
    }

    @Synchronized
    fun clearVeto(targetKey: String): Boolean {
        val removed = vetoMemoryByTarget.remove(targetKey) != null
        if (removed) {
            auditLog.record(
                timestampEpochMs = clock(),
                actor = ActorKind.HUMAN,
                method = "bubbles.clear_veto",
                targetSummary = targetKey,
                outcome = AuditOutcome.ALLOWED,
                reason = "Human cleared dismissal veto.",
            )
        }
        return removed
    }

    @Synchronized
    fun snapshot(): WorkspaceSnapshot = buildSnapshot()

    @Synchronized
    fun railLayout(maxVisibleSlots: Int = maxDockedSlots): RailLayout =
        computeRailLayout(buildSnapshot(), maxVisibleSlots)

    /**
     * Returns an agent-safe projected [WorkspaceSnapshot].
     * When [strictPrivacy] is `true`, strips private human note bodies (`MicroToolSpec.body` on
     * scratchpad/quick-capture and human-created micro-tools), strips sensitive notification
     * captions on conversation bubbles, and ensures `foregroundApp` is privacy-filtered.
     */
    @Synchronized
    fun agentWorkspaceSnapshot(strictPrivacy: Boolean = preferences.strictPrivacy): WorkspaceSnapshot {
        val raw = buildSnapshot()
        if (!strictPrivacy) return raw
        return raw.copy(
            foregroundApp = raw.foregroundApp?.let { fg ->
                if (fg.isPrivacyFiltered) fg else fg.copy(activityClass = null, isPrivacyFiltered = true)
            },
            dockedBubbles = raw.dockedBubbles.map { redactBubbleForAgent(it) },
            activeBubbles = raw.activeBubbles.map { redactBubbleForAgent(it) },
            overflowBubbles = raw.overflowBubbles.map { redactBubbleForAgent(it) },
        )
    }

    @Synchronized
    fun agentWorkspaceView(
        strictPrivacy: Boolean = preferences.strictPrivacy,
        maxVisibleSlots: Int = maxDockedSlots,
    ): AgentWorkspaceView {
        val projected = agentWorkspaceSnapshot(strictPrivacy)
        return AgentWorkspaceView(
            snapshot = projected,
            strictPrivacyApplied = strictPrivacy,
            railLayout = computeRailLayout(projected, maxVisibleSlots),
        )
    }

    private fun redactBubbleForAgent(bubble: BubbleState): BubbleState {
        val spec = bubble.microToolSpec
        val redactedSpec = if (spec != null &&
            (spec.toolType == MicroToolType.SCRATCHPAD ||
                spec.toolType == MicroToolType.QUICK_CAPTURE ||
                bubble.origin.actor == ActorKind.HUMAN)
        ) {
            spec.copy(body = null)
        } else {
            spec
        }
        val shouldRedactCaption = bubble.kind == BubbleKind.CONVERSATION ||
            spec?.toolType == MicroToolType.SCRATCHPAD ||
            spec?.toolType == MicroToolType.QUICK_CAPTURE
        val redactedCaption = if (shouldRedactCaption) null else bubble.shortCaption
        val redactedOrigin = if (bubble.origin.actor == ActorKind.HUMAN && bubble.origin.reason != null) {
            bubble.origin.copy(reason = null)
        } else {
            bubble.origin
        }
        return bubble.copy(
            shortCaption = redactedCaption,
            microToolSpec = redactedSpec,
            origin = redactedOrigin,
        )
    }

    /**
     * Exports durable workspace state suitable for atomic storage across process death.
     * Only [PinPolicy.PERSISTENT] bubbles are persisted (hibernated with transient `taskId` cleared).
     */
    @Synchronized
    fun exportPersistedState(): PersistedWorkspaceState {
        val now = clock()
        pruneExpiredVetos(now)
        val persistent = bubbles.values
            .filter { it.pinPolicy == PinPolicy.PERSISTENT }
            .map { b ->
                val durablePresentation = if (isExpandedPresentation(b.presentation)) {
                    PresentationMode.COLLAPSED_DOCK
                } else {
                    b.presentation
                }
                b.copy(
                    presentation = durablePresentation,
                    taskId = null,
                    isHibernated = true,
                )
            }
        return PersistedWorkspaceState(
            schemaVersion = PersistedWorkspaceState.CURRENT_SCHEMA_VERSION,
            persistentBubbles = persistent,
            agentProfiles = agentProfiles.values.toList(),
            vetoMemoryByTarget = vetoMemoryByTarget.toMap(),
            focusMode = environment.focusMode,
            defaultAutonomyTier = preferences.defaultAutonomyTier,
            globalAutonomyCap = preferences.globalAutonomyCap,
            strictPrivacy = preferences.strictPrivacy,
            railAnchorEdge = preferences.railAnchorEdge,
            autoTuckRail = preferences.autoTuckRail,
            highContrast = preferences.highContrast,
            auditEntries = auditLog.exportEntries(),
            savedAtEpochMs = now,
        )
    }

    /**
     * Rehydrates durable state into this engine before serving traffic.
     */
    @Synchronized
    fun restorePersistedState(state: PersistedWorkspaceState): WorkspaceSnapshot {
        val now = clock()
        bubbles.clear()
        agentProfiles.clear()
        vetoMemoryByTarget.clear()

        state.agentProfiles.forEach { agentProfiles[it.agentId] = it }
        state.vetoMemoryByTarget.forEach { (key, memory) ->
            if (gatekeeper.isVetoActive(memory, now)) {
                vetoMemoryByTarget[key] = memory
            }
        }

        preferences = WorkspacePreferences(
            defaultAutonomyTier = state.defaultAutonomyTier,
            globalAutonomyCap = state.globalAutonomyCap,
            strictPrivacy = state.strictPrivacy,
            railAnchorEdge = state.railAnchorEdge,
            autoTuckRail = state.autoTuckRail,
            highContrast = state.highContrast,
        )

        environment = environment.copy(focusMode = state.focusMode)

        var maxNumericSuffix = idCounter
        state.persistentBubbles
            .filter { it.pinPolicy == PinPolicy.PERSISTENT }
            .forEach { b ->
                val baseMode = if (b.presentation == PresentationMode.OVERFLOW) {
                    PresentationMode.OVERFLOW
                } else {
                    PresentationMode.COLLAPSED_DOCK
                }
                val finalMode = enforceCapacitiesOnMap(bubbles, baseMode, b.id, now, pendingEvents = null)
                bubbles[b.id] = b.copy(
                    presentation = finalMode,
                    taskId = null,
                    isHibernated = true,
                )
                val suffix = b.id.substringAfterLast('-', "").toLongOrNull()
                if (suffix != null && suffix > maxNumericSuffix) {
                    maxNumericSuffix = suffix
                }
            }
        idCounter = maxNumericSuffix

        auditLog.restoreEntries(state.auditEntries)
        if (preferences.strictPrivacy) {
            scrubPrivateCaptionsLocked()
        }
        val snap = buildSnapshot()
        _workspace.value = snap
        return snap
    }

    // -------------------------------------------------------------------------
    // Atomic Immutable Environment State Setters (Race-Free)
    // -------------------------------------------------------------------------

    @Synchronized
    fun environmentState(): EnvironmentState = environment

    @Synchronized
    fun patchEnvironment(
        actor: ActorKind = ActorKind.SYSTEM,
        reason: String? = null,
        transform: EnvironmentState.() -> EnvironmentState,
    ): EnvironmentState {
        val prev = environment
        val next = prev.transform()
        environment = next
        publishSnapshot()

        if (prev.focusMode != next.focusMode) {
            auditLog.record(
                timestampEpochMs = clock(),
                actor = actor,
                method = "bubbles.set_focus_mode",
                targetSummary = next.focusMode.name.lowercase(),
                outcome = AuditOutcome.ALLOWED,
                reason = reason ?: "Focus mode changed from ${prev.focusMode} to ${next.focusMode}.",
            )
            emitEvent(
                ReactiveEventType.FOCUS_MODE_CHANGED,
                ReactiveEventPayload(focusMode = next.focusMode, previousFocusMode = prev.focusMode),
            )
        }
        return next
    }

    @Synchronized
    fun setFocusMode(
        focusMode: FocusMode,
        actor: ActorKind = ActorKind.HUMAN,
        agentId: String? = null,
        reason: String? = null,
    ): EngineResult<WorkspaceSnapshot> {
        val now = clock()
        val profile = agentId?.let { agentProfiles[it] }
        val decision = gatekeeper.evaluateOperation(
            operation = ControlPlaneOperation.SET_FOCUS_MODE,
            principal = CallerPrincipal(actor, agentId),
            profile = profile,
        )
        if (!decision.allowed) {
            auditLog.record(
                timestampEpochMs = now,
                actor = actor,
                agentId = agentId,
                permissionLevel = profile?.permissionLevel,
                method = "bubbles.set_focus_mode",
                targetSummary = focusMode.name.lowercase(),
                outcome = AuditOutcome.DENIED,
                errorCode = decision.errorCode,
                reason = decision.reason,
            )
            return EngineResult(
                ok = false,
                errorCode = decision.errorCode,
                errorMessage = decision.reason,
            )
        }
        patchEnvironment(actor = actor, reason = reason) { copy(focusMode = focusMode) }
        return EngineResult(ok = true, value = buildSnapshot())
    }

    @Synchronized
    fun setStylusActive(active: Boolean): EnvironmentState =
        patchEnvironment { copy(stylusActive = active) }

    @Synchronized
    fun setTypingActive(active: Boolean): EnvironmentState =
        patchEnvironment { copy(typingActive = active) }

    @Synchronized
    fun setForegroundApp(foregroundApp: ForegroundAppMetadata?): EnvironmentState =
        patchEnvironment { copy(foregroundApp = foregroundApp) }

    @Synchronized
    fun setOrientation(orientation: Orientation): EnvironmentState =
        patchEnvironment { copy(orientation = orientation) }

    @Synchronized
    fun setRailState(railState: RailState): EnvironmentState =
        patchEnvironment { copy(railState = railState) }

    @Synchronized
    fun setViewport(viewport: ViewportMetrics?): EnvironmentState =
        patchEnvironment { copy(viewport = viewport) }

    /**
     * Race-free delta-based overload of `updateEnvironment`.
     * All omitted parameters default to `null` (never reading mutable fields outside `@Synchronized`).
     * To explicitly clear `foregroundApp` or `viewport`, pass `clearForegroundApp = true` / `clearViewport = true`
     * or call [setForegroundApp] / [setViewport] directly.
     */
    @Synchronized
    fun updateEnvironment(
        foregroundApp: ForegroundAppMetadata? = null,
        clearForegroundApp: Boolean = false,
        focusMode: FocusMode? = null,
        stylusActive: Boolean? = null,
        typingActive: Boolean? = null,
        orientation: Orientation? = null,
        railState: RailState? = null,
        viewport: ViewportMetrics? = null,
        clearViewport: Boolean = false,
        actor: ActorKind = ActorKind.SYSTEM,
    ): EnvironmentState = patchEnvironment(actor = actor) {
        copy(
            foregroundApp = when {
                clearForegroundApp -> null
                foregroundApp != null -> foregroundApp
                else -> this.foregroundApp
            },
            focusMode = focusMode ?: this.focusMode,
            stylusActive = stylusActive ?: this.stylusActive,
            typingActive = typingActive ?: this.typingActive,
            orientation = orientation ?: this.orientation,
            railState = railState ?: this.railState,
            viewport = when {
                clearViewport -> null
                viewport != null -> viewport
                else -> this.viewport
            },
        )
    }

    // -------------------------------------------------------------------------
    // Core Bubble Lifecycle Mutations
    // -------------------------------------------------------------------------

    @Synchronized
    fun openOrStageBubble(
        id: String? = null,
        kind: BubbleKind,
        target: BubbleTarget,
        label: String,
        monochromeIcon: MonochromeIcon,
        actor: ActorKind,
        agentId: String? = null,
        reason: String? = null,
        requestedPresentation: PresentationMode = PresentationMode.COLLAPSED_DOCK,
        requestedAutonomyTier: AutonomyTier? = null,
        pinPolicy: PinPolicy = PinPolicy.EPHEMERAL,
        geometry: BubbleGeometry = BubbleGeometry(),
        statusGlyph: StatusGlyph = StatusGlyph.IDLE,
        shortCaption: String? = null,
        microToolSpec: MicroToolSpec? = null,
        methodName: String = "bubbles.open_app",
        allowMultipleInstances: Boolean = false,
    ): EngineResult<BubbleState> {
        val now = clock()
        pruneExpiredVetos(now)
        val pendingEvents = mutableListOf<Pair<ReactiveEventType, ReactiveEventPayload>>()
        var counter = idCounter
        val effectiveTier = requestedAutonomyTier ?: resolveDefaultAutonomyTier(actor)

        val stagedRes = stageIntoWorkingMap(
            workingBubbles = bubbles,
            workingVetos = vetoMemoryByTarget,
            allocateId = { prefix -> "$prefix-${++counter}" },
            explicitId = id?.takeIf { it.isNotBlank() },
            kind = kind,
            target = target,
            label = label,
            monochromeIcon = monochromeIcon,
            actor = actor,
            agentId = agentId,
            reason = reason,
            requestedPresentation = requestedPresentation,
            requestedAutonomyTier = effectiveTier,
            pinPolicy = pinPolicy,
            geometry = geometry,
            statusGlyph = statusGlyph,
            shortCaption = shortCaption,
            microToolSpec = microToolSpec,
            allowMultipleInstances = allowMultipleInstances,
            now = now,
            pendingEvents = pendingEvents,
        )

        val profile = agentId?.let { agentProfiles[it] }
        if (!stagedRes.ok || stagedRes.value == null) {
            auditLog.record(
                timestampEpochMs = now,
                actor = actor,
                agentId = agentId,
                permissionLevel = profile?.permissionLevel,
                method = methodName,
                bubbleId = id,
                targetSummary = target.canonicalKey(),
                requestedAutonomyTier = effectiveTier,
                effectiveAutonomyTier = AutonomyTier.SILENT_STAGE,
                outcome = AuditOutcome.DENIED,
                errorCode = stagedRes.errorCode,
                reason = stagedRes.errorMessage,
            )
            return stagedRes
        }

        idCounter = counter
        publishSnapshot()

        val updated = stagedRes.value
        auditLog.record(
            timestampEpochMs = now,
            actor = actor,
            agentId = agentId,
            permissionLevel = profile?.permissionLevel,
            method = methodName,
            bubbleId = updated.id,
            targetSummary = updated.target.canonicalKey(),
            requestedAutonomyTier = effectiveTier,
            effectiveAutonomyTier = updated.autonomyTier,
            outcome = if (stagedRes.warningCode != null) AuditOutcome.DOWNGRADED else AuditOutcome.ALLOWED,
            errorCode = stagedRes.warningCode,
            reason = stagedRes.warningMessage ?: reason,
        )
        pendingEvents.forEach { (type, payload) -> emitEvent(type, payload) }
        return stagedRes
    }

    @Synchronized
    fun openLink(
        url: String,
        readerMode: Boolean = true,
        label: String? = null,
        title: String? = null,
        domain: String? = null,
        actor: ActorKind = ActorKind.HUMAN,
        agentId: String? = null,
        reason: String? = null,
        requestedPresentation: PresentationMode = PresentationMode.COLLAPSED_DOCK,
        requestedAutonomyTier: AutonomyTier? = null,
        anchorEdge: AnchorEdge = AnchorEdge.RIGHT,
        pinPolicy: PinPolicy = PinPolicy.EPHEMERAL,
        geometry: BubbleGeometry? = null,
        allowMultipleInstances: Boolean = false,
    ): EngineResult<BubbleState> {
        val trimmedUrl = url.trim()
        if (!trimmedUrl.startsWith("http://") && !trimmedUrl.startsWith("https://")) {
            return EngineResult(
                ok = false,
                errorCode = ErrorCode.INVALID_ARGUMENT,
                errorMessage = "Link Bubble URL must start with http:// or https://",
            )
        }
        val resolvedDomain = domain?.takeIf { it.isNotBlank() } ?: LinkTarget.extractDomain(trimmedUrl)
        val resolvedLabel = (label ?: title)?.takeIf { it.isNotBlank() } ?: resolvedDomain
        val monogram = resolvedDomain
            .split('.')
            .firstOrNull()
            ?.take(2)
            ?.uppercase()
            ?.ifBlank { "LN" }
            ?: "LN"
        val linkTarget = LinkTarget(
            url = trimmedUrl,
            title = title,
            domain = resolvedDomain,
            readerMode = readerMode,
            loadState = LinkLoadState.QUEUED,
            loadProgress = 0,
        )
        return openOrStageBubble(
            id = null,
            kind = BubbleKind.LINK,
            target = BubbleTarget(
                packageName = "com.daylight.solos.bubbles",
                intentUri = trimmedUrl,
                link = linkTarget,
            ),
            label = resolvedLabel.take(48),
            monochromeIcon = MonochromeIcon(kind = MonochromeIconKind.INITIALS, value = monogram),
            actor = actor,
            agentId = agentId,
            reason = reason,
            requestedPresentation = requestedPresentation,
            requestedAutonomyTier = requestedAutonomyTier,
            pinPolicy = pinPolicy,
            geometry = geometry ?: BubbleGeometry(anchorEdge = anchorEdge),
            statusGlyph = StatusGlyph.LOADING,
            shortCaption = resolvedDomain,
            methodName = "bubbles.open_link",
            allowMultipleInstances = allowMultipleInstances,
        )
    }

    @Synchronized
    fun openConversation(
        packageName: String,
        shortcutId: String? = null,
        locusId: String? = null,
        conversationKey: String? = null,
        intentUri: String? = null,
        contactName: String? = null,
        label: String? = null,
        actor: ActorKind = ActorKind.HUMAN,
        agentId: String? = null,
        reason: String? = null,
        requestedPresentation: PresentationMode = PresentationMode.COLLAPSED_DOCK,
        requestedAutonomyTier: AutonomyTier? = null,
        pinPolicy: PinPolicy = PinPolicy.EPHEMERAL,
        geometry: BubbleGeometry = BubbleGeometry(),
        allowMultipleInstances: Boolean = false,
    ): EngineResult<BubbleState> {
        if (packageName.isBlank()) {
            return EngineResult(
                ok = false,
                errorCode = ErrorCode.INVALID_ARGUMENT,
                errorMessage = "packageName is required for openConversation.",
            )
        }
        val resolvedLabel = (label ?: contactName ?: conversationKey ?: shortcutId ?: packageName).take(48)
        val initials = resolvedLabel
            .split(' ', '-', '_')
            .filter { it.isNotBlank() }
            .take(2)
            .joinToString("") { it.first().uppercase() }
            .ifBlank { "C" }
        return openOrStageBubble(
            id = null,
            kind = BubbleKind.CONVERSATION,
            target = BubbleTarget(
                packageName = packageName,
                intentUri = intentUri,
                shortcutId = shortcutId,
                locusId = locusId,
                conversationKey = conversationKey ?: shortcutId ?: contactName,
            ),
            label = resolvedLabel,
            monochromeIcon = MonochromeIcon(kind = MonochromeIconKind.INITIALS, value = initials),
            actor = actor,
            agentId = agentId,
            reason = reason,
            requestedPresentation = requestedPresentation,
            requestedAutonomyTier = requestedAutonomyTier,
            pinPolicy = pinPolicy,
            geometry = geometry,
            statusGlyph = StatusGlyph.IDLE,
            methodName = "bubbles.open_conversation",
            allowMultipleInstances = allowMultipleInstances,
        )
    }

    @Synchronized
    fun openMicroTool(
        microToolSpec: MicroToolSpec,
        label: String = microToolSpec.title,
        id: String? = null,
        stableKey: String? = null,
        monochromeIcon: MonochromeIcon = MonochromeIcon(
            kind = MonochromeIconKind.GLYPH_NAME,
            value = microToolSpec.toolType.name.lowercase(),
        ),
        actor: ActorKind = ActorKind.HUMAN,
        agentId: String? = null,
        reason: String? = null,
        requestedPresentation: PresentationMode = PresentationMode.COLLAPSED_DOCK,
        requestedAutonomyTier: AutonomyTier? = null,
        pinPolicy: PinPolicy = PinPolicy.EPHEMERAL,
        geometry: BubbleGeometry = BubbleGeometry(),
        statusGlyph: StatusGlyph = StatusGlyph.IDLE,
        shortCaption: String? = null,
        allowMultipleInstances: Boolean = false,
    ): EngineResult<BubbleState> {
        val explicitId = id?.takeIf { it.isNotBlank() }
        val componentKey = when {
            !stableKey.isNullOrBlank() -> "micro_tool/${microToolSpec.toolType.name.lowercase()}/$stableKey"
            explicitId != null -> "micro_tool/${microToolSpec.toolType.name.lowercase()}/$explicitId"
            else -> "micro_tool/${microToolSpec.toolType.name.lowercase()}/anon-${idCounter + 1}"
        }
        return openOrStageBubble(
            id = explicitId,
            kind = BubbleKind.MICRO_TOOL,
            target = BubbleTarget(
                packageName = "com.daylight.solos.bubbles",
                component = componentKey,
            ),
            label = label.take(48),
            monochromeIcon = monochromeIcon,
            actor = actor,
            agentId = agentId,
            reason = reason,
            requestedPresentation = requestedPresentation,
            requestedAutonomyTier = requestedAutonomyTier,
            pinPolicy = pinPolicy,
            geometry = geometry,
            statusGlyph = statusGlyph,
            shortCaption = shortCaption,
            microToolSpec = microToolSpec,
            methodName = "bubbles.open_micro_tool",
            allowMultipleInstances = allowMultipleInstances,
        )
    }

    @Synchronized
    fun setPresentation(
        bubbleId: String,
        presentation: PresentationMode,
        actor: ActorKind = ActorKind.HUMAN,
        agentId: String? = null,
        geometry: BubbleGeometry? = null,
        requestedAutonomyTier: AutonomyTier = AutonomyTier.ACTIVE_PRESENT,
        reason: String? = null,
    ): EngineResult<BubbleState> {
        if (presentation == PresentationMode.DISMISSED) {
            return dismissBubble(
                bubbleId = bubbleId,
                actor = actor,
                agentId = agentId,
                recordUserVeto = (actor == ActorKind.HUMAN),
                reason = reason,
            )
        }

        val now = clock()
        val existing = bubbles[bubbleId] ?: return EngineResult(
            ok = false,
            errorCode = ErrorCode.BUBBLE_NOT_FOUND,
            errorMessage = "Bubble '$bubbleId' not found.",
        )

        val profile = agentId?.let { agentProfiles[it] }
        val targetKey = existing.target.canonicalKey()
        val effectiveRequestedTier = if (isExpandedPresentation(presentation)) {
            requestedAutonomyTier
        } else {
            AutonomyTier.SILENT_STAGE
        }

        val decision = gatekeeper.evaluateOperation(
            operation = ControlPlaneOperation.SET_PRESENTATION,
            principal = CallerPrincipal(actor, agentId),
            profile = profile,
            existingOwner = existing.origin,
            packageName = existing.target.packageName,
            requestedPresentation = presentation,
            requestedAutonomyTier = effectiveRequestedTier,
            focusMode = environment.focusMode,
            stylusActive = environment.stylusActive,
            typingActive = environment.typingActive,
            nowEpochMs = now,
            isUpdateToExisting = true,
            globalAutonomyCap = preferences.globalAutonomyCap,
        )

        if (!decision.allowed) {
            auditLog.record(
                timestampEpochMs = now,
                actor = actor,
                agentId = agentId,
                permissionLevel = profile?.permissionLevel,
                method = "bubbles.set_presentation",
                bubbleId = bubbleId,
                targetSummary = targetKey,
                requestedAutonomyTier = effectiveRequestedTier,
                effectiveAutonomyTier = decision.effectiveAutonomyTier,
                outcome = AuditOutcome.DENIED,
                errorCode = decision.errorCode,
                reason = decision.reason,
            )
            return EngineResult(
                ok = false,
                errorCode = decision.errorCode,
                errorMessage = decision.reason,
            )
        }

        val pendingEvents = mutableListOf<Pair<ReactiveEventType, ReactiveEventPayload>>()
        val finalPresentation = enforceCapacitiesOnMap(
            map = bubbles,
            requested = decision.effectivePresentation,
            incomingId = bubbleId,
            now = now,
            pendingEvents = pendingEvents,
        )
        val wasExpanded = isExpandedPresentation(existing.presentation)
        val nowExpanded = isExpandedPresentation(finalPresentation)

        val updated = existing.copy(
            presentation = finalPresentation,
            geometry = geometry ?: existing.geometry,
            autonomyTier = decision.effectiveAutonomyTier,
            isHibernated = isHibernatedPresentation(finalPresentation),
            generation = if (existing.presentation != finalPresentation) existing.generation + 1L else existing.generation,
            updatedAtEpochMs = now,
        )
        bubbles[bubbleId] = updated
        publishSnapshot()

        auditLog.record(
            timestampEpochMs = now,
            actor = actor,
            agentId = agentId,
            permissionLevel = profile?.permissionLevel,
            method = "bubbles.set_presentation",
            bubbleId = bubbleId,
            targetSummary = targetKey,
            requestedAutonomyTier = effectiveRequestedTier,
            effectiveAutonomyTier = decision.effectiveAutonomyTier,
            outcome = if (decision.warningCode != null) AuditOutcome.DOWNGRADED else AuditOutcome.ALLOWED,
            errorCode = decision.warningCode,
            reason = decision.reason ?: reason,
        )

        pendingEvents.forEach { (type, payload) -> emitEvent(type, payload) }
        if (!wasExpanded && nowExpanded) {
            emitEvent(
                ReactiveEventType.BUBBLE_EXPANDED,
                ReactiveEventPayload(
                    bubbleId = bubbleId,
                    bubbleKind = updated.kind,
                    packageName = updated.target.packageName,
                    conversationKey = updated.target.conversationKey,
                    presentation = finalPresentation,
                ),
            )
        } else if (wasExpanded && !nowExpanded) {
            emitEvent(
                ReactiveEventType.BUBBLE_COLLAPSED,
                ReactiveEventPayload(
                    bubbleId = bubbleId,
                    bubbleKind = updated.kind,
                    packageName = updated.target.packageName,
                    conversationKey = updated.target.conversationKey,
                    presentation = finalPresentation,
                ),
            )
        }

        return EngineResult(
            ok = true,
            value = updated,
            warningCode = decision.warningCode,
            warningMessage = decision.reason,
        )
    }

    @Synchronized
    fun updateStatus(
        bubbleId: String,
        statusGlyph: StatusGlyph,
        shortCaption: String? = null,
        unreadCount: Int? = null,
        actor: ActorKind = ActorKind.SYSTEM,
        agentId: String? = null,
        reason: String? = null,
        microToolSpec: MicroToolSpec? = null,
        linkUpdate: LinkTarget? = null,
        clearCaption: Boolean = false,
    ): EngineResult<BubbleState> {
        val now = clock()
        val existing = bubbles[bubbleId] ?: return EngineResult(
            ok = false,
            errorCode = ErrorCode.BUBBLE_NOT_FOUND,
            errorMessage = "Bubble '$bubbleId' not found.",
        )

        val profile = agentId?.let { agentProfiles[it] }
        val decision = gatekeeper.evaluateOperation(
            operation = ControlPlaneOperation.UPDATE_STATUS,
            principal = CallerPrincipal(actor, agentId),
            profile = profile,
            existingOwner = existing.origin,
            packageName = existing.target.packageName,
        )
        if (!decision.allowed) {
            auditLog.record(
                timestampEpochMs = now,
                actor = actor,
                agentId = agentId,
                permissionLevel = profile?.permissionLevel,
                method = "bubbles.update_status",
                bubbleId = bubbleId,
                targetSummary = existing.target.canonicalKey(),
                outcome = AuditOutcome.DENIED,
                errorCode = decision.errorCode,
                reason = decision.reason,
            )
            return EngineResult(
                ok = false,
                errorCode = decision.errorCode,
                errorMessage = decision.reason,
            )
        }

        val updatedTarget = if (linkUpdate != null) {
            val prevLink = existing.target.link
            if (existing.kind != BubbleKind.LINK || prevLink == null) {
                return EngineResult(
                    ok = false,
                    errorCode = ErrorCode.INVALID_ARGUMENT,
                    errorMessage = "linkUpdate is only valid for link bubbles.",
                )
            }
            val mergedFinalUrl = linkUpdate.finalUrl ?: prevLink.finalUrl
            val mergedAliases = buildSet {
                addAll(prevLink.redirectAliasKeys)
                addAll(linkUpdate.redirectAliasKeys)
                if (linkUpdate.url.isNotBlank()) {
                    val key = LinkTarget.canonicalizeUrl(linkUpdate.url)
                    if (key != prevLink.canonicalUrlKey()) add(key)
                }
                mergedFinalUrl?.takeIf { it.isNotBlank() }?.let {
                    val key = LinkTarget.canonicalizeUrl(it)
                    if (key != prevLink.canonicalUrlKey()) add(key)
                }
            }.toList()
            existing.target.copy(
                link = prevLink.copy(
                    finalUrl = mergedFinalUrl,
                    title = linkUpdate.title ?: prevLink.title,
                    domain = linkUpdate.domain ?: prevLink.domain,
                    readerMode = linkUpdate.readerMode,
                    loadState = linkUpdate.loadState,
                    loadProgress = linkUpdate.loadProgress ?: prevLink.loadProgress,
                    readingTimeMin = linkUpdate.readingTimeMin ?: prevLink.readingTimeMin,
                    redirectAliasKeys = mergedAliases,
                ),
            )
        } else {
            existing.target
        }

        val resolvedCaption = when {
            clearCaption -> null
            shortCaption != null -> shortCaption
            else -> existing.shortCaption
        }

        val updated = existing.copy(
            target = updatedTarget,
            statusGlyph = statusGlyph,
            shortCaption = resolvedCaption,
            unreadCount = unreadCount ?: existing.unreadCount,
            microToolSpec = microToolSpec ?: existing.microToolSpec,
            updatedAtEpochMs = now,
        )
        bubbles[bubbleId] = updated
        publishSnapshot()

        auditLog.record(
            timestampEpochMs = now,
            actor = actor,
            agentId = agentId,
            permissionLevel = profile?.permissionLevel,
            method = "bubbles.update_status",
            bubbleId = bubbleId,
            targetSummary = existing.target.canonicalKey(),
            outcome = AuditOutcome.ALLOWED,
            reason = reason ?: resolvedCaption,
        )

        return EngineResult(ok = true, value = updated)
    }

    @Synchronized
    fun updateLinkLoadState(
        bubbleId: String,
        loadState: LinkLoadState,
        loadProgress: Int? = null,
        title: String? = null,
        domain: String? = null,
        finalUrl: String? = null,
        readingTimeMin: Int? = null,
        readerMode: Boolean? = null,
        actor: ActorKind = ActorKind.SYSTEM,
        agentId: String? = null,
    ): EngineResult<BubbleState> {
        val now = clock()
        val existing = bubbles[bubbleId] ?: return EngineResult(
            ok = false,
            errorCode = ErrorCode.BUBBLE_NOT_FOUND,
            errorMessage = "Bubble '$bubbleId' not found.",
        )

        val profile = agentId?.let { agentProfiles[it] }
        val decision = gatekeeper.evaluateOperation(
            operation = ControlPlaneOperation.UPDATE_LINK_STATE,
            principal = CallerPrincipal(actor, agentId),
            profile = profile,
            existingOwner = existing.origin,
            packageName = existing.target.packageName,
        )
        if (!decision.allowed) {
            auditLog.record(
                timestampEpochMs = now,
                actor = actor,
                agentId = agentId,
                permissionLevel = profile?.permissionLevel,
                method = "bubbles.update_link_state",
                bubbleId = bubbleId,
                targetSummary = existing.target.canonicalKey(),
                outcome = AuditOutcome.DENIED,
                errorCode = decision.errorCode,
                reason = decision.reason,
            )
            return EngineResult(
                ok = false,
                errorCode = decision.errorCode,
                errorMessage = decision.reason,
            )
        }

        val prevLink = existing.target.link ?: return EngineResult(
            ok = false,
            errorCode = ErrorCode.INVALID_ARGUMENT,
            errorMessage = "Bubble '$bubbleId' is not a link bubble.",
        )

        val resolvedFinalUrl = finalUrl ?: prevLink.finalUrl
        val resolvedDomain = domain
            ?: finalUrl?.let { LinkTarget.extractDomain(it) }
            ?: prevLink.domain

        val updatedAliases = buildSet {
            addAll(prevLink.redirectAliasKeys)
            resolvedFinalUrl?.takeIf { it.isNotBlank() }?.let { resolved ->
                val canonFinal = LinkTarget.canonicalizeUrl(resolved)
                if (canonFinal != prevLink.canonicalUrlKey()) {
                    add(canonFinal)
                }
            }
        }.toList()

        val updatedLink = prevLink.copy(
            finalUrl = resolvedFinalUrl,
            title = title ?: prevLink.title,
            domain = resolvedDomain,
            readerMode = readerMode ?: prevLink.readerMode,
            loadState = loadState,
            loadProgress = loadProgress?.coerceIn(0, 100) ?: when (loadState) {
                LinkLoadState.QUEUED -> 0
                LinkLoadState.READY, LinkLoadState.HIBERNATED -> 100
                else -> prevLink.loadProgress
            },
            readingTimeMin = readingTimeMin ?: prevLink.readingTimeMin,
            redirectAliasKeys = updatedAliases,
        )

        val syncedGlyph = glyphForLinkLoadState(loadState)
        val updatedLabel = title?.takeIf { it.isNotBlank() }?.take(48) ?: existing.label
        val captionParts = buildList {
            resolvedDomain?.takeIf { it.isNotBlank() }?.let { add(it) }
            updatedLink.readingTimeMin?.let { add("${it}m") }
        }
        val updated = existing.copy(
            target = existing.target.copy(link = updatedLink),
            label = updatedLabel,
            statusGlyph = syncedGlyph,
            shortCaption = captionParts.joinToString(" · ").ifBlank { existing.shortCaption },
            isHibernated = if (loadState == LinkLoadState.HIBERNATED) true else existing.isHibernated,
            updatedAtEpochMs = now,
        )
        bubbles[bubbleId] = updated
        publishSnapshot()

        if (actor != ActorKind.SYSTEM || loadState == LinkLoadState.READY || loadState == LinkLoadState.ERROR) {
            auditLog.record(
                timestampEpochMs = now,
                actor = actor,
                agentId = agentId,
                permissionLevel = profile?.permissionLevel,
                method = "bubbles.update_link_state",
                bubbleId = bubbleId,
                targetSummary = existing.target.canonicalKey(),
                outcome = AuditOutcome.ALLOWED,
                reason = "Link state -> $loadState",
            )
        }

        return EngineResult(ok = true, value = updated)
    }

    @Synchronized
    fun updatePinPolicy(
        bubbleId: String,
        pinPolicy: PinPolicy,
        actor: ActorKind = ActorKind.HUMAN,
        agentId: String? = null,
    ): EngineResult<BubbleState> {
        val now = clock()
        val existing = bubbles[bubbleId] ?: return EngineResult(
            ok = false,
            errorCode = ErrorCode.BUBBLE_NOT_FOUND,
            errorMessage = "Bubble '$bubbleId' not found.",
        )

        val profile = agentId?.let { agentProfiles[it] }
        val decision = gatekeeper.evaluateOperation(
            operation = ControlPlaneOperation.UPDATE_PIN_POLICY,
            principal = CallerPrincipal(actor, agentId),
            profile = profile,
            existingOwner = existing.origin,
            packageName = existing.target.packageName,
        )
        if (!decision.allowed) {
            auditLog.record(
                timestampEpochMs = now,
                actor = actor,
                agentId = agentId,
                permissionLevel = profile?.permissionLevel,
                method = "bubbles.update_pin_policy",
                bubbleId = bubbleId,
                targetSummary = existing.target.canonicalKey(),
                outcome = AuditOutcome.DENIED,
                errorCode = decision.errorCode,
                reason = decision.reason,
            )
            return EngineResult(
                ok = false,
                errorCode = decision.errorCode,
                errorMessage = decision.reason,
            )
        }

        val updated = existing.copy(
            pinPolicy = pinPolicy,
            updatedAtEpochMs = now,
        )
        bubbles[bubbleId] = updated
        publishSnapshot()

        auditLog.record(
            timestampEpochMs = now,
            actor = actor,
            agentId = agentId,
            permissionLevel = profile?.permissionLevel,
            method = "bubbles.update_pin_policy",
            bubbleId = bubbleId,
            targetSummary = existing.target.canonicalKey(),
            outcome = AuditOutcome.ALLOWED,
            reason = "Pin policy set to $pinPolicy",
        )

        emitEvent(
            ReactiveEventType.BUBBLE_PINNED,
            ReactiveEventPayload(
                bubbleId = bubbleId,
                bubbleKind = updated.kind,
                packageName = updated.target.packageName,
                conversationKey = updated.target.conversationKey,
                pinPolicy = pinPolicy,
            ),
        )
        return EngineResult(ok = true, value = updated)
    }

    @Synchronized
    fun setTaskId(bubbleId: String, taskId: Int?): EngineResult<BubbleState> {
        val existing = bubbles[bubbleId] ?: return EngineResult(
            ok = false,
            errorCode = ErrorCode.BUBBLE_NOT_FOUND,
            errorMessage = "Bubble '$bubbleId' not found.",
        )
        val updated = existing.copy(taskId = taskId, updatedAtEpochMs = clock())
        bubbles[bubbleId] = updated
        publishSnapshot()
        return EngineResult(ok = true, value = updated)
    }

    @Synchronized
    fun updateMicroToolSpec(bubbleId: String, spec: MicroToolSpec): EngineResult<BubbleState> {
        val existing = bubbles[bubbleId] ?: return EngineResult(
            ok = false,
            errorCode = ErrorCode.BUBBLE_NOT_FOUND,
            errorMessage = "Bubble '$bubbleId' not found.",
        )
        val updated = existing.copy(
            microToolSpec = spec,
            label = spec.title.take(48),
            updatedAtEpochMs = clock(),
        )
        bubbles[bubbleId] = updated
        publishSnapshot()
        return EngineResult(ok = true, value = updated)
    }

    // -------------------------------------------------------------------------
    // Transactional Workspace Presets & Shared Named Preset Catalog
    // -------------------------------------------------------------------------

    @Synchronized
    fun applyNamedPreset(
        presetName: String,
        actor: ActorKind = ActorKind.HUMAN,
        agentId: String? = null,
        anchorEdge: AnchorEdge = preferences.railAnchorEdge,
        requestedAutonomyTier: AutonomyTier? = null,
        mode: PresetApplyMode = PresetApplyMode.ATOMIC,
        reason: String? = null,
    ): EngineResult<PresetApplyResult> {
        val preset = WorkspacePresetCatalog.get(presetName, anchorEdge)
            ?: return EngineResult(
                ok = false,
                errorCode = ErrorCode.INVALID_ARGUMENT,
                errorMessage = "Unknown built-in workspace preset '$presetName'.",
            )
        return applyWorkspacePresetInternal(
            presetName = preset.name,
            specs = preset.bubbles,
            actor = actor,
            agentId = agentId,
            clearExistingAi = preset.clearExistingAi,
            requestedAutonomyTier = requestedAutonomyTier,
            mode = mode,
            reason = reason ?: "Named preset: ${preset.name}",
            focusModeOverride = preset.focusMode,
            railStateOverride = preset.railState,
        )
    }

    /**
     * Transactional workspace preset application:
     * - Validates caller permissions and all entries on an isolated copy of the workspace FIRST.
     * - In [PresetApplyMode.ATOMIC] (default), any blocked/invalid entry aborts the transaction
     *   with ZERO mutations to existing bubbles (no pre-wipe!).
     * - In [PresetApplyMode.BEST_EFFORT], commits only if at least one entry staged (otherwise
     *   aborts without pre-wiping existing bubbles) and marks `PresetApplyResult.partial = true`
     *   whenever any entries were blocked.
     * - Emits at most ONE workspace snapshot on commit.
     */
    @Synchronized
    fun applyWorkspacePreset(
        presetName: String,
        specs: List<PresetBubbleSpec>,
        actor: ActorKind = ActorKind.HUMAN,
        agentId: String? = null,
        clearExistingAi: Boolean = true,
        requestedAutonomyTier: AutonomyTier? = null,
        reason: String? = null,
        mode: PresetApplyMode = PresetApplyMode.ATOMIC,
    ): EngineResult<PresetApplyResult> = applyWorkspacePresetInternal(
        presetName = presetName,
        specs = specs,
        actor = actor,
        agentId = agentId,
        clearExistingAi = clearExistingAi,
        requestedAutonomyTier = requestedAutonomyTier,
        mode = mode,
        reason = reason,
        focusModeOverride = null,
        railStateOverride = null,
    )

    private fun applyWorkspacePresetInternal(
        presetName: String,
        specs: List<PresetBubbleSpec>,
        actor: ActorKind,
        agentId: String?,
        clearExistingAi: Boolean,
        requestedAutonomyTier: AutonomyTier?,
        mode: PresetApplyMode,
        reason: String?,
        focusModeOverride: FocusMode?,
        railStateOverride: RailState?,
    ): EngineResult<PresetApplyResult> {
        val now = clock()
        pruneExpiredVetos(now)
        val profile = agentId?.let { agentProfiles[it] }
        val effectiveTier = requestedAutonomyTier ?: resolveDefaultAutonomyTier(actor)
        val requestsExpansion = specs.any { isExpandedPresentation(it.presentation) } ||
            effectiveTier == AutonomyTier.ACTIVE_PRESENT
        val changesEnv = focusModeOverride != null || railStateOverride != null

        val topDecision = gatekeeper.evaluateOperation(
            operation = ControlPlaneOperation.APPLY_WORKSPACE_PRESET,
            principal = CallerPrincipal(actor, agentId),
            profile = profile,
            requestedAutonomyTier = effectiveTier,
            presetClearsExistingAi = clearExistingAi,
            presetRequestsExpansion = requestsExpansion,
            presetChangesEnvironment = changesEnv,
        )
        if (!topDecision.allowed) {
            auditLog.record(
                timestampEpochMs = now,
                actor = actor,
                agentId = agentId,
                permissionLevel = profile?.permissionLevel,
                method = "bubbles.apply_workspace_preset",
                targetSummary = presetName,
                requestedAutonomyTier = effectiveTier,
                outcome = AuditOutcome.DENIED,
                errorCode = topDecision.errorCode,
                reason = topDecision.reason,
            )
            return EngineResult(
                ok = false,
                errorCode = topDecision.errorCode,
                errorMessage = topDecision.reason,
            )
        }

        // Work on isolated transactional copies FIRST — never mutate live `bubbles` until commit!
        val workingBubbles = LinkedHashMap(bubbles)
        val workingVetos = vetoMemoryByTarget.toMutableMap()
        val pendingEvents = mutableListOf<Pair<ReactiveEventType, ReactiveEventPayload>>()
        var workingIdCounter = idCounter

        val clearedCount = if (clearExistingAi) {
            val clearTargetAgent = if (actor == ActorKind.AI) agentId else null
            val toClear = workingBubbles.values.filter { b ->
                b.origin.actor == ActorKind.AI &&
                    (clearTargetAgent == null || b.origin.creatorAgentId == clearTargetAgent) &&
                    b.pinPolicy == PinPolicy.EPHEMERAL
            }.map { it.id }
            toClear.forEach { workingBubbles.remove(it) }
            toClear.size
        } else {
            0
        }

        val staged = mutableListOf<BubbleState>()
        val downgraded = mutableListOf<BubbleState>()
        val blocked = mutableListOf<PresetBlockedEntry>()
        val presetReason = reason ?: "Preset: $presetName"

        for ((index, spec) in specs.withIndex()) {
            val geom = spec.effectiveGeometry(preferences.railAnchorEdge)
            val result = stagePresetSpecIntoWorkingMap(
                workingBubbles = workingBubbles,
                workingVetos = workingVetos,
                allocateId = { prefix -> "$prefix-${++workingIdCounter}" },
                presetName = presetName,
                entryIndex = index,
                spec = spec,
                geom = geom,
                actor = actor,
                agentId = agentId,
                presetReason = presetReason,
                requestedAutonomyTier = effectiveTier,
                now = now,
                pendingEvents = pendingEvents,
            )

            if (result.ok && result.value != null) {
                staged.add(result.value)
                if (result.warningCode == ErrorCode.DOWNGRADED_TO_SILENT_STAGE) {
                    downgraded.add(result.value)
                }
            } else {
                val targetSummary = spec.url?.let { "link:${LinkTarget.canonicalizeUrl(it)}" }
                    ?: spec.conversationKey
                    ?: spec.packageName
                    ?: spec.stableKey
                    ?: spec.label
                    ?: "entry-$index"
                blocked.add(
                    PresetBlockedEntry(
                        targetKey = targetSummary,
                        errorCode = result.errorCode ?: ErrorCode.INTERNAL_ERROR,
                        reason = result.errorMessage,
                        retryAfterMs = result.retryAfterMs,
                    ),
                )
            }
        }

        // Transactional commit / rollback decision:
        val shouldAbort = when (mode) {
            PresetApplyMode.ATOMIC -> blocked.isNotEmpty()
            PresetApplyMode.BEST_EFFORT -> blocked.isNotEmpty() && staged.isEmpty() && !changesEnv
        }

        if (shouldAbort) {
            val primaryError = blocked.first()
            auditLog.record(
                timestampEpochMs = now,
                actor = actor,
                agentId = agentId,
                permissionLevel = profile?.permissionLevel,
                method = "bubbles.apply_workspace_preset",
                targetSummary = presetName,
                requestedAutonomyTier = effectiveTier,
                outcome = AuditOutcome.DENIED,
                errorCode = primaryError.errorCode,
                reason = "Preset '$presetName' rolled back (${mode.name.lowercase()}): ${blocked.size} entry/entries blocked (${primaryError.reason ?: primaryError.errorCode}).",
            )
            return EngineResult(
                ok = false,
                value = PresetApplyResult(
                    presetName = presetName,
                    staged = emptyList(),
                    downgraded = emptyList(),
                    blocked = blocked,
                    clearedCount = 0,
                    partial = false,
                ),
                errorCode = primaryError.errorCode,
                errorMessage = primaryError.reason ?: "Preset '$presetName' aborted because ${blocked.size} entry/entries were blocked.",
                retryAfterMs = primaryError.retryAfterMs,
            )
        }

        // COMMIT atomically
        bubbles.clear()
        bubbles.putAll(workingBubbles)
        vetoMemoryByTarget.clear()
        vetoMemoryByTarget.putAll(workingVetos)
        idCounter = workingIdCounter

        val prevFocus = environment.focusMode
        if (changesEnv) {
            environment = environment.copy(
                focusMode = focusModeOverride ?: environment.focusMode,
                railState = railStateOverride ?: environment.railState,
            )
            if (prevFocus != environment.focusMode) {
                pendingEvents.add(
                    ReactiveEventType.FOCUS_MODE_CHANGED to ReactiveEventPayload(
                        focusMode = environment.focusMode,
                        previousFocusMode = prevFocus,
                    ),
                )
            }
        }

        // Publish ONE atomic snapshot and flush events
        publishSnapshot()
        pendingEvents.forEach { (type, payload) -> emitEvent(type, payload) }

        val isPartial = blocked.isNotEmpty()
        val summary = PresetApplyResult(
            presetName = presetName,
            staged = staged,
            downgraded = downgraded,
            blocked = blocked,
            clearedCount = clearedCount,
            partial = isPartial,
        )

        auditLog.record(
            timestampEpochMs = now,
            actor = actor,
            agentId = agentId,
            permissionLevel = profile?.permissionLevel,
            method = "bubbles.apply_workspace_preset",
            targetSummary = presetName,
            requestedAutonomyTier = effectiveTier,
            outcome = if (downgraded.isNotEmpty()) AuditOutcome.DOWNGRADED else AuditOutcome.ALLOWED,
            reason = "Preset '$presetName' (${mode.name.lowercase()}): staged=${staged.size}, downgraded=${downgraded.size}, blocked=${blocked.size}, cleared=$clearedCount, partial=$isPartial",
        )

        return EngineResult(
            ok = true,
            value = summary,
            warningCode = if (downgraded.isNotEmpty()) ErrorCode.DOWNGRADED_TO_SILENT_STAGE else null,
            warningMessage = if (downgraded.isNotEmpty()) "${downgraded.size} preset bubble(s) downgraded to silent_stage." else null,
        )
    }

    @Synchronized
    fun dismissBubble(
        bubbleId: String,
        actor: ActorKind,
        agentId: String? = null,
        recordUserVeto: Boolean = (actor == ActorKind.HUMAN),
        reason: String? = null,
    ): EngineResult<BubbleState> {
        val now = clock()
        val existing = bubbles[bubbleId] ?: return EngineResult(
            ok = false,
            errorCode = ErrorCode.BUBBLE_NOT_FOUND,
            errorMessage = "Bubble '$bubbleId' not found.",
        )

        val profile = agentId?.let { agentProfiles[it] }
        val decision = gatekeeper.evaluateOperation(
            operation = ControlPlaneOperation.DISMISS_BUBBLE,
            principal = CallerPrincipal(actor, agentId),
            profile = profile,
            existingOwner = existing.origin,
            packageName = existing.target.packageName,
        )
        if (!decision.allowed) {
            auditLog.record(
                timestampEpochMs = now,
                actor = actor,
                agentId = agentId,
                permissionLevel = profile?.permissionLevel,
                method = "bubbles.dismiss",
                bubbleId = bubbleId,
                targetSummary = existing.target.canonicalKey(),
                outcome = AuditOutcome.DENIED,
                errorCode = decision.errorCode,
                reason = decision.reason,
            )
            return EngineResult(
                ok = false,
                errorCode = decision.errorCode,
                errorMessage = decision.reason,
            )
        }

        bubbles.remove(bubbleId)
        val allTargetKeys = existing.target.allCanonicalKeys()
        val primaryKey = existing.target.canonicalKey()
        val updatedVeto = if (recordUserVeto || actor == ActorKind.HUMAN) {
            val prev = allTargetKeys.firstNotNullOfOrNull { vetoMemoryByTarget[it] } ?: existing.dismissalMemory
            prev.copy(
                dismissCount = prev.dismissCount + 1,
                lastDismissedAtEpochMs = now,
                cooldownUntilEpochMs = now + gatekeeper.defaultVetoCooldownMs,
                suppressedForSession = true,
                lastDismissedBy = actor,
            ).also { veto ->
                allTargetKeys.forEach { key -> vetoMemoryByTarget[key] = veto }
            }
        } else {
            existing.dismissalMemory
        }

        val dismissed = existing.copy(
            presentation = PresentationMode.DISMISSED,
            isHibernated = true,
            dismissalMemory = updatedVeto,
            generation = existing.generation + 1L,
            updatedAtEpochMs = now,
        )
        publishSnapshot()

        auditLog.record(
            timestampEpochMs = now,
            actor = actor,
            agentId = agentId,
            permissionLevel = profile?.permissionLevel,
            method = "bubbles.dismiss",
            bubbleId = bubbleId,
            targetSummary = primaryKey,
            outcome = AuditOutcome.ALLOWED,
            reason = reason,
        )

        if (actor == ActorKind.HUMAN) {
            emitEvent(
                ReactiveEventType.BUBBLE_DISMISSED_BY_HUMAN,
                ReactiveEventPayload(
                    bubbleId = bubbleId,
                    bubbleKind = existing.kind,
                    packageName = existing.target.packageName,
                    conversationKey = existing.target.conversationKey,
                    presentation = PresentationMode.DISMISSED,
                    cooldownUntilEpochMs = updatedVeto.cooldownUntilEpochMs,
                ),
            )
        }
        return EngineResult(ok = true, value = dismissed)
    }

    /**
     * Policy-enforced bulk clearing of AI-staged bubbles, returning an [EngineResult] with accurate
     * caller attribution in the audit log.
     */
    @Synchronized
    fun clearAiStagedResult(
        actor: ActorKind = ActorKind.HUMAN,
        callerAgentId: String? = null,
        targetAgentId: String? = null,
        includePinned: Boolean = false,
    ): EngineResult<Int> {
        val now = clock()
        val profile = callerAgentId?.let { agentProfiles[it] }
        val decision = gatekeeper.evaluateOperation(
            operation = ControlPlaneOperation.CLEAR_AI_STAGED,
            principal = CallerPrincipal(actor, callerAgentId),
            profile = profile,
            targetAgentIdForClear = targetAgentId,
            includePinnedForClear = includePinned,
        )
        if (!decision.allowed) {
            auditLog.record(
                timestampEpochMs = now,
                actor = actor,
                agentId = callerAgentId,
                permissionLevel = profile?.permissionLevel,
                method = "bubbles.clear_ai_staged",
                targetSummary = targetAgentId,
                outcome = AuditOutcome.DENIED,
                errorCode = decision.errorCode,
                reason = decision.reason,
            )
            return EngineResult(
                ok = false,
                errorCode = decision.errorCode,
                errorMessage = decision.reason,
            )
        }

        val toRemove = bubbles.values.filter { b ->
            b.origin.actor == ActorKind.AI &&
                (targetAgentId == null || b.origin.creatorAgentId == targetAgentId) &&
                (includePinned || b.pinPolicy == PinPolicy.EPHEMERAL)
        }.map { it.id }
        toRemove.forEach { bubbles.remove(it) }
        if (toRemove.isNotEmpty()) {
            publishSnapshot()
        }
        auditLog.record(
            timestampEpochMs = now,
            actor = actor,
            agentId = callerAgentId ?: targetAgentId,
            permissionLevel = profile?.permissionLevel,
            method = "bubbles.clear_ai_staged",
            targetSummary = targetAgentId ?: "all_ai",
            outcome = AuditOutcome.ALLOWED,
            reason = "Cleared ${toRemove.size} AI-staged bubbles.",
        )
        return EngineResult(ok = true, value = toRemove.size)
    }

    /** Backwards-compatible human-actor helper returning the count of cleared AI bubbles. */
    @Synchronized
    fun clearAiStaged(agentId: String? = null, includePinned: Boolean = false): Int =
        clearAiStagedResult(
            actor = ActorKind.HUMAN,
            callerAgentId = null,
            targetAgentId = agentId,
            includePinned = includePinned,
        ).value ?: 0

    // -------------------------------------------------------------------------
    // Internal Staging & Capacity Helpers (Shared by Live & Transactional Paths)
    // -------------------------------------------------------------------------

    private fun stagePresetSpecIntoWorkingMap(
        workingBubbles: LinkedHashMap<String, BubbleState>,
        workingVetos: MutableMap<String, DismissalMemory>,
        allocateId: (String) -> String,
        presetName: String,
        entryIndex: Int,
        spec: PresetBubbleSpec,
        geom: BubbleGeometry,
        actor: ActorKind,
        agentId: String?,
        presetReason: String,
        requestedAutonomyTier: AutonomyTier,
        now: Long,
        pendingEvents: MutableList<Pair<ReactiveEventType, ReactiveEventPayload>>,
    ): EngineResult<BubbleState> {
        return when (spec.kind) {
            BubbleKind.APP -> {
                val pkg = spec.packageName
                if (pkg.isNullOrBlank()) {
                    EngineResult(false, errorCode = ErrorCode.INVALID_ARGUMENT, errorMessage = "Missing packageName for app preset entry")
                } else {
                    val lbl = (spec.label ?: pkg.substringAfterLast('.')).take(48)
                    stageIntoWorkingMap(
                        workingBubbles = workingBubbles,
                        workingVetos = workingVetos,
                        allocateId = allocateId,
                        explicitId = null,
                        kind = BubbleKind.APP,
                        target = BubbleTarget(
                            packageName = pkg,
                            component = spec.component,
                            intentUri = spec.intentUri,
                        ),
                        label = lbl,
                        monochromeIcon = MonochromeIcon(kind = MonochromeIconKind.APP_MONOCHROME, value = pkg),
                        actor = actor,
                        agentId = agentId,
                        reason = presetReason,
                        requestedPresentation = spec.presentation,
                        requestedAutonomyTier = requestedAutonomyTier,
                        pinPolicy = spec.pinPolicy,
                        geometry = geom,
                        statusGlyph = StatusGlyph.IDLE,
                        shortCaption = null,
                        microToolSpec = null,
                        allowMultipleInstances = false,
                        now = now,
                        pendingEvents = pendingEvents,
                    )
                }
            }

            BubbleKind.CONVERSATION -> {
                val pkg = spec.packageName
                if (pkg.isNullOrBlank()) {
                    EngineResult(false, errorCode = ErrorCode.INVALID_ARGUMENT, errorMessage = "Missing packageName for conversation preset entry")
                } else {
                    val resolvedLabel = (spec.label ?: spec.conversationKey ?: spec.shortcutId ?: pkg).take(48)
                    val initials = resolvedLabel
                        .split(' ', '-', '_')
                        .filter { it.isNotBlank() }
                        .take(2)
                        .joinToString("") { it.first().uppercase() }
                        .ifBlank { "C" }
                    stageIntoWorkingMap(
                        workingBubbles = workingBubbles,
                        workingVetos = workingVetos,
                        allocateId = allocateId,
                        explicitId = null,
                        kind = BubbleKind.CONVERSATION,
                        target = BubbleTarget(
                            packageName = pkg,
                            intentUri = spec.intentUri,
                            shortcutId = spec.shortcutId,
                            locusId = spec.locusId,
                            conversationKey = spec.conversationKey ?: spec.shortcutId ?: spec.label,
                        ),
                        label = resolvedLabel,
                        monochromeIcon = MonochromeIcon(kind = MonochromeIconKind.INITIALS, value = initials),
                        actor = actor,
                        agentId = agentId,
                        reason = presetReason,
                        requestedPresentation = spec.presentation,
                        requestedAutonomyTier = requestedAutonomyTier,
                        pinPolicy = spec.pinPolicy,
                        geometry = geom,
                        statusGlyph = StatusGlyph.IDLE,
                        shortCaption = null,
                        microToolSpec = null,
                        allowMultipleInstances = false,
                        now = now,
                        pendingEvents = pendingEvents,
                    )
                }
            }

            BubbleKind.LINK -> {
                val url = spec.url?.trim()
                if (url.isNullOrBlank() || (!url.startsWith("http://") && !url.startsWith("https://"))) {
                    EngineResult(false, errorCode = ErrorCode.INVALID_ARGUMENT, errorMessage = "Invalid or missing http(s) url for link preset entry")
                } else {
                    val resolvedDomain = LinkTarget.extractDomain(url)
                    val resolvedLabel = spec.label?.takeIf { it.isNotBlank() } ?: resolvedDomain
                    val monogram = resolvedDomain.split('.').firstOrNull()?.take(2)?.uppercase()?.ifBlank { "LN" } ?: "LN"
                    stageIntoWorkingMap(
                        workingBubbles = workingBubbles,
                        workingVetos = workingVetos,
                        allocateId = allocateId,
                        explicitId = null,
                        kind = BubbleKind.LINK,
                        target = BubbleTarget(
                            packageName = "com.daylight.solos.bubbles",
                            intentUri = url,
                            link = LinkTarget(
                                url = url,
                                domain = resolvedDomain,
                                readerMode = spec.readerMode,
                                loadState = LinkLoadState.QUEUED,
                                loadProgress = 0,
                            ),
                        ),
                        label = resolvedLabel.take(48),
                        monochromeIcon = MonochromeIcon(kind = MonochromeIconKind.INITIALS, value = monogram),
                        actor = actor,
                        agentId = agentId,
                        reason = presetReason,
                        requestedPresentation = spec.presentation,
                        requestedAutonomyTier = requestedAutonomyTier,
                        pinPolicy = spec.pinPolicy,
                        geometry = geom,
                        statusGlyph = StatusGlyph.LOADING,
                        shortCaption = resolvedDomain,
                        microToolSpec = null,
                        allowMultipleInstances = false,
                        now = now,
                        pendingEvents = pendingEvents,
                    )
                }
            }

            BubbleKind.MICRO_TOOL -> {
                val toolSpec = spec.microToolSpec
                if (toolSpec == null) {
                    EngineResult(false, errorCode = ErrorCode.INVALID_ARGUMENT, errorMessage = "Missing microToolSpec for micro_tool preset entry")
                } else {
                    val deterministicKey = spec.stableKey?.takeIf { it.isNotBlank() }
                        ?: "preset:${presetName.trim().lowercase()}:${toolSpec.toolType.name.lowercase()}:${toolSpec.title.trim().lowercase()}:$entryIndex"
                    stageIntoWorkingMap(
                        workingBubbles = workingBubbles,
                        workingVetos = workingVetos,
                        allocateId = allocateId,
                        explicitId = null,
                        kind = BubbleKind.MICRO_TOOL,
                        target = BubbleTarget(
                            packageName = "com.daylight.solos.bubbles",
                            component = "micro_tool/${toolSpec.toolType.name.lowercase()}/$deterministicKey",
                        ),
                        label = (spec.label ?: toolSpec.title).take(48),
                        monochromeIcon = MonochromeIcon(
                            kind = MonochromeIconKind.GLYPH_NAME,
                            value = toolSpec.toolType.name.lowercase(),
                        ),
                        actor = actor,
                        agentId = agentId,
                        reason = presetReason,
                        requestedPresentation = spec.presentation,
                        requestedAutonomyTier = requestedAutonomyTier,
                        pinPolicy = spec.pinPolicy,
                        geometry = geom,
                        statusGlyph = StatusGlyph.IDLE,
                        shortCaption = null,
                        microToolSpec = toolSpec,
                        allowMultipleInstances = false,
                        now = now,
                        pendingEvents = pendingEvents,
                    )
                }
            }
        }
    }

    private fun stageIntoWorkingMap(
        workingBubbles: LinkedHashMap<String, BubbleState>,
        workingVetos: MutableMap<String, DismissalMemory>,
        allocateId: (String) -> String,
        explicitId: String?,
        kind: BubbleKind,
        target: BubbleTarget,
        label: String,
        monochromeIcon: MonochromeIcon,
        actor: ActorKind,
        agentId: String?,
        reason: String?,
        requestedPresentation: PresentationMode,
        requestedAutonomyTier: AutonomyTier,
        pinPolicy: PinPolicy,
        geometry: BubbleGeometry,
        statusGlyph: StatusGlyph,
        shortCaption: String?,
        microToolSpec: MicroToolSpec?,
        allowMultipleInstances: Boolean,
        now: Long,
        pendingEvents: MutableList<Pair<ReactiveEventType, ReactiveEventPayload>>,
    ): EngineResult<BubbleState> {
        if (requestedPresentation == PresentationMode.DISMISSED) {
            return EngineResult(
                ok = false,
                errorCode = ErrorCode.INVALID_ARGUMENT,
                errorMessage = "Cannot create or stage a bubble with presentation=dismissed; use dismiss instead.",
            )
        }

        val allTargetKeys = target.allCanonicalKeys()
        val profile = agentId?.let { agentProfiles[it] }
        val existingVeto = allTargetKeys.firstNotNullOfOrNull { workingVetos[it] }

        // Resolve existing bubble without allowing colliding explicit IDs to overwrite unrelated kinds/components.
        val existingMatch: BubbleState? = if (explicitId != null && workingBubbles.containsKey(explicitId)) {
            val byId = workingBubbles[explicitId]!!
            if (byId.kind != kind) {
                return EngineResult(
                    ok = false,
                    errorCode = ErrorCode.INVALID_ARGUMENT,
                    errorMessage = "Bubble id '$explicitId' already exists with kind ${byId.kind}, cannot replace with $kind.",
                )
            }
            if (kind == BubbleKind.APP &&
                (byId.target.packageName != target.packageName ||
                    (byId.target.component != null && target.component != null && byId.target.component != target.component))
            ) {
                return EngineResult(
                    ok = false,
                    errorCode = ErrorCode.INVALID_ARGUMENT,
                    errorMessage = "Bubble id '$explicitId' belongs to target '${byId.target.canonicalKey()}', cannot overwrite with '${target.canonicalKey()}'.",
                )
            }
            byId
        } else if (!allowMultipleInstances) {
            workingBubbles.values.firstOrNull { matchesCanonicalTarget(it, kind, target) }
        } else {
            null
        }

        val kindPrefix = when (kind) {
            BubbleKind.APP -> "app"
            BubbleKind.CONVERSATION -> "conv"
            BubbleKind.LINK -> "link"
            BubbleKind.MICRO_TOOL -> "tool"
        }
        val effectiveId = existingMatch?.id ?: explicitId ?: allocateId(kindPrefix)

        val currentAgentStaged = if (actor == ActorKind.AI && !agentId.isNullOrBlank()) {
            workingBubbles.values.count { it.origin.actor == ActorKind.AI && it.origin.creatorAgentId == agentId }
        } else {
            0
        }

        val decision = gatekeeper.evaluateOperation(
            operation = ControlPlaneOperation.OPEN_OR_STAGE_BUBBLE,
            principal = CallerPrincipal(actor, agentId),
            profile = profile,
            existingOwner = existingMatch?.origin,
            packageName = target.packageName,
            requestedPresentation = requestedPresentation,
            requestedAutonomyTier = requestedAutonomyTier,
            focusMode = environment.focusMode,
            stylusActive = environment.stylusActive,
            typingActive = environment.typingActive,
            dismissalMemory = existingVeto,
            nowEpochMs = now,
            currentAgentStagedCount = currentAgentStaged,
            isUpdateToExisting = existingMatch != null,
            globalAutonomyCap = preferences.globalAutonomyCap,
        )

        if (!decision.allowed) {
            return EngineResult(
                ok = false,
                errorCode = decision.errorCode,
                errorMessage = decision.reason,
                retryAfterMs = decision.retryAfterMs,
            )
        }

        // Human explicit reopen clears previous dismissal veto for this target (including redirect aliases).
        if (actor == ActorKind.HUMAN) {
            allTargetKeys.forEach { workingVetos.remove(it) }
            existingMatch?.target?.allCanonicalKeys()?.forEach { workingVetos.remove(it) }
        }

        val finalPresentation = enforceCapacitiesOnMap(
            map = workingBubbles,
            requested = decision.effectivePresentation,
            incomingId = effectiveId,
            now = now,
            pendingEvents = pendingEvents,
        )
        val isHibernated = isHibernatedPresentation(finalPresentation)

        val mergedTarget = if (existingMatch != null &&
            kind == BubbleKind.LINK &&
            target.link != null &&
            existingMatch.target.link != null
        ) {
            val prevLink = existingMatch.target.link
            val nextLink = target.link
            val mergedAliases = buildSet {
                addAll(prevLink.redirectAliasKeys)
                addAll(nextLink.redirectAliasKeys)
                val incomingKey = nextLink.canonicalUrlKey()
                if (incomingKey != prevLink.canonicalUrlKey()) add(incomingKey)
            }.toList()
            existingMatch.target.copy(
                link = prevLink.copy(
                    readerMode = nextLink.readerMode,
                    title = nextLink.title ?: prevLink.title,
                    domain = nextLink.domain ?: prevLink.domain,
                    redirectAliasKeys = mergedAliases,
                ),
            )
        } else {
            target
        }

        // Derive consistent status glyph when deduplicating an existing LINK bubble (fixes P1-07).
        val resolvedStatusGlyph = when {
            existingMatch != null && kind == BubbleKind.LINK && mergedTarget.link != null ->
                glyphForLinkLoadState(mergedTarget.link.loadState)
            existingMatch != null && statusGlyph == StatusGlyph.IDLE -> existingMatch.statusGlyph
            else -> statusGlyph
        }

        val resolvedGeneration = when {
            existingMatch == null -> 1L
            existingMatch.presentation != finalPresentation -> existingMatch.generation + 1L
            else -> existingMatch.generation
        }

        val updated = BubbleState(
            id = effectiveId,
            kind = kind,
            target = mergedTarget,
            label = if (existingMatch != null && label.isBlank()) existingMatch.label else label,
            monochromeIcon = monochromeIcon,
            statusGlyph = resolvedStatusGlyph,
            unreadCount = existingMatch?.unreadCount ?: 0,
            shortCaption = shortCaption ?: existingMatch?.shortCaption,
            presentation = finalPresentation,
            geometry = geometry,
            origin = if (existingMatch != null && actor == ActorKind.AI && existingMatch.origin.actor == ActorKind.HUMAN) {
                existingMatch.origin
            } else {
                BubbleOrigin(actor = actor, creatorAgentId = agentId, reason = reason)
            },
            pinPolicy = if (existingMatch != null && existingMatch.pinPolicy != PinPolicy.EPHEMERAL && actor == ActorKind.AI) {
                existingMatch.pinPolicy
            } else {
                pinPolicy
            },
            autonomyTier = decision.effectiveAutonomyTier,
            dismissalMemory = mergedTarget.allCanonicalKeys().firstNotNullOfOrNull { workingVetos[it] } ?: DismissalMemory(),
            microToolSpec = microToolSpec ?: existingMatch?.microToolSpec,
            taskId = existingMatch?.taskId,
            isHibernated = isHibernated,
            generation = resolvedGeneration,
            createdAtEpochMs = existingMatch?.createdAtEpochMs ?: now,
            updatedAtEpochMs = now,
        )
        workingBubbles[effectiveId] = updated

        if (isExpandedPresentation(finalPresentation) &&
            (existingMatch == null || !isExpandedPresentation(existingMatch.presentation))
        ) {
            pendingEvents.add(
                ReactiveEventType.BUBBLE_EXPANDED to ReactiveEventPayload(
                    bubbleId = effectiveId,
                    bubbleKind = kind,
                    packageName = mergedTarget.packageName,
                    conversationKey = mergedTarget.conversationKey,
                    presentation = finalPresentation,
                ),
            )
        }

        return EngineResult(
            ok = true,
            value = updated,
            warningCode = decision.warningCode,
            warningMessage = decision.reason,
        )
    }

    private fun matchesCanonicalTarget(existing: BubbleState, kind: BubbleKind, incoming: BubbleTarget): Boolean {
        if (existing.kind != kind) return false
        if (kind == BubbleKind.LINK && existing.target.link != null && incoming.link != null) {
            val existingKeys = existing.target.link.allCanonicalUrlKeys()
            val incomingKeys = incoming.link.allCanonicalUrlKeys()
            return existingKeys.any { it in incomingKeys }
        }
        return existing.target.canonicalKey() == incoming.canonicalKey()
    }

    private fun enforceCapacitiesOnMap(
        map: LinkedHashMap<String, BubbleState>,
        requested: PresentationMode,
        incomingId: String,
        now: Long,
        pendingEvents: MutableList<Pair<ReactiveEventType, ReactiveEventPayload>>?,
    ): PresentationMode {
        if (requested == PresentationMode.COLLAPSED_DOCK) {
            val currentDocked = map.values.count {
                it.id != incomingId && it.presentation == PresentationMode.COLLAPSED_DOCK
            }
            if (currentDocked >= maxDockedSlots) {
                return PresentationMode.OVERFLOW
            }
            return requested
        }

        if (isExpandedPresentation(requested)) {
            val activeOthers = map.values
                .filter { it.id != incomingId && isExpandedPresentation(it.presentation) }
                .sortedBy { it.updatedAtEpochMs }
            val overflowActiveCount = (activeOthers.size + 1) - maxActiveExpanded
            if (overflowActiveCount > 0) {
                activeOthers.take(overflowActiveCount).forEach { oldest ->
                    val dockedCount = map.values.count {
                        it.id != oldest.id && it.presentation == PresentationMode.COLLAPSED_DOCK
                    }
                    val collapsedMode = if (dockedCount >= maxDockedSlots) {
                        PresentationMode.OVERFLOW
                    } else {
                        PresentationMode.COLLAPSED_DOCK
                    }
                    map[oldest.id] = oldest.copy(
                        presentation = collapsedMode,
                        isHibernated = true,
                        generation = oldest.generation + 1L,
                        updatedAtEpochMs = now,
                    )
                    pendingEvents?.add(
                        ReactiveEventType.BUBBLE_COLLAPSED to ReactiveEventPayload(
                            bubbleId = oldest.id,
                            bubbleKind = oldest.kind,
                            packageName = oldest.target.packageName,
                            conversationKey = oldest.target.conversationKey,
                            presentation = collapsedMode,
                        ),
                    )
                }
            }
        }
        return requested
    }

    private fun resolveDefaultAutonomyTier(actor: ActorKind): AutonomyTier =
        if (actor == ActorKind.AI) preferences.defaultAutonomyTier else AutonomyTier.SILENT_STAGE

    private fun glyphForLinkLoadState(loadState: LinkLoadState): StatusGlyph = when (loadState) {
        LinkLoadState.QUEUED, LinkLoadState.LOADING -> StatusGlyph.LOADING
        LinkLoadState.READY, LinkLoadState.HIBERNATED -> StatusGlyph.IDLE
        LinkLoadState.ERROR -> StatusGlyph.ERROR
    }

    private fun pruneExpiredVetos(now: Long) {
        val iter = vetoMemoryByTarget.entries.iterator()
        while (iter.hasNext()) {
            val entry = iter.next()
            if (!gatekeeper.isVetoActive(entry.value, now)) {
                iter.remove()
            }
        }
    }

    private fun isExpandedPresentation(mode: PresentationMode): Boolean =
        mode == PresentationMode.EXPANDED_FLOATING || mode == PresentationMode.EXPANDED_SIDE_SHEET

    private fun isHibernatedPresentation(mode: PresentationMode): Boolean =
        mode == PresentationMode.COLLAPSED_DOCK ||
            mode == PresentationMode.OVERFLOW ||
            mode == PresentationMode.DISMISSED

    private fun buildSnapshot(): WorkspaceSnapshot {
        val all = bubbles.values.toList()
        val env = environment
        return WorkspaceSnapshot(
            foregroundApp = env.foregroundApp,
            dockedBubbles = all.filter { it.presentation == PresentationMode.COLLAPSED_DOCK },
            activeBubbles = all.filter { isExpandedPresentation(it.presentation) },
            overflowBubbles = all.filter { it.presentation == PresentationMode.OVERFLOW },
            focusMode = env.focusMode,
            stylusActive = env.stylusActive,
            typingActive = env.typingActive,
            orientation = env.orientation,
            railState = env.railState,
            viewport = env.viewport,
            timestampEpochMs = clock(),
        )
    }

    private fun publishSnapshot() {
        _workspace.value = buildSnapshot()
    }

    private fun emitEvent(type: ReactiveEventType, payload: ReactiveEventPayload) {
        val event = ReactiveEvent(
            eventId = "evt-${++eventCounter}",
            type = type,
            timestampEpochMs = clock(),
            payload = payload,
        )
        _events.tryEmit(event)
    }
}
