package com.daylight.solos.bubbles.controlplane

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import android.webkit.WebView
import android.widget.FrameLayout
import com.daylight.solos.bubbles.bridge.ActiveConversationNotification
import com.daylight.solos.bubbles.bridge.BubbleNotificationListenerService
import com.daylight.solos.bubbles.bridge.BubblesQuickSettingsTileService
import com.daylight.solos.bubbles.bridge.ConversationNotificationListener
import com.daylight.solos.bubbles.bridge.ConversationTargetResolver
import com.daylight.solos.bubbles.bridge.ExtractedArticle
import com.daylight.solos.bubbles.bridge.FreeformTaskLauncher
import com.daylight.solos.bubbles.bridge.LaunchStatus
import com.daylight.solos.bubbles.bridge.LinkInterceptActivity
import com.daylight.solos.bubbles.bridge.LinkPreloadListener
import com.daylight.solos.bubbles.bridge.LinkPreloadPool
import com.daylight.solos.bubbles.bridge.QuickSettingsTileDelegate
import com.daylight.solos.bubbles.bridge.QuickSettingsTileSnapshot
import com.daylight.solos.bubbles.bridge.WorkspaceAccessibilityService
import com.daylight.solos.bubbles.bridge.WorkspaceObserverListener
import com.daylight.solos.bubbles.bridge.WorkspaceShortcut
import com.daylight.solos.bubbles.core.engine.BubbleStateEngine
import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.model.AnchorEdge
import com.daylight.solos.bubbles.core.model.AutonomyTier
import com.daylight.solos.bubbles.core.model.BubbleKind
import com.daylight.solos.bubbles.core.model.BubbleState
import com.daylight.solos.bubbles.core.model.FocusMode
import com.daylight.solos.bubbles.core.model.ForegroundAppMetadata
import com.daylight.solos.bubbles.core.model.LinkLoadState
import com.daylight.solos.bubbles.core.model.PinPolicy
import com.daylight.solos.bubbles.core.model.PresentationMode
import com.daylight.solos.bubbles.core.model.RailState
import com.daylight.solos.bubbles.core.model.StatusGlyph
import com.daylight.solos.bubbles.core.model.WorkspaceSnapshot
import com.daylight.solos.bubbles.core.rpc.RpcDispatcher
import com.daylight.solos.bubbles.core.rpc.RpcRequest
import com.daylight.solos.bubbles.core.rpc.RpcResponse
import com.daylight.solos.bubbles.ui.BubbleRailOverlay
import com.daylight.solos.bubbles.ui.BubblesConsoleHost
import com.daylight.solos.bubbles.ui.BubblesSettingsActivity
import com.daylight.solos.bubbles.ui.BubblesUiRegistry
import com.daylight.solos.bubbles.ui.HoverPeekTooltip
import com.daylight.solos.bubbles.ui.LinkArticleContent
import com.daylight.solos.bubbles.ui.LinkReaderListener
import com.daylight.solos.bubbles.ui.LinkReaderOverlay
import com.daylight.solos.bubbles.ui.MicroToolListener
import com.daylight.solos.bubbles.ui.MicroToolOverlay
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/**
 * Persistent low-overhead foreground orchestration service for the Sol:OS Bubbles System on DC-1.
 *
 * Wires together:
 *  - `:core-state`: [BubbleStateEngine] + [RpcDispatcher] (via [BubblesRuntime])
 *  - `bridge/`: [FreeformTaskLauncher], [ConversationTargetResolver], [LinkPreloadPool],
 *    [LinkInterceptActivity], [BubbleNotificationListenerService], [WorkspaceAccessibilityService],
 *    [BubblesQuickSettingsTileService]
 *  - `ui/`: [BubbleRailOverlay], [HoverPeekTooltip], [LinkReaderOverlay], [MicroToolOverlay],
 *    [BubblesUiRegistry]
 *  - `controlplane/`: [LocalHttpControlServer] (`127.0.0.1:8765`) + [WorkspaceEventBus]
 *
 * Strictly enforces aggressive hibernation whenever any bubble transitions to `COLLAPSED_DOCK`
 * or `OVERFLOW` so MT8781 idle CPU & battery overhead stays near zero.
 */
class BubblesControlPlaneService : Service() {

    private val engine: BubbleStateEngine get() = BubblesRuntime.engine
    private val eventBus: WorkspaceEventBus get() = BubblesRuntime.eventBus
    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var freeformLauncher: FreeformTaskLauncher
    private lateinit var targetResolver: ConversationTargetResolver
    private lateinit var linkPreloadPool: LinkPreloadPool
    private lateinit var dispatcher: RpcDispatcher
    private lateinit var httpServer: LocalHttpControlServer

    private lateinit var hoverTooltip: HoverPeekTooltip
    private lateinit var railOverlay: BubbleRailOverlay
    private lateinit var linkReaderOverlay: LinkReaderOverlay
    private lateinit var microToolOverlay: MicroToolOverlay

    private val previousBubbles = mutableMapOf<String, BubbleState>()
    private var lastTileSignature: String = ""

    private val workspaceObserver = object : WorkspaceObserverListener {
        override fun onForegroundAppChanged(app: ForegroundAppMetadata) {
            val geom = freeformLauncher.currentDisplayGeometry()
            engine.updateEnvironment(
                foregroundApp = app,
                orientation = geom.orientation,
                viewport = geom.toViewportMetrics(),
            )
        }

        override fun onImeWindowChanged(imeVisible: Boolean) {
            engine.updateEnvironment(typingActive = imeVisible)
        }
    }

    private val shortcutListener = { shortcut: WorkspaceShortcut ->
        when (shortcut) {
            WorkspaceShortcut.ToggleRail -> {
                toggleRailVisibility()
                true
            }
            is WorkspaceShortcut.SummonSlot -> summonDockedSlot(shortcut.slotIndex)
            WorkspaceShortcut.CollapseActiveBubble -> collapseActiveBubblesIfAny()
        }
    }

    private val notificationListener = object : ConversationNotificationListener {
        override fun onConversationUpdated(conversation: ActiveConversationNotification) {
            val matching = engine.listBubbles().firstOrNull { b ->
                b.kind == BubbleKind.CONVERSATION &&
                    b.target.packageName == conversation.packageName &&
                    (
                        b.target.conversationKey == conversation.notificationKey ||
                            (conversation.shortcutId != null && b.target.shortcutId == conversation.shortcutId) ||
                            (conversation.locusId != null && b.target.locusId == conversation.locusId)
                        )
            } ?: return
            engine.updateStatus(
                bubbleId = matching.id,
                statusGlyph = if (conversation.unreadCount > 0) StatusGlyph.UNREAD_COUNT else StatusGlyph.IDLE,
                unreadCount = conversation.unreadCount,
                shortCaption = conversation.previewSnippet,
                actor = ActorKind.SYSTEM,
            )
        }
    }

    private val linkPreloadListener = LinkPreloadListener { bubbleId, link, article, errorMessage ->
        val updated = engine.updateLinkLoadState(
            bubbleId = bubbleId,
            loadState = link.loadState,
            loadProgress = link.loadProgress,
            title = article?.title ?: link.title,
            domain = article?.domain ?: link.domain,
            finalUrl = article?.finalUrl ?: link.finalUrl,
            readingTimeMin = article?.readingTimeMin ?: link.readingTimeMin,
            readerMode = link.readerMode,
        ).value ?: return@LinkPreloadListener

        if (updated.presentation == PresentationMode.EXPANDED_FLOATING ||
            updated.presentation == PresentationMode.EXPANDED_SIDE_SHEET
        ) {
            linkReaderOverlay.updateArticle(updated, buildArticleContent(updated, article, errorMessage))
        }
    }

    private val railListener = object : BubbleRailOverlay.Listener {
        override fun onBubbleClicked(bubble: BubbleState) {
            val isExpanded = bubble.presentation == PresentationMode.EXPANDED_FLOATING ||
                bubble.presentation == PresentationMode.EXPANDED_SIDE_SHEET
            val nextMode = if (isExpanded) {
                PresentationMode.COLLAPSED_DOCK
            } else {
                PresentationMode.EXPANDED_FLOATING
            }
            engine.setPresentation(
                bubbleId = bubble.id,
                presentation = nextMode,
                actor = ActorKind.HUMAN,
                reason = if (isExpanded) "Collapsed from rail" else "Expanded from rail",
            )
        }

        override fun onBubbleLongPressed(bubble: BubbleState) {
            val nextPolicy = when (bubble.pinPolicy) {
                PinPolicy.EPHEMERAL -> PinPolicy.SESSION_PINNED
                PinPolicy.SESSION_PINNED -> PinPolicy.PERSISTENT
                PinPolicy.PERSISTENT -> PinPolicy.EPHEMERAL
            }
            engine.updatePinPolicy(bubble.id, nextPolicy, ActorKind.HUMAN)
        }

        override fun onBubbleDismissed(bubble: BubbleState) {
            engine.dismissBubble(
                bubbleId = bubble.id,
                actor = ActorKind.HUMAN,
                recordUserVeto = true,
                reason = "Dismissed from Bubble Rail",
            )
        }

        override fun onRailStateChanged(railState: RailState) {
            engine.setRailState(railState)
        }

        override fun onAnchorEdgeChanged(anchorEdge: AnchorEdge, offsetY: Int) {
            BubblesRuntime.setRailAnchorEdge(anchorEdge)
        }

        override fun onClearAiClicked() {
            engine.clearAiStaged(agentId = null, includePinned = false)
        }

        override fun onTapOutsideExpanded() {
            collapseActiveBubblesIfAny()
        }

        override fun onStylusHoverChanged(active: Boolean, hoveredBubble: BubbleState?) {
            engine.updateEnvironment(stylusActive = active)
        }

        override fun onOpenSettingsClicked() {
            val settingsIntent = Intent(this@BubblesControlPlaneService, BubblesSettingsActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { startActivity(settingsIntent) }
        }
    }

    private val linkReaderListener = object : LinkReaderListener {
        override fun onToggleReaderMode(bubbleId: String, readerMode: Boolean) {
            val current = engine.getBubble(bubbleId) ?: return
            val link = current.target.link ?: return
            if (readerMode) {
                linkPreloadPool.detachWebView(bubbleId, hibernateAfterDetach = true)
            }
            engine.updateLinkLoadState(
                bubbleId = bubbleId,
                loadState = link.loadState,
                readerMode = readerMode,
            )
        }

        override fun onTogglePresentation(bubbleId: String, nextMode: PresentationMode) {
            engine.setPresentation(
                bubbleId = bubbleId,
                presentation = nextMode,
                actor = ActorKind.HUMAN,
                reason = "Switched link card presentation",
            )
        }

        override fun onOpenExternalBrowser(bubbleId: String, url: String) {
            linkPreloadPool.openInExternalBrowser(url)
            engine.setPresentation(
                bubbleId = bubbleId,
                presentation = PresentationMode.COLLAPSED_DOCK,
                actor = ActorKind.HUMAN,
                reason = "Opened in external browser",
            )
        }

        override fun onTogglePin(bubbleId: String, nextPolicy: PinPolicy) {
            engine.updatePinPolicy(bubbleId, nextPolicy, ActorKind.HUMAN)
        }

        override fun onCollapseToRail(bubbleId: String) {
            engine.setPresentation(
                bubbleId = bubbleId,
                presentation = PresentationMode.COLLAPSED_DOCK,
                actor = ActorKind.HUMAN,
                reason = "Collapsed link card",
            )
        }

        override fun onDismiss(bubbleId: String) {
            engine.dismissBubble(
                bubbleId = bubbleId,
                actor = ActorKind.HUMAN,
                recordUserVeto = true,
                reason = "Dismissed link card",
            )
        }

        override fun onUndoAiStage(bubbleId: String) {
            engine.dismissBubble(
                bubbleId = bubbleId,
                actor = ActorKind.HUMAN,
                recordUserVeto = true,
                reason = "Undid AI-staged link bubble",
            )
        }

        override fun onAttachWebView(bubbleId: String): WebView? {
            val bubble = engine.getBubble(bubbleId) ?: return null
            val link = bubble.target.link ?: return null
            if (linkPreloadPool.getLinkState(bubbleId) == null) {
                linkPreloadPool.enqueue(bubbleId, link)
            }
            val scratchContainer = FrameLayout(applicationContext)
            return linkPreloadPool.attachWebView(bubbleId, scratchContainer, monochromeCss = true)
        }

        override fun onDetachWebView(bubbleId: String, webView: WebView) {
            linkPreloadPool.detachWebView(bubbleId, hibernateAfterDetach = true)
        }
    }

    private val microToolListener = object : MicroToolListener {
        override fun onActionTriggered(bubbleId: String, actionId: String) {
            val current = engine.getBubble(bubbleId) ?: return
            when (actionId.lowercase()) {
                "dismiss", "close" -> engine.dismissBubble(
                    bubbleId = bubbleId,
                    actor = ActorKind.HUMAN,
                    recordUserVeto = true,
                    reason = "Micro-tool action: $actionId",
                )
                "approve", "done", "complete" -> engine.updateStatus(
                    bubbleId = bubbleId,
                    statusGlyph = StatusGlyph.DONE,
                    shortCaption = "Approved by human",
                    actor = ActorKind.HUMAN,
                    reason = "Micro-tool action: $actionId",
                )
                "pause" -> engine.updateStatus(
                    bubbleId = bubbleId,
                    statusGlyph = StatusGlyph.IDLE,
                    shortCaption = "Paused by human",
                    actor = ActorKind.HUMAN,
                    reason = "Micro-tool action: $actionId",
                )
                else -> engine.updateStatus(
                    bubbleId = bubbleId,
                    statusGlyph = current.statusGlyph,
                    shortCaption = "Action: $actionId",
                    actor = ActorKind.HUMAN,
                    reason = "Micro-tool action: $actionId",
                )
            }
        }

        override fun onChecklistToggled(bubbleId: String, itemId: String, checked: Boolean) {
            val spec = engine.getBubble(bubbleId)?.microToolSpec ?: return
            val updatedItems = spec.checklistItems.map { item ->
                if (item.id == itemId) item.copy(checked = checked) else item
            }
            engine.updateMicroToolSpec(bubbleId, spec.copy(checklistItems = updatedItems))
        }

        override fun onTextUpdated(bubbleId: String, text: String) {
            val spec = engine.getBubble(bubbleId)?.microToolSpec ?: return
            engine.updateMicroToolSpec(bubbleId, spec.copy(body = text))
        }

        override fun onTogglePresentation(bubbleId: String, nextMode: PresentationMode) {
            engine.setPresentation(
                bubbleId = bubbleId,
                presentation = nextMode,
                actor = ActorKind.HUMAN,
                reason = "Switched micro-tool presentation",
            )
        }

        override fun onTogglePin(bubbleId: String, nextPolicy: PinPolicy) {
            engine.updatePinPolicy(bubbleId, nextPolicy, ActorKind.HUMAN)
        }

        override fun onCollapseToRail(bubbleId: String) {
            engine.setPresentation(
                bubbleId = bubbleId,
                presentation = PresentationMode.COLLAPSED_DOCK,
                actor = ActorKind.HUMAN,
                reason = "Collapsed micro-tool card",
            )
        }

        override fun onDismiss(bubbleId: String) {
            engine.dismissBubble(
                bubbleId = bubbleId,
                actor = ActorKind.HUMAN,
                recordUserVeto = true,
                reason = "Dismissed micro-tool card",
            )
        }

        override fun onUndoAiStage(bubbleId: String) {
            engine.dismissBubble(
                bubbleId = bubbleId,
                actor = ActorKind.HUMAN,
                recordUserVeto = true,
                reason = "Undid AI-staged micro-tool",
            )
        }
    }

    private val quickSettingsDelegate = object : QuickSettingsTileDelegate {
        override fun getTileSnapshot(): QuickSettingsTileSnapshot {
            val snap = engine.snapshot()
            return QuickSettingsTileSnapshot(
                railVisible = BubblesRuntime.isOverlayRunning.value && snap.railState != RailState.HIDDEN,
                focusMode = snap.focusMode,
                dockedCount = snap.dockedBubbles.size,
                activeCount = snap.activeBubbles.size,
            )
        }

        override fun onToggleRailRequested() {
            toggleRailVisibility()
        }

        override fun onCycleFocusModeRequested() {
            val next = when (engine.snapshot().focusMode) {
                FocusMode.OFF -> FocusMode.READING
                FocusMode.READING -> FocusMode.WRITING
                FocusMode.WRITING -> FocusMode.DND
                FocusMode.DND -> FocusMode.OFF
            }
            engine.setFocusMode(next)
        }
    }

    private val consoleHost = object : BubblesConsoleHost {
        override val engine: BubbleStateEngine get() = BubblesRuntime.engine
        override val isOverlayRunning: StateFlow<Boolean> get() = BubblesRuntime.isOverlayRunning
        override val railAnchorEdge: StateFlow<AnchorEdge> get() = BubblesRuntime.railAnchorEdge
        override val autoTuckEnabled: StateFlow<Boolean> get() = BubblesRuntime.autoTuckEnabled
        override val defaultAutonomyTier: StateFlow<AutonomyTier> get() = BubblesRuntime.defaultAutonomyTier
        override val privacyFilterEnabled: StateFlow<Boolean> get() = BubblesRuntime.privacyFilterEnabled

        override fun startOverlay() {
            startOverlayMode()
        }

        override fun stopOverlay() {
            stopOverlayMode()
        }

        override fun setRailAnchorEdge(edge: AnchorEdge) {
            BubblesRuntime.setRailAnchorEdge(edge)
        }

        override fun setAutoTuckEnabled(enabled: Boolean) {
            BubblesRuntime.setAutoTuckEnabled(enabled)
        }

        override fun setDefaultAutonomyTier(tier: AutonomyTier) {
            BubblesRuntime.setDefaultAutonomyTier(tier)
        }

        override fun setPrivacyFilterEnabled(enabled: Boolean) {
            BubblesRuntime.setPrivacyFilterEnabled(enabled)
        }

        override fun onLinkBubbleStaged(bubbleId: String, url: String, readerMode: Boolean) {
            val bubble = engine.getBubble(bubbleId)
            val link = bubble?.target?.link ?: return
            linkPreloadPool.enqueue(bubbleId, link.copy(readerMode = readerMode))
        }

        override fun onAppBubbleExpandRequested(bubbleId: String) {
            engine.setPresentation(
                bubbleId = bubbleId,
                presentation = PresentationMode.EXPANDED_FLOATING,
                actor = ActorKind.HUMAN,
                reason = "Expanded from Companion Console",
            )
        }
    }

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
        startForeground(NOTIFICATION_ID, buildCalmNotification())

        freeformLauncher = FreeformTaskLauncher(applicationContext)
        targetResolver = ConversationTargetResolver(applicationContext, freeformLauncher)
        linkPreloadPool = LinkPreloadPool(applicationContext)
        linkPreloadPool.addListener(linkPreloadListener)

        hoverTooltip = HoverPeekTooltip(applicationContext)
        railOverlay = BubbleRailOverlay(applicationContext, hoverTooltip, railListener)
        linkReaderOverlay = LinkReaderOverlay(applicationContext, linkReaderListener)
        microToolOverlay = MicroToolOverlay(applicationContext, microToolListener)

        dispatcher = RpcDispatcher(engine = engine, targetProvider = targetResolver)
        httpServer = LocalHttpControlServer(
            engine = engine,
            eventBus = eventBus,
            rpcExecutor = ::handleDispatchedRpc,
        )

        // Bind global runtime, bridge callbacks, Quick Settings tile, and Settings Console host.
        BubblesRuntime.rpcExecutor = ::handleDispatchedRpc
        BubblesRuntime.onToggleRail = ::toggleRailVisibility
        BubblesRuntime.onStageLinkUrl = { url, title, reason -> stageLinkFromIntent(url, title, reason) }
        BubblesRuntime.onBubbleExpandRequested = { id ->
            engine.setPresentation(id, PresentationMode.EXPANDED_FLOATING, ActorKind.HUMAN)
        }
        BubblesRuntime.onBubbleHibernateRequested = { id -> hibernateBubbleResources(id) }
        BubblesRuntime.onRailAnchorEdgeChanged = { edge ->
            railOverlay.setAnchorEdge(edge)
            if (BubblesRuntime.isOverlayRunning.value && canDrawOverlays()) {
                railOverlay.renderWorkspace(engine.snapshot(), edge)
            }
        }
        BubblesRuntime.onAutoTuckChanged = { enabled -> railOverlay.setAutoTuckEnabled(enabled) }
        BubblesRuntime.onPrivacyFilterChanged = { enabled ->
            BubbleNotificationListenerService.allowMessageTextPreview.set(!enabled)
        }
        BubblesRuntime.setServiceRunning(true)

        BubblesUiRegistry.host = consoleHost
        BubblesQuickSettingsTileService.delegate = quickSettingsDelegate
        WorkspaceAccessibilityService.addObserverListener(workspaceObserver)
        WorkspaceAccessibilityService.addShortcutListener(shortcutListener)
        BubbleNotificationListenerService.addListener(notificationListener)
        LinkInterceptActivity.onLinkIntercepted = { intercepted ->
            stageLinkFromIntent(
                url = intercepted.url,
                title = intercepted.sharedTitle,
                reason = intercepted.referrerPackage?.let { "Link from $it" } ?: "Intercepted link",
            )
            true
        }

        // Seed initial display metrics into BubbleStateEngine.
        val displayGeom = freeformLauncher.currentDisplayGeometry()
        engine.updateEnvironment(
            orientation = displayGeom.orientation,
            viewport = displayGeom.toViewportMetrics(),
            foregroundApp = WorkspaceAccessibilityService.foregroundApp.value,
        )

        eventBus.start(applicationContext)
        httpServer.start()

        // Observe live workspace state transitions for UI rendering, task launching & hibernation.
        serviceScope.launch {
            engine.workspace.collect { snapshot ->
                onWorkspaceUpdated(snapshot)
            }
        }

        Log.i(TAG, "BubblesControlPlaneService ready; loopback HTTP on 127.0.0.1:${httpServer.boundPort()}")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START_OVERLAY -> startOverlayMode()
            ACTION_STOP_OVERLAY -> stopOverlayMode()
            ACTION_TOGGLE_RAIL -> toggleRailVisibility()
            ACTION_STAGE_LINK -> {
                val url = intent.getStringExtra(EXTRA_LINK_URL)
                    ?: intent.getStringExtra("extra_url")
                    ?: intent.dataString
                if (!url.isNullOrBlank()) {
                    stageLinkFromIntent(
                        url = url,
                        title = intent.getStringExtra(EXTRA_LINK_TITLE),
                        reason = intent.getStringExtra(EXTRA_LINK_REASON) ?: "Intercepted link",
                    )
                }
            }
            AdbBroadcastReceiver.ACTION_RPC -> {
                val payload = intent.getStringExtra(AdbBroadcastReceiver.EXTRA_PAYLOAD)
                val reqId = intent.getStringExtra(AdbBroadcastReceiver.EXTRA_REQUEST_ID) ?: "adb"
                if (!payload.isNullOrBlank()) {
                    val responseJson = httpServer.handleRpc(payload)
                    BubblesRuntime.lastRpcResponseJson = responseJson
                    AdbBroadcastReceiver.persistAndLogResponse(applicationContext, reqId, responseJson)
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        stopOverlayMode()
        httpServer.stop()
        eventBus.stop()
        linkPreloadPool.removeListener(linkPreloadListener)
        linkPreloadPool.shutdown()

        LinkInterceptActivity.onLinkIntercepted = null
        BubbleNotificationListenerService.removeListener(notificationListener)
        WorkspaceAccessibilityService.removeObserverListener(workspaceObserver)
        WorkspaceAccessibilityService.removeShortcutListener(shortcutListener)
        BubblesQuickSettingsTileService.delegate = null
        if (BubblesUiRegistry.host === consoleHost) {
            BubblesUiRegistry.host = null
        }

        railOverlay.destroy()
        linkReaderOverlay.destroy()
        microToolOverlay.destroy()
        hoverTooltip.destroy()

        BubblesRuntime.rpcExecutor = null
        BubblesRuntime.onToggleRail = null
        BubblesRuntime.onStageLinkUrl = null
        BubblesRuntime.onBubbleExpandRequested = null
        BubblesRuntime.onBubbleHibernateRequested = null
        BubblesRuntime.onRailAnchorEdgeChanged = null
        BubblesRuntime.onAutoTuckChanged = null
        BubblesRuntime.onPrivacyFilterChanged = null
        BubblesRuntime.setServiceRunning(false)
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    fun events() = eventBus.events

    private fun handleDispatchedRpc(request: RpcRequest): RpcResponse {
        return dispatcher.dispatch(request)
    }

    private fun onWorkspaceUpdated(snapshot: WorkspaceSnapshot) {
        val currentMap = LinkedHashMap<String, BubbleState>()
        for (b in snapshot.dockedBubbles) currentMap[b.id] = b
        for (b in snapshot.activeBubbles) currentMap[b.id] = b
        for (b in snapshot.overflowBubbles) currentMap[b.id] = b

        // 1. Evict dismissed link bubbles cleanly to free WebViews & RAM.
        for ((prevId, prevBubble) in previousBubbles) {
            if (!currentMap.containsKey(prevId)) {
                if (prevBubble.kind == BubbleKind.LINK) {
                    linkPreloadPool.evict(prevId)
                }
            }
        }

        // 2. React to newly staged bubbles, expansions, and hibernation transitions.
        for ((id, bubble) in currentMap) {
            val prev = previousBubbles[id]
            val wasExpanded = prev?.presentation == PresentationMode.EXPANDED_FLOATING ||
                prev?.presentation == PresentationMode.EXPANDED_SIDE_SHEET
            val isExpanded = bubble.presentation == PresentationMode.EXPANDED_FLOATING ||
                bubble.presentation == PresentationMode.EXPANDED_SIDE_SHEET

            // Enqueue Flynx background WebView preload as soon as a Link Bubble appears.
            if (bubble.kind == BubbleKind.LINK) {
                val link = bubble.target.link
                if (link != null && linkPreloadPool.getLinkState(id) == null) {
                    linkPreloadPool.enqueue(id, link)
                }
            }

            // Enforce aggressive hibernation whenever a bubble collapses to dock or overflow.
            if (wasExpanded && (bubble.presentation == PresentationMode.COLLAPSED_DOCK ||
                    bubble.presentation == PresentationMode.OVERFLOW)
            ) {
                hibernateBubbleResources(id, bubble)
            }

            // Launch Freeform Activity / Conversation target when an APP or CONVERSATION expands.
            if (isExpanded && (!wasExpanded || prev.presentation != bubble.presentation)) {
                if (bubble.kind == BubbleKind.APP || bubble.kind == BubbleKind.CONVERSATION) {
                    launchExternalBubbleTask(bubble)
                }
            }
        }

        previousBubbles.clear()
        previousBubbles.putAll(currentMap)

        // 3. Render overlays when permitted and overlay mode is active.
        if (BubblesRuntime.isOverlayRunning.value && canDrawOverlays()) {
            railOverlay.renderWorkspace(snapshot, BubblesRuntime.railAnchorEdge.value)
            syncExpandedOverlayCards(snapshot)
        } else {
            linkReaderOverlay.hide()
            microToolOverlay.hide()
        }

        // 4. Refresh Quick Settings tile when summary changes.
        val tileSig = "${BubblesRuntime.isOverlayRunning.value}:${snapshot.railState}:${snapshot.focusMode}:${snapshot.dockedBubbles.size}:${snapshot.activeBubbles.size}"
        if (tileSig != lastTileSignature) {
            lastTileSignature = tileSig
            BubblesQuickSettingsTileService.requestTileRefresh(applicationContext)
        }
    }

    private fun syncExpandedOverlayCards(snapshot: WorkspaceSnapshot) {
        // Keep LinkReaderOverlay and MicroToolOverlay strictly mutually exclusive on 4:3 portrait
        // so cards never overlap each other.
        val overlayCandidates = snapshot.activeBubbles.filter {
            it.kind == BubbleKind.LINK || it.kind == BubbleKind.MICRO_TOOL
        }
        val activeCard = overlayCandidates.maxByOrNull { it.updatedAtEpochMs }

        if (overlayCandidates.size > 1 && activeCard != null) {
            for (older in overlayCandidates) {
                if (older.id != activeCard.id) {
                    engine.setPresentation(
                        bubbleId = older.id,
                        presentation = PresentationMode.COLLAPSED_DOCK,
                        actor = ActorKind.SYSTEM,
                        reason = "Collapsed previous overlay card to prevent overlap",
                    )
                }
            }
        }

        // Never place a full-screen dismiss scrim above the active card or Bubble Rail
        // (cards provide explicit Collapse/Dismiss/<Esc> controls and 4:3 Side Sheet stays interactive).
        railOverlay.setExpandedCardScrimVisible(false)

        when (activeCard?.kind) {
            BubbleKind.LINK -> {
                microToolOverlay.hide()
                val cached = linkPreloadPool.getCachedArticle(activeCard.id)
                linkReaderOverlay.show(activeCard, buildArticleContent(activeCard, cached, null))
            }
            BubbleKind.MICRO_TOOL -> {
                linkReaderOverlay.hide()
                microToolOverlay.show(activeCard)
            }
            else -> {
                linkReaderOverlay.hide()
                microToolOverlay.hide()
            }
        }
    }

    private fun launchExternalBubbleTask(bubble: BubbleState) {
        serviceScope.launch(Dispatchers.IO) {
            val display = freeformLauncher.currentDisplayGeometry()
            val bounds = freeformLauncher.computeBounds(bubble.presentation, bubble.geometry, display)
            when (bubble.kind) {
                BubbleKind.APP -> {
                    val result = freeformLauncher.launch(bubble.target, bubble.presentation, bubble.geometry)
                    if (result.taskId != null) {
                        engine.setTaskId(bubble.id, result.taskId)
                    }
                    if (result.status == LaunchStatus.NON_RESIZABLE_FALLBACK_FULLSCREEN) {
                        engine.updateStatus(
                            bubbleId = bubble.id,
                            statusGlyph = StatusGlyph.IDLE,
                            shortCaption = result.notice ?: "Opened full-screen (non-resizable app)",
                            actor = ActorKind.SYSTEM,
                        )
                    } else if (result.status == LaunchStatus.FAILED) {
                        engine.updateStatus(
                            bubbleId = bubble.id,
                            statusGlyph = StatusGlyph.ERROR,
                            shortCaption = result.notice ?: "Unable to launch app",
                            actor = ActorKind.SYSTEM,
                        )
                    }
                }
                BubbleKind.CONVERSATION -> {
                    val result = targetResolver.launchConversation(bubble.target, bounds)
                    if (!result.ok) {
                        engine.updateStatus(
                            bubbleId = bubble.id,
                            statusGlyph = StatusGlyph.ERROR,
                            shortCaption = result.message ?: "Conversation target unavailable",
                            actor = ActorKind.SYSTEM,
                        )
                    }
                }
                else -> Unit
            }
        }
    }

    private fun hibernateBubbleResources(bubbleId: String, bubble: BubbleState? = engine.getBubble(bubbleId)) {
        val targetBubble = bubble ?: return
        when (targetBubble.kind) {
            BubbleKind.LINK -> {
                linkPreloadPool.detachWebView(bubbleId, hibernateAfterDetach = true)
                linkPreloadPool.hibernate(bubbleId)
            }
            BubbleKind.APP, BubbleKind.CONVERSATION -> {
                serviceScope.launch(Dispatchers.IO) {
                    val prevPkg = WorkspaceAccessibilityService.previousForegroundApp.value?.packageName
                    val collapsed = freeformLauncher.collapseOrHibernateTask(targetBubble.taskId, prevPkg)
                    if (!collapsed) {
                        WorkspaceAccessibilityService.collapseToPreviousApp(fallbackToBack = false)
                    }
                }
            }
            BubbleKind.MICRO_TOOL -> {
                // Native Compose/View micro-tool card is detached immediately by syncExpandedOverlayCards().
                microToolOverlay.hide()
            }
        }
    }

    private fun buildArticleContent(
        bubble: BubbleState,
        article: ExtractedArticle?,
        errorMessage: String?,
    ): LinkArticleContent {
        val link = bubble.target.link
        val domain = article?.domain ?: link?.domain ?: bubble.label
        val finalUrl = article?.finalUrl ?: link?.finalUrl ?: link?.url ?: ""
        val paragraphs = when {
            article != null && article.cleanParagraphs.isNotEmpty() -> article.cleanParagraphs
            article != null && article.textContent.isNotBlank() ->
                article.textContent.split("\n\n").map { it.trim() }.filter { it.isNotEmpty() }
            else -> emptyList()
        }
        return LinkArticleContent(
            title = article?.title ?: link?.title ?: bubble.label,
            byline = article?.byline,
            domain = domain,
            finalUrl = finalUrl,
            paragraphs = paragraphs,
            readingTimeMin = article?.readingTimeMin ?: link?.readingTimeMin,
            loadState = link?.loadState ?: LinkLoadState.QUEUED,
            loadProgress = link?.loadProgress,
            errorMessage = errorMessage,
        )
    }

    private fun startOverlayMode() {
        BubblesRuntime.setOverlayRunning(true)
        if (engine.snapshot().focusMode == FocusMode.OFF) {
            engine.setRailState(RailState.EXPANDED_PILL)
        } else if (engine.snapshot().railState == RailState.HIDDEN) {
            engine.setRailState(RailState.AUTO_TUCKED_TAB)
        }
        if (canDrawOverlays()) {
            val snap = engine.snapshot()
            railOverlay.setAutoTuckEnabled(BubblesRuntime.autoTuckEnabled.value)
            railOverlay.renderWorkspace(snap, BubblesRuntime.railAnchorEdge.value)
            syncExpandedOverlayCards(snap)
        }
    }

    private fun stopOverlayMode() {
        BubblesRuntime.setOverlayRunning(false)
        engine.setRailState(RailState.HIDDEN)
        linkReaderOverlay.hide()
        microToolOverlay.hide()
        hoverTooltip.hide()
        railOverlay.hide()
    }

    private fun toggleRailVisibility() {
        val current = engine.snapshot().railState
        val next = when (current) {
            RailState.HIDDEN -> RailState.EXPANDED_PILL
            RailState.AUTO_TUCKED_TAB -> RailState.EXPANDED_PILL
            RailState.EXPANDED_PILL -> RailState.AUTO_TUCKED_TAB
        }
        engine.setRailState(next)
        if (next != RailState.HIDDEN && !BubblesRuntime.isOverlayRunning.value) {
            startOverlayMode()
        }
    }

    private fun summonDockedSlot(slotIndex: Int): Boolean {
        val docked = engine.snapshot().dockedBubbles
        val bubble = docked.getOrNull(slotIndex - 1) ?: return false
        engine.setPresentation(
            bubbleId = bubble.id,
            presentation = PresentationMode.EXPANDED_FLOATING,
            actor = ActorKind.HUMAN,
            reason = "Summoned via Meta+$slotIndex",
        )
        return true
    }

    private fun collapseActiveBubblesIfAny(): Boolean {
        val active = engine.snapshot().activeBubbles
        if (active.isEmpty()) return false
        for (b in active) {
            engine.setPresentation(
                bubbleId = b.id,
                presentation = PresentationMode.COLLAPSED_DOCK,
                actor = ActorKind.HUMAN,
                reason = "Collapsed active bubble",
            )
        }
        return true
    }

    private fun stageLinkFromIntent(url: String, title: String?, reason: String?) {
        val res = engine.openLink(
            url = url,
            readerMode = true,
            title = title,
            actor = ActorKind.HUMAN,
            reason = reason,
            requestedPresentation = PresentationMode.COLLAPSED_DOCK,
            requestedAutonomyTier = AutonomyTier.SILENT_STAGE,
        )
        val staged = res.value
        val link = staged?.target?.link
        if (staged != null && link != null) {
            linkPreloadPool.enqueue(staged.id, link)
        }
        if (canDrawOverlays() && !BubblesRuntime.isOverlayRunning.value) {
            startOverlayMode()
        }
    }

    private fun canDrawOverlays(): Boolean = runCatching { Settings.canDrawOverlays(this) }.getOrDefault(false)

    private fun ensureNotificationChannel() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Sol:OS Bubbles Control Plane",
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            description = "Calm monochrome Bubble Rail & local AI control plane (127.0.0.1:8765)."
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
            setSound(null, null)
        }
        mgr.createNotificationChannel(channel)
    }

    private fun buildCalmNotification(): Notification {
        val launchIntent = Intent(this, BubblesSettingsActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        }
        val pending = PendingIntent.getActivity(
            this,
            0,
            launchIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Sol:OS Bubbles")
            .setContentText("Calm rail & local control plane active (127.0.0.1:8765)")
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pending)
            .build()
    }

    companion object {
        const val ACTION_START_OVERLAY: String = "com.daylight.solos.bubbles.ACTION_START_OVERLAY"
        const val ACTION_STOP_OVERLAY: String = "com.daylight.solos.bubbles.ACTION_STOP_OVERLAY"
        const val ACTION_TOGGLE_RAIL: String = "com.daylight.solos.bubbles.ACTION_TOGGLE_RAIL"
        const val ACTION_STAGE_LINK: String = "com.daylight.solos.bubbles.ACTION_STAGE_LINK"

        const val EXTRA_LINK_URL: String = "url"
        const val EXTRA_LINK_TITLE: String = "title"
        const val EXTRA_LINK_REASON: String = "reason"

        private const val TAG: String = "SolOsBubblesSvc"
        private const val CHANNEL_ID: String = "solos_bubbles_control_plane"
        private const val NOTIFICATION_ID: Int = 4107
    }
}
