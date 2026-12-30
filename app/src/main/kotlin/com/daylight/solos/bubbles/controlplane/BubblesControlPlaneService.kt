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
import com.daylight.solos.bubbles.bridge.ConversationLaunchOutcome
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
import com.daylight.solos.bubbles.bridge.ReaderBlockKind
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
import com.daylight.solos.bubbles.core.model.MicroToolType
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
import com.daylight.solos.bubbles.ui.ReaderBlock as UiReaderBlock
import com.daylight.solos.bubbles.ui.ReaderBlockType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Persistent low-overhead foreground orchestration service for the Sol:OS Bubbles System on DC-1.
 *
 * Wires together:
 *  - `controlplane/`: [WorkspaceRepository] (single authoritative engine + durable persistence +
 *    bearer auth), [LocalHttpControlServer] (`127.0.0.1:8765`), and [WorkspaceEventBus]
 *  - `bridge/`: [FreeformTaskLauncher] (truthful freeform verification + task cleanup),
 *    [ConversationTargetResolver] (full selector & tier fallthrough), [LinkPreloadPool]
 *    (single generation-safe scheduler + renderer-crash safety), [LinkInterceptActivity],
 *    [BubbleNotificationListenerService], [WorkspaceAccessibilityService],
 *    [BubblesQuickSettingsTileService]
 *  - `ui/`: [BubbleRailOverlay], [HoverPeekTooltip], [LinkReaderOverlay], [MicroToolOverlay],
 *    [BubblesUiRegistry] (system-wide High Contrast, Strict Privacy, local Scratchpad notes)
 */
class BubblesControlPlaneService : Service() {

    private val engine: BubbleStateEngine get() = WorkspaceRepository.engine
    private val eventBus: WorkspaceEventBus get() = WorkspaceRepository.eventBus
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
    private val bubbleTaskJobs = ConcurrentHashMap<String, Job>()
    private val _railOccupiedWidthDp = MutableStateFlow(0)
    private var lastTileSignature: String = ""

    private val workspaceObserver = object : WorkspaceObserverListener {
        override fun onForegroundAppChanged(app: ForegroundAppMetadata) {
            val geom = freeformLauncher.currentDisplayGeometry()
            engine.patchEnvironment {
                copy(
                    foregroundApp = app,
                    orientation = geom.orientation,
                    viewport = geom.toViewportMetrics(),
                )
            }
        }

        override fun onImeWindowChanged(imeVisible: Boolean) {
            // Atomic single-field setter: never overwrites concurrent human focusMode changes.
            engine.setTypingActive(imeVisible)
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
            syncConversationNotification(conversation)
        }

        override fun onSnapshotReconciled(active: List<ActiveConversationNotification>) {
            for (conv in active) {
                syncConversationNotification(conv)
            }
        }
    }

    private fun syncConversationNotification(conversation: ActiveConversationNotification) {
        val matching = engine.listBubbles().firstOrNull { b ->
            b.kind == BubbleKind.CONVERSATION &&
                b.target.packageName == conversation.packageName &&
                (
                    b.target.conversationKey == conversation.notificationKey ||
                        (conversation.shortcutId != null && b.target.shortcutId == conversation.shortcutId) ||
                        (conversation.bubbleShortcutId != null && b.target.shortcutId == conversation.bubbleShortcutId) ||
                        (conversation.locusId != null && b.target.locusId == conversation.locusId)
                    )
        } ?: return

        val strict = WorkspaceRepository.strictPrivacy.value
        engine.updateStatus(
            bubbleId = matching.id,
            statusGlyph = if (conversation.unreadCount > 0) StatusGlyph.UNREAD_COUNT else StatusGlyph.IDLE,
            unreadCount = conversation.unreadCount,
            shortCaption = if (strict) null else conversation.previewSnippet,
            clearCaption = strict,
            actor = ActorKind.SYSTEM,
        )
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
            actor = ActorKind.SYSTEM,
        ).value ?: return@LinkPreloadListener

        if (BubblesRuntime.isOverlayRunning.value &&
            (updated.presentation == PresentationMode.EXPANDED_FLOATING ||
                updated.presentation == PresentationMode.EXPANDED_SIDE_SHEET)
        ) {
            linkReaderOverlay.updateArticle(updated, buildArticleContent(updated, article, errorMessage))
        }
    }

    private val railListener = object : BubbleRailOverlay.Listener {
        override fun onBubbleClicked(bubble: BubbleState) {
            toggleBubbleExpansion(bubble, reasonPrefix = "rail")
        }

        override fun onBubbleLongPressed(bubble: BubbleState) {
            val nextPolicy = when (bubble.pinPolicy) {
                PinPolicy.EPHEMERAL -> PinPolicy.SESSION_PINNED
                PinPolicy.SESSION_PINNED -> PinPolicy.PERSISTENT
                PinPolicy.PERSISTENT -> PinPolicy.EPHEMERAL
            }
            engine.updatePinPolicy(bubble.id, nextPolicy, ActorKind.HUMAN)
            WorkspaceRepository.schedulePersist(immediate = true)
        }

        override fun onBubblePinToggled(bubble: BubbleState, nextPolicy: PinPolicy) {
            engine.updatePinPolicy(bubble.id, nextPolicy, ActorKind.HUMAN)
            WorkspaceRepository.schedulePersist(immediate = true)
        }

        override fun onBubbleDockToggled(bubble: BubbleState) {
            toggleBubbleExpansion(bubble, reasonPrefix = "accessibility action")
        }

        override fun onBubbleDismissed(bubble: BubbleState) {
            engine.dismissBubble(
                bubbleId = bubble.id,
                actor = ActorKind.HUMAN,
                recordUserVeto = true,
                reason = "Dismissed from Bubble Rail",
            )
            WorkspaceRepository.schedulePersist(immediate = true)
        }

        override fun onBubbleUndoDismiss(bubble: BubbleState) {
            restoreDismissedBubble(bubble)
        }

        override fun onRailStateChanged(railState: RailState) {
            engine.setRailState(railState)
        }

        override fun onAnchorEdgeChanged(anchorEdge: AnchorEdge, offsetY: Int) {
            BubblesRuntime.setRailAnchorEdge(anchorEdge)
        }

        override fun onRailBoundsChanged(occupiedWidthDp: Int, anchorEdge: AnchorEdge, railState: RailState) {
            _railOccupiedWidthDp.value = if (railState == RailState.HIDDEN || !BubblesRuntime.isOverlayRunning.value) {
                0
            } else {
                occupiedWidthDp.coerceAtLeast(0)
            }
        }

        override fun onClearAiClicked() {
            engine.clearAiStagedResult(actor = ActorKind.HUMAN, includePinned = false)
            WorkspaceRepository.schedulePersist(immediate = true)
        }

        override fun onTapOutsideExpanded() {
            collapseActiveBubblesIfAny()
        }

        override fun onStylusHoverChanged(active: Boolean, hoveredBubble: BubbleState?) {
            // Hovering over the Bubble Rail is tracked locally inside BubbleRailOverlay (`hoveringRail`)
            // and must NOT assert global inking (`stylusActive`), which would conflict with hover-peek.
        }

        override fun onOpenSettingsClicked() {
            val settingsIntent = Intent(this@BubblesControlPlaneService, BubblesSettingsActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            runCatching { startActivity(settingsIntent) }
        }
    }

    private fun toggleBubbleExpansion(bubble: BubbleState, reasonPrefix: String) {
        val isExpanded = isExpandedPresentation(bubble.presentation)
        val nextMode = if (isExpanded) {
            PresentationMode.COLLAPSED_DOCK
        } else {
            PresentationMode.EXPANDED_FLOATING
        }
        engine.setPresentation(
            bubbleId = bubble.id,
            presentation = nextMode,
            actor = ActorKind.HUMAN,
            reason = if (isExpanded) "Collapsed from $reasonPrefix" else "Expanded from $reasonPrefix",
        )
    }

    private fun restoreDismissedBubble(bubble: BubbleState) {
        engine.clearVeto(bubble.target.canonicalKey())
        when (bubble.kind) {
            BubbleKind.LINK -> {
                val link = bubble.target.link ?: return
                engine.openLink(
                    url = link.url,
                    readerMode = link.readerMode,
                    label = bubble.label,
                    title = link.title,
                    domain = link.domain,
                    actor = ActorKind.HUMAN,
                    reason = "Undo rail dismissal",
                    requestedPresentation = PresentationMode.COLLAPSED_DOCK,
                    pinPolicy = bubble.pinPolicy,
                    geometry = bubble.geometry,
                )
            }
            BubbleKind.CONVERSATION -> {
                val pkg = bubble.target.packageName
                if (pkg.isBlank()) return
                engine.openConversation(
                    packageName = pkg,
                    shortcutId = bubble.target.shortcutId,
                    locusId = bubble.target.locusId,
                    conversationKey = bubble.target.conversationKey,
                    intentUri = bubble.target.intentUri,
                    contactName = bubble.label,
                    label = bubble.label,
                    actor = ActorKind.HUMAN,
                    reason = "Undo rail dismissal",
                    requestedPresentation = PresentationMode.COLLAPSED_DOCK,
                    pinPolicy = bubble.pinPolicy,
                    geometry = bubble.geometry,
                )
            }
            BubbleKind.MICRO_TOOL -> {
                val spec = bubble.microToolSpec ?: return
                engine.openMicroTool(
                    microToolSpec = spec,
                    label = bubble.label,
                    id = bubble.id,
                    monochromeIcon = bubble.monochromeIcon,
                    actor = ActorKind.HUMAN,
                    reason = "Undo rail dismissal",
                    requestedPresentation = PresentationMode.COLLAPSED_DOCK,
                    pinPolicy = bubble.pinPolicy,
                    geometry = bubble.geometry,
                )
            }
            BubbleKind.APP -> {
                engine.openOrStageBubble(
                    id = bubble.id,
                    kind = BubbleKind.APP,
                    target = bubble.target,
                    label = bubble.label,
                    monochromeIcon = bubble.monochromeIcon,
                    actor = ActorKind.HUMAN,
                    reason = "Undo rail dismissal",
                    requestedPresentation = PresentationMode.COLLAPSED_DOCK,
                    pinPolicy = bubble.pinPolicy,
                    geometry = bubble.geometry,
                )
            }
        }
        WorkspaceRepository.schedulePersist(immediate = true)
    }

    private val linkReaderListener = object : LinkReaderListener {
        override fun onToggleReaderMode(bubbleId: String, readerMode: Boolean) {
            val current = engine.getBubble(bubbleId) ?: return
            val link = current.target.link ?: return
            linkPreloadPool.syncReaderMode(bubbleId, readerMode)
            if (readerMode) {
                linkPreloadPool.detachWebView(bubbleId, hibernateAfterDetach = true)
            }
            engine.updateLinkLoadState(
                bubbleId = bubbleId,
                loadState = link.loadState,
                readerMode = readerMode,
                actor = ActorKind.HUMAN,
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

        override fun onOpenExternalBrowser(bubbleId: String, url: String): Boolean {
            val opened = linkPreloadPool.openInExternalBrowser(url)
            if (opened) {
                engine.setPresentation(
                    bubbleId = bubbleId,
                    presentation = PresentationMode.COLLAPSED_DOCK,
                    actor = ActorKind.HUMAN,
                    reason = "Opened in external browser",
                )
            }
            return opened
        }

        override fun onRetryLoad(bubbleId: String) {
            linkPreloadPool.retry(bubbleId)
        }

        override fun onTogglePin(bubbleId: String, nextPolicy: PinPolicy) {
            engine.updatePinPolicy(bubbleId, nextPolicy, ActorKind.HUMAN)
            WorkspaceRepository.schedulePersist(immediate = true)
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
            WorkspaceRepository.schedulePersist(immediate = true)
        }

        override fun onUndoAiStage(bubbleId: String) {
            engine.dismissBubble(
                bubbleId = bubbleId,
                actor = ActorKind.HUMAN,
                recordUserVeto = true,
                reason = "Undid AI-staged link bubble",
            )
            WorkspaceRepository.schedulePersist(immediate = true)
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
                "dismiss", "close" -> {
                    engine.dismissBubble(
                        bubbleId = bubbleId,
                        actor = ActorKind.HUMAN,
                        recordUserVeto = true,
                        reason = "Micro-tool action: $actionId",
                    )
                    WorkspaceRepository.schedulePersist(immediate = true)
                }
                "save_note", "capture_save" -> {
                    val savedText = WorkspaceRepository.getLocalNote(bubbleId)
                        ?: current.microToolSpec?.body
                        ?: ""
                    WorkspaceRepository.saveLocalNote(bubbleId, savedText)
                    engine.updateStatus(
                        bubbleId = bubbleId,
                        statusGlyph = StatusGlyph.DONE,
                        shortCaption = if (WorkspaceRepository.strictPrivacy.value) null else "Saved locally",
                        clearCaption = WorkspaceRepository.strictPrivacy.value,
                        actor = ActorKind.HUMAN,
                        reason = "Saved local note",
                    )
                }
                "capture_clear" -> {
                    WorkspaceRepository.clearLocalNote(bubbleId)
                    engine.updateStatus(
                        bubbleId = bubbleId,
                        statusGlyph = StatusGlyph.IDLE,
                        shortCaption = null,
                        clearCaption = true,
                        actor = ActorKind.HUMAN,
                        reason = "Cleared local note",
                    )
                }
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
            // Always persist human Scratchpad / QuickCapture text in app-private local storage.
            WorkspaceRepository.saveLocalNote(bubbleId, text)
            val isPrivateNoteTool = spec.toolType == MicroToolType.SCRATCHPAD ||
                spec.toolType == MicroToolType.QUICK_CAPTURE
            if (!isPrivateNoteTool || !WorkspaceRepository.strictPrivacy.value) {
                engine.updateMicroToolSpec(bubbleId, spec.copy(body = text))
            }
        }

        override fun onSaveLocalNote(bubbleId: String, text: String): Boolean {
            WorkspaceRepository.saveLocalNote(bubbleId, text)
            return true
        }

        override fun onLoadLocalNote(bubbleId: String): String? =
            WorkspaceRepository.getLocalNote(bubbleId)

        override fun onClearLocalNote(bubbleId: String): Boolean {
            WorkspaceRepository.clearLocalNote(bubbleId)
            return true
        }

        override fun onStylusInkingChanged(bubbleId: String, inking: Boolean) {
            engine.setStylusActive(inking)
            railOverlay.setInkingActive(inking)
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
            WorkspaceRepository.schedulePersist(immediate = true)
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
            WorkspaceRepository.schedulePersist(immediate = true)
        }

        override fun onUndoAiStage(bubbleId: String) {
            engine.dismissBubble(
                bubbleId = bubbleId,
                actor = ActorKind.HUMAN,
                recordUserVeto = true,
                reason = "Undid AI-staged micro-tool",
            )
            WorkspaceRepository.schedulePersist(immediate = true)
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
            engine.setFocusMode(next, actor = ActorKind.HUMAN, reason = "Cycled from Quick Settings")
            WorkspaceRepository.schedulePersist(immediate = true)
        }
    }

    private val consoleHost = object : BubblesConsoleHost {
        override val engine: BubbleStateEngine get() = WorkspaceRepository.engine
        override val isOverlayRunning: StateFlow<Boolean> get() = WorkspaceRepository.isOverlayRunning
        override val railAnchorEdge: StateFlow<AnchorEdge> get() = WorkspaceRepository.railAnchorEdge
        override val autoTuckEnabled: StateFlow<Boolean> get() = WorkspaceRepository.autoTuckEnabled
        override val defaultAutonomyTier: StateFlow<AutonomyTier> get() = WorkspaceRepository.defaultAutonomyTier
        override val privacyFilterEnabled: StateFlow<Boolean> get() = WorkspaceRepository.strictPrivacy
        override val highContrastEnabled: StateFlow<Boolean> get() = WorkspaceRepository.highContrast
        override val railOccupiedWidthDp: StateFlow<Int> get() = _railOccupiedWidthDp.asStateFlow()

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

        override fun setHighContrastEnabled(enabled: Boolean) {
            BubblesRuntime.setHighContrast(enabled)
        }

        override fun onLinkBubbleStaged(bubbleId: String, url: String, readerMode: Boolean) {
            // Single scheduler invariant: `onWorkspaceUpdated` handles idempotent LinkPreloadPool
            // enqueueing; here we only sync readerMode preference if already tracked.
            linkPreloadPool.syncReaderMode(bubbleId, readerMode)
        }

        override fun onOpenExternalBrowser(bubbleId: String, url: String): Boolean {
            val opened = linkPreloadPool.openInExternalBrowser(url)
            if (opened) {
                engine.setPresentation(
                    bubbleId = bubbleId,
                    presentation = PresentationMode.COLLAPSED_DOCK,
                    actor = ActorKind.HUMAN,
                    reason = "Opened in external browser from Console",
                )
            }
            return opened
        }

        override fun saveLocalScratchpadNote(bubbleId: String, text: String): Boolean {
            WorkspaceRepository.saveLocalNote(bubbleId, text)
            return true
        }

        override fun loadLocalScratchpadNote(bubbleId: String): String? =
            WorkspaceRepository.getLocalNote(bubbleId)

        override fun clearLocalScratchpadNote(bubbleId: String): Boolean {
            WorkspaceRepository.clearLocalNote(bubbleId)
            return true
        }
    }

    override fun onCreate() {
        super.onCreate()
        // Rehydrate single authoritative WorkspaceRepository + bearer tokens BEFORE serving traffic!
        WorkspaceRepository.initialize(applicationContext)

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
            authManager = WorkspaceRepository.authManager,
        )

        // Apply persisted High Contrast & Strict Privacy preferences system-wide immediately.
        applyHighContrastToAllOverlays(WorkspaceRepository.highContrast.value)
        applyStrictPrivacy(WorkspaceRepository.strictPrivacy.value)
        railOverlay.setAutoTuckEnabled(WorkspaceRepository.autoTuckEnabled.value)
        railOverlay.setAnchorEdge(WorkspaceRepository.railAnchorEdge.value)
        linkPreloadPool.setPreloadingEnabled(BubblesRuntime.isOverlayRunning.value)

        // Bind global runtime, bridge callbacks, Quick Settings tile, and Settings Console host.
        BubblesRuntime.rpcExecutor = ::handleDispatchedRpc
        BubblesRuntime.onToggleRail = ::toggleRailVisibility
        BubblesRuntime.onStageLinkUrl = { url, title, reason -> stageLinkFromIntent(url, title, reason) }
        BubblesRuntime.onRailAnchorEdgeChanged = { edge ->
            railOverlay.setAnchorEdge(edge)
            if (BubblesRuntime.isOverlayRunning.value && canDrawOverlays()) {
                railOverlay.renderWorkspace(engine.snapshot(), edge)
            }
        }
        BubblesRuntime.onAutoTuckChanged = { enabled ->
            railOverlay.setAutoTuckEnabled(enabled)
        }
        BubblesRuntime.onPrivacyFilterChanged = { strict ->
            applyStrictPrivacy(strict)
        }
        BubblesRuntime.onHighContrastChanged = { enabled ->
            applyHighContrastToAllOverlays(enabled)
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

        // Seed initial display metrics atomically into BubbleStateEngine.
        val displayGeom = freeformLauncher.currentDisplayGeometry()
        engine.patchEnvironment {
            copy(
                orientation = displayGeom.orientation,
                viewport = displayGeom.toViewportMetrics(),
                foregroundApp = WorkspaceAccessibilityService.foregroundApp.value ?: foregroundApp,
            )
        }

        eventBus.start(applicationContext)
        val httpBound = httpServer.start()
        if (httpBound) {
            Log.i(TAG, "BubblesControlPlaneService ready; authenticated HTTP on 127.0.0.1:${httpServer.boundPort()}")
        } else {
            Log.e(
                TAG,
                "BubblesControlPlaneService failed to bind loopback HTTP server: ${httpServer.lastStartError() ?: "unknown error"}",
            )
        }

        // Observe live workspace state transitions for UI rendering, task launching & hibernation.
        serviceScope.launch {
            engine.workspace.collect { snapshot ->
                onWorkspaceUpdated(snapshot)
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Ensure durable rehydration on START_STICKY null-intent restart as well.
        WorkspaceRepository.initialize(applicationContext)

        if (intent == null) {
            // Process was recreated by Android via START_STICKY: re-render restored persistent pins
            // if overlay permission is granted and persistent bubbles exist.
            val snap = engine.snapshot()
            if (canDrawOverlays() && (snap.dockedBubbles.isNotEmpty() || snap.overflowBubbles.isNotEmpty())) {
                startOverlayMode()
            }
            return START_STICKY
        }

        when (intent.action) {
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
        }
        return START_STICKY
    }

    override fun onDestroy() {
        WorkspaceRepository.persistNow()
        stopOverlayMode()
        bubbleTaskJobs.values.forEach { it.cancel() }
        bubbleTaskJobs.clear()

        httpServer.stop()
        eventBus.stop()
        linkPreloadPool.removeListener(linkPreloadListener)
        linkPreloadPool.shutdown()

        LinkInterceptActivity.onLinkIntercepted = null
        BubbleNotificationListenerService.removeListener(notificationListener)
        WorkspaceAccessibilityService.removeObserverListener(workspaceObserver)
        WorkspaceAccessibilityService.removeShortcutListener(shortcutListener)
        BubblesQuickSettingsTileService.delegate = null

        // Hand off UI registry to a standalone host backed by the SAME WorkspaceRepository.engine
        // so BubblesSettingsActivity never splits workspaces when the service stops.
        if (BubblesUiRegistry.host === consoleHost) {
            BubblesUiRegistry.host = WorkspaceRepository.createStandaloneConsoleHost(applicationContext)
        }

        railOverlay.destroy()
        linkReaderOverlay.destroy()
        microToolOverlay.destroy()
        hoverTooltip.destroy()

        BubblesRuntime.rpcExecutor = null
        BubblesRuntime.onToggleRail = null
        BubblesRuntime.onStageLinkUrl = null
        BubblesRuntime.onRailAnchorEdgeChanged = null
        BubblesRuntime.onAutoTuckChanged = null
        BubblesRuntime.onPrivacyFilterChanged = null
        BubblesRuntime.onHighContrastChanged = null
        BubblesRuntime.setServiceRunning(false)
        serviceScope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    fun events() = eventBus.events

    private fun handleDispatchedRpc(request: RpcRequest): RpcResponse {
        val response = dispatcher.dispatch(request)
        if (response.ok) {
            WorkspaceRepository.schedulePersist(immediate = false)
        }
        return response
    }

    private fun applyHighContrastToAllOverlays(enabled: Boolean) {
        railOverlay.setHighContrast(enabled)
        linkReaderOverlay.setHighContrast(enabled)
        microToolOverlay.setHighContrast(enabled)
    }

    private fun applyStrictPrivacy(strict: Boolean) {
        BubbleNotificationListenerService.setAllowMessageTextPreview(!strict)
        microToolOverlay.setStrictPrivacy(strict)
    }

    private fun onWorkspaceUpdated(snapshot: WorkspaceSnapshot) {
        val currentMap = LinkedHashMap<String, BubbleState>()
        for (b in snapshot.dockedBubbles) currentMap[b.id] = b
        for (b in snapshot.activeBubbles) currentMap[b.id] = b
        for (b in snapshot.overflowBubbles) currentMap[b.id] = b

        val overlayActive = BubblesRuntime.isOverlayRunning.value

        // 1. Clean up removed / dismissed bubbles (Links, Apps, Conversations).
        for ((prevId, prevBubble) in previousBubbles) {
            if (!currentMap.containsKey(prevId)) {
                bubbleTaskJobs.remove(prevId)?.cancel()
                when (prevBubble.kind) {
                    BubbleKind.LINK -> linkPreloadPool.evict(prevId)
                    BubbleKind.APP, BubbleKind.CONVERSATION -> {
                        if (prevBubble.taskId != null || isExpandedPresentation(prevBubble.presentation)) {
                            cleanupDismissedExternalTask(prevBubble)
                        }
                    }
                    BubbleKind.MICRO_TOOL -> Unit
                }
            }
        }

        // 2. React to newly staged bubbles, expansions, and hibernation transitions.
        for ((id, bubble) in currentMap) {
            val prev = previousBubbles[id]
            val wasExpanded = prev != null && isExpandedPresentation(prev.presentation)
            val isExpanded = isExpandedPresentation(bubble.presentation)

            // Single scheduler for Flynx Link Preload Pool (idempotent across QUEUED/LOADING/READY).
            // Suspend background preloads cleanly whenever overlay rail is stopped!
            if (bubble.kind == BubbleKind.LINK && overlayActive) {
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

            // Launch Freeform Activity / Conversation target when an APP or CONVERSATION expands
            // (suspended when overlay rail is stopped to avoid unsolicited background launches).
            if (overlayActive && isExpanded && (!wasExpanded || prev.presentation != bubble.presentation)) {
                if (bubble.kind == BubbleKind.APP || bubble.kind == BubbleKind.CONVERSATION) {
                    launchExternalBubbleTask(bubble)
                }
            }
        }

        previousBubbles.clear()
        previousBubbles.putAll(currentMap)

        // 3. Render overlays when permitted and overlay mode is active.
        if (overlayActive && canDrawOverlays()) {
            railOverlay.renderWorkspace(snapshot, WorkspaceRepository.railAnchorEdge.value)
            syncExpandedOverlayCards(snapshot)
        } else {
            linkReaderOverlay.hide()
            microToolOverlay.hide()
        }

        // 4. Refresh Quick Settings tile when summary changes.
        val tileSig = "$overlayActive:${snapshot.railState}:${snapshot.focusMode}:${snapshot.dockedBubbles.size}:${snapshot.activeBubbles.size}"
        if (tileSig != lastTileSignature) {
            lastTileSignature = tileSig
            BubblesQuickSettingsTileService.requestTileRefresh(applicationContext)
        }
    }

    private fun syncExpandedOverlayCards(snapshot: WorkspaceSnapshot) {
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
        val launchGen = bubble.generation
        bubbleTaskJobs[bubble.id]?.cancel()
        bubbleTaskJobs[bubble.id] = serviceScope.launch(Dispatchers.IO) {
            val display = freeformLauncher.currentDisplayGeometry()
            val bounds = freeformLauncher.computeBounds(bubble.presentation, bubble.geometry, display)
            when (bubble.kind) {
                BubbleKind.APP -> {
                    val result = freeformLauncher.launch(bubble.target, bubble.presentation, bubble.geometry)
                    // Correlate with (bubbleId, generation) so stale launches never mutate a collapsed/dismissed bubble.
                    val latest = engine.getBubble(bubble.id) ?: return@launch
                    if (latest.generation != launchGen || !isExpandedPresentation(latest.presentation)) {
                        if (result.taskId != null) {
                            freeformLauncher.collapseOrHibernateTask(
                                taskId = result.taskId,
                                previousPackageName = WorkspaceAccessibilityService.previousForegroundApp.value?.packageName,
                            )
                        }
                        return@launch
                    }
                    if (result.taskId != null) {
                        engine.setTaskId(bubble.id, result.taskId)
                    }
                    when (result.status) {
                        LaunchStatus.FREEFORM_CONFIRMED -> {
                            engine.updateStatus(
                                bubbleId = bubble.id,
                                statusGlyph = StatusGlyph.IDLE,
                                shortCaption = null,
                                clearCaption = true,
                                actor = ActorKind.SYSTEM,
                            )
                        }
                        LaunchStatus.FREEFORM_REQUESTED_UNVERIFIED -> {
                            engine.updateStatus(
                                bubbleId = bubble.id,
                                statusGlyph = StatusGlyph.IDLE,
                                shortCaption = result.notice ?: "Launched (window mode unverified)",
                                actor = ActorKind.SYSTEM,
                            )
                        }
                        LaunchStatus.NON_RESIZABLE_FALLBACK_FULLSCREEN -> {
                            engine.updateStatus(
                                bubbleId = bubble.id,
                                statusGlyph = StatusGlyph.IDLE,
                                shortCaption = result.notice ?: "Opened full-screen (non-resizable app)",
                                actor = ActorKind.SYSTEM,
                            )
                        }
                        LaunchStatus.FULLSCREEN_LAUNCHED -> {
                            engine.updateStatus(
                                bubbleId = bubble.id,
                                statusGlyph = StatusGlyph.IDLE,
                                shortCaption = result.notice ?: "Opened full-screen",
                                actor = ActorKind.SYSTEM,
                            )
                        }
                        LaunchStatus.FAILED -> {
                            engine.updateStatus(
                                bubbleId = bubble.id,
                                statusGlyph = StatusGlyph.ERROR,
                                shortCaption = result.notice ?: "Unable to launch app",
                                actor = ActorKind.SYSTEM,
                            )
                        }
                    }
                }
                BubbleKind.CONVERSATION -> {
                    val result = targetResolver.launchConversation(
                        target = bubble.target,
                        boundsPx = bounds,
                        contactName = bubble.label,
                        notificationKey = bubble.target.conversationKey,
                    )
                    val latest = engine.getBubble(bubble.id) ?: return@launch
                    if (latest.generation != launchGen || !isExpandedPresentation(latest.presentation)) {
                        if (result.taskId != null) {
                            freeformLauncher.collapseOrHibernateTask(
                                taskId = result.taskId,
                                previousPackageName = WorkspaceAccessibilityService.previousForegroundApp.value?.packageName,
                            )
                        }
                        return@launch
                    }
                    if (result.taskId != null) {
                        engine.setTaskId(bubble.id, result.taskId)
                    }
                    if (!result.ok || result.launchOutcome == ConversationLaunchOutcome.FAILED) {
                        engine.updateStatus(
                            bubbleId = bubble.id,
                            statusGlyph = StatusGlyph.ERROR,
                            shortCaption = result.message ?: "Conversation target unavailable",
                            actor = ActorKind.SYSTEM,
                        )
                    } else if (result.launchOutcome == ConversationLaunchOutcome.FALLBACK_LAUNCHED &&
                        !WorkspaceRepository.strictPrivacy.value
                    ) {
                        engine.updateStatus(
                            bubbleId = bubble.id,
                            statusGlyph = StatusGlyph.IDLE,
                            shortCaption = result.message ?: "Opened messaging app",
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
        bubbleTaskJobs.remove(bubbleId)?.cancel()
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
                microToolOverlay.hide()
            }
        }
    }

    private fun cleanupDismissedExternalTask(prevBubble: BubbleState) {
        serviceScope.launch(Dispatchers.IO) {
            val prevPkg = WorkspaceAccessibilityService.previousForegroundApp.value?.packageName
            freeformLauncher.cleanupDismissedTask(
                taskId = prevBubble.taskId,
                packageName = prevBubble.target.packageName,
                previousPackageName = prevPkg,
                forceStopIfSoleTask = false,
            )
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
        val uiBlocks = article?.blocks?.map { block ->
            val (type, level) = when (block.kind) {
                ReaderBlockKind.HEADING -> ReaderBlockType.HEADING to 1
                ReaderBlockKind.SUBHEADING -> ReaderBlockType.HEADING to 2
                ReaderBlockKind.PARAGRAPH -> ReaderBlockType.PARAGRAPH to 0
                ReaderBlockKind.BLOCKQUOTE -> ReaderBlockType.QUOTE to 0
                ReaderBlockKind.CODE -> ReaderBlockType.CODE to 0
                ReaderBlockKind.LIST_ITEM -> ReaderBlockType.LIST_ITEM to 0
            }
            UiReaderBlock(type = type, text = block.text, level = level)
        } ?: emptyList()

        return LinkArticleContent(
            title = article?.title ?: link?.title ?: bubble.label,
            byline = article?.byline,
            domain = domain,
            finalUrl = finalUrl,
            paragraphs = paragraphs,
            blocks = uiBlocks,
            readingTimeMin = article?.readingTimeMin ?: link?.readingTimeMin,
            loadState = link?.loadState ?: LinkLoadState.QUEUED,
            loadProgress = link?.loadProgress,
            errorMessage = errorMessage,
        )
    }

    private fun startOverlayMode() {
        BubblesRuntime.setOverlayRunning(true)
        linkPreloadPool.setPreloadingEnabled(true)
        if (engine.snapshot().focusMode == FocusMode.OFF) {
            engine.setRailState(RailState.EXPANDED_PILL)
        } else if (engine.snapshot().railState == RailState.HIDDEN) {
            engine.setRailState(RailState.AUTO_TUCKED_TAB)
        }
        if (canDrawOverlays()) {
            val snap = engine.snapshot()
            applyHighContrastToAllOverlays(WorkspaceRepository.highContrast.value)
            railOverlay.setAutoTuckEnabled(WorkspaceRepository.autoTuckEnabled.value)
            railOverlay.renderWorkspace(snap, WorkspaceRepository.railAnchorEdge.value)
            syncExpandedOverlayCards(snap)
        }
    }

    private fun stopOverlayMode() {
        BubblesRuntime.setOverlayRunning(false)
        _railOccupiedWidthDp.value = 0
        linkPreloadPool.setPreloadingEnabled(false)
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
        // Consume unified RailLayout so Meta+1..5 always matches the exact visible rail slots!
        val bubble = engine.railLayout().visible.getOrNull(slotIndex - 1) ?: return false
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
        // Single scheduler invariant: engine.openLink triggers onWorkspaceUpdated -> linkPreloadPool.enqueue.
        engine.openLink(
            url = url,
            readerMode = true,
            title = title,
            actor = ActorKind.HUMAN,
            reason = reason,
            requestedPresentation = PresentationMode.COLLAPSED_DOCK,
            requestedAutonomyTier = AutonomyTier.SILENT_STAGE,
        )
        if (canDrawOverlays() && !BubblesRuntime.isOverlayRunning.value) {
            startOverlayMode()
        }
    }

    private fun isExpandedPresentation(mode: PresentationMode): Boolean =
        mode == PresentationMode.EXPANDED_FLOATING || mode == PresentationMode.EXPANDED_SIDE_SHEET

    private fun canDrawOverlays(): Boolean = runCatching { Settings.canDrawOverlays(this) }.getOrDefault(false)

    private fun ensureNotificationChannel() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Sol:OS Bubbles Control Plane",
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            description = "Calm monochrome Bubble Rail & authenticated local control plane (127.0.0.1:8765)."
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
        val activePort = if (::httpServer.isInitialized) httpServer.boundPort() else LocalHttpControlServer.DEFAULT_PORT
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Sol:OS Bubbles")
            .setContentText("Calm rail & authenticated control plane (127.0.0.1:$activePort)")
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
