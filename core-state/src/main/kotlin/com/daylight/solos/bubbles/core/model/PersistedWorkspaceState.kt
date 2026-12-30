package com.daylight.solos.bubbles.core.model

import com.daylight.solos.bubbles.core.audit.AuditLogEntry
import kotlinx.serialization.Serializable

/**
 * Durable user & co-agency workspace preferences persisted across process death.
 */
@Serializable
data class WorkspacePreferences(
    val defaultAutonomyTier: AutonomyTier = AutonomyTier.SILENT_STAGE,
    val globalAutonomyCap: AutonomyTier? = null,
    val strictPrivacy: Boolean = true,
    val railAnchorEdge: AnchorEdge = AnchorEdge.RIGHT,
    val autoTuckRail: Boolean = true,
    val highContrast: Boolean = false,
)

/**
 * Versioned durable state snapshot exported by [com.daylight.solos.bubbles.core.engine.BubbleStateEngine.exportPersistedState]
 * and rehydrated by [com.daylight.solos.bubbles.core.engine.BubbleStateEngine.restorePersistedState].
 *
 * Explicitly classifies durable vs transient state:
 * - Durable: persistent pinned bubbles (with transient taskId stripped & hibernated), agent permission profiles,
 *   active veto memory, focus mode, default autonomy tier, strict privacy, rail edge/auto-tuck/high-contrast prefs,
 *   and bounded audit log entries.
 * - Transient (excluded): ephemeral/session bubbles, active Android taskIds, live stylus/typing flags, viewport metrics.
 */
@Serializable
data class PersistedWorkspaceState(
    val schemaVersion: Int = CURRENT_SCHEMA_VERSION,
    val persistentBubbles: List<BubbleState> = emptyList(),
    val agentProfiles: List<AgentPermissionProfile> = emptyList(),
    val vetoMemoryByTarget: Map<String, DismissalMemory> = emptyMap(),
    val focusMode: FocusMode = FocusMode.OFF,
    val defaultAutonomyTier: AutonomyTier = AutonomyTier.SILENT_STAGE,
    val globalAutonomyCap: AutonomyTier? = null,
    val strictPrivacy: Boolean = true,
    val railAnchorEdge: AnchorEdge = AnchorEdge.RIGHT,
    val autoTuckRail: Boolean = true,
    val highContrast: Boolean = false,
    val auditEntries: List<AuditLogEntry> = emptyList(),
    val savedAtEpochMs: Long = 0L,
) {
    companion object {
        const val CURRENT_SCHEMA_VERSION: Int = 1
    }
}
