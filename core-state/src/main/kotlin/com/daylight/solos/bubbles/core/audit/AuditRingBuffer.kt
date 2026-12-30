package com.daylight.solos.bubbles.core.audit

import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.model.AgentPermissionLevel
import com.daylight.solos.bubbles.core.model.AutonomyTier
import com.daylight.solos.bubbles.core.model.ErrorCode
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class AuditOutcome {
    @SerialName("allowed") ALLOWED,
    @SerialName("downgraded") DOWNGRADED,
    @SerialName("denied") DENIED,
    @SerialName("failed") FAILED,
}

@Serializable
data class AuditLogEntry(
    val seq: Long,
    val timestampEpochMs: Long,
    val actor: ActorKind,
    val agentId: String? = null,
    val permissionLevel: AgentPermissionLevel? = null,
    val method: String,
    val bubbleId: String? = null,
    val targetSummary: String? = null,
    val requestedAutonomyTier: AutonomyTier? = null,
    val effectiveAutonomyTier: AutonomyTier? = null,
    val outcome: AuditOutcome,
    val errorCode: ErrorCode? = null,
    val reason: String? = null,
    val latencyMs: Long? = null,
)

/**
 * Thread-safe bounded ring buffer for human-inspectable AI/human bubble actions.
 */
class AuditRingBuffer(
    private val capacity: Int = DEFAULT_CAPACITY,
) {
    init {
        require(capacity > 0) { "capacity must be > 0" }
    }

    private val entries = ArrayDeque<AuditLogEntry>(capacity)
    private var nextSeq: Long = 1L

    @Synchronized
    fun record(
        timestampEpochMs: Long,
        actor: ActorKind,
        agentId: String? = null,
        permissionLevel: AgentPermissionLevel? = null,
        method: String,
        bubbleId: String? = null,
        targetSummary: String? = null,
        requestedAutonomyTier: AutonomyTier? = null,
        effectiveAutonomyTier: AutonomyTier? = null,
        outcome: AuditOutcome,
        errorCode: ErrorCode? = null,
        reason: String? = null,
        latencyMs: Long? = null,
    ): AuditLogEntry {
        val entry = AuditLogEntry(
            seq = nextSeq++,
            timestampEpochMs = timestampEpochMs,
            actor = actor,
            agentId = agentId,
            permissionLevel = permissionLevel,
            method = method,
            bubbleId = bubbleId,
            targetSummary = targetSummary,
            requestedAutonomyTier = requestedAutonomyTier,
            effectiveAutonomyTier = effectiveAutonomyTier,
            outcome = outcome,
            errorCode = errorCode,
            reason = reason,
            latencyMs = latencyMs,
        )
        if (entries.size == capacity) {
            entries.removeFirst()
        }
        entries.addLast(entry)
        return entry
    }

    @Synchronized
    fun query(sinceSeq: Long = 0L, limit: Int = 50): List<AuditLogEntry> {
        val clamped = limit.coerceIn(1, capacity)
        return entries.filter { it.seq > sinceSeq }.takeLast(clamped)
    }

    @Synchronized
    fun size(): Int = entries.size

    companion object {
        const val DEFAULT_CAPACITY: Int = 256
    }
}
