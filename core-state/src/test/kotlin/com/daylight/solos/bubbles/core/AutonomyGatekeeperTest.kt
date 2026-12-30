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
import com.daylight.solos.bubbles.core.policy.AutonomyGatekeeper
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AutonomyGatekeeperTest {

    @Test
    fun humanSupremacyDowngradesAiActivePresentWhenStylusTypingOrFocusModeActive() {
        val scenarios = listOf(
            Triple(FocusMode.READING, false, false),
            Triple(FocusMode.WRITING, false, false),
            Triple(FocusMode.DND, false, false),
            Triple(FocusMode.OFF, true, false),  // stylusActive
            Triple(FocusMode.OFF, false, true),  // typingActive
        )

        for ((focus, stylus, typing) in scenarios) {
            val engine = BubbleStateEngine(clock = { 10_000L })
            engine.registerAgentProfile(
                AgentPermissionProfile(
                    agentId = "dive-ai",
                    permissionLevel = AgentPermissionLevel.FULL_CONTROL,
                    allowActivePresent = true,
                ),
            )
            engine.updateEnvironment(
                focusMode = focus,
                stylusActive = stylus,
                typingActive = typing,
            )

            val res = engine.openOrStageBubble(
                id = "b-app",
                kind = BubbleKind.APP,
                target = BubbleTarget(packageName = "md.obsidian"),
                label = "Obsidian",
                monochromeIcon = MonochromeIcon(value = "md.obsidian"),
                actor = ActorKind.AI,
                agentId = "dive-ai",
                requestedPresentation = PresentationMode.EXPANDED_FLOATING,
                requestedAutonomyTier = AutonomyTier.ACTIVE_PRESENT,
            )

            assertTrue(res.ok, "Expected downgraded staging for ($focus, $stylus, $typing)")
            assertEquals(ErrorCode.DOWNGRADED_TO_SILENT_STAGE, res.warningCode)
            assertEquals(PresentationMode.COLLAPSED_DOCK, res.value?.presentation)
            assertEquals(AutonomyTier.SILENT_STAGE, res.value?.autonomyTier)
            assertTrue(res.value?.isHibernated == true)
        }
    }

    @Test
    fun fullControlAgentCanPresentWhenHumanIdleAndAllowActivePresentTrue() {
        val engine = BubbleStateEngine(clock = { 20_000L })
        engine.registerAgentProfile(
            AgentPermissionProfile(
                agentId = "dive-ai",
                permissionLevel = AgentPermissionLevel.FULL_CONTROL,
                allowActivePresent = true,
            ),
        )
        engine.updateEnvironment(focusMode = FocusMode.OFF, stylusActive = false, typingActive = false)

        val res = engine.openOrStageBubble(
            id = "b-cal",
            kind = BubbleKind.APP,
            target = BubbleTarget(packageName = "com.google.android.calendar"),
            label = "Calendar",
            monochromeIcon = MonochromeIcon(value = "cal"),
            actor = ActorKind.AI,
            agentId = "dive-ai",
            requestedPresentation = PresentationMode.EXPANDED_SIDE_SHEET,
            requestedAutonomyTier = AutonomyTier.ACTIVE_PRESENT,
        )

        assertTrue(res.ok)
        assertNull(res.warningCode)
        assertEquals(PresentationMode.EXPANDED_SIDE_SHEET, res.value?.presentation)
        assertEquals(AutonomyTier.ACTIVE_PRESENT, res.value?.autonomyTier)
        assertFalse(res.value?.isHibernated == true)
    }

    @Test
    fun readOnlyAndStageOnlyAndAllowedPackagesAndQuotaEnforced() {
        val engine = BubbleStateEngine(clock = { 30_000L })
        engine.registerAgentProfile(
            AgentPermissionProfile(
                agentId = "observer",
                permissionLevel = AgentPermissionLevel.READ_ONLY,
            ),
        )
        engine.registerAgentProfile(
            AgentPermissionProfile(
                agentId = "stager",
                permissionLevel = AgentPermissionLevel.STAGE_ONLY,
                allowedPackages = listOf("md.obsidian", "com.daylight.solos.bubbles"),
                maxStagedBubbles = 2,
            ),
        )

        // READ_ONLY denied on write
        val denied = engine.openLink(
            url = "https://daylightcomputer.com/dc1",
            actor = ActorKind.AI,
            agentId = "observer",
        )
        assertFalse(denied.ok)
        assertEquals(ErrorCode.PERMISSION_DENIED, denied.errorCode)

        // STAGE_ONLY denied on package outside allowedPackages
        val blockedPkg = engine.openOrStageBubble(
            id = "b-chrome",
            kind = BubbleKind.APP,
            target = BubbleTarget(packageName = "com.android.chrome"),
            label = "Chrome",
            monochromeIcon = MonochromeIcon(value = "chrome"),
            actor = ActorKind.AI,
            agentId = "stager",
        )
        assertFalse(blockedPkg.ok)
        assertEquals(ErrorCode.PERMISSION_DENIED, blockedPkg.errorCode)

        // STAGE_ONLY active_present downgraded to silent_stage
        val downgraded = engine.openOrStageBubble(
            id = "b-obs",
            kind = BubbleKind.APP,
            target = BubbleTarget(packageName = "md.obsidian"),
            label = "Obsidian",
            monochromeIcon = MonochromeIcon(value = "obs"),
            actor = ActorKind.AI,
            agentId = "stager",
            requestedPresentation = PresentationMode.EXPANDED_FLOATING,
            requestedAutonomyTier = AutonomyTier.ACTIVE_PRESENT,
        )
        assertTrue(downgraded.ok)
        assertEquals(ErrorCode.DOWNGRADED_TO_SILENT_STAGE, downgraded.warningCode)
        assertEquals(PresentationMode.COLLAPSED_DOCK, downgraded.value?.presentation)

        // Second staged bubble succeeds (quota = 2)
        val linkOk = engine.openLink(
            url = "https://example.com/1",
            actor = ActorKind.AI,
            agentId = "stager",
        )
        assertTrue(linkOk.ok)

        // Third distinct bubble hits maxStagedBubbles=2
        val quotaHit = engine.openLink(
            url = "https://example.com/2",
            actor = ActorKind.AI,
            agentId = "stager",
        )
        assertFalse(quotaHit.ok)
        assertEquals(ErrorCode.CAPACITY_OVERFLOW, quotaHit.errorCode)
    }

    @Test
    fun vetoMemoryBlocksAiUntilCooldownExpiresOrHumanExplicitlyReopens() {
        var now = 1_000_000L
        val cooldownMs = 60_000L
        val engine = BubbleStateEngine(
            gatekeeper = AutonomyGatekeeper(defaultVetoCooldownMs = cooldownMs),
            clock = { now },
        )
        engine.registerAgentProfile(
            AgentPermissionProfile(
                agentId = "dive-ai",
                permissionLevel = AgentPermissionLevel.STAGE_ONLY,
            ),
        )

        // 1) AI stages a conversation
        val first = engine.openConversation(
            packageName = "org.telegram.messenger",
            conversationKey = "bob",
            contactName = "Bob",
            actor = ActorKind.AI,
            agentId = "dive-ai",
        )
        assertTrue(first.ok)
        val bubbleId = first.value!!.id

        // 2) Human dismisses -> records veto
        assertTrue(engine.dismissBubble(bubbleId, ActorKind.HUMAN).ok)
        assertEquals(1, engine.getVetoMemories().size)

        // 3) AI respawn blocked with DISMISSED_BY_USER + retryAfterMs
        now += 15_000L
        val blocked = engine.openConversation(
            packageName = "org.telegram.messenger",
            conversationKey = "bob",
            contactName = "Bob",
            actor = ActorKind.AI,
            agentId = "dive-ai",
        )
        assertFalse(blocked.ok)
        assertEquals(ErrorCode.DISMISSED_BY_USER, blocked.errorCode)
        assertEquals(45_000L, blocked.retryAfterMs)

        // 4) Human explicit reopen clears veto immediately
        val humanReopen = engine.openConversation(
            packageName = "org.telegram.messenger",
            conversationKey = "bob",
            contactName = "Bob",
            actor = ActorKind.HUMAN,
        )
        assertTrue(humanReopen.ok)
        assertTrue(engine.getVetoMemories().isEmpty())

        // 5) Dismiss again and verify cooldown expiry clears veto automatically
        assertTrue(engine.dismissBubble(humanReopen.value!!.id, ActorKind.HUMAN).ok)
        now += cooldownMs + 1L
        val afterExpiry = engine.openConversation(
            packageName = "org.telegram.messenger",
            conversationKey = "bob",
            contactName = "Bob",
            actor = ActorKind.AI,
            agentId = "dive-ai",
        )
        assertTrue(afterExpiry.ok)
        assertNotNull(afterExpiry.value)
    }
}
