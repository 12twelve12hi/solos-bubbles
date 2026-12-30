package com.daylight.solos.bubbles.core

import com.daylight.solos.bubbles.core.audit.AuditOutcome
import com.daylight.solos.bubbles.core.audit.AuditRingBuffer
import com.daylight.solos.bubbles.core.engine.BubbleStateEngine
import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.model.AgentPermissionLevel
import com.daylight.solos.bubbles.core.model.AgentPermissionProfile
import com.daylight.solos.bubbles.core.model.AnchorEdge
import com.daylight.solos.bubbles.core.model.AutonomyTier
import com.daylight.solos.bubbles.core.model.BubbleKind
import com.daylight.solos.bubbles.core.model.BubbleTarget
import com.daylight.solos.bubbles.core.model.ErrorCode
import com.daylight.solos.bubbles.core.model.FocusMode
import com.daylight.solos.bubbles.core.model.LinkLoadState
import com.daylight.solos.bubbles.core.model.LinkTarget
import com.daylight.solos.bubbles.core.model.MicroToolSpec
import com.daylight.solos.bubbles.core.model.MicroToolType
import com.daylight.solos.bubbles.core.model.MonochromeIcon
import com.daylight.solos.bubbles.core.model.PinPolicy
import com.daylight.solos.bubbles.core.model.PresentationMode
import com.daylight.solos.bubbles.core.model.PresetApplyMode
import com.daylight.solos.bubbles.core.model.PresetBubbleSpec
import com.daylight.solos.bubbles.core.model.RailState
import com.daylight.solos.bubbles.core.model.ReactiveEvent
import com.daylight.solos.bubbles.core.model.ReactiveEventType
import com.daylight.solos.bubbles.core.model.StatusGlyph
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BubbleStateEngineTest {

    @Test
    fun allFourBubbleKindsAndLinkLifecycleAndCanonicalDeduplication() {
        var now = 100_000L
        val engine = BubbleStateEngine(clock = { now })

        // 1. App bubble
        val app = engine.openOrStageBubble(
            id = "app-notes",
            kind = BubbleKind.APP,
            target = BubbleTarget(packageName = "com.daylight.notes"),
            label = "Notes",
            monochromeIcon = MonochromeIcon(value = "com.daylight.notes"),
            actor = ActorKind.HUMAN,
        )
        assertTrue(app.ok)
        assertEquals(BubbleKind.APP, app.value?.kind)

        // 2. Conversation bubble
        val conv = engine.openConversation(
            packageName = "org.telegram.messenger",
            shortcutId = "tg-alice",
            contactName = "Alice",
            actor = ActorKind.HUMAN,
        )
        assertTrue(conv.ok)
        assertEquals(BubbleKind.CONVERSATION, conv.value?.kind)

        // 3. Link bubble + canonical deduplication + full load lifecycle
        val link1 = engine.openLink(
            url = "https://DaylightComputer.com/blog/livepaper/?utm_source=feed&id=42#intro",
            readerMode = true,
            actor = ActorKind.HUMAN,
        )
        assertTrue(link1.ok)
        val linkBubble = link1.value!!
        val linkId = linkBubble.id
        assertEquals(LinkLoadState.QUEUED, linkBubble.target.link?.loadState)
        assertEquals(StatusGlyph.LOADING, linkBubble.statusGlyph)

        // Staging same canonical URL with different tracking params deduplicates cleanly
        val linkDup = engine.openLink(
            url = "https://daylightcomputer.com/blog/livepaper?id=42&fbclid=xyz",
            readerMode = true,
            actor = ActorKind.HUMAN,
        )
        assertTrue(linkDup.ok)
        assertEquals(linkId, linkDup.value!!.id)
        assertEquals(3, engine.listBubbles().size)

        // QUEUED -> LOADING -> READY -> HIBERNATED
        val loading = engine.updateLinkLoadState(linkId, LinkLoadState.LOADING, loadProgress = 45)
        assertTrue(loading.ok)
        assertEquals(StatusGlyph.LOADING, loading.value?.statusGlyph)
        assertEquals(45, loading.value?.target?.link?.loadProgress)

        val ready = engine.updateLinkLoadState(
            bubbleId = linkId,
            loadState = LinkLoadState.READY,
            title = "Why LivePaper Isn't E-Ink",
            domain = "daylightcomputer.com",
            readingTimeMin = 5,
        )
        assertTrue(ready.ok)
        assertEquals(StatusGlyph.IDLE, ready.value?.statusGlyph)
        assertEquals("Why LivePaper Isn't E-Ink", ready.value?.label)
        assertEquals(100, ready.value?.target?.link?.loadProgress)
        assertEquals(5, ready.value?.target?.link?.readingTimeMin)

        // Reopening an already-READY link preserves StatusGlyph.IDLE (no contradictory loading spinner)
        val reopenedReady = engine.openLink(
            url = "https://daylightcomputer.com/blog/livepaper?id=42",
            readerMode = true,
            actor = ActorKind.HUMAN,
        )
        assertTrue(reopenedReady.ok)
        val reopenedBubble = reopenedReady.value!!
        assertEquals(linkId, reopenedBubble.id)
        assertEquals(LinkLoadState.READY, reopenedBubble.target.link?.loadState)
        assertEquals(StatusGlyph.IDLE, reopenedBubble.statusGlyph)

        val hibernated = engine.updateLinkLoadState(linkId, LinkLoadState.HIBERNATED)
        assertTrue(hibernated.ok)
        val hibernatedBubble = hibernated.value!!
        assertTrue(hibernatedBubble.isHibernated)
        assertEquals(LinkLoadState.HIBERNATED, hibernatedBubble.target.link?.loadState)

        // Error state syncs StatusGlyph.ERROR
        val err = engine.updateLinkLoadState(linkId, LinkLoadState.ERROR)
        assertTrue(err.ok)
        assertEquals(StatusGlyph.ERROR, err.value?.statusGlyph)

        // 4. Micro-tool bubble + updateMicroToolSpec + setTaskId
        val tool = engine.openMicroTool(
            microToolSpec = MicroToolSpec(toolType = MicroToolType.SCRATCHPAD, title = "Quick Sketch"),
            actor = ActorKind.HUMAN,
        )
        assertTrue(tool.ok)
        val toolBubble = tool.value!!
        val toolId = toolBubble.id
        assertEquals(BubbleKind.MICRO_TOOL, toolBubble.kind)
        assertTrue(engine.updateMicroToolSpec(toolId, MicroToolSpec(MicroToolType.SCRATCHPAD, "Updated Sketch", "Ink notes")).ok)
        assertEquals("Updated Sketch", engine.getBubble(toolId)?.label)
        assertTrue(engine.setTaskId("app-notes", 77).ok)
        assertEquals(77, engine.getBubble("app-notes")?.taskId)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun maxDockedSlotsOverflowAndMaxActiveExpandedAutoCollapse() = runTest {
        var now = 200_000L
        val engine = BubbleStateEngine(clock = { ++now }, maxDockedSlots = 5, maxActiveExpanded = 2)
        val events = mutableListOf<ReactiveEvent>()
        val job = launch(UnconfinedTestDispatcher(testScheduler)) {
            engine.events.collect { events.add(it) }
        }

        // Stage 6 links -> 5 docked, 1 overflow
        val ids = (1..6).map { i ->
            engine.openLink("https://example.com/p/$i", actor = ActorKind.HUMAN).value!!.id
        }
        assertEquals(5, engine.snapshot().dockedBubbles.size)
        assertEquals(1, engine.snapshot().overflowBubbles.size)
        assertEquals(PresentationMode.OVERFLOW, engine.getBubble(ids[5])?.presentation)

        // Expand 3 bubbles -> oldest active auto-collapses to dock when maxActiveExpanded == 2
        assertTrue(engine.setPresentation(ids[0], PresentationMode.EXPANDED_FLOATING, ActorKind.HUMAN).ok)
        assertTrue(engine.setPresentation(ids[1], PresentationMode.EXPANDED_SIDE_SHEET, ActorKind.HUMAN).ok)
        assertEquals(2, engine.snapshot().activeBubbles.size)
        assertFalse(engine.getBubble(ids[0])!!.isHibernated)

        assertTrue(engine.setPresentation(ids[2], PresentationMode.EXPANDED_FLOATING, ActorKind.HUMAN).ok)
        assertEquals(2, engine.snapshot().activeBubbles.size)
        assertEquals(PresentationMode.COLLAPSED_DOCK, engine.getBubble(ids[0])?.presentation)
        assertTrue(engine.getBubble(ids[0])!!.isHibernated)

        // Pin + Focus mode + Dismiss events emitted
        assertTrue(engine.updatePinPolicy(ids[1], PinPolicy.PERSISTENT, ActorKind.HUMAN).ok)
        engine.setFocusMode(FocusMode.READING)
        engine.setRailState(RailState.EXPANDED_PILL)
        assertEquals(RailState.EXPANDED_PILL, engine.snapshot().railState)
        assertTrue(engine.dismissBubble(ids[1], ActorKind.HUMAN).ok)

        val types = events.map { it.type }
        assertTrue(ReactiveEventType.BUBBLE_EXPANDED in types)
        assertTrue(ReactiveEventType.BUBBLE_COLLAPSED in types)
        assertTrue(ReactiveEventType.BUBBLE_PINNED in types)
        assertTrue(ReactiveEventType.FOCUS_MODE_CHANGED in types)
        assertTrue(ReactiveEventType.BUBBLE_DISMISSED_BY_HUMAN in types)
        job.cancel()
    }

    @Test
    fun transactionalPresetAbortsAtomicallyAndBestEffortReportsPartial() {
        var now = 500_000L
        val engine = BubbleStateEngine(clock = { ++now })
        engine.registerAgentProfile(
            AgentPermissionProfile(
                agentId = "research-ai",
                permissionLevel = AgentPermissionLevel.FULL_CONTROL,
                allowActivePresent = true,
                maxStagedBubbles = 5,
            ),
        )

        // Pre-stage one ephemeral AI bubble and one session-pinned AI bubble
        val oldEphemeral = engine.openLink(
            url = "https://old.example.com/temp",
            actor = ActorKind.AI,
            agentId = "research-ai",
            pinPolicy = PinPolicy.EPHEMERAL,
        ).value!!
        val oldPinned = engine.openLink(
            url = "https://keep.example.com/pinned",
            actor = ActorKind.AI,
            agentId = "research-ai",
            pinPolicy = PinPolicy.SESSION_PINNED,
        ).value!!

        // Dismiss a specific link as human to install a veto lock
        val vetoTarget = engine.openLink(
            url = "https://vetoed.example.com/doc",
            actor = ActorKind.AI,
            agentId = "research-ai",
        ).value!!
        assertTrue(engine.dismissBubble(vetoTarget.id, ActorKind.HUMAN).ok)

        // Enable WRITING focus mode so active_present requests get downgraded
        engine.setFocusMode(FocusMode.WRITING)

        val mixedSpecs = listOf(
            PresetBubbleSpec(
                kind = BubbleKind.APP,
                packageName = "md.obsidian",
                label = "Obsidian",
                presentation = PresentationMode.EXPANDED_SIDE_SHEET,
                anchorEdge = AnchorEdge.LEFT,
            ),
            PresetBubbleSpec(
                kind = BubbleKind.LINK,
                url = "https://vetoed.example.com/doc?utm_source=ai",
                label = "Vetoed Doc",
            ),
            PresetBubbleSpec(
                kind = BubbleKind.MICRO_TOOL,
                label = "Outline",
                microToolSpec = MicroToolSpec(MicroToolType.CHECKLIST, "Outline"),
            ),
        )

        // 1) ATOMIC mode (default): rolls back completely — existing ephemeral bubble is NOT wiped!
        val atomicRes = engine.applyWorkspacePreset(
            presetName = "Research",
            specs = mixedSpecs,
            actor = ActorKind.AI,
            agentId = "research-ai",
            clearExistingAi = true,
            requestedAutonomyTier = AutonomyTier.ACTIVE_PRESENT,
            mode = PresetApplyMode.ATOMIC,
        )
        assertFalse(atomicRes.ok)
        assertEquals(ErrorCode.DISMISSED_BY_USER, atomicRes.errorCode)
        assertNotNull(engine.getBubble(oldEphemeral.id), "ATOMIC rollback must preserve existing ephemeral bubble")
        assertNotNull(engine.getBubble(oldPinned.id), "ATOMIC rollback must preserve pinned bubble")
        assertEquals(2, engine.listBubbles().size)

        // 2) BEST_EFFORT mode: stages valid entries, downgrades under WRITING focus, and marks partial=true
        val bestEffortRes = engine.applyWorkspacePreset(
            presetName = "Research",
            specs = mixedSpecs,
            actor = ActorKind.AI,
            agentId = "research-ai",
            clearExistingAi = true,
            requestedAutonomyTier = AutonomyTier.ACTIVE_PRESENT,
            mode = PresetApplyMode.BEST_EFFORT,
        )
        assertTrue(bestEffortRes.ok)
        val summary = bestEffortRes.value!!
        assertEquals("Research", summary.presetName)
        assertTrue(summary.partial)
        assertEquals(1, summary.clearedCount) // oldEphemeral cleared; oldPinned preserved
        assertNotNull(engine.getBubble(oldPinned.id))
        assertNull(engine.getBubble(oldEphemeral.id))
        assertEquals(2, summary.staged.size)
        assertEquals(2, summary.downgraded.size) // WRITING focus downgraded both
        assertEquals(1, summary.blocked.size)
        assertEquals(ErrorCode.DISMISSED_BY_USER, summary.blocked.first().errorCode)
    }

    @Test
    fun auditRingBufferEnforcesBoundedCapacityAndCanonicalUrlNormalization() {
        val ring = AuditRingBuffer(capacity = 3)
        repeat(5) { idx ->
            ring.record(
                timestampEpochMs = 1000L + idx,
                actor = ActorKind.AI,
                method = "bubbles.open_app",
                outcome = AuditOutcome.ALLOWED,
            )
        }
        assertEquals(3, ring.size())
        val all = ring.query(sinceSeq = 0, limit = 10)
        assertEquals(listOf(3L, 4L, 5L), all.map { it.seq })

        assertEquals(
            "https://example.com/path?a=1&b=2",
            LinkTarget.canonicalizeUrl("https://EXAMPLE.COM/path/?b=2&utm_campaign=x&a=1&fbclid=99#section"),
        )
    }
}
