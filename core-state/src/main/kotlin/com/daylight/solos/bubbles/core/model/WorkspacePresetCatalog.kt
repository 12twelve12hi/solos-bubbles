package com.daylight.solos.bubbles.core.model

import kotlinx.serialization.Serializable

/**
 * Single authoritative definition of a named workspace preset shared by Console, CLI, MCP, and RPC.
 * Every micro-tool entry carries a deterministic [PresetBubbleSpec.stableKey] so re-applying a preset
 * is idempotent and never duplicates micro-tools.
 */
@Serializable
data class NamedWorkspacePreset(
    val id: String,
    val name: String,
    val description: String,
    val clearExistingAi: Boolean = true,
    val focusMode: FocusMode? = null,
    val railState: RailState? = null,
    val bubbles: List<PresetBubbleSpec> = emptyList(),
)

object WorkspacePresetCatalog {
    const val RESEARCH_ID: String = "research"
    const val REVIEW_ID: String = "review"
    const val FOCUS_ID: String = "focus"

    fun builtinPresets(anchorEdge: AnchorEdge = AnchorEdge.RIGHT): List<NamedWorkspacePreset> = listOf(
        research(anchorEdge),
        review(anchorEdge),
        focus(anchorEdge),
    )

    fun get(nameOrId: String, anchorEdge: AnchorEdge = AnchorEdge.RIGHT): NamedWorkspacePreset? {
        return when (nameOrId.trim().lowercase()) {
            RESEARCH_ID -> research(anchorEdge)
            REVIEW_ID -> review(anchorEdge)
            FOCUS_ID -> focus(anchorEdge)
            else -> null
        }
    }

    fun research(anchorEdge: AnchorEdge = AnchorEdge.RIGHT): NamedWorkspacePreset = NamedWorkspacePreset(
        id = RESEARCH_ID,
        name = "Research",
        description = "LivePaper article reader, research scratchpad, and Obsidian vault.",
        clearExistingAi = true,
        bubbles = listOf(
            PresetBubbleSpec(
                kind = BubbleKind.LINK,
                url = "https://daylightcomputer.com/product",
                label = "LivePaper Spec",
                readerMode = true,
                presentation = PresentationMode.COLLAPSED_DOCK,
                anchorEdge = anchorEdge,
                pinPolicy = PinPolicy.EPHEMERAL,
            ),
            PresetBubbleSpec(
                kind = BubbleKind.MICRO_TOOL,
                label = "Research Scratchpad",
                presentation = PresentationMode.COLLAPSED_DOCK,
                anchorEdge = anchorEdge,
                pinPolicy = PinPolicy.SESSION_PINNED,
                stableKey = "preset:research:scratchpad",
                microToolSpec = MicroToolSpec(
                    toolType = MicroToolType.SCRATCHPAD,
                    title = "Research Scratchpad",
                    body = "Capture key insights while reading.",
                ),
            ),
            PresetBubbleSpec(
                kind = BubbleKind.APP,
                packageName = "md.obsidian",
                label = "Obsidian",
                presentation = PresentationMode.COLLAPSED_DOCK,
                anchorEdge = anchorEdge,
                pinPolicy = PinPolicy.SESSION_PINNED,
            ),
        ),
    )

    fun review(anchorEdge: AnchorEdge = AnchorEdge.RIGHT): NamedWorkspacePreset = NamedWorkspacePreset(
        id = REVIEW_ID,
        name = "Review",
        description = "Review conversation thread, agent monitor, and monochrome sign-off checklist.",
        clearExistingAi = true,
        bubbles = listOf(
            PresetBubbleSpec(
                kind = BubbleKind.MICRO_TOOL,
                label = "Agent Monitor",
                presentation = PresentationMode.COLLAPSED_DOCK,
                anchorEdge = anchorEdge,
                pinPolicy = PinPolicy.EPHEMERAL,
                stableKey = "preset:review:agent_monitor",
                microToolSpec = MicroToolSpec(
                    toolType = MicroToolType.AGENT_PROGRESS,
                    title = "PR Review Agent",
                    body = "Awaiting human sign-off.",
                    progressFraction = 0.85,
                ),
            ),
            PresetBubbleSpec(
                kind = BubbleKind.MICRO_TOOL,
                label = "Sign-Off Checklist",
                presentation = PresentationMode.COLLAPSED_DOCK,
                anchorEdge = anchorEdge,
                pinPolicy = PinPolicy.SESSION_PINNED,
                stableKey = "preset:review:checklist",
                microToolSpec = MicroToolSpec(
                    toolType = MicroToolType.CHECKLIST,
                    title = "Sign-Off Checklist",
                    checklistItems = listOf(
                        ChecklistItem("r1", "Check unit tests", true),
                        ChecklistItem("r2", "Inspect monochrome contrast", false),
                        ChecklistItem("r3", "Confirm zero idle overhead", false),
                    ),
                ),
            ),
        ),
    )

    fun focus(anchorEdge: AnchorEdge = AnchorEdge.RIGHT): NamedWorkspacePreset = NamedWorkspacePreset(
        id = FOCUS_ID,
        name = "Focus",
        description = "Enables Reading focus mode, tucks the rail, clears ephemeral AI bubbles, and stages a focus timer.",
        clearExistingAi = true,
        focusMode = FocusMode.READING,
        railState = RailState.AUTO_TUCKED_TAB,
        bubbles = listOf(
            PresetBubbleSpec(
                kind = BubbleKind.MICRO_TOOL,
                label = "Focus Timer",
                presentation = PresentationMode.COLLAPSED_DOCK,
                anchorEdge = anchorEdge,
                pinPolicy = PinPolicy.SESSION_PINNED,
                stableKey = "preset:focus:timer",
                microToolSpec = MicroToolSpec(
                    toolType = MicroToolType.TIMER,
                    title = "Deep Work (25m)",
                    body = "Calm LivePaper focus session",
                ),
            ),
        ),
    )
}
