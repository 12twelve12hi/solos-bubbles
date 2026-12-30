package com.daylight.solos.bubbles.core

import com.daylight.solos.bubbles.core.engine.BubbleStateEngine
import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.model.AgentPermissionLevel
import com.daylight.solos.bubbles.core.model.AgentPermissionProfile
import com.daylight.solos.bubbles.core.model.AutonomyTier
import com.daylight.solos.bubbles.core.model.BubbleKind
import com.daylight.solos.bubbles.core.model.BubbleTarget
import com.daylight.solos.bubbles.core.model.ErrorCode
import com.daylight.solos.bubbles.core.model.FocusMode
import com.daylight.solos.bubbles.core.model.MonochromeIcon
import com.daylight.solos.bubbles.core.model.PresentationMode
import com.daylight.solos.bubbles.core.model.WorkspaceSnapshot
import com.daylight.solos.bubbles.core.rpc.BubblesJson
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class BubbleCoreScaffoldTest {

    @Test
    fun focusModeDowngradesAiActivePresentToSilentStage() {
        var now = 1_000_000L
        val engine = BubbleStateEngine(clock = { now })
        engine.registerAgentProfile(
            AgentPermissionProfile(
                agentId = "dive-ai",
                permissionLevel = AgentPermissionLevel.FULL_CONTROL,
                allowActivePresent = true,
            ),
        )
        engine.updateEnvironment(focusMode = FocusMode.READING)

        val result = engine.openOrStageBubble(
            id = "b-notes",
            kind = BubbleKind.APP,
            target = BubbleTarget(packageName = "com.daylight.notes"),
            label = "Notes",
            monochromeIcon = MonochromeIcon(value = "note"),
            actor = ActorKind.AI,
            agentId = "dive-ai",
            requestedPresentation = PresentationMode.EXPANDED_FLOATING,
            requestedAutonomyTier = AutonomyTier.ACTIVE_PRESENT,
        )

        assertTrue(result.ok)
        assertEquals(ErrorCode.DOWNGRADED_TO_SILENT_STAGE, result.warningCode)
        assertEquals(PresentationMode.COLLAPSED_DOCK, result.value?.presentation)
        assertEquals(AutonomyTier.SILENT_STAGE, result.value?.autonomyTier)
        assertTrue(result.value?.isHibernated == true)
    }

    @Test
    fun humanDismissalEnforcesVetoMemoryAgainstAiRestaging() {
        var now = 2_000_000L
        val engine = BubbleStateEngine(clock = { now })
        engine.registerAgentProfile(
            AgentPermissionProfile(
                agentId = "dive-ai",
                permissionLevel = AgentPermissionLevel.STAGE_ONLY,
            ),
        )

        val target = BubbleTarget(packageName = "org.thoughtcrime.securesms", conversationKey = "alice")
        val first = engine.openOrStageBubble(
            id = "conv-alice",
            kind = BubbleKind.CONVERSATION,
            target = target,
            label = "Alice",
            monochromeIcon = MonochromeIcon(value = "A"),
            actor = ActorKind.AI,
            agentId = "dive-ai",
        )
        assertTrue(first.ok)

        val dismissed = engine.dismissBubble(bubbleId = "conv-alice", actor = ActorKind.HUMAN)
        assertTrue(dismissed.ok)

        now += 5_000L
        val retry = engine.openOrStageBubble(
            id = "conv-alice-2",
            kind = BubbleKind.CONVERSATION,
            target = target,
            label = "Alice",
            monochromeIcon = MonochromeIcon(value = "A"),
            actor = ActorKind.AI,
            agentId = "dive-ai",
        )
        assertFalse(retry.ok)
        assertEquals(ErrorCode.DISMISSED_BY_USER, retry.errorCode)
        assertNotNull(retry.retryAfterMs)
    }

    @Test
    fun workspaceSnapshotRoundTripsViaKotlinxSerialization() {
        val engine = BubbleStateEngine(clock = { 3_000_000L })
        engine.openOrStageBubble(
            id = "b-reader",
            kind = BubbleKind.APP,
            target = BubbleTarget(packageName = "com.daylight.reader"),
            label = "Reader",
            monochromeIcon = MonochromeIcon(value = "book"),
            actor = ActorKind.HUMAN,
        )

        val snapshot = engine.snapshot()
        val encoded = BubblesJson.encodeToString(WorkspaceSnapshot.serializer(), snapshot)
        val decoded = BubblesJson.decodeFromString(WorkspaceSnapshot.serializer(), encoded)

        assertEquals(1, decoded.dockedBubbles.size)
        assertEquals("b-reader", decoded.dockedBubbles.first().id)
        assertTrue(engine.auditLog.size() >= 1)
    }

    @Test
    fun linkBubbleCanonicalUrlKeyEnforcesVetoAcrossTrackingParams() {
        var now = 4_000_000L
        val engine = BubbleStateEngine(clock = { now })
        engine.registerAgentProfile(
            AgentPermissionProfile(
                agentId = "research-agent",
                permissionLevel = AgentPermissionLevel.STAGE_ONLY,
            ),
        )

        val link1 = BubbleTarget(
            link = com.daylight.solos.bubbles.core.model.LinkTarget(
                url = "https://example.com/articles/livepaper/?utm_source=hn#top",
                domain = "example.com",
                title = "LivePaper Architecture",
                readerMode = true,
                loadState = com.daylight.solos.bubbles.core.model.LinkLoadState.LOADING,
                loadProgress = 35,
            ),
        )
        val staged = engine.openOrStageBubble(
            id = "link-1",
            kind = BubbleKind.LINK,
            target = link1,
            label = "LivePaper Architecture",
            monochromeIcon = MonochromeIcon(value = "EX"),
            actor = ActorKind.AI,
            agentId = "research-agent",
            statusGlyph = com.daylight.solos.bubbles.core.model.StatusGlyph.LOADING,
            methodName = "bubbles.open_link",
        )
        assertTrue(staged.ok)
        assertEquals(BubbleKind.LINK, staged.value?.kind)
        assertTrue(staged.value?.target?.link?.readerMode == true)

        assertTrue(engine.dismissBubble("link-1", ActorKind.HUMAN).ok)

        now += 10_000L
        val link2 = BubbleTarget(
            link = com.daylight.solos.bubbles.core.model.LinkTarget(
                url = "https://example.com/articles/livepaper?utm_medium=ai",
                domain = "example.com",
                readerMode = true,
            ),
        )
        val blocked = engine.openOrStageBubble(
            id = "link-2",
            kind = BubbleKind.LINK,
            target = link2,
            label = "LivePaper Architecture",
            monochromeIcon = MonochromeIcon(value = "EX"),
            actor = ActorKind.AI,
            agentId = "research-agent",
            methodName = "bubbles.open_link",
        )
        assertFalse(blocked.ok)
        assertEquals(ErrorCode.DISMISSED_BY_USER, blocked.errorCode)
    }
}
