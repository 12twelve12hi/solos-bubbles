package com.daylight.solos.bubbles.core.engine

import com.daylight.solos.bubbles.core.audit.AuditOutcome
import com.daylight.solos.bubbles.core.audit.AuditRingBuffer
import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.model.AgentPermissionProfile
import com.daylight.solos.bubbles.core.model.AnchorEdge
import com.daylight.solos.bubbles.core.model.AutonomyTier
import com.daylight.solos.bubbles.core.model.BubbleGeometry
import com.daylight.solos.bubbles.core.model.BubbleKind
import com.daylight.solos.bubbles.core.model.BubbleOrigin
import com.daylight.solos.bubbles.core.model.BubbleState
import com.daylight.solos.bubbles.core.model.BubbleTarget
import com.daylight.solos.bubbles.core.model.DismissalMemory
import com.daylight.solos.bubbles.core.model.ErrorCode
import com.daylight.solos.bubbles.core.model.FocusMode
import com.daylight.solos.bubbles.core.model.ForegroundAppMetadata
import com.daylight.solos.bubbles.core.model.LinkLoadState
import com.daylight.solos.bubbles.core.model.LinkTarget
import com.daylight.solos.bubbles.core.model.MicroToolSpec
import com.daylight.solos.bubbles.core.model.MonochromeIcon
import com.daylight.solos.bubbles.core.model.MonochromeIconKind
import com.daylight.solos.bubbles.core.model.Orientation
import com.daylight.solos.bubbles.core.model.PinPolicy
import com.daylight.solos.bubbles.core.model.PresentationMode
import com.daylight.solos.bubbles.core.model.PresetApplyResult
import com.daylight.solos.bubbles.core.model.PresetBlockedEntry
import com.daylight.solos.bubbles.core.model.PresetBubbleSpec
import com.daylight.solos.bubbles.core.model.RailState
import com.daylight.solos.bubbles.core.model.ReactiveEvent
import com.daylight.solos.bubbles.core.model.ReactiveEventPayload
import com.daylight.solos.bubbles.core.model.ReactiveEventType
import com.daylight.solos.bubbles.core.model.StatusGlyph
import com.daylight.solos.bubbles.core.model.ViewportMetrics
import com.daylight.solos.bubbles.core.model.WorkspaceSnapshot
import com.daylight.solos.bubbles.core.policy.AutonomyGatekeeper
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
 * Enforces the 5-slot docked rail cap, max active expanded cap (auto-collapsing oldest active),
 * hibernation of collapsed bubbles, human veto memory, per-agent permissions, and bounded audit logging.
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

    private var foregroundApp: ForegroundAppMetadata? = null
    private var focusMode: FocusMode = FocusMode.OFF
    private var stylusActive: Boolean = false
    private var typingActive: Boolean = false
    private var orientation: Orientation = Orientation.PORTRAIT
    private var railState: RailState = RailState.AUTO_TUCKED_TAB
    private var viewport: ViewportMetrics? = null

    private val _workspace = MutableStateFlow(buildSnapshot())
    val workspace: StateFlow<WorkspaceSnapshot> = _workspace.asStateFlow()

    private val _events = MutableSharedFlow<ReactiveEvent>(extraBufferCapacity = 64)
    val events: SharedFlow<ReactiveEvent> = _events.asSharedFlow()

    @Synchronized
    fun registerAgentProfile(profile: AgentPermissionProfile) {
        agentProfiles[profile.agentId] = profile
    }

    @Synchronized
    fun getAgentProfiles(): List<AgentPermissionProfile> = agentProfiles.values.toList()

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
    fun setRailState(railState: RailState) {
        this.railState = railState
        publishSnapshot()
    }

    @Synchronized
    fun setFocusMode(focusMode: FocusMode) {
        updateEnvironment(focusMode = focusMode)
    }

    @Synchronized
    fun updateEnvironment(
        foregroundApp: ForegroundAppMetadata? = this.foregroundApp,
        focusMode: FocusMode = this.focusMode,
        stylusActive: Boolean = this.stylusActive,
        typingActive: Boolean = this.typingActive,
        orientation: Orientation = this.orientation,
        railState: RailState = this.railState,
        viewport: ViewportMetrics? = this.viewport,
    ) {
        val previousFocus = this.focusMode
        this.foregroundApp = foregroundApp
        this.focusMode = focusMode
        this.stylusActive = stylusActive
        this.typingActive = typingActive
        this.orientation = orientation
        this.railState = railState
        this.viewport = viewport
        publishSnapshot()

        if (previousFocus != focusMode) {
            emitEvent(
                ReactiveEventType.FOCUS_MODE_CHANGED,
                ReactiveEventPayload(focusMode = focusMode, previousFocusMode = previousFocus),
            )
        }
    }

    @Synchronized
    fun openOrStageBubble(
        id: String,
        kind: BubbleKind,
        target: BubbleTarget,
        label: String,
        monochromeIcon: MonochromeIcon,
        actor: ActorKind,
        agentId: String? = null,
        reason: String? = null,
        requestedPresentation: PresentationMode = PresentationMode.COLLAPSED_DOCK,
        requestedAutonomyTier: AutonomyTier = AutonomyTier.SILENT_STAGE,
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
        val targetKey = target.canonicalKey()
        val profile = agentId?.let { agentProfiles[it] }
        val existingVeto = vetoMemoryByTarget[targetKey]

        // Deduplicate by canonical target key unless caller explicitly asks for multiple instances.
        val existingMatch = bubbles[id] ?: if (!allowMultipleInstances) {
            bubbles.values.firstOrNull { it.kind == kind && it.target.canonicalKey() == targetKey }
        } else {
            null
        }
        val effectiveId = existingMatch?.id ?: id

        val currentAgentStaged = if (actor == ActorKind.AI && agentId != null) {
            bubbles.values.count { it.origin.actor == ActorKind.AI && it.origin.creatorAgentId == agentId }
        } else {
            0
        }

        val decision = gatekeeper.evaluateMutation(
            actor = actor,
            profile = profile,
            packageName = target.packageName,
            requestedPresentation = requestedPresentation,
            requestedAutonomyTier = requestedAutonomyTier,
            focusMode = focusMode,
            stylusActive = stylusActive,
            typingActive = typingActive,
            dismissalMemory = existingVeto,
            nowEpochMs = now,
            currentAgentStagedCount = currentAgentStaged,
            isUpdateToExisting = existingMatch != null,
        )

        if (!decision.allowed) {
            auditLog.record(
                timestampEpochMs = now,
                actor = actor,
                agentId = agentId,
                permissionLevel = profile?.permissionLevel,
                method = methodName,
                bubbleId = effectiveId,
                targetSummary = targetKey,
                requestedAutonomyTier = requestedAutonomyTier,
                effectiveAutonomyTier = decision.effectiveAutonomyTier,
                outcome = AuditOutcome.DENIED,
                errorCode = decision.errorCode,
                reason = decision.reason,
            )
            return EngineResult(
                ok = false,
                errorCode = decision.errorCode,
                errorMessage = decision.reason,
                retryAfterMs = decision.retryAfterMs,
            )
        }

        // Human explicit reopen clears previous dismissal veto for this target.
        if (actor == ActorKind.HUMAN) {
            vetoMemoryByTarget.remove(targetKey)
        }

        val finalPresentation = enforceCapacities(decision.effectivePresentation, effectiveId, now)
        val isHibernated = isHibernatedPresentation(finalPresentation)

        val mergedTarget = if (existingMatch != null && kind == BubbleKind.LINK && target.link != null && existingMatch.target.link != null) {
            // Preserve preloaded title/progress/finalUrl if re-staging an already-loading link.
            val prevLink = existingMatch.target.link
            val nextLink = target.link
            target.copy(
                link = prevLink.copy(
                    readerMode = nextLink.readerMode,
                    title = nextLink.title ?: prevLink.title,
                    domain = nextLink.domain ?: prevLink.domain,
                ),
            )
        } else {
            target
        }

        val updated = BubbleState(
            id = effectiveId,
            kind = kind,
            target = mergedTarget,
            label = if (existingMatch != null && label.isBlank()) existingMatch.label else label,
            monochromeIcon = monochromeIcon,
            statusGlyph = if (existingMatch != null && statusGlyph == StatusGlyph.IDLE) existingMatch.statusGlyph else statusGlyph,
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
            dismissalMemory = vetoMemoryByTarget[targetKey] ?: DismissalMemory(),
            microToolSpec = microToolSpec ?: existingMatch?.microToolSpec,
            taskId = existingMatch?.taskId,
            isHibernated = isHibernated,
            createdAtEpochMs = existingMatch?.createdAtEpochMs ?: now,
            updatedAtEpochMs = now,
        )
        bubbles[effectiveId] = updated
        publishSnapshot()

        auditLog.record(
            timestampEpochMs = now,
            actor = actor,
            agentId = agentId,
            permissionLevel = profile?.permissionLevel,
            method = methodName,
            bubbleId = effectiveId,
            targetSummary = targetKey,
            requestedAutonomyTier = requestedAutonomyTier,
            effectiveAutonomyTier = decision.effectiveAutonomyTier,
            outcome = if (decision.warningCode != null) AuditOutcome.DOWNGRADED else AuditOutcome.ALLOWED,
            errorCode = decision.warningCode,
            reason = decision.reason ?: reason,
        )

        if (isExpandedPresentation(finalPresentation) &&
            (existingMatch == null || !isExpandedPresentation(existingMatch.presentation))
        ) {
            emitEvent(
                ReactiveEventType.BUBBLE_EXPANDED,
                ReactiveEventPayload(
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
        requestedAutonomyTier: AutonomyTier = AutonomyTier.SILENT_STAGE,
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
            id = "link-${++idCounter}",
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
        requestedAutonomyTier: AutonomyTier = AutonomyTier.SILENT_STAGE,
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
            id = "conv-${++idCounter}",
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
        monochromeIcon: MonochromeIcon = MonochromeIcon(
            kind = MonochromeIconKind.GLYPH_NAME,
            value = microToolSpec.toolType.name.lowercase(),
        ),
        actor: ActorKind = ActorKind.HUMAN,
        agentId: String? = null,
        reason: String? = null,
        requestedPresentation: PresentationMode = PresentationMode.COLLAPSED_DOCK,
        requestedAutonomyTier: AutonomyTier = AutonomyTier.SILENT_STAGE,
        pinPolicy: PinPolicy = PinPolicy.EPHEMERAL,
        geometry: BubbleGeometry = BubbleGeometry(),
        statusGlyph: StatusGlyph = StatusGlyph.IDLE,
        shortCaption: String? = null,
        allowMultipleInstances: Boolean = false,
    ): EngineResult<BubbleState> {
        val bubbleId = id?.takeIf { it.isNotBlank() } ?: "tool-${++idCounter}"
        return openOrStageBubble(
            id = bubbleId,
            kind = BubbleKind.MICRO_TOOL,
            target = BubbleTarget(
                packageName = "com.daylight.solos.bubbles",
                component = "micro_tool/${microToolSpec.toolType.name.lowercase()}/$bubbleId",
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

        val decision = gatekeeper.evaluateMutation(
            actor = actor,
            profile = profile,
            packageName = existing.target.packageName,
            requestedPresentation = presentation,
            requestedAutonomyTier = effectiveRequestedTier,
            focusMode = focusMode,
            stylusActive = stylusActive,
            typingActive = typingActive,
            dismissalMemory = null, // Bubble is already live in workspace
            nowEpochMs = now,
            isUpdateToExisting = true,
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

        val finalPresentation = enforceCapacities(decision.effectivePresentation, bubbleId, now)
        val wasExpanded = isExpandedPresentation(existing.presentation)
        val nowExpanded = isExpandedPresentation(finalPresentation)

        val updated = existing.copy(
            presentation = finalPresentation,
            geometry = geometry ?: existing.geometry,
            autonomyTier = decision.effectiveAutonomyTier,
            isHibernated = isHibernatedPresentation(finalPresentation),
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
    ): EngineResult<BubbleState> {
        val now = clock()
        val existing = bubbles[bubbleId] ?: return EngineResult(
            ok = false,
            errorCode = ErrorCode.BUBBLE_NOT_FOUND,
            errorMessage = "Bubble '$bubbleId' not found.",
        )

        val profile = agentId?.let { agentProfiles[it] }
        val writeCheck = gatekeeper.evaluateWritePermission(actor, profile, existing.target.packageName)
        if (!writeCheck.allowed) {
            auditLog.record(
                timestampEpochMs = now,
                actor = actor,
                agentId = agentId,
                permissionLevel = profile?.permissionLevel,
                method = "bubbles.update_status",
                bubbleId = bubbleId,
                targetSummary = existing.target.canonicalKey(),
                outcome = AuditOutcome.DENIED,
                errorCode = writeCheck.errorCode,
                reason = writeCheck.reason,
            )
            return EngineResult(
                ok = false,
                errorCode = writeCheck.errorCode,
                errorMessage = writeCheck.reason,
            )
        }

        val updated = existing.copy(
            statusGlyph = statusGlyph,
            shortCaption = shortCaption ?: existing.shortCaption,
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
            reason = reason ?: shortCaption,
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
    ): EngineResult<BubbleState> {
        val now = clock()
        val existing = bubbles[bubbleId] ?: return EngineResult(
            ok = false,
            errorCode = ErrorCode.BUBBLE_NOT_FOUND,
            errorMessage = "Bubble '$bubbleId' not found.",
        )
        val prevLink = existing.target.link ?: return EngineResult(
            ok = false,
            errorCode = ErrorCode.INVALID_ARGUMENT,
            errorMessage = "Bubble '$bubbleId' is not a link bubble.",
        )

        val resolvedFinalUrl = finalUrl ?: prevLink.finalUrl
        val resolvedDomain = domain
            ?: finalUrl?.let { LinkTarget.extractDomain(it) }
            ?: prevLink.domain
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
        )

        val syncedGlyph = when (loadState) {
            LinkLoadState.QUEUED, LinkLoadState.LOADING -> StatusGlyph.LOADING
            LinkLoadState.READY, LinkLoadState.HIBERNATED -> StatusGlyph.IDLE
            LinkLoadState.ERROR -> StatusGlyph.ERROR
        }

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

        return EngineResult(ok = true, value = updated)
    }

    @Synchronized
    fun updatePinPolicy(
        bubbleId: String,
        pinPolicy: PinPolicy,
        actor: ActorKind = ActorKind.HUMAN,
    ): EngineResult<BubbleState> {
        val now = clock()
        val existing = bubbles[bubbleId] ?: return EngineResult(
            ok = false,
            errorCode = ErrorCode.BUBBLE_NOT_FOUND,
            errorMessage = "Bubble '$bubbleId' not found.",
        )
        val updated = existing.copy(
            pinPolicy = pinPolicy,
            updatedAtEpochMs = now,
        )
        bubbles[bubbleId] = updated
        publishSnapshot()

        auditLog.record(
            timestampEpochMs = now,
            actor = actor,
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

    @Synchronized
    fun applyWorkspacePreset(
        presetName: String,
        specs: List<PresetBubbleSpec>,
        actor: ActorKind = ActorKind.HUMAN,
        agentId: String? = null,
        clearExistingAi: Boolean = true,
        requestedAutonomyTier: AutonomyTier = AutonomyTier.SILENT_STAGE,
        reason: String? = null,
    ): EngineResult<PresetApplyResult> {
        val now = clock()
        val profile = agentId?.let { agentProfiles[it] }
        val writeCheck = gatekeeper.evaluateWritePermission(actor, profile)
        if (!writeCheck.allowed) {
            auditLog.record(
                timestampEpochMs = now,
                actor = actor,
                agentId = agentId,
                permissionLevel = profile?.permissionLevel,
                method = "bubbles.apply_workspace_preset",
                targetSummary = presetName,
                outcome = AuditOutcome.DENIED,
                errorCode = writeCheck.errorCode,
                reason = writeCheck.reason,
            )
            return EngineResult(
                ok = false,
                errorCode = writeCheck.errorCode,
                errorMessage = writeCheck.reason,
            )
        }

        val clearedCount = if (clearExistingAi) {
            clearAiStaged(agentId = if (actor == ActorKind.AI) agentId else null, includePinned = false)
        } else {
            0
        }

        val staged = mutableListOf<BubbleState>()
        val downgraded = mutableListOf<BubbleState>()
        val blocked = mutableListOf<PresetBlockedEntry>()

        for (spec in specs) {
            val geom = BubbleGeometry(anchorEdge = spec.anchorEdge ?: AnchorEdge.RIGHT)
            val presetReason = reason ?: "Preset: $presetName"
            val result = when (spec.kind) {
                BubbleKind.APP -> {
                    val pkg = spec.packageName
                    if (pkg.isNullOrBlank()) {
                        EngineResult(false, errorCode = ErrorCode.INVALID_ARGUMENT, errorMessage = "Missing packageName for app preset entry")
                    } else {
                        val lbl = (spec.label ?: pkg.substringAfterLast('.')).take(48)
                        openOrStageBubble(
                            id = "app-${++idCounter}",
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
                            methodName = "bubbles.apply_workspace_preset",
                        )
                    }
                }
                BubbleKind.CONVERSATION -> {
                    val pkg = spec.packageName
                    if (pkg.isNullOrBlank()) {
                        EngineResult(false, errorCode = ErrorCode.INVALID_ARGUMENT, errorMessage = "Missing packageName for conversation preset entry")
                    } else {
                        openConversation(
                            packageName = pkg,
                            shortcutId = spec.shortcutId,
                            locusId = spec.locusId,
                            conversationKey = spec.conversationKey,
                            intentUri = spec.intentUri,
                            label = spec.label,
                            actor = actor,
                            agentId = agentId,
                            reason = presetReason,
                            requestedPresentation = spec.presentation,
                            requestedAutonomyTier = requestedAutonomyTier,
                            pinPolicy = spec.pinPolicy,
                            geometry = geom,
                        )
                    }
                }
                BubbleKind.LINK -> {
                    val url = spec.url
                    if (url.isNullOrBlank()) {
                        EngineResult(false, errorCode = ErrorCode.INVALID_ARGUMENT, errorMessage = "Missing url for link preset entry")
                    } else {
                        openLink(
                            url = url,
                            readerMode = spec.readerMode,
                            label = spec.label,
                            actor = actor,
                            agentId = agentId,
                            reason = presetReason,
                            requestedPresentation = spec.presentation,
                            requestedAutonomyTier = requestedAutonomyTier,
                            anchorEdge = spec.anchorEdge ?: AnchorEdge.RIGHT,
                            pinPolicy = spec.pinPolicy,
                            geometry = geom,
                        )
                    }
                }
                BubbleKind.MICRO_TOOL -> {
                    val toolSpec = spec.microToolSpec
                    if (toolSpec == null) {
                        EngineResult(false, errorCode = ErrorCode.INVALID_ARGUMENT, errorMessage = "Missing microToolSpec for micro_tool preset entry")
                    } else {
                        openMicroTool(
                            microToolSpec = toolSpec,
                            label = spec.label ?: toolSpec.title,
                            actor = actor,
                            agentId = agentId,
                            reason = presetReason,
                            requestedPresentation = spec.presentation,
                            requestedAutonomyTier = requestedAutonomyTier,
                            pinPolicy = spec.pinPolicy,
                            geometry = geom,
                        )
                    }
                }
            }

            if (result.ok && result.value != null) {
                staged.add(result.value)
                if (result.warningCode == ErrorCode.DOWNGRADED_TO_SILENT_STAGE) {
                    downgraded.add(result.value)
                }
            } else {
                val targetSummary = spec.url?.let { "link:${LinkTarget.canonicalizeUrl(it)}" }
                    ?: spec.conversationKey
                    ?: spec.packageName
                    ?: spec.label
                    ?: "unknown"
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

        val summary = PresetApplyResult(
            presetName = presetName,
            staged = staged,
            downgraded = downgraded,
            blocked = blocked,
            clearedCount = clearedCount,
        )

        auditLog.record(
            timestampEpochMs = now,
            actor = actor,
            agentId = agentId,
            permissionLevel = profile?.permissionLevel,
            method = "bubbles.apply_workspace_preset",
            targetSummary = presetName,
            requestedAutonomyTier = requestedAutonomyTier,
            outcome = if (downgraded.isNotEmpty()) AuditOutcome.DOWNGRADED else AuditOutcome.ALLOWED,
            reason = "Preset '$presetName': staged=${staged.size}, downgraded=${downgraded.size}, blocked=${blocked.size}, cleared=$clearedCount",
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
        val profile = agentId?.let { agentProfiles[it] }
        val writeCheck = gatekeeper.evaluateWritePermission(actor, profile)
        if (!writeCheck.allowed) {
            auditLog.record(
                timestampEpochMs = now,
                actor = actor,
                agentId = agentId,
                permissionLevel = profile?.permissionLevel,
                method = "bubbles.dismiss",
                bubbleId = bubbleId,
                outcome = AuditOutcome.DENIED,
                errorCode = writeCheck.errorCode,
                reason = writeCheck.reason,
            )
            return EngineResult(
                ok = false,
                errorCode = writeCheck.errorCode,
                errorMessage = writeCheck.reason,
            )
        }

        val existing = bubbles.remove(bubbleId) ?: return EngineResult(
            ok = false,
            errorCode = ErrorCode.BUBBLE_NOT_FOUND,
            errorMessage = "Bubble '$bubbleId' not found.",
        )

        val targetKey = existing.target.canonicalKey()
        val updatedVeto = if (recordUserVeto || actor == ActorKind.HUMAN) {
            val prev = vetoMemoryByTarget[targetKey] ?: existing.dismissalMemory
            prev.copy(
                dismissCount = prev.dismissCount + 1,
                lastDismissedAtEpochMs = now,
                cooldownUntilEpochMs = now + gatekeeper.defaultVetoCooldownMs,
                suppressedForSession = true,
                lastDismissedBy = actor,
            ).also { vetoMemoryByTarget[targetKey] = it }
        } else {
            existing.dismissalMemory
        }

        val dismissed = existing.copy(
            presentation = PresentationMode.DISMISSED,
            isHibernated = true,
            dismissalMemory = updatedVeto,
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
            targetSummary = targetKey,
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

    @Synchronized
    fun clearAiStaged(agentId: String? = null, includePinned: Boolean = false): Int {
        val toRemove = bubbles.values.filter { b ->
            b.origin.actor == ActorKind.AI &&
                (agentId == null || b.origin.creatorAgentId == agentId) &&
                (includePinned || b.pinPolicy == PinPolicy.EPHEMERAL)
        }.map { it.id }
        toRemove.forEach { bubbles.remove(it) }
        if (toRemove.isNotEmpty()) {
            publishSnapshot()
        }
        auditLog.record(
            timestampEpochMs = clock(),
            actor = ActorKind.HUMAN,
            agentId = agentId,
            method = "bubbles.clear_ai_staged",
            outcome = AuditOutcome.ALLOWED,
            reason = "Cleared ${toRemove.size} AI-staged bubbles.",
        )
        return toRemove.size
    }

    @Synchronized
    fun snapshot(): WorkspaceSnapshot = buildSnapshot()

    private fun enforceCapacities(
        requested: PresentationMode,
        incomingId: String,
        now: Long,
    ): PresentationMode {
        if (requested == PresentationMode.COLLAPSED_DOCK) {
            val currentDocked = bubbles.values.count {
                it.id != incomingId && it.presentation == PresentationMode.COLLAPSED_DOCK
            }
            if (currentDocked >= maxDockedSlots) {
                return PresentationMode.OVERFLOW
            }
            return requested
        }

        if (isExpandedPresentation(requested)) {
            val activeOthers = bubbles.values
                .filter { it.id != incomingId && isExpandedPresentation(it.presentation) }
                .sortedBy { it.updatedAtEpochMs }
            val overflowActiveCount = (activeOthers.size + 1) - maxActiveExpanded
            if (overflowActiveCount > 0) {
                activeOthers.take(overflowActiveCount).forEach { oldest ->
                    val dockedCount = bubbles.values.count {
                        it.id != oldest.id && it.presentation == PresentationMode.COLLAPSED_DOCK
                    }
                    val collapsedMode = if (dockedCount >= maxDockedSlots) {
                        PresentationMode.OVERFLOW
                    } else {
                        PresentationMode.COLLAPSED_DOCK
                    }
                    bubbles[oldest.id] = oldest.copy(
                        presentation = collapsedMode,
                        isHibernated = true,
                        updatedAtEpochMs = now,
                    )
                    emitEvent(
                        ReactiveEventType.BUBBLE_COLLAPSED,
                        ReactiveEventPayload(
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
        return WorkspaceSnapshot(
            foregroundApp = foregroundApp,
            dockedBubbles = all.filter { it.presentation == PresentationMode.COLLAPSED_DOCK },
            activeBubbles = all.filter { isExpandedPresentation(it.presentation) },
            overflowBubbles = all.filter { it.presentation == PresentationMode.OVERFLOW },
            focusMode = focusMode,
            stylusActive = stylusActive,
            typingActive = typingActive,
            orientation = orientation,
            railState = railState,
            viewport = viewport,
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
