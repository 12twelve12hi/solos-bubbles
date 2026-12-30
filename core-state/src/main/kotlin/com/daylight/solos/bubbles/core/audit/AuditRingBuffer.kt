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
 * Forward-paginated cursor result from [AuditRingBuffer.list].
 */
@Serializable
data class AuditPage(
    val entries: List<AuditLogEntry> = emptyList(),
    val oldestAvailableSeq: Long? = null,
    val nextCursor: Long = 0L,
    val hasMore: Boolean = false,
    val totalRetained: Int = 0,
)

/**
 * Thread-safe bounded ring buffer for human-inspectable AI/human bubble actions.
 * Supports gap-free forward cursor pagination via [list] and newest-first UI inspection via [latest].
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

    /**
     * Forward cursor pagination: returns up to [limit] oldest entries with `seq > afterSeq`
     * in ascending sequence order, along with [AuditPage.nextCursor] and [AuditPage.hasMore]
     * so callers can page forward without ever skipping retained entries.
     */
    @Synchronized
    fun list(afterSeq: Long = 0L, limit: Int = 50): AuditPage {
        val clamped = limit.coerceIn(1, capacity)
        val matching = entries.filter { it.seq > afterSeq }
        val page = matching.take(clamped)
        val hasMore = matching.size > page.size
        val cursor = page.lastOrNull()?.seq ?: afterSeq
        return AuditPage(
            entries = page,
            oldestAvailableSeq = entries.firstOrNull()?.seq,
            nextCursor = cursor,
            hasMore = hasMore,
            totalRetained = entries.size,
        )
    }

    /**
     * Forward cursor query returning entries with `seq > sinceSeq` in ascending order (`take(limit)`).
     */
    @Synchronized
    fun query(sinceSeq: Long = 0L, limit: Int = 50): List<AuditLogEntry> =
        list(afterSeq = sinceSeq, limit = limit).entries

    /**
     * Returns the newest [limit] retained entries (ascending order; reverse in UI for newest-first display).
     */
    @Synchronized
    fun latest(limit: Int = 50): List<AuditLogEntry> {
        val clamped = limit.coerceIn(1, capacity)
        return entries.takeLast(clamped)
    }

    @Synchronized
    fun exportEntries(): List<AuditLogEntry> = entries.toList()

    @Synchronized
    fun restoreEntries(restored: List<AuditLogEntry>) {
        entries.clear()
        val trimmed = restored.sortedBy { it.seq }.takeLast(capacity)
        entries.addAll(trimmed)
        val maxSeq = trimmed.maxOfOrNull { it.seq } ?: 0L
        if (nextSeq <= maxSeq) {
            nextSeq = maxSeq + 1L
        }
    }

    @Synchronized
    fun size(): Int = entries.size

    companion object {
        const val DEFAULT_CAPACITY: Int = 256
    }
}
