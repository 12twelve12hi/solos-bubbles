package com.daylight.solos.bubbles.core.model

import kotlinx.serialization.Serializable

/**
 * Single authoritative rail layout projection consumed by:
 * - Bubble Rail UI (visible slots + `+N` overflow pill)
 * - Overflow Drawer (all bubbles beyond [maxVisibleSlots])
 * - `Meta+1..5` keyboard shortcut indices
 */
@Serializable
data class RailLayout(
    val visible: List<BubbleState> = emptyList(),
    val overflow: List<BubbleState> = emptyList(),
    val hiddenCount: Int = overflow.size,
    val maxVisibleSlots: Int = DEFAULT_MAX_VISIBLE_SLOTS,
) {
    companion object {
        const val DEFAULT_MAX_VISIBLE_SLOTS: Int = 5
    }
}

/**
 * Computes a deterministic, deduplicated rail layout from [snapshot].
 * Active bubbles appear first so currently expanded surfaces are always addressable,
 * followed by docked bubbles, then overflow bubbles. Any bubble beyond [maxVisibleSlots]
 * is placed in [RailLayout.overflow] and counted in [RailLayout.hiddenCount].
 */
fun computeRailLayout(
    snapshot: WorkspaceSnapshot,
    maxVisibleSlots: Int = RailLayout.DEFAULT_MAX_VISIBLE_SLOTS,
): RailLayout {
    val cap = maxVisibleSlots.coerceAtLeast(1)
    val seen = LinkedHashSet<String>()
    val ordered = buildList {
        for (bubble in snapshot.activeBubbles) {
            if (seen.add(bubble.id)) add(bubble)
        }
        for (bubble in snapshot.dockedBubbles) {
            if (seen.add(bubble.id)) add(bubble)
        }
        for (bubble in snapshot.overflowBubbles) {
            if (seen.add(bubble.id)) add(bubble)
        }
    }
    val visible = ordered.take(cap)
    val overflow = ordered.drop(cap)
    return RailLayout(
        visible = visible,
        overflow = overflow,
        hiddenCount = overflow.size,
        maxVisibleSlots = cap,
    )
}

fun WorkspaceSnapshot.toRailLayout(
    maxVisibleSlots: Int = RailLayout.DEFAULT_MAX_VISIBLE_SLOTS,
): RailLayout = computeRailLayout(this, maxVisibleSlots)
