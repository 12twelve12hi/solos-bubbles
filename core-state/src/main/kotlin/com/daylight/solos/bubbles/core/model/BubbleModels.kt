package com.daylight.solos.bubbles.core.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class BubbleKind {
    @SerialName("app") APP,
    @SerialName("conversation") CONVERSATION,
    @SerialName("link") LINK,
    @SerialName("micro_tool") MICRO_TOOL,
}

@Serializable
enum class LinkLoadState {
    @SerialName("queued") QUEUED,
    @SerialName("loading") LOADING,
    @SerialName("ready") READY,
    @SerialName("hibernated") HIBERNATED,
    @SerialName("error") ERROR,
}

@Serializable
enum class StatusGlyph {
    @SerialName("idle") IDLE,
    @SerialName("loading") LOADING,
    @SerialName("running") RUNNING,
    @SerialName("needs_human") NEEDS_HUMAN,
    @SerialName("unread_count") UNREAD_COUNT,
    @SerialName("done") DONE,
    @SerialName("error") ERROR,
}

@Serializable
enum class PresentationMode {
    @SerialName("collapsed_dock") COLLAPSED_DOCK,
    @SerialName("expanded_floating") EXPANDED_FLOATING,
    @SerialName("expanded_side_sheet") EXPANDED_SIDE_SHEET,
    @SerialName("overflow") OVERFLOW,
    @SerialName("dismissed") DISMISSED,
}

@Serializable
enum class AnchorEdge {
    @SerialName("left") LEFT,
    @SerialName("right") RIGHT,
}

@Serializable
enum class ActorKind {
    @SerialName("human") HUMAN,
    @SerialName("ai") AI,
    @SerialName("system") SYSTEM,
}

@Serializable
enum class PinPolicy {
    @SerialName("ephemeral") EPHEMERAL,
    @SerialName("session_pinned") SESSION_PINNED,
    @SerialName("persistent") PERSISTENT,
}

@Serializable
enum class AutonomyTier {
    @SerialName("silent_stage") SILENT_STAGE,
    @SerialName("subtle_nudge") SUBTLE_NUDGE,
    @SerialName("active_present") ACTIVE_PRESENT,
}

@Serializable
enum class FocusMode {
    @SerialName("off") OFF,
    @SerialName("reading") READING,
    @SerialName("writing") WRITING,
    @SerialName("dnd") DND,
}

@Serializable
enum class Orientation {
    @SerialName("portrait") PORTRAIT,
    @SerialName("landscape") LANDSCAPE,
}

@Serializable
enum class RailState {
    @SerialName("expanded_pill") EXPANDED_PILL,
    @SerialName("auto_tucked_tab") AUTO_TUCKED_TAB,
    @SerialName("hidden") HIDDEN,
}

@Serializable
enum class AgentPermissionLevel {
    @SerialName("read_only") READ_ONLY,
    @SerialName("stage_only") STAGE_ONLY,
    @SerialName("full_control") FULL_CONTROL,
}

@Serializable
enum class ErrorCode {
    @SerialName("DISMISSED_BY_USER") DISMISSED_BY_USER,
    @SerialName("PERMISSION_DENIED") PERMISSION_DENIED,
    @SerialName("DOWNGRADED_TO_SILENT_STAGE") DOWNGRADED_TO_SILENT_STAGE,
    @SerialName("FOCUS_MODE_BLOCKED") FOCUS_MODE_BLOCKED,
    @SerialName("INPUT_ACTIVE_DEFERRED") INPUT_ACTIVE_DEFERRED,
    @SerialName("RATE_LIMITED") RATE_LIMITED,
    @SerialName("TARGET_NOT_FOUND") TARGET_NOT_FOUND,
    @SerialName("TARGET_NOT_RESIZABLE_FALLBACK") TARGET_NOT_RESIZABLE_FALLBACK,
    @SerialName("BUBBLE_NOT_FOUND") BUBBLE_NOT_FOUND,
    @SerialName("CAPACITY_OVERFLOW") CAPACITY_OVERFLOW,
    @SerialName("INVALID_ARGUMENT") INVALID_ARGUMENT,
    @SerialName("INTERNAL_ERROR") INTERNAL_ERROR,
}

@Serializable
data class LinkTarget(
    val url: String,
    val finalUrl: String? = null,
    val title: String? = null,
    val domain: String? = null,
    val readerMode: Boolean = true,
    val loadState: LinkLoadState = LinkLoadState.QUEUED,
    val loadProgress: Int? = null,
    val readingTimeMin: Int? = null,
) {
    /** Canonical URL key (strips fragment and common tracking parameters) for dedupe & veto memory. */
    fun canonicalUrlKey(): String = canonicalizeUrl(finalUrl ?: url)

    companion object {
        private val TRACKING_KEYS = setOf(
            "fbclid",
            "gclid",
            "dclid",
            "msclkid",
            "mc_cid",
            "mc_eid",
            "ref",
            "ref_src",
            "igshid",
            "si",
        )

        fun canonicalizeUrl(rawUrl: String): String {
            val raw = rawUrl.trim()
            val noFragment = raw.substringBefore('#')
            val base = noFragment.substringBefore('?')
            val query = noFragment.substringAfter('?', missingDelimiterValue = "")
            val normalizedBase = base.trimEnd('/').lowercase()
            if (query.isEmpty()) return normalizedBase
            val keptParams = query.split('&')
                .filter { param ->
                    val k = param.substringBefore('=').lowercase()
                    k.isNotEmpty() && !k.startsWith("utm_") && k !in TRACKING_KEYS
                }
                .sorted()
                .joinToString("&")
            return if (keptParams.isEmpty()) normalizedBase else "$normalizedBase?$keptParams"
        }

        fun extractDomain(rawUrl: String): String {
            val withoutScheme = rawUrl.trim()
                .substringAfter("://", missingDelimiterValue = rawUrl.trim())
            val hostPort = withoutScheme.substringBefore('/').substringBefore('?').substringBefore('#')
            return hostPort.substringBefore(':').removePrefix("www.").lowercase()
        }
    }
}

@Serializable
data class BubbleTarget(
    val packageName: String = "com.daylight.solos.bubbles",
    val component: String? = null,
    val intentUri: String? = null,
    val shortcutId: String? = null,
    val locusId: String? = null,
    val conversationKey: String? = null,
    val link: LinkTarget? = null,
) {
    /** Stable key used for deduplication and user-dismissal veto memory. */
    fun canonicalKey(): String = buildString {
        if (link != null) {
            append("link:").append(link.canonicalUrlKey())
            return@buildString
        }
        append(packageName)
        if (!conversationKey.isNullOrBlank()) {
            append(":conv:").append(conversationKey)
        } else if (!shortcutId.isNullOrBlank()) {
            append(":sc:").append(shortcutId)
        } else if (!locusId.isNullOrBlank()) {
            append(":locus:").append(locusId)
        } else if (!component.isNullOrBlank()) {
            append(":cmp:").append(component)
        }
    }
}

@Serializable
enum class MonochromeIconKind {
    @SerialName("glyph_name") GLYPH_NAME,
    @SerialName("app_monochrome") APP_MONOCHROME,
    @SerialName("initials") INITIALS,
    @SerialName("svg_path") SVG_PATH,
}

@Serializable
enum class BadgePattern {
    @SerialName("none") NONE,
    @SerialName("solid_dot") SOLID_DOT,
    @SerialName("ring") RING,
    @SerialName("diagonal_hatch") DIAGONAL_HATCH,
    @SerialName("check") CHECK,
}

@Serializable
data class MonochromeIcon(
    val kind: MonochromeIconKind = MonochromeIconKind.APP_MONOCHROME,
    val value: String,
    val badgePattern: BadgePattern = BadgePattern.NONE,
)

@Serializable
data class BubbleGeometry(
    val anchorEdge: AnchorEdge = AnchorEdge.RIGHT,
    val widthDp: Int = 420,
    val heightDp: Int = 540,
    val offsetY: Int = 96,
)

@Serializable
data class BubbleOrigin(
    val actor: ActorKind,
    val creatorAgentId: String? = null,
    val reason: String? = null,
)

@Serializable
data class DismissalMemory(
    val dismissCount: Int = 0,
    val lastDismissedAtEpochMs: Long? = null,
    val cooldownUntilEpochMs: Long? = null,
    val suppressedForSession: Boolean = false,
    val lastDismissedBy: ActorKind? = null,
)

@Serializable
enum class MicroToolType {
    @SerialName("timer") TIMER,
    @SerialName("scratchpad") SCRATCHPAD,
    @SerialName("checklist") CHECKLIST,
    @SerialName("agent_progress") AGENT_PROGRESS,
    @SerialName("quick_capture") QUICK_CAPTURE,
    @SerialName("custom_card") CUSTOM_CARD,
}

@Serializable
enum class MicroToolActionStyle {
    @SerialName("primary_ink") PRIMARY_INK,
    @SerialName("secondary_outline") SECONDARY_OUTLINE,
    @SerialName("destructive_outline") DESTRUCTIVE_OUTLINE,
}

@Serializable
data class MicroToolAction(
    val id: String,
    val label: String,
    val style: MicroToolActionStyle = MicroToolActionStyle.SECONDARY_OUTLINE,
)

@Serializable
data class ChecklistItem(
    val id: String,
    val text: String,
    val checked: Boolean = false,
)

@Serializable
data class MicroToolSpec(
    val toolType: MicroToolType,
    val title: String,
    val body: String? = null,
    val progressFraction: Double? = null,
    val checklistItems: List<ChecklistItem> = emptyList(),
    val actions: List<MicroToolAction> = emptyList(),
)

@Serializable
data class BubbleState(
    val id: String,
    val kind: BubbleKind,
    val target: BubbleTarget,
    val label: String,
    val monochromeIcon: MonochromeIcon,
    val statusGlyph: StatusGlyph = StatusGlyph.IDLE,
    val unreadCount: Int = 0,
    val shortCaption: String? = null,
    val presentation: PresentationMode = PresentationMode.COLLAPSED_DOCK,
    val geometry: BubbleGeometry = BubbleGeometry(),
    val origin: BubbleOrigin,
    val pinPolicy: PinPolicy = PinPolicy.EPHEMERAL,
    val autonomyTier: AutonomyTier = AutonomyTier.SILENT_STAGE,
    val dismissalMemory: DismissalMemory = DismissalMemory(),
    val microToolSpec: MicroToolSpec? = null,
    val taskId: Int? = null,
    val isHibernated: Boolean = true,
    val createdAtEpochMs: Long = 0L,
    val updatedAtEpochMs: Long = 0L,
)

@Serializable
data class AvailableTarget(
    val kind: BubbleKind,
    val packageName: String,
    val label: String,
    val component: String? = null,
    val intentUri: String? = null,
    val shortcutId: String? = null,
    val locusId: String? = null,
    val conversationKey: String? = null,
    val url: String? = null,
    val isResizable: Boolean = true,
    val source: String = "installed_app",
    val subtitle: String? = null,
    val unreadCount: Int = 0,
)

@Serializable
data class PresetBubbleSpec(
    val kind: BubbleKind,
    val packageName: String? = null,
    val component: String? = null,
    val intentUri: String? = null,
    val shortcutId: String? = null,
    val locusId: String? = null,
    val conversationKey: String? = null,
    val url: String? = null,
    val readerMode: Boolean = true,
    val label: String? = null,
    val presentation: PresentationMode = PresentationMode.COLLAPSED_DOCK,
    val anchorEdge: AnchorEdge? = null,
    val pinPolicy: PinPolicy = PinPolicy.SESSION_PINNED,
    val microToolSpec: MicroToolSpec? = null,
)

@Serializable
data class PresetBlockedEntry(
    val targetKey: String,
    val errorCode: ErrorCode,
    val reason: String? = null,
    val retryAfterMs: Long? = null,
)

@Serializable
data class PresetApplyResult(
    val presetName: String,
    val staged: List<BubbleState> = emptyList(),
    val downgraded: List<BubbleState> = emptyList(),
    val blocked: List<PresetBlockedEntry> = emptyList(),
    val clearedCount: Int = 0,
)

@Serializable
data class ForegroundAppMetadata(
    val packageName: String,
    val appLabel: String? = null,
    val activityClass: String? = null,
    val category: String? = null,
    val isPrivacyFiltered: Boolean = true,
)

@Serializable
data class ViewportMetrics(
    val widthDp: Int,
    val heightDp: Int,
    val activeWidthPx: Int,
    val activeHeightPx: Int,
    val density: Float,
)

@Serializable
data class WorkspaceSnapshot(
    val foregroundApp: ForegroundAppMetadata? = null,
    val dockedBubbles: List<BubbleState> = emptyList(),
    val activeBubbles: List<BubbleState> = emptyList(),
    val overflowBubbles: List<BubbleState> = emptyList(),
    val focusMode: FocusMode = FocusMode.OFF,
    val stylusActive: Boolean = false,
    val typingActive: Boolean = false,
    val orientation: Orientation = Orientation.PORTRAIT,
    val railState: RailState = RailState.AUTO_TUCKED_TAB,
    val viewport: ViewportMetrics? = null,
    val timestampEpochMs: Long = 0L,
)

@Serializable
data class AgentPermissionProfile(
    val agentId: String,
    val displayName: String = agentId,
    val permissionLevel: AgentPermissionLevel = AgentPermissionLevel.STAGE_ONLY,
    val allowedPackages: List<String> = emptyList(),
    val maxStagedBubbles: Int = 3,
    val allowActivePresent: Boolean = false,
)

@Serializable
enum class ReactiveEventType {
    @SerialName("bubble_expanded") BUBBLE_EXPANDED,
    @SerialName("bubble_collapsed") BUBBLE_COLLAPSED,
    @SerialName("bubble_pinned") BUBBLE_PINNED,
    @SerialName("bubble_dismissed_by_human") BUBBLE_DISMISSED_BY_HUMAN,
    @SerialName("focus_mode_changed") FOCUS_MODE_CHANGED,
}

@Serializable
data class ReactiveEventPayload(
    val bubbleId: String? = null,
    val bubbleKind: BubbleKind? = null,
    val packageName: String? = null,
    val conversationKey: String? = null,
    val presentation: PresentationMode? = null,
    val pinPolicy: PinPolicy? = null,
    val focusMode: FocusMode? = null,
    val previousFocusMode: FocusMode? = null,
    val cooldownUntilEpochMs: Long? = null,
)

@Serializable
data class ReactiveEvent(
    val eventId: String,
    val type: ReactiveEventType,
    val timestampEpochMs: Long,
    val payload: ReactiveEventPayload,
)
