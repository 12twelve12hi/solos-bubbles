package com.daylight.solos.bubbles.core.policy

import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.model.AgentPermissionLevel
import com.daylight.solos.bubbles.core.model.AgentPermissionProfile
import com.daylight.solos.bubbles.core.model.AutonomyTier
import com.daylight.solos.bubbles.core.model.DismissalMemory
import com.daylight.solos.bubbles.core.model.ErrorCode
import com.daylight.solos.bubbles.core.model.FocusMode
import com.daylight.solos.bubbles.core.model.PresentationMode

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
 * Enforces Human-AI Co-Agency invariants:
 * - Human and internal System actions bypass AI autonomy restrictions.
 * - Per-agent permission levels (`READ_ONLY`, `STAGE_ONLY`, `FULL_CONTROL`), `allowedPackages`,
 *   and `maxStagedBubbles` bound every AI mutation.
 * - Human Supremacy: `focusMode != OFF`, `stylusActive`, or `typingActive` always downgrade
 *   AI `ACTIVE_PRESENT` or expanded presentation requests to `SILENT_STAGE` + `COLLAPSED_DOCK`
 *   with warning `DOWNGRADED_TO_SILENT_STAGE`.
 * - Dismissal Veto Memory: AI respawn of a user-dismissed target is rejected with
 *   `DISMISSED_BY_USER` + `retryAfterMs` until the cooldown expires or the human explicitly reopens.
 */
class AutonomyGatekeeper(
    val defaultVetoCooldownMs: Long = 30L * 60L * 1000L, // 30 minutes
) {
    fun evaluateWritePermission(
        actor: ActorKind,
        profile: AgentPermissionProfile?,
        packageName: String? = null,
    ): GateDecision {
        if (actor != ActorKind.AI) {
            return GateDecision(
                allowed = true,
                effectivePresentation = PresentationMode.COLLAPSED_DOCK,
                effectiveAutonomyTier = AutonomyTier.SILENT_STAGE,
            )
        }

        val effectiveProfile = profile ?: AgentPermissionProfile(
            agentId = "anonymous",
            permissionLevel = AgentPermissionLevel.STAGE_ONLY,
        )

        if (effectiveProfile.permissionLevel == AgentPermissionLevel.READ_ONLY) {
            return GateDecision(
                allowed = false,
                effectivePresentation = PresentationMode.COLLAPSED_DOCK,
                effectiveAutonomyTier = AutonomyTier.SILENT_STAGE,
                errorCode = ErrorCode.PERMISSION_DENIED,
                reason = "Agent '${effectiveProfile.agentId}' has read_only permission.",
            )
        }

        if (packageName != null &&
            effectiveProfile.allowedPackages.isNotEmpty() &&
            packageName !in effectiveProfile.allowedPackages
        ) {
            return GateDecision(
                allowed = false,
                effectivePresentation = PresentationMode.COLLAPSED_DOCK,
                effectiveAutonomyTier = AutonomyTier.SILENT_STAGE,
                errorCode = ErrorCode.PERMISSION_DENIED,
                reason = "Package '$packageName' is not in allowedPackages for agent '${effectiveProfile.agentId}'.",
            )
        }

        return GateDecision(
            allowed = true,
            effectivePresentation = PresentationMode.COLLAPSED_DOCK,
            effectiveAutonomyTier = AutonomyTier.SILENT_STAGE,
        )
    }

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
    ): GateDecision {
        if (actor != ActorKind.AI) {
            return GateDecision(
                allowed = true,
                effectivePresentation = requestedPresentation,
                effectiveAutonomyTier = requestedAutonomyTier,
            )
        }

        val effectiveProfile = profile ?: AgentPermissionProfile(
            agentId = "anonymous",
            permissionLevel = AgentPermissionLevel.STAGE_ONLY,
        )

        val writeCheck = evaluateWritePermission(actor, effectiveProfile, packageName)
        if (!writeCheck.allowed) {
            return writeCheck
        }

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

        // Per-agent staged bubble quota enforcement (for newly staged bubbles).
        if (!isUpdateToExisting && currentAgentStagedCount >= effectiveProfile.maxStagedBubbles) {
            return GateDecision(
                allowed = false,
                effectivePresentation = PresentationMode.DISMISSED,
                effectiveAutonomyTier = AutonomyTier.SILENT_STAGE,
                errorCode = ErrorCode.CAPACITY_OVERFLOW,
                reason = "Agent '${effectiveProfile.agentId}' reached maxStagedBubbles (${effectiveProfile.maxStagedBubbles}).",
            )
        }

        val wantsExpansion = requestedPresentation == PresentationMode.EXPANDED_FLOATING ||
            requestedPresentation == PresentationMode.EXPANDED_SIDE_SHEET ||
            requestedAutonomyTier == AutonomyTier.ACTIVE_PRESENT

        if (wantsExpansion) {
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
            effectiveAutonomyTier = requestedAutonomyTier,
        )
    }

    fun isVetoActive(memory: DismissalMemory, nowEpochMs: Long): Boolean {
        val cooldownUntil = memory.cooldownUntilEpochMs
        return if (cooldownUntil != null) {
            cooldownUntil > nowEpochMs
        } else {
            memory.suppressedForSession
        }
    }
}
