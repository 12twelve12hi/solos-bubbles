package com.daylight.solos.bubbles.core.policy

import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.model.AgentPermissionLevel
import com.daylight.solos.bubbles.core.model.AgentPermissionProfile
import com.daylight.solos.bubbles.core.model.AutonomyTier
import com.daylight.solos.bubbles.core.model.BubbleOrigin
import com.daylight.solos.bubbles.core.model.DismissalMemory
import com.daylight.solos.bubbles.core.model.ErrorCode
import com.daylight.solos.bubbles.core.model.FocusMode
import com.daylight.solos.bubbles.core.model.PresentationMode

enum class ControlPlaneOperation {
    READ_WORKSPACE,
    LIST_TARGETS,
    READ_AUDIT_LOG,
    OPEN_OR_STAGE_BUBBLE,
    SET_PRESENTATION,
    UPDATE_STATUS,
    UPDATE_LINK_STATE,
    UPDATE_PIN_POLICY,
    DISMISS_BUBBLE,
    CLEAR_AI_STAGED,
    APPLY_WORKSPACE_PRESET,
    SET_FOCUS_MODE,
    SET_AGENT_PERMISSION,
}

data class CallerPrincipal(
    val actor: ActorKind,
    val agentId: String? = null,
)

data class GateDecision(
    val allowed: Boolean,
    val effectivePresentation: PresentationMode,
    val effectiveAutonomyTier: AutonomyTier,
    val warningCode: ErrorCode? = null,
    val errorCode: ErrorCode? = null,
    val reason: String? = null,
    val retryAfterMs: Long? = null,
)

/**
 * Centralized Human-AI Co-Agency Policy & Permission Matrix.
 *
 * Enforces `operation × principal(actor, agentId) × owner × quota` invariants across EVERY mutation:
 * - Human and System callers bypass AI restrictions.
 * - Anonymous / null / blank `agentId` under `ActorKind.AI` is DENIED (`PERMISSION_DENIED`) for all mutations.
 * - `READ_ONLY` agents are denied all mutations.
 * - `STAGE_ONLY` agents may only stage collapsed bubbles within `allowedPackages` & `maxStagedBubbles`,
 *   and may update/dismiss/clear ONLY their own ephemeral/staged bubbles; they CANNOT mutate bubbles owned
 *   by `HUMAN` or another agent, CANNOT expand via `set_presentation`, CANNOT clear other agents or pinned bubbles,
 *   and CANNOT apply destructive or expanding presets.
 * - `FULL_CONTROL` agents may mutate existing bubbles, request `active_present` (when `allowActivePresent = true`),
 *   and apply destructive/expanding workspace presets (still bounded by `allowedPackages`, quota, human veto memory,
 *   and Human Supremacy focus/stylus/typing guardrails).
 * - Only `HUMAN` and `SYSTEM` may modify `focusMode` or `AgentPermissionProfile`.
 */
class AutonomyGatekeeper(
    val defaultVetoCooldownMs: Long = 30L * 60L * 1000L, // 30 minutes
) {
    fun evaluateOperation(
        operation: ControlPlaneOperation,
        principal: CallerPrincipal,
        profile: AgentPermissionProfile?,
        existingOwner: BubbleOrigin? = null,
        packageName: String? = null,
        requestedPresentation: PresentationMode = PresentationMode.COLLAPSED_DOCK,
        requestedAutonomyTier: AutonomyTier = AutonomyTier.SILENT_STAGE,
        focusMode: FocusMode = FocusMode.OFF,
        stylusActive: Boolean = false,
        typingActive: Boolean = false,
        dismissalMemory: DismissalMemory? = null,
        nowEpochMs: Long = 0L,
        currentAgentStagedCount: Int = 0,
        isUpdateToExisting: Boolean = false,
        targetAgentIdForClear: String? = null,
        includePinnedForClear: Boolean = false,
        presetClearsExistingAi: Boolean = false,
        presetRequestsExpansion: Boolean = false,
        presetChangesEnvironment: Boolean = false,
        globalAutonomyCap: AutonomyTier? = null,
    ): GateDecision {
        // 1. Human & System callers are authoritative.
        if (principal.actor != ActorKind.AI) {
            return GateDecision(
                allowed = true,
                effectivePresentation = requestedPresentation,
                effectiveAutonomyTier = requestedAutonomyTier,
            )
        }

        // 2. Read-only operations are permitted for AI callers (privacy projection is applied at read boundary).
        if (operation == ControlPlaneOperation.READ_WORKSPACE ||
            operation == ControlPlaneOperation.LIST_TARGETS ||
            operation == ControlPlaneOperation.READ_AUDIT_LOG
        ) {
            return GateDecision(
                allowed = true,
                effectivePresentation = requestedPresentation,
                effectiveAutonomyTier = requestedAutonomyTier,
            )
        }

        // 3. Human/System-only administrative mutations are unconditionally denied for AI.
        if (operation == ControlPlaneOperation.SET_FOCUS_MODE ||
            operation == ControlPlaneOperation.SET_AGENT_PERMISSION
        ) {
            return deny(
                ErrorCode.PERMISSION_DENIED,
                "Operation $operation is restricted to human or system callers.",
            )
        }

        // 4. Reject anonymous / missing / blank agentId on EVERY AI mutation (never grant quota count 0).
        val agentId = principal.agentId?.trim()
        if (agentId.isNullOrEmpty()) {
            return deny(
                ErrorCode.PERMISSION_DENIED,
                "AI caller must provide a non-empty agentId for $operation.",
            )
        }

        val effectiveProfile = profile ?: AgentPermissionProfile(
            agentId = agentId,
            permissionLevel = AgentPermissionLevel.STAGE_ONLY,
        )

        // 5. READ_ONLY agents cannot perform any mutation.
        if (effectiveProfile.permissionLevel == AgentPermissionLevel.READ_ONLY) {
            return deny(
                ErrorCode.PERMISSION_DENIED,
                "Agent '$agentId' has read_only permission and cannot perform $operation.",
            )
        }

        // 6. Package allowlist check (when applicable).
        if (packageName != null &&
            effectiveProfile.allowedPackages.isNotEmpty() &&
            packageName !in effectiveProfile.allowedPackages
        ) {
            return deny(
                ErrorCode.PERMISSION_DENIED,
                "Package '$packageName' is not in allowedPackages for agent '$agentId'.",
            )
        }

        // 7. Ownership check for mutations against an existing bubble.
        val isOwnedByCaller = existingOwner != null &&
            existingOwner.actor == ActorKind.AI &&
            existingOwner.creatorAgentId == agentId

        if (existingOwner != null && !isOwnedByCaller &&
            effectiveProfile.permissionLevel != AgentPermissionLevel.FULL_CONTROL
        ) {
            return deny(
                ErrorCode.PERMISSION_DENIED,
                "Agent '$agentId' (${effectiveProfile.permissionLevel}) cannot mutate bubble owned by " +
                    "${existingOwner.actor}${existingOwner.creatorAgentId?.let { ":$it" } ?: ""}.",
            )
        }

        // 8. Operation-specific capability matrix checks.
        when (operation) {
            ControlPlaneOperation.UPDATE_PIN_POLICY -> {
                if (effectiveProfile.permissionLevel != AgentPermissionLevel.FULL_CONTROL) {
                    return deny(
                        ErrorCode.PERMISSION_DENIED,
                        "Agent '$agentId' requires full_control to modify pinPolicy.",
                    )
                }
                return allow(requestedPresentation, requestedAutonomyTier)
            }

            ControlPlaneOperation.CLEAR_AI_STAGED -> {
                if (effectiveProfile.permissionLevel == AgentPermissionLevel.STAGE_ONLY) {
                    if (includePinnedForClear) {
                        return deny(
                            ErrorCode.PERMISSION_DENIED,
                            "Agent '$agentId' (stage_only) cannot clear pinned bubbles.",
                        )
                    }
                    if (targetAgentIdForClear == null || targetAgentIdForClear != agentId) {
                        return deny(
                            ErrorCode.PERMISSION_DENIED,
                            "Agent '$agentId' (stage_only) may only clear its own ephemeral bubbles.",
                        )
                    }
                }
                return allow(requestedPresentation, requestedAutonomyTier)
            }

            ControlPlaneOperation.APPLY_WORKSPACE_PRESET -> {
                if (presetChangesEnvironment) {
                    return deny(
                        ErrorCode.PERMISSION_DENIED,
                        "AI agents cannot apply presets that modify focusMode or rail environment.",
                    )
                }
                if (effectiveProfile.permissionLevel != AgentPermissionLevel.FULL_CONTROL) {
                    if (presetClearsExistingAi || presetRequestsExpansion ||
                        requestedAutonomyTier == AutonomyTier.ACTIVE_PRESENT
                    ) {
                        return deny(
                            ErrorCode.PERMISSION_DENIED,
                            "Agent '$agentId' requires full_control for destructive or expanding workspace presets.",
                        )
                    }
                }
                return allow(requestedPresentation, requestedAutonomyTier)
            }

            ControlPlaneOperation.UPDATE_STATUS,
            ControlPlaneOperation.UPDATE_LINK_STATE,
            ControlPlaneOperation.DISMISS_BUBBLE -> {
                return allow(requestedPresentation, requestedAutonomyTier)
            }

            ControlPlaneOperation.SET_PRESENTATION -> {
                val wantsExpansion = isExpandedPresentation(requestedPresentation)
                if (wantsExpansion && effectiveProfile.permissionLevel != AgentPermissionLevel.FULL_CONTROL) {
                    return deny(
                        ErrorCode.PERMISSION_DENIED,
                        "Agent '$agentId' (${effectiveProfile.permissionLevel}) cannot expand bubbles via set_presentation.",
                    )
                }
                return evaluatePresentationAndGuardrails(
                    effectiveProfile = effectiveProfile,
                    requestedPresentation = requestedPresentation,
                    requestedAutonomyTier = requestedAutonomyTier,
                    focusMode = focusMode,
                    stylusActive = stylusActive,
                    typingActive = typingActive,
                    globalAutonomyCap = globalAutonomyCap,
                )
            }

            ControlPlaneOperation.OPEN_OR_STAGE_BUBBLE -> {
                // Human veto check: never re-pop a target the human explicitly dismissed until cooldown
                // expires or the human explicitly reopens it.
                if (dismissalMemory != null && isVetoActive(dismissalMemory, nowEpochMs)) {
                    val cooldownUntil = dismissalMemory.cooldownUntilEpochMs
                    val retryAfter = cooldownUntil?.let { (it - nowEpochMs).coerceAtLeast(1L) }
                    return GateDecision(
                        allowed = false,
                        effectivePresentation = PresentationMode.DISMISSED,
                        effectiveAutonomyTier = AutonomyTier.SILENT_STAGE,
                        errorCode = ErrorCode.DISMISSED_BY_USER,
                        reason = "Target was dismissed by the human; respecting user veto.",
                        retryAfterMs = retryAfter,
                    )
                }

                // Per-agent staged bubble quota enforcement for newly created bubbles (or ownership transfer).
                val countsAgainstQuota = !isUpdateToExisting || !isOwnedByCaller
                if (countsAgainstQuota && currentAgentStagedCount >= effectiveProfile.maxStagedBubbles) {
                    return GateDecision(
                        allowed = false,
                        effectivePresentation = PresentationMode.DISMISSED,
                        effectiveAutonomyTier = AutonomyTier.SILENT_STAGE,
                        errorCode = ErrorCode.CAPACITY_OVERFLOW,
                        reason = "Agent '$agentId' reached maxStagedBubbles (${effectiveProfile.maxStagedBubbles}).",
                    )
                }

                return evaluatePresentationAndGuardrails(
                    effectiveProfile = effectiveProfile,
                    requestedPresentation = requestedPresentation,
                    requestedAutonomyTier = requestedAutonomyTier,
                    focusMode = focusMode,
                    stylusActive = stylusActive,
                    typingActive = typingActive,
                    globalAutonomyCap = globalAutonomyCap,
                )
            }

            ControlPlaneOperation.READ_WORKSPACE,
            ControlPlaneOperation.LIST_TARGETS,
            ControlPlaneOperation.READ_AUDIT_LOG,
            ControlPlaneOperation.SET_FOCUS_MODE,
            ControlPlaneOperation.SET_AGENT_PERMISSION -> {
                return allow(requestedPresentation, requestedAutonomyTier)
            }
        }
    }

    private fun evaluatePresentationAndGuardrails(
        effectiveProfile: AgentPermissionProfile,
        requestedPresentation: PresentationMode,
        requestedAutonomyTier: AutonomyTier,
        focusMode: FocusMode,
        stylusActive: Boolean,
        typingActive: Boolean,
        globalAutonomyCap: AutonomyTier?,
    ): GateDecision {
        // Apply global autonomy cap if configured (e.g. Console sets global cap to SILENT_STAGE).
        val cappedTier = if (globalAutonomyCap != null && requestedAutonomyTier.ordinal > globalAutonomyCap.ordinal) {
            globalAutonomyCap
        } else {
            requestedAutonomyTier
        }
        val wasGloballyCapped = cappedTier != requestedAutonomyTier

        val wantsExpansion = isExpandedPresentation(requestedPresentation) ||
            requestedAutonomyTier == AutonomyTier.ACTIVE_PRESENT

        if (wantsExpansion) {
            if (wasGloballyCapped && cappedTier != AutonomyTier.ACTIVE_PRESENT) {
                return GateDecision(
                    allowed = true,
                    effectivePresentation = PresentationMode.COLLAPSED_DOCK,
                    effectiveAutonomyTier = cappedTier,
                    warningCode = ErrorCode.DOWNGRADED_TO_SILENT_STAGE,
                    reason = "Global autonomy cap ($globalAutonomyCap) downgraded active_present to $cappedTier.",
                )
            }
            val canPresent = effectiveProfile.permissionLevel == AgentPermissionLevel.FULL_CONTROL &&
                effectiveProfile.allowActivePresent
            if (!canPresent) {
                return GateDecision(
                    allowed = true,
                    effectivePresentation = PresentationMode.COLLAPSED_DOCK,
                    effectiveAutonomyTier = AutonomyTier.SILENT_STAGE,
                    warningCode = ErrorCode.DOWNGRADED_TO_SILENT_STAGE,
                    reason = "Agent lacks active_present permission; staged silently on rail.",
                )
            }
            if (focusMode != FocusMode.OFF) {
                return GateDecision(
                    allowed = true,
                    effectivePresentation = PresentationMode.COLLAPSED_DOCK,
                    effectiveAutonomyTier = AutonomyTier.SILENT_STAGE,
                    warningCode = ErrorCode.DOWNGRADED_TO_SILENT_STAGE,
                    reason = "Focus mode ($focusMode) active; downgraded active_present to silent_stage.",
                )
            }
            if (stylusActive || typingActive) {
                return GateDecision(
                    allowed = true,
                    effectivePresentation = PresentationMode.COLLAPSED_DOCK,
                    effectiveAutonomyTier = AutonomyTier.SILENT_STAGE,
                    warningCode = ErrorCode.DOWNGRADED_TO_SILENT_STAGE,
                    reason = "Human is actively inking or typing; downgraded active_present to silent_stage.",
                )
            }
        }

        return GateDecision(
            allowed = true,
            effectivePresentation = requestedPresentation,
            effectiveAutonomyTier = cappedTier,
            warningCode = if (wasGloballyCapped) ErrorCode.DOWNGRADED_TO_SILENT_STAGE else null,
            reason = if (wasGloballyCapped) "Global autonomy cap ($globalAutonomyCap) applied." else null,
        )
    }

    /** Backwards-compatible helper delegating to [evaluateOperation]. */
    fun evaluateWritePermission(
        actor: ActorKind,
        profile: AgentPermissionProfile?,
        packageName: String? = null,
        agentId: String? = profile?.agentId,
        existingOwner: BubbleOrigin? = null,
    ): GateDecision = evaluateOperation(
        operation = ControlPlaneOperation.UPDATE_STATUS,
        principal = CallerPrincipal(actor, agentId),
        profile = profile,
        existingOwner = existingOwner,
        packageName = packageName,
    )

    /** Backwards-compatible helper delegating to [evaluateOperation]. */
    fun evaluateMutation(
        actor: ActorKind,
        profile: AgentPermissionProfile?,
        packageName: String?,
        requestedPresentation: PresentationMode,
        requestedAutonomyTier: AutonomyTier,
        focusMode: FocusMode,
        stylusActive: Boolean,
        typingActive: Boolean,
        dismissalMemory: DismissalMemory?,
        nowEpochMs: Long,
        currentAgentStagedCount: Int = 0,
        isUpdateToExisting: Boolean = false,
        agentId: String? = profile?.agentId,
        existingOwner: BubbleOrigin? = null,
        globalAutonomyCap: AutonomyTier? = null,
    ): GateDecision = evaluateOperation(
        operation = ControlPlaneOperation.OPEN_OR_STAGE_BUBBLE,
        principal = CallerPrincipal(actor, agentId),
        profile = profile,
        existingOwner = existingOwner,
        packageName = packageName,
        requestedPresentation = requestedPresentation,
        requestedAutonomyTier = requestedAutonomyTier,
        focusMode = focusMode,
        stylusActive = stylusActive,
        typingActive = typingActive,
        dismissalMemory = dismissalMemory,
        nowEpochMs = nowEpochMs,
        currentAgentStagedCount = currentAgentStagedCount,
        isUpdateToExisting = isUpdateToExisting,
        globalAutonomyCap = globalAutonomyCap,
    )

    fun isVetoActive(memory: DismissalMemory, nowEpochMs: Long): Boolean {
        val cooldownUntil = memory.cooldownUntilEpochMs
        return if (cooldownUntil != null) {
            cooldownUntil > nowEpochMs
        } else {
            memory.suppressedForSession
        }
    }

    private fun isExpandedPresentation(mode: PresentationMode): Boolean =
        mode == PresentationMode.EXPANDED_FLOATING || mode == PresentationMode.EXPANDED_SIDE_SHEET

    private fun allow(
        presentation: PresentationMode,
        autonomyTier: AutonomyTier,
    ): GateDecision = GateDecision(
        allowed = true,
        effectivePresentation = presentation,
        effectiveAutonomyTier = autonomyTier,
    )

    private fun deny(errorCode: ErrorCode, reason: String): GateDecision = GateDecision(
        allowed = false,
        effectivePresentation = PresentationMode.COLLAPSED_DOCK,
        effectiveAutonomyTier = AutonomyTier.SILENT_STAGE,
        errorCode = errorCode,
        reason = reason,
    )
}
