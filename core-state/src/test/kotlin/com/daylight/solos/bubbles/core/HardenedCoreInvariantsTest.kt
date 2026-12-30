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
import com.daylight.solos.bubbles.core.model.ForegroundAppMetadata
import com.daylight.solos.bubbles.core.model.LinkLoadState
import com.daylight.solos.bubbles.core.model.LinkTarget
import com.daylight.solos.bubbles.core.model.MicroToolSpec
import com.daylight.solos.bubbles.core.model.MicroToolType
import com.daylight.solos.bubbles.core.model.MonochromeIcon
import com.daylight.solos.bubbles.core.model.Orientation
import com.daylight.solos.bubbles.core.model.PersistedWorkspaceState
import com.daylight.solos.bubbles.core.model.PinPolicy
import com.daylight.solos.bubbles.core.model.PresentationMode
import com.daylight.solos.bubbles.core.model.PresetApplyMode
import com.daylight.solos.bubbles.core.model.PresetBubbleSpec
import com.daylight.solos.bubbles.core.model.RailState
import com.daylight.solos.bubbles.core.model.StatusGlyph
import com.daylight.solos.bubbles.core.model.WorkspacePresetCatalog
import com.daylight.solos.bubbles.core.model.computeRailLayout
import com.daylight.solos.bubbles.core.policy.AutonomyGatekeeper
import com.daylight.solos.bubbles.core.rpc.BubblesJson
import com.daylight.solos.bubbles.core.rpc.RpcDispatcher
import com.daylight.solos.bubbles.core.rpc.RpcResponse
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HardenedCoreInvariantsTest {

    // -------------------------------------------------------------------------
    // 1. Concurrent Environment Update Race Stress Test (P0 #2)
    // -------------------------------------------------------------------------

    @Test
    fun concurrentEnvironmentPatchesNeverLoseHumanFocusMode() {
        val engine = BubbleStateEngine()
        val iterations = 2_000
        val startLatch = CountDownLatch(1)
        val failed = AtomicBoolean(false)

        val focusThread = thread(name = "human-focus-writer") {
            startLatch.await(2, TimeUnit.SECONDS)
            // Human switches focus mode to READING and keeps asserting it is never overwritten by typing updates.
            engine.setFocusMode(FocusMode.READING)
            repeat(iterations) {
                if (engine.environmentState().focusMode != FocusMode.READING) {
                    failed.set(true)
                }
                engine.patchEnvironment { copy(orientation = if (it % 2 == 0) Orientation.LANDSCAPE else Orientation.PORTRAIT) }
            }
        }

        val typingThread = thread(name = "ime-typing-writer") {
            startLatch.await(2, TimeUnit.SECONDS)
            repeat(iterations) { i ->
                engine.setTypingActive(i % 2 == 0)
                engine.setStylusActive(i % 3 == 0)
                engine.updateEnvironment(typingActive = (i % 2 == 0))
            }
        }

        startLatch.countDown()
        focusThread.join(10_000)
        typingThread.join(10_000)

        assertFalse(failed.get(), "Focus mode was overwritten by a concurrent typing/stylus update!")
        assertEquals(FocusMode.READING, engine.environmentState().focusMode)
        assertEquals(FocusMode.READING, engine.snapshot().focusMode)
    }

    // -------------------------------------------------------------------------
    // 2. Centralized Permission Matrix, Principal Binding & Default Autonomy Tier
    // -------------------------------------------------------------------------

    @Test
    fun centralizedPermissionMatrixEnforcesPrincipalOwnerQuotaAndLinkAuth() {
        var now = 10_000L
        val engine = BubbleStateEngine(clock = { ++now })
        val dispatcher = RpcDispatcher(engine)

        engine.registerAgentProfile(
            AgentPermissionProfile(agentId = "ro-agent", permissionLevel = AgentPermissionLevel.READ_ONLY),
        )
        engine.registerAgentProfile(
            AgentPermissionProfile(
                agentId = "stage-a",
                permissionLevel = AgentPermissionLevel.STAGE_ONLY,
                maxStagedBubbles = 3,
            ),
        )
        engine.registerAgentProfile(
            AgentPermissionProfile(
                agentId = "stage-b",
                permissionLevel = AgentPermissionLevel.STAGE_ONLY,
                maxStagedBubbles = 3,
            ),
        )
        engine.registerAgentProfile(
            AgentPermissionProfile(
                agentId = "full-agent",
                permissionLevel = AgentPermissionLevel.FULL_CONTROL,
                allowActivePresent = true,
                maxStagedBubbles = 5,
            ),
        )

        // (a) Null/blank agentId under ActorKind.AI is DENIED on EVERY mutation (never quota 0)
        val anonStage = engine.openLink("https://example.com/anon", actor = ActorKind.AI, agentId = null)
        assertFalse(anonStage.ok)
        assertEquals(ErrorCode.PERMISSION_DENIED, anonStage.errorCode)

        val blankStage = engine.openLink("https://example.com/blank", actor = ActorKind.AI, agentId = "   ")
        assertFalse(blankStage.ok)
        assertEquals(ErrorCode.PERMISSION_DENIED, blankStage.errorCode)

        // (b) Human stages a bubble; stage-a stages its own link bubble
        val humanBubble = engine.openLink("https://example.com/human-doc", actor = ActorKind.HUMAN).value!!
        val agentABubble = engine.openLink("https://example.com/agent-a", actor = ActorKind.AI, agentId = "stage-a").value!!

        // (c) READ_ONLY denied on all mutations including update_link_state and clear_ai_staged
        assertEquals(
            ErrorCode.PERMISSION_DENIED,
            engine.updateStatus(agentABubble.id, StatusGlyph.DONE, actor = ActorKind.AI, agentId = "ro-agent").errorCode,
        )
        assertEquals(
            ErrorCode.PERMISSION_DENIED,
            engine.updateLinkLoadState(agentABubble.id, LinkLoadState.READY, actor = ActorKind.AI, agentId = "ro-agent").errorCode,
        )
        assertEquals(
            ErrorCode.PERMISSION_DENIED,
            engine.dismissBubble(agentABubble.id, actor = ActorKind.AI, agentId = "ro-agent").errorCode,
        )
        assertEquals(
            ErrorCode.PERMISSION_DENIED,
            engine.clearAiStagedResult(actor = ActorKind.AI, callerAgentId = "ro-agent", targetAgentId = "ro-agent").errorCode,
        )

        // (d) STAGE_ONLY ownership protection: stage-b CANNOT update/dismiss/updateLinkState on human OR stage-a bubbles
        assertEquals(
            ErrorCode.PERMISSION_DENIED,
            engine.updateStatus(humanBubble.id, StatusGlyph.DONE, actor = ActorKind.AI, agentId = "stage-b").errorCode,
        )
        assertEquals(
            ErrorCode.PERMISSION_DENIED,
            engine.dismissBubble(humanBubble.id, actor = ActorKind.AI, agentId = "stage-b").errorCode,
        )
        assertEquals(
            ErrorCode.PERMISSION_DENIED,
            engine.updateStatus(agentABubble.id, StatusGlyph.DONE, actor = ActorKind.AI, agentId = "stage-b").errorCode,
        )
        assertEquals(
            ErrorCode.PERMISSION_DENIED,
            engine.dismissBubble(agentABubble.id, actor = ActorKind.AI, agentId = "stage-b").errorCode,
        )
        assertEquals(
            ErrorCode.PERMISSION_DENIED,
            engine.updateLinkLoadState(agentABubble.id, LinkLoadState.READY, actor = ActorKind.AI, agentId = "stage-b").errorCode,
        )

        // (e) STAGE_ONLY CANNOT expand via set_presentation, CANNOT modify focus/permissions, CANNOT clear other agents
        assertEquals(
            ErrorCode.PERMISSION_DENIED,
            engine.setPresentation(agentABubble.id, PresentationMode.EXPANDED_FLOATING, actor = ActorKind.AI, agentId = "stage-a").errorCode,
        )
        assertEquals(
            ErrorCode.PERMISSION_DENIED,
            engine.setFocusMode(FocusMode.READING, actor = ActorKind.AI, agentId = "stage-a").errorCode,
        )
        assertEquals(
            ErrorCode.PERMISSION_DENIED,
            engine.clearAiStagedResult(actor = ActorKind.AI, callerAgentId = "stage-a", targetAgentId = null).errorCode,
        )
        assertEquals(
            ErrorCode.PERMISSION_DENIED,
            engine.clearAiStagedResult(actor = ActorKind.AI, callerAgentId = "stage-a", targetAgentId = "stage-a", includePinned = true).errorCode,
        )

        // (f) STAGE_ONLY CAN update & clear its OWN bubble
        assertTrue(engine.updateStatus(agentABubble.id, StatusGlyph.DONE, actor = ActorKind.AI, agentId = "stage-a").ok)
        assertTrue(engine.updateLinkLoadState(agentABubble.id, LinkLoadState.READY, actor = ActorKind.AI, agentId = "stage-a").ok)

        // (g) RPC update_link_state enforces caller permissions (no unauthenticated AI bypass)
        val rpcDeniedLinkState = BubblesJson.decodeFromString(
            RpcResponse.serializer(),
            dispatcher.dispatchJson(
                """{"jsonrpc":"2.0","id":"u1","caller":{"actor":"ai","agentId":"stage-b"},"method":"bubbles.update_link_state","params":{"bubbleId":"${agentABubble.id}","loadState":"error"}}""",
            ),
        )
        assertFalse(rpcDeniedLinkState.ok)
        assertEquals(ErrorCode.PERMISSION_DENIED, rpcDeniedLinkState.error?.code)

        // (h) STAGE_ONLY denied destructive preset (`clearExistingAi = true`) or expanding preset, allowed additive silent preset
        val destructiveDenied = engine.applyWorkspacePreset(
            presetName = "Wipe",
            specs = listOf(PresetBubbleSpec(kind = BubbleKind.LINK, url = "https://example.com/p1")),
            actor = ActorKind.AI,
            agentId = "stage-a",
            clearExistingAi = true,
        )
        assertFalse(destructiveDenied.ok)
        assertEquals(ErrorCode.PERMISSION_DENIED, destructiveDenied.errorCode)

        val additiveAllowed = engine.applyWorkspacePreset(
            presetName = "Additive",
            specs = listOf(PresetBubbleSpec(kind = BubbleKind.LINK, url = "https://example.com/p1")),
            actor = ActorKind.AI,
            agentId = "stage-a",
            clearExistingAi = false,
            requestedAutonomyTier = AutonomyTier.SILENT_STAGE,
        )
        assertTrue(additiveAllowed.ok)

        // (i) FULL_CONTROL can expand, mutate existing bubbles, and is still blocked from set_focus_mode
        assertTrue(engine.setPresentation(agentABubble.id, PresentationMode.EXPANDED_FLOATING, actor = ActorKind.AI, agentId = "full-agent").ok)
        assertEquals(
            ErrorCode.PERMISSION_DENIED,
            engine.setFocusMode(FocusMode.DND, actor = ActorKind.AI, agentId = "full-agent").errorCode,
        )

        // (j) Server-level defaultAutonomyTier & globalAutonomyCap
        assertTrue(engine.setDefaultAutonomyTier(AutonomyTier.SUBTLE_NUDGE).ok)
        val defaultedRes = BubblesJson.decodeFromString(
            RpcResponse.serializer(),
            dispatcher.dispatchJson(
                """{"jsonrpc":"2.0","id":"d1","caller":{"actor":"ai","agentId":"full-agent"},"method":"bubbles.open_link","params":{"url":"https://example.com/default-tier"}}""",
            ),
        )
        assertTrue(defaultedRes.ok)
        assertEquals("subtle_nudge", defaultedRes.result!!.jsonObject["autonomyTier"]!!.jsonPrimitive.content)

        assertTrue(engine.setGlobalAutonomyCap(AutonomyTier.SILENT_STAGE).ok)
        val cappedRes = engine.openLink(
            url = "https://example.com/capped",
            actor = ActorKind.AI,
            agentId = "full-agent",
            requestedPresentation = PresentationMode.EXPANDED_FLOATING,
            requestedAutonomyTier = AutonomyTier.ACTIVE_PRESENT,
        )
        assertTrue(cappedRes.ok)
        assertEquals(ErrorCode.DOWNGRADED_TO_SILENT_STAGE, cappedRes.warningCode)
        assertEquals(PresentationMode.COLLAPSED_DOCK, cappedRes.value?.presentation)
        assertEquals(AutonomyTier.SILENT_STAGE, cappedRes.value?.autonomyTier)
    }

    // -------------------------------------------------------------------------
    // 3. Named Preset Catalog Idempotency & Best-Effort Zero-Pre-Wipe Protection
    // -------------------------------------------------------------------------

    @Test
    fun namedWorkspacePresetsAreIdempotentAndNeverDuplicateMicroTools() {
        var now = 50_000L
        val engine = BubbleStateEngine(clock = { ++now })

        val r1 = engine.applyNamedPreset("Research", actor = ActorKind.HUMAN)
        assertTrue(r1.ok)
        assertEquals(3, engine.listBubbles().size)
        val idsAfterFirst = engine.listBubbles().map { it.id }.toSet()

        // Re-applying Research must deduplicate Link, App, AND MicroTool (zero duplicate scratchpads!)
        val r2 = engine.applyNamedPreset("Research", actor = ActorKind.HUMAN)
        assertTrue(r2.ok)
        assertEquals(3, engine.listBubbles().size)
        assertEquals(idsAfterFirst, engine.listBubbles().map { it.id }.toSet())

        // Focus preset activates READING focus mode & auto-tucks rail
        val focusRes = engine.applyNamedPreset("Focus", actor = ActorKind.HUMAN)
        assertTrue(focusRes.ok)
        assertEquals(FocusMode.READING, engine.snapshot().focusMode)
        assertEquals(RailState.AUTO_TUCKED_TAB, engine.snapshot().railState)

        // All 3 built-in presets exist in single catalog
        assertEquals(setOf("research", "review", "focus"), WorkspacePresetCatalog.builtinPresets().map { it.id }.toSet())

        // Best-effort preset where ALL entries are blocked must NOT pre-wipe existing AI bubbles!
        engine.registerAgentProfile(
            AgentPermissionProfile(agentId = "ai-1", permissionLevel = AgentPermissionLevel.FULL_CONTROL),
        )
        val existingAi = engine.openLink("https://example.com/keep-me", actor = ActorKind.AI, agentId = "ai-1").value!!
        val allInvalid = engine.applyWorkspacePreset(
            presetName = "Broken",
            specs = listOf(PresetBubbleSpec(kind = BubbleKind.LINK, url = "ftp://not-http")),
            actor = ActorKind.AI,
            agentId = "ai-1",
            clearExistingAi = true,
            mode = PresetApplyMode.BEST_EFFORT,
        )
        assertFalse(allInvalid.ok)
        assertNotNull(engine.getBubble(existingAi.id), "Failed best-effort preset must not pre-wipe existing AI bubbles")
    }

    // -------------------------------------------------------------------------
    // 4. Strict Privacy Projection (`AgentWorkspaceView`) & Caption Scrubbing
    // -------------------------------------------------------------------------

    @Test
    fun strictPrivacyRedactsHumanNotesAndCaptionsAndScrubsOnToggle() {
        var now = 80_000L
        val engine = BubbleStateEngine(clock = { ++now })
        val dispatcher = RpcDispatcher(engine)

        // Start in Relaxed privacy so a notification preview caption gets stored
        engine.setStrictPrivacy(false)
        engine.setForegroundApp(
            ForegroundAppMetadata(
                packageName = "com.daylight.notes",
                activityClass = "com.daylight.notes.PrivateEntryActivity",
                isPrivacyFiltered = false,
            ),
        )

        val scratch = engine.openMicroTool(
            microToolSpec = MicroToolSpec(
                toolType = MicroToolType.SCRATCHPAD,
                title = "Private Journal",
                body = "SECRET_MEDICAL_NOTE_123",
            ),
            actor = ActorKind.HUMAN,
            shortCaption = "Private draft",
        ).value!!

        val quickCapture = engine.openMicroTool(
            microToolSpec = MicroToolSpec(
                toolType = MicroToolType.QUICK_CAPTURE,
                title = "Quick Note",
                body = "SECRET_PIN_9999",
            ),
            actor = ActorKind.HUMAN,
        ).value!!

        val conv = engine.openConversation(
            packageName = "org.thoughtcrime.securesms",
            conversationKey = "signal:mom",
            contactName = "Mom",
            actor = ActorKind.HUMAN,
        ).value!!
        engine.updateStatus(
            bubbleId = conv.id,
            statusGlyph = StatusGlyph.UNREAD_COUNT,
            shortCaption = "SECRET_SMS_PREVIEW: Meet at 5pm",
            unreadCount = 1,
            actor = ActorKind.SYSTEM,
        )

        // Verify strict privacy projection strips private note bodies & notification captions
        val strictSnap = engine.agentWorkspaceSnapshot(strictPrivacy = true)
        val encodedStrict = BubblesJson.encodeToString(
            com.daylight.solos.bubbles.core.model.WorkspaceSnapshot.serializer(),
            strictSnap,
        )
        assertFalse("SECRET_MEDICAL_NOTE_123" in encodedStrict)
        assertFalse("SECRET_PIN_9999" in encodedStrict)
        assertFalse("SECRET_SMS_PREVIEW" in encodedStrict)
        val strictFg = strictSnap.foregroundApp!!
        assertTrue(strictFg.isPrivacyFiltered)
        assertNull(strictFg.activityClass)

        val view = engine.agentWorkspaceView(strictPrivacy = true)
        assertTrue(view.strictPrivacyApplied)
        assertEquals(3, view.railLayout.visible.size)

        // Toggle Relaxed -> Strict must automatically scrub stale captions in engine state!
        engine.setStrictPrivacy(true)
        assertNull(engine.getBubble(conv.id)?.shortCaption)
        assertNull(engine.getBubble(scratch.id)?.shortCaption)

        // AI calling RPC bubbles.get_workspace receives the redacted projection (never raw note bodies!)
        val aiWsResp = BubblesJson.decodeFromString(
            RpcResponse.serializer(),
            dispatcher.dispatchJson(
                """{"jsonrpc":"2.0","id":"priv-1","caller":{"actor":"ai","agentId":"dive-ai"},"method":"bubbles.get_workspace","params":{}}""",
            ),
        )
        assertTrue(aiWsResp.ok)
        val aiWsJson = aiWsResp.result.toString()
        assertFalse("SECRET_MEDICAL_NOTE_123" in aiWsJson)
        assertFalse("SECRET_PIN_9999" in aiWsJson)
        assertFalse("SECRET_SMS_PREVIEW" in aiWsJson)

        // Human still sees their own full notes!
        assertEquals("SECRET_MEDICAL_NOTE_123", engine.getBubble(scratch.id)?.microToolSpec?.body)
        assertEquals("SECRET_PIN_9999", engine.getBubble(quickCapture.id)?.microToolSpec?.body)

        // updateStatus(..., clearCaption = true) genuinely clears a non-null caption
        val app = engine.openOrStageBubble(
            kind = BubbleKind.APP,
            target = BubbleTarget(packageName = "md.obsidian"),
            label = "Obsidian",
            monochromeIcon = MonochromeIcon(value = "md.obsidian"),
            actor = ActorKind.HUMAN,
            shortCaption = "Vault open",
        ).value!!
        assertEquals("Vault open", engine.getBubble(app.id)?.shortCaption)
        assertTrue(engine.updateStatus(app.id, StatusGlyph.IDLE, shortCaption = null, clearCaption = true).ok)
        assertNull(engine.getBubble(app.id)?.shortCaption)
    }

    // -------------------------------------------------------------------------
    // 5. Durable State Export -> Fresh Engine Rehydrate Round-Trip
    // -------------------------------------------------------------------------

    @Test
    fun exportAndRestorePersistedStateRoundTripsPinsVetosProfilesPreferencesAndAudit() {
        var now = 200_000L
        val engine1 = BubbleStateEngine(
            gatekeeper = AutonomyGatekeeper(defaultVetoCooldownMs = 60_000L),
            clock = { now },
        )
        engine1.registerAgentProfile(
            AgentPermissionProfile(
                agentId = "dive-ai",
                displayName = "Dive AI",
                permissionLevel = AgentPermissionLevel.FULL_CONTROL,
                allowedPackages = listOf("md.obsidian", "com.daylight.solos.bubbles"),
                maxStagedBubbles = 4,
                allowActivePresent = true,
            ),
        )
        engine1.setFocusMode(FocusMode.WRITING)
        engine1.setDefaultAutonomyTier(AutonomyTier.SUBTLE_NUDGE)
        engine1.setHighContrast(true)
        engine1.setRailAnchorEdge(AnchorEdge.LEFT)
        engine1.setAutoTuckRail(false)

        val persistentApp = engine1.openOrStageBubble(
            kind = BubbleKind.APP,
            target = BubbleTarget(packageName = "md.obsidian"),
            label = "Obsidian",
            monochromeIcon = MonochromeIcon(value = "md.obsidian"),
            actor = ActorKind.HUMAN,
            pinPolicy = PinPolicy.PERSISTENT,
            requestedPresentation = PresentationMode.EXPANDED_FLOATING,
        ).value!!
        engine1.setTaskId(persistentApp.id, 404)

        val ephemeralLink = engine1.openLink(
            url = "https://example.com/ephemeral",
            actor = ActorKind.HUMAN,
            pinPolicy = PinPolicy.EPHEMERAL,
        ).value!!

        val vetoedLink = engine1.openLink(
            url = "https://example.com/vetoed-article",
            actor = ActorKind.HUMAN,
        ).value!!
        engine1.dismissBubble(vetoedLink.id, ActorKind.HUMAN)

        val exported = engine1.exportPersistedState()
        val wireJson = BubblesJson.encodeToString(PersistedWorkspaceState.serializer(), exported)
        val decoded = BubblesJson.decodeFromString(PersistedWorkspaceState.serializer(), wireJson)

        // Restore into a brand-new engine (simulating cold process restart)
        now += 5_000L
        val engine2 = BubbleStateEngine(
            gatekeeper = AutonomyGatekeeper(defaultVetoCooldownMs = 60_000L),
            clock = { now },
        )
        engine2.restorePersistedState(decoded)

        // Persistent bubble survived with transient taskId stripped & hibernated; ephemeral bubble was NOT restored
        val restoredApp = engine2.getBubble(persistentApp.id)
        assertNotNull(restoredApp)
        assertEquals(PinPolicy.PERSISTENT, restoredApp.pinPolicy)
        assertEquals(PresentationMode.COLLAPSED_DOCK, restoredApp.presentation)
        assertNull(restoredApp.taskId)
        assertTrue(restoredApp.isHibernated)
        assertNull(engine2.getBubble(ephemeralLink.id))

        // Agent profile, focus mode, preferences, and audit entries survived
        val restoredProfile = engine2.getAgentProfile("dive-ai")
        assertNotNull(restoredProfile)
        assertEquals(AgentPermissionLevel.FULL_CONTROL, restoredProfile.permissionLevel)
        assertEquals(FocusMode.WRITING, engine2.snapshot().focusMode)
        assertEquals(AutonomyTier.SUBTLE_NUDGE, engine2.getDefaultAutonomyTier())
        assertTrue(engine2.getPreferences().highContrast)
        assertEquals(AnchorEdge.LEFT, engine2.getPreferences().railAnchorEdge)
        assertFalse(engine2.getPreferences().autoTuckRail)
        assertTrue(engine2.auditLog.size() >= 4)

        // Veto memory survived restart and STILL blocks AI from re-staging vetoed link!
        val blockedAfterRestart = engine2.openLink(
            url = "https://example.com/vetoed-article?utm_source=retry",
            actor = ActorKind.AI,
            agentId = "dive-ai",
        )
        assertFalse(blockedAfterRestart.ok)
        assertEquals(ErrorCode.DISMISSED_BY_USER, blockedAfterRestart.errorCode)
    }

    // -------------------------------------------------------------------------
    // 6. Unified RailLayout Overflow Consistency (6 bubbles & 2 active + 5 docked)
    // -------------------------------------------------------------------------

    @Test
    fun railLayoutProjectionNeverSilentlyHidesBubbles() {
        var now = 300_000L
        val engine = BubbleStateEngine(clock = { ++now }, maxDockedSlots = 5, maxActiveExpanded = 2)

        // 6 docked bubbles -> 5 visible, 1 overflow, hiddenCount == 1
        val ids = (1..6).map { i ->
            engine.openLink("https://example.com/item/$i", actor = ActorKind.HUMAN).value!!.id
        }
        val layout6 = engine.railLayout(maxVisibleSlots = 5)
        assertEquals(5, layout6.visible.size)
        assertEquals(1, layout6.overflow.size)
        assertEquals(1, layout6.hiddenCount)
        assertEquals(6, (layout6.visible + layout6.overflow).map { it.id }.toSet().size)

        // Expand 2 bubbles + stage 1 more -> 2 active + 5 docked = 7 total -> 5 visible (2 active + 3 docked), 2 overflow!
        engine.setPresentation(ids[0], PresentationMode.EXPANDED_FLOATING, ActorKind.HUMAN)
        engine.setPresentation(ids[1], PresentationMode.EXPANDED_SIDE_SHEET, ActorKind.HUMAN)
        engine.openLink("https://example.com/item/7", actor = ActorKind.HUMAN)
        val snap7 = engine.snapshot()
        val layout7 = computeRailLayout(snap7, maxVisibleSlots = 5)
        assertEquals(5, layout7.visible.size)
        assertEquals(2, layout7.overflow.size)
        assertEquals(2, layout7.hiddenCount)
        // Active bubbles occupy the first two visible slots
        assertEquals(setOf(ids[0], ids[1]), layout7.visible.take(2).map { it.id }.toSet())
        // Union of visible + overflow covers 100% of live bubbles
        assertEquals(7, (layout7.visible + layout7.overflow).map { it.id }.toSet().size)
    }

    // -------------------------------------------------------------------------
    // 7. URL Canonicalization (Case-Sensitive Path), Redirect Aliases & Distinct App Components
    // -------------------------------------------------------------------------

    @Test
    fun urlCanonicalizationPreservesPathCaseStripsTrackingAndTracksRedirects() {
        val upperPath = LinkTarget.canonicalizeUrl("https://EN.WIKIPEDIA.ORG:443/Wiki/CaseSensitive/?utm_source=hn&ref=front&K=Val#sec")
        val lowerPath = LinkTarget.canonicalizeUrl("https://en.wikipedia.org/wiki/casesensitive?gclid=123&K=Val")
        assertEquals("https://en.wikipedia.org/Wiki/CaseSensitive?K=Val", upperPath)
        assertEquals("https://en.wikipedia.org/wiki/casesensitive?K=Val", lowerPath)
        assertNotEquals(upperPath, lowerPath)

        // Redirect alias deduplication & veto across redirects
        var now = 400_000L
        val engine = BubbleStateEngine(clock = { ++now })
        engine.registerAgentProfile(AgentPermissionProfile(agentId = "agent-x", permissionLevel = AgentPermissionLevel.STAGE_ONLY))

        val shortLink = engine.openLink("https://short.example.com/AbC", actor = ActorKind.AI, agentId = "agent-x").value!!
        assertTrue(
            engine.updateLinkLoadState(
                bubbleId = shortLink.id,
                loadState = LinkLoadState.READY,
                finalUrl = "https://blog.example.com/Articles/LivePaper?utm_medium=social",
                actor = ActorKind.SYSTEM,
            ).ok,
        )

        // Re-opening either the original short URL OR the redirected final URL deduplicates to the same bubble!
        val reopenOriginal = engine.openLink("https://short.example.com/AbC?fbclid=77", actor = ActorKind.AI, agentId = "agent-x")
        val reopenFinal = engine.openLink("https://blog.example.com/Articles/LivePaper", actor = ActorKind.AI, agentId = "agent-x")
        assertEquals(shortLink.id, reopenOriginal.value?.id)
        assertEquals(shortLink.id, reopenFinal.value?.id)
        assertEquals(1, engine.listBubbles().size)

        // Human dismissal vetoes BOTH original and final redirected URLs
        assertTrue(engine.dismissBubble(shortLink.id, ActorKind.HUMAN).ok)
        assertEquals(
            ErrorCode.DISMISSED_BY_USER,
            engine.openLink("https://short.example.com/AbC", actor = ActorKind.AI, agentId = "agent-x").errorCode,
        )
        assertEquals(
            ErrorCode.DISMISSED_BY_USER,
            engine.openLink("https://blog.example.com/Articles/LivePaper", actor = ActorKind.AI, agentId = "agent-x").errorCode,
        )

        // Distinct components of the same package do NOT collapse into one bubble!
        val dispatcher = RpcDispatcher(engine)
        val c1 = BubblesJson.decodeFromString(
            RpcResponse.serializer(),
            dispatcher.dispatchJson(
                """{"jsonrpc":"2.0","id":"c1","caller":{"actor":"human"},"method":"bubbles.open_app","params":{"packageName":"com.example.multi","component":"com.example.multi/.EditorActivity","label":"Editor"}}""",
            ),
        )
        val c2 = BubblesJson.decodeFromString(
            RpcResponse.serializer(),
            dispatcher.dispatchJson(
                """{"jsonrpc":"2.0","id":"c2","caller":{"actor":"human"},"method":"bubbles.open_app","params":{"packageName":"com.example.multi","component":"com.example.multi/.PreviewActivity","label":"Preview"}}""",
            ),
        )
        assertTrue(c1.ok && c2.ok)
        val id1 = c1.result!!.jsonObject["id"]!!.jsonPrimitive.content
        val id2 = c2.result!!.jsonObject["id"]!!.jsonPrimitive.content
        assertNotEquals(id1, id2)
        assertEquals(2, engine.listBubbles().size)
    }

    // -------------------------------------------------------------------------
    // 8. AuditRingBuffer Forward Cursor Pagination Without Gaps
    // -------------------------------------------------------------------------

    @Test
    fun auditRingBufferForwardCursorPaginationNeverSkipsEntries() {
        val ring = AuditRingBuffer(capacity = 10)
        repeat(7) { idx ->
            ring.record(
                timestampEpochMs = 1000L + idx,
                actor = ActorKind.HUMAN,
                method = "bubbles.open_link",
                targetSummary = "item-$idx",
                outcome = AuditOutcome.ALLOWED,
            )
        }

        val collected = mutableListOf<Long>()
        var cursor = 0L
        var pages = 0
        while (true) {
            val page = ring.list(afterSeq = cursor, limit = 2)
            pages++
            collected.addAll(page.entries.map { it.seq })
            cursor = page.nextCursor
            if (!page.hasMore) break
            assertTrue(pages < 10, "Pagination loop failed to terminate")
        }

        assertEquals(listOf(1L, 2L, 3L, 4L, 5L, 6L, 7L), collected)
        assertEquals(4, pages) // [1,2], [3,4], [5,6], [7]
        assertEquals(listOf(6L, 7L), ring.latest(limit = 2).map { it.seq })
    }
}
