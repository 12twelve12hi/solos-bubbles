package com.daylight.solos.bubbles.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.Editable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.text.TextWatcher
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.model.AnchorEdge
import com.daylight.solos.bubbles.core.model.BubbleState
import com.daylight.solos.bubbles.core.model.ChecklistItem
import com.daylight.solos.bubbles.core.model.MicroToolAction
import com.daylight.solos.bubbles.core.model.MicroToolActionStyle
import com.daylight.solos.bubbles.core.model.MicroToolSpec
import com.daylight.solos.bubbles.core.model.MicroToolType
import com.daylight.solos.bubbles.core.model.PinPolicy
import com.daylight.solos.bubbles.core.model.PresentationMode
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.math.abs
import kotlin.math.hypot

/**
 * Callback interface for `MicroToolOverlay`.
 * All new callbacks carry clean default implementations so hosts can wire incrementally.
 */
interface MicroToolListener {
    fun onActionTriggered(bubbleId: String, actionId: String) {}
    fun onChecklistToggled(bubbleId: String, itemId: String, checked: Boolean) {}
    fun onTextUpdated(bubbleId: String, text: String) {}
    fun onStylusInkingChanged(bubbleId: String, inking: Boolean) {}
    fun onSaveLocalNote(bubbleId: String, text: String): Boolean = false
    fun onLoadLocalNote(bubbleId: String): String? = null
    fun onClearLocalNote(bubbleId: String): Boolean = false
    fun onTogglePresentation(bubbleId: String, nextMode: PresentationMode) {}
    fun onTogglePin(bubbleId: String, nextPolicy: PinPolicy) {}
    fun onCollapseToRail(bubbleId: String) {}
    fun onDismiss(bubbleId: String) {}
    fun onUndoAiStage(bubbleId: String) {}
}

/**
 * Extensible Monochrome Floating Card / 4:3 Side Sheet overlay (`TYPE_APPLICATION_OVERLAY`)
 * for `BubbleKind.MICRO_TOOL` bubbles on Daylight DC-1 LivePaper.
 *
 * Refactored features:
 * - Non-destructive keyed updates (`renderedBubbleId` + `renderedToolType`): never tears down
 *   `EditText` or `MonochromeInkCanvasView` on workspace emissions; preserves cursor/IME composing
 *   text and defers structural relayout until stylus pen-up.
 * - Wacom EMR multi-pointer tracking by `pointerId`, `ACTION_CANCEL`/`FLAG_CANCELED` stroke rollback,
 *   guaranteed `stylusActive` reset with 350ms post-pen palm-grace timer, and O(1) backing `Bitmap`
 *   committed-stroke cache for fluid 60-120Hz sketching.
 * - Real local app-private Scratchpad & QuickCapture persistence (never leaked into AI `MicroToolSpec.body`
 *   when Strict Privacy is ON), honest save status (`Saved on device` / `Saving…` / `Couldn't save`),
 *   and reversible Clear with a 5-second monochrome Undo chip.
 * - Adaptive 56dp header with `>=48dp` targets, `⋯` overflow menu, Floating Card drag handle,
 *   hardware-keyboard focusability with `2dp` `--os-1000` focus rings, and system-wide High Contrast.
 */
class MicroToolOverlay(
    private val context: Context,
    listener: MicroToolListener? = null,
) {
    private val windowManager: WindowManager? = context.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchSlopPx: Int = ViewConfiguration.get(context).scaledTouchSlop
    private val localStore = LocalScratchpadStore(context)

    @Volatile
    private var listener: MicroToolListener? = listener

    private var rootFrame: FrameLayout? = null
    private var cardLayout: MonochromeBorderedCardLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var isShowing: Boolean = false

    private var renderedBubbleId: String? = null
    private var renderedToolType: MicroToolType? = null
    private var currentBubble: BubbleState? = null
    private var currentPresentation: PresentationMode = PresentationMode.EXPANDED_FLOATING
    private var highContrast: Boolean = false
    private var strictPrivacy: Boolean = true
    private var sideSheetWidthFraction: Float = 0.45f
    private var overflowMenuVisible: Boolean = false

    // Deferred relayout while actively drawing a Wacom ink stroke
    private var isCurrentlyInking: Boolean = false
    private var deferredBubbleUpdate: BubbleState? = null

    private var customFloatingX: Int? = null
    private var customFloatingY: Int? = null

    // Per-bubble local scratchpad/capture state (backed by LocalScratchpadStore on disk)
    private val scratchpadStrokesByBubble = mutableMapOf<String, MutableList<InkStroke>>()
    private val scratchpadNotesByBubble = mutableMapOf<String, String>()
    private val scratchpadModeIsInk = mutableMapOf<String, Boolean>()
    private val loadedFromDiskIds = mutableSetOf<String>()
    private var textAutosaveRunnable: Runnable? = null

    // Reversible Clear undo state (5-second window)
    private var clearedStrokesBackup: List<InkStroke>? = null
    private var clearedTextBackup: String? = null
    private var clearUndoExpireRunnable: Runnable? = null

    // Retained chrome views
    private var headerBar: LinearLayout? = null
    private var dragGripView: View? = null
    private var headerTitleView: TextView? = null
    private var collapseBtn: TextView? = null
    private var moreBtn: TextView? = null
    private var dismissBtn: TextView? = null
    private var headerDivider: View? = null

    private var overflowMenuPanel: LinearLayout? = null
    private var menuPresentationItem: TextView? = null
    private var menuPinItem: TextView? = null
    private var menuWidthItem: TextView? = null

    private var aiBannerRow: LinearLayout? = null
    private var aiBannerLabel: TextView? = null
    private var aiBannerDivider: View? = null

    private var bodyContainer: FrameLayout? = null
    private var lastLayoutKey: String? = null

    // Retained mode-specific views for in-place updates
    private var scratchpadInkBtn: TextView? = null
    private var scratchpadTextBtn: TextView? = null
    private var scratchpadUndoBtn: TextView? = null
    private var scratchpadClearBtn: TextView? = null
    private var scratchpadSaveBtn: TextView? = null
    private var scratchpadStatusView: TextView? = null
    private var scratchpadInkCanvas: MonochromeInkCanvasView? = null
    private var scratchpadNoteEditor: EditText? = null
    private var undoClearBar: LinearLayout? = null
    private var undoClearMessage: TextView? = null

    private var quickCaptureEditor: EditText? = null
    private var quickCaptureStatusView: TextView? = null

    private var agentStatusText: TextView? = null
    private var agentProgressBar: MonochromeProgressBarView? = null
    private var agentBodyText: TextView? = null
    private var checklistItemsHost: LinearLayout? = null
    private var lastChecklistSignature: String? = null
    private var customBodyText: TextView? = null
    private var customProgressBar: MonochromeProgressBarView? = null

    // Local focus timer state
    private var timerSecondsRemaining: Int = 25 * 60
    private var timerTotalSeconds: Int = 25 * 60
    private var timerRunning: Boolean = false
    private var timerDisplayView: TextView? = null
    private var timerProgressView: MonochromeProgressBarView? = null
    private var timerStartPauseBtn: TextView? = null
    private val timerTicker = object : Runnable {
        override fun run() {
            if (!timerRunning) return
            if (timerSecondsRemaining > 0) {
                timerSecondsRemaining--
                updateTimerWidgets()
                mainHandler.postDelayed(this, 1000L)
            } else {
                timerRunning = false
                updateTimerWidgets()
            }
        }
    }

    fun setListener(newListener: MicroToolListener?) {
        this.listener = newListener
    }

    fun setStrictPrivacy(enabled: Boolean) {
        strictPrivacy = enabled
    }

    fun setHighContrast(enabled: Boolean) {
        if (highContrast == enabled) return
        highContrast = enabled
        runOnMain {
            if (isShowing && cardLayout != null) {
                applyThemeStyling()
                lastChecklistSignature = null
                currentBubble?.let { updateInPlace(it) }
            }
        }
    }

    fun isShowing(): Boolean = isShowing

    fun currentBubbleId(): String? = currentBubble?.id

    fun show(bubble: BubbleState) {
        runOnMain {
            val wm = windowManager ?: return@runOnMain
            if (isCurrentlyInking && isShowing && renderedBubbleId == bubble.id) {
                // Defer all structural / layout updates until pen-up so ink strokes are never disrupted!
                deferredBubbleUpdate = bubble
                currentBubble = bubble
                return@runOnMain
            }

            val spec = effectiveSpec(bubble)
            val isSameBubbleAndTool = isShowing &&
                renderedBubbleId == bubble.id &&
                renderedToolType == spec.toolType &&
                rootFrame != null &&
                cardLayout != null

            if (isSameBubbleAndTool) {
                currentBubble = bubble
                updateInPlace(bubble)
                return@runOnMain
            }

            // Switching to a different bubble or tool type
            flushPendingTextAutosave()
            hideClearUndoBar()

            currentBubble = bubble
            renderedBubbleId = bubble.id
            renderedToolType = spec.toolType
            overflowMenuVisible = false
            lastChecklistSignature = null

            val presentation = resolvePresentation(bubble.presentation)
            currentPresentation = presentation

            val host = ensureHostAndChromeCreated()
            val params = buildCardLayoutParams(bubble, presentation)
            layoutParams = params
            lastLayoutKey = computeLayoutKey(bubble, presentation)

            rebuildModeBody(bubble, spec)
            updateInPlace(bubble)

            if (!isShowing) {
                if (safeAddView(host, params)) {
                    host.alpha = 0f
                    host.translationY = SolPalette.dpToPx(context, 10f)
                    host.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setDuration(SolPalette.MOTION_MEDIUM_MS)
                        .setInterpolator(SolPalette.easeOutInterpolator())
                        .start()
                    host.requestFocus()
                }
            } else {
                try {
                    wm.updateViewLayout(host, params)
                } catch (_: Exception) {
                    safeRemoveView(host)
                    safeAddView(host, params)
                }
            }
        }
    }

    fun hide() {
        runOnMain {
            flushPendingTextAutosave()
            hideClearUndoBar()
            timerRunning = false
            mainHandler.removeCallbacks(timerTicker)
            timerDisplayView = null
            timerProgressView = null
            timerStartPauseBtn = null
            scratchpadInkCanvas?.releaseBitmap()
            if (isCurrentlyInking) {
                isCurrentlyInking = false
                renderedBubbleId?.let { listener?.onStylusInkingChanged(it, false) }
            }
            deferredBubbleUpdate = null
            val host = rootFrame
            if (isShowing && host != null) {
                safeRemoveView(host)
            }
            isShowing = false
            renderedBubbleId = null
            renderedToolType = null
            currentBubble = null
            overflowMenuVisible = false
            lastLayoutKey = null
        }
    }

    fun destroy() {
        hide()
        runOnMain {
            rootFrame = null
            cardLayout = null
            layoutParams = null
            scratchpadStrokesByBubble.clear()
            scratchpadNotesByBubble.clear()
            scratchpadModeIsInk.clear()
            loadedFromDiskIds.clear()
        }
    }

    private fun effectiveSpec(bubble: BubbleState): MicroToolSpec =
        bubble.microToolSpec ?: MicroToolSpec(
            toolType = MicroToolType.CUSTOM_CARD,
            title = bubble.label,
            body = bubble.shortCaption,
        )

    private fun resolvePresentation(mode: PresentationMode): PresentationMode = when (mode) {
        PresentationMode.EXPANDED_SIDE_SHEET -> PresentationMode.EXPANDED_SIDE_SHEET
        else -> PresentationMode.EXPANDED_FLOATING
    }

    private fun computeLayoutKey(bubble: BubbleState, presentation: PresentationMode): String =
        "${presentation.name}:${bubble.geometry.anchorEdge.name}:${bubble.geometry.widthDp}:${bubble.geometry.heightDp}:$sideSheetWidthFraction"

    private fun ensureLocalDraftLoaded(bubble: BubbleState, spec: MicroToolSpec) {
        if (bubble.id in loadedFromDiskIds) return
        loadedFromDiskIds.add(bubble.id)

        val diskDoc = localStore.load(bubble.id)
        val hostNote = listener?.onLoadLocalNote(bubble.id)

        val resolvedText = when {
            !hostNote.isNullOrEmpty() -> hostNote
            diskDoc != null -> diskDoc.text
            else -> spec.body.orEmpty()
        }
        scratchpadNotesByBubble[bubble.id] = resolvedText

        val strokesList = scratchpadStrokesByBubble.getOrPut(bubble.id) { mutableListOf() }
        if (strokesList.isEmpty() && diskDoc != null && diskDoc.strokes.isNotEmpty()) {
            diskDoc.strokes.forEach { ps ->
                val pts = ps.points.mapTo(mutableListOf()) { InkPoint(it.x, it.y, it.p) }
                if (pts.isNotEmpty()) strokesList.add(InkStroke(pts))
            }
        }
    }

    private fun persistLocalDraft(bubbleId: String, statusTarget: TextView? = null): Boolean {
        val text = scratchpadNotesByBubble[bubbleId].orEmpty()
        val strokes = scratchpadStrokesByBubble[bubbleId].orEmpty()
        val diskOk = localStore.save(bubbleId, text, strokes)
        val hostOk = listener?.onSaveLocalNote(bubbleId, text) ?: false
        val saved = diskOk || hostOk
        statusTarget?.text = if (saved) "Saved on device" else "Couldn't save"
        return saved
    }

    private fun scheduleTextAutosave(bubbleId: String, statusTarget: TextView?) {
        textAutosaveRunnable?.let { mainHandler.removeCallbacks(it) }
        statusTarget?.text = "Saving…"
        val task = Runnable {
            textAutosaveRunnable = null
            persistLocalDraft(bubbleId, statusTarget)
        }
        textAutosaveRunnable = task
        mainHandler.postDelayed(task, TEXT_AUTOSAVE_DEBOUNCE_MS)
    }

    private fun flushPendingTextAutosave() {
        val pending = textAutosaveRunnable ?: return
        mainHandler.removeCallbacks(pending)
        textAutosaveRunnable = null
        renderedBubbleId?.let { id ->
            persistLocalDraft(id, scratchpadStatusView ?: quickCaptureStatusView)
        }
    }

    private fun updateInPlace(bubble: BubbleState) {
        val spec = effectiveSpec(bubble)
        val presentation = resolvePresentation(bubble.presentation)
        val layoutKey = computeLayoutKey(bubble, presentation)

        if (layoutKey != lastLayoutKey && isShowing && rootFrame != null) {
            currentPresentation = presentation
            val newParams = buildCardLayoutParams(bubble, presentation)
            layoutParams = newParams
            lastLayoutKey = layoutKey
            try {
                windowManager?.updateViewLayout(rootFrame, newParams)
            } catch (_: Exception) {
                // Ignored
            }
        } else {
            currentPresentation = presentation
        }

        // Header updates in place (clean title without noisy "scratchpad · idle" subtitle)
        headerTitleView?.text = spec.title.ifBlank { bubble.label }
        dragGripView?.visibility = if (presentation == PresentationMode.EXPANDED_FLOATING) View.VISIBLE else View.GONE

        // Overflow menu labels
        val isPinned = bubble.pinPolicy != PinPolicy.EPHEMERAL
        menuPresentationItem?.text = if (presentation == PresentationMode.EXPANDED_SIDE_SHEET) {
            "Switch to Floating Card"
        } else {
            "Switch to Side Sheet"
        }
        menuPinItem?.text = if (isPinned) "Unpin bubble" else "Pin bubble"
        menuWidthItem?.apply {
            val pct = (sideSheetWidthFraction * 100).toInt()
            text = "Side Sheet width: $pct% (cycle 35 / 45 / 55%)"
            visibility = if (presentation == PresentationMode.EXPANDED_SIDE_SHEET) View.VISIBLE else View.GONE
        }
        overflowMenuPanel?.visibility = if (overflowMenuVisible) View.VISIBLE else View.GONE

        // AI Attribution Banner in place
        if (bubble.origin.actor == ActorKind.AI) {
            val agent = bubble.origin.creatorAgentId?.takeIf { it.isNotBlank() } ?: "AI"
            val reason = bubble.origin.reason?.takeIf { it.isNotBlank() }
            aiBannerLabel?.text = if (reason != null) "✦ Suggested by $agent · $reason" else "✦ Suggested by $agent"
            aiBannerRow?.visibility = View.VISIBLE
            aiBannerDivider?.visibility = View.VISIBLE
        } else {
            aiBannerRow?.visibility = View.GONE
            aiBannerDivider?.visibility = View.GONE
        }

        // Mode-specific non-destructive in-place updates (NEVER resets EditText cursor or Ink canvas!)
        when (spec.toolType) {
            MicroToolType.SCRATCHPAD -> {
                updateScratchpadModeVisibility(bubble.id)
            }
            MicroToolType.QUICK_CAPTURE -> {
                // Never overwrite editor while user is typing!
            }
            MicroToolType.AGENT_PROGRESS -> {
                val fraction = spec.progressFraction?.toFloat()?.coerceIn(0f, 1f)
                val pctLabel = fraction?.let { "${(it * 100).toInt()}%" } ?: "In progress"
                agentStatusText?.text = "${bubble.shortCaption ?: "Agent working…"}  ·  $pctLabel"
                agentProgressBar?.setProgress(fraction ?: 0.35f)
                agentBodyText?.apply {
                    val body = spec.body?.takeIf { it.isNotBlank() }
                    text = body.orEmpty()
                    visibility = if (body != null) View.VISIBLE else View.GONE
                }
            }
            MicroToolType.CHECKLIST -> {
                val sig = spec.checklistItems.joinToString("|") { "${it.id}:${it.checked}:${it.text}" } + "|$highContrast"
                if (sig != lastChecklistSignature) {
                    lastChecklistSignature = sig
                    val host = checklistItemsHost
                    if (host != null) {
                        host.removeAllViews()
                        if (spec.checklistItems.isEmpty()) {
                            host.addView(
                                TextView(context).apply {
                                    text = "No checklist items."
                                    setTextColor(SolPalette.IntColors.OS_400)
                                    textSize = 14.5f
                                },
                            )
                        } else {
                            for (item in spec.checklistItems) {
                                host.addView(buildChecklistRow(bubble.id, item))
                            }
                        }
                    }
                }
            }
            MicroToolType.TIMER -> {
                updateTimerWidgets()
            }
            MicroToolType.CUSTOM_CARD -> {
                spec.progressFraction?.let { customProgressBar?.setProgress(it.toFloat()) }
                customBodyText?.text = spec.body ?: bubble.shortCaption.orEmpty()
            }
        }
    }

    private fun rebuildModeBody(bubble: BubbleState, spec: MicroToolSpec) {
        val bodyHost = bodyContainer ?: return
        scratchpadInkCanvas?.releaseBitmap()
        bodyHost.removeAllViews()

        scratchpadInkBtn = null
        scratchpadTextBtn = null
        scratchpadUndoBtn = null
        scratchpadClearBtn = null
        scratchpadSaveBtn = null
        scratchpadStatusView = null
        scratchpadInkCanvas = null
        scratchpadNoteEditor = null
        undoClearBar = null
        undoClearMessage = null
        quickCaptureEditor = null
        quickCaptureStatusView = null
        agentStatusText = null
        agentProgressBar = null
        agentBodyText = null
        checklistItemsHost = null
        customBodyText = null
        customProgressBar = null
        timerDisplayView = null
        timerProgressView = null
        timerStartPauseBtn = null

        val modeView = when (spec.toolType) {
            MicroToolType.SCRATCHPAD -> buildScratchpadView(bubble, spec)
            MicroToolType.AGENT_PROGRESS -> buildAgentProgressView(bubble, spec)
            MicroToolType.CHECKLIST -> buildChecklistView(bubble, spec)
            MicroToolType.TIMER -> buildTimerView(bubble, spec)
            MicroToolType.QUICK_CAPTURE -> buildQuickCaptureView(bubble, spec)
            MicroToolType.CUSTOM_CARD -> buildCustomCardView(bubble, spec)
        }
        bodyHost.addView(modeView)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun ensureHostAndChromeCreated(): FrameLayout {
        rootFrame?.let { return it }

        val host = object : FrameLayout(context) {
            override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                if (event.keyCode == KeyEvent.KEYCODE_ESCAPE && event.action == KeyEvent.ACTION_UP) {
                    if (overflowMenuVisible) {
                        overflowMenuVisible = false
                        overflowMenuPanel?.visibility = View.GONE
                    } else {
                        currentBubble?.id?.let { listener?.onCollapseToRail(it) }
                    }
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
        }.apply {
            isFocusableInTouchMode = true
            setOnApplyWindowInsetsListener { v, insets ->
                val imeBottom = insets.getInsets(WindowInsets.Type.ime()).bottom
                val overlap = computeImeOverlapPx(v, imeBottom)
                v.setPadding(0, 0, 0, overlap)
                insets
            }
        }

        val borderColor = if (highContrast) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_900
        val card = MonochromeBorderedCardLayout(
            context = context,
            fillColor = SolPalette.IntColors.OS_0,
            borderColor = borderColor,
            borderWidthPx = SolPalette.dpToPx(context, if (highContrast) 2.5f else 1.5f),
            cornerRadiusPx = SolPalette.dpToPx(context, 12f),
        ).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        // 1) Adaptive 56dp Header Bar (priority title + drag grip + 3 >=48dp actions)
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(if (highContrast) SolPalette.IntColors.OS_0 else SolPalette.IntColors.OS_50)
            setPadding(
                SolPalette.dpToPxInt(context, 12f),
                SolPalette.dpToPxInt(context, 4f),
                SolPalette.dpToPxInt(context, 6f),
                SolPalette.dpToPxInt(context, 4f),
            )
            minimumHeight = SolPalette.dpToPxInt(context, 56f)
        }

        val dragRegion = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = SolPalette.dpToPxInt(context, 6f)
            }
            setOnTouchListener(createFloatingCardDragListener())
        }
        val grip = View(context).apply {
            setBackgroundColor(SolPalette.IntColors.OS_400)
            layoutParams = LinearLayout.LayoutParams(
                SolPalette.dpToPxInt(context, 28f),
                SolPalette.dpToPxInt(context, 3f),
            ).apply {
                bottomMargin = SolPalette.dpToPxInt(context, 4f)
            }
        }
        val hTitle = TextView(context).apply {
            setTextColor(SolPalette.IntColors.OS_900)
            textSize = 16f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        dragRegion.addView(grip)
        dragRegion.addView(hTitle)
        bar.addView(dragRegion)

        val btnCollapse = createHeaderIconButton("—", "Collapse tool to rail") {
            currentBubble?.id?.let { listener?.onCollapseToRail(it) }
        }
        val btnMore = createHeaderIconButton("⋯", "More tool actions") {
            overflowMenuVisible = !overflowMenuVisible
            overflowMenuPanel?.visibility = if (overflowMenuVisible) View.VISIBLE else View.GONE
        }
        val btnDismiss = createHeaderIconButton("✕", "Dismiss tool") {
            currentBubble?.id?.let { listener?.onDismiss(it) }
        }
        bar.addView(btnCollapse)
        bar.addView(btnMore)
        bar.addView(btnDismiss)

        val hDiv = createHairlineDivider()
        card.addView(bar)
        card.addView(hDiv)

        // 2) Overflow Menu Panel
        val menuPanel = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(SolPalette.IntColors.OS_50)
            setPadding(
                SolPalette.dpToPxInt(context, 12f),
                SolPalette.dpToPxInt(context, 4f),
                SolPalette.dpToPxInt(context, 12f),
                SolPalette.dpToPxInt(context, 8f),
            )
            visibility = View.GONE
        }
        val mPres = createMenuRow("Switch to Side Sheet") {
            overflowMenuVisible = false
            menuPanel.visibility = View.GONE
            val next = if (currentPresentation == PresentationMode.EXPANDED_SIDE_SHEET) {
                PresentationMode.EXPANDED_FLOATING
            } else {
                PresentationMode.EXPANDED_SIDE_SHEET
            }
            currentBubble?.id?.let { listener?.onTogglePresentation(it, next) }
        }
        val mWidth = createMenuRow("Side Sheet width: 45%") {
            sideSheetWidthFraction = when {
                sideSheetWidthFraction < 0.40f -> 0.45f
                sideSheetWidthFraction < 0.50f -> 0.55f
                else -> 0.35f
            }
            currentBubble?.let { updateInPlace(it) }
        }
        val mPin = createMenuRow("Pin bubble") {
            overflowMenuVisible = false
            menuPanel.visibility = View.GONE
            val b = currentBubble ?: return@createMenuRow
            val nextPolicy = if (b.pinPolicy != PinPolicy.EPHEMERAL) PinPolicy.EPHEMERAL else PinPolicy.SESSION_PINNED
            listener?.onTogglePin(b.id, nextPolicy)
        }
        menuPanel.addView(mPres)
        menuPanel.addView(mWidth)
        menuPanel.addView(mPin)
        card.addView(menuPanel)

        // 3) AI Attribution Banner
        val aiRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(SolPalette.IntColors.OS_150)
            setPadding(
                SolPalette.dpToPxInt(context, 12f),
                SolPalette.dpToPxInt(context, 4f),
                SolPalette.dpToPxInt(context, 8f),
                SolPalette.dpToPxInt(context, 4f),
            )
            minimumHeight = SolPalette.dpToPxInt(context, 48f)
            visibility = View.GONE
        }
        val aiLabel = TextView(context).apply {
            setTextColor(SolPalette.IntColors.OS_900)
            textSize = 12.5f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = SolPalette.dpToPxInt(context, 8f)
            }
        }
        val aiUndo = createButtonChip(label = "Undo", contentDesc = "Undo AI suggestion", inverted = true) {
            currentBubble?.id?.let { listener?.onUndoAiStage(it) }
        }
        aiRow.addView(aiLabel)
        aiRow.addView(aiUndo)
        val aiDiv = createHairlineDivider().apply { visibility = View.GONE }
        card.addView(aiRow)
        card.addView(aiDiv)

        // 4) Mode Body Host
        val bHost = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        card.addView(bHost)
        host.addView(card)

        rootFrame = host
        cardLayout = card
        headerBar = bar
        dragGripView = grip
        headerTitleView = hTitle
        collapseBtn = btnCollapse
        moreBtn = btnMore
        dismissBtn = btnDismiss
        headerDivider = hDiv
        overflowMenuPanel = menuPanel
        menuPresentationItem = mPres
        menuPinItem = mPin
        menuWidthItem = mWidth
        aiBannerRow = aiRow
        aiBannerLabel = aiLabel
        aiBannerDivider = aiDiv
        bodyContainer = bHost

        applyThemeStyling()
        return host
    }

    private fun applyThemeStyling() {
        val primaryInk = if (highContrast) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_900
        val borderColor = if (highContrast) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_900
        val divColor = if (highContrast) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_100

        cardLayout?.updateStyle(
            fillColor = SolPalette.IntColors.OS_0,
            borderColor = borderColor,
            newBorderWidthPx = SolPalette.dpToPx(context, if (highContrast) 2.5f else 1.5f),
        )
        headerBar?.setBackgroundColor(if (highContrast) SolPalette.IntColors.OS_0 else SolPalette.IntColors.OS_50)
        headerTitleView?.setTextColor(primaryInk)
        headerDivider?.setBackgroundColor(divColor)
        aiBannerDivider?.setBackgroundColor(divColor)
        aiBannerLabel?.setTextColor(primaryInk)

        listOf(collapseBtn, moreBtn, dismissBtn).forEach { btn ->
            btn?.setTextColor(primaryInk)
            btn?.background = SolPalette.createFocusableButtonDrawable(
                context = context,
                fillColor = SolPalette.IntColors.OS_0,
                borderColor = borderColor,
                borderWidthDp = if (highContrast) 2f else 1.25f,
                cornerRadiusDp = 8f,
            )
        }
    }

    /**
     * SCRATCHPAD mode: Wacom EMR pressure-sensitive O(1) Ink Canvas + Private Local Text Notes
     * with reversible Clear + 5-second Undo bar and honest Save status.
     */
    private fun buildScratchpadView(bubble: BubbleState, spec: MicroToolSpec): View {
        ensureLocalDraftLoaded(bubble, spec)

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        val strokes = scratchpadStrokesByBubble.getOrPut(bubble.id) { mutableListOf() }
        val initialText = scratchpadNotesByBubble.getOrPut(bubble.id) { "" }
        val isInk = scratchpadModeIsInk.getOrPut(bubble.id) { true }

        val statusLabel = TextView(context).apply {
            text = if (strictPrivacy) "Private · On device" else "Saved on device"
            setTextColor(SolPalette.IntColors.OS_400)
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setPadding(
                SolPalette.dpToPxInt(context, 12f),
                SolPalette.dpToPxInt(context, 4f),
                SolPalette.dpToPxInt(context, 12f),
                SolPalette.dpToPxInt(context, 4f),
            )
            setBackgroundColor(SolPalette.IntColors.OS_50)
        }
        scratchpadStatusView = statusLabel

        val inkCanvas = MonochromeInkCanvasView(
            context = context,
            strokes = strokes,
            onInkingStateChanged = { inking ->
                isCurrentlyInking = inking
                listener?.onStylusInkingChanged(bubble.id, inking)
                if (!inking) {
                    val deferred = deferredBubbleUpdate
                    if (deferred != null) {
                        deferredBubbleUpdate = null
                        show(deferred)
                    }
                }
            },
            onStrokesCommitted = {
                persistLocalDraft(bubble.id, statusLabel)
            },
        ).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            visibility = if (isInk) View.VISIBLE else View.GONE
        }
        scratchpadInkCanvas = inkCanvas

        val noteEditor = EditText(context).apply {
            setText(initialText)
            hint = "Write a private note on device…"
            // WCAG AA+ contrast: --os-400 (#535353, 7.69:1 on #FFFFFF)
            setHintTextColor(SolPalette.IntColors.OS_400)
            setTextColor(SolPalette.IntColors.OS_900)
            textSize = 16.5f
            typeface = Typeface.SERIF
            lineHeight = SolPalette.spToPx(context, 25f).toInt()
            gravity = Gravity.TOP or Gravity.START
            background = null
            val pad = SolPalette.dpToPxInt(context, 16f)
            setPadding(pad, pad, pad, pad)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            visibility = if (isInk) View.GONE else View.VISIBLE
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val value = s?.toString().orEmpty()
                    scratchpadNotesByBubble[bubble.id] = value
                    scheduleTextAutosave(bubble.id, statusLabel)
                    // Strict Privacy isolation: NEVER leak private scratchpad drafts to AI MicroToolSpec.body!
                    if (!strictPrivacy) {
                        listener?.onTextUpdated(bubble.id, value)
                    }
                }
            })
        }
        scratchpadNoteEditor = noteEditor

        // Reversible Clear 5-second Undo strip (inline above canvas)
        val undoBar = buildUndoClearStrip(bubble.id)
        undoClearBar = undoBar

        // Toolbar row: Ink | Text | spacer | Undo / Clear (Ink) OR Save / Clear (Text)
        val toolbar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(SolPalette.IntColors.OS_0)
            setPadding(
                SolPalette.dpToPxInt(context, 10f),
                SolPalette.dpToPxInt(context, 6f),
                SolPalette.dpToPxInt(context, 10f),
                SolPalette.dpToPxInt(context, 6f),
            )
        }

        val inkBtn = createButtonChip(label = "Ink", contentDesc = "Switch to stylus ink mode", inverted = isInk) {
            scratchpadModeIsInk[bubble.id] = true
            updateScratchpadModeVisibility(bubble.id)
        }
        val textBtn = createButtonChip(label = "Text", contentDesc = "Switch to text note mode", inverted = !isInk) {
            scratchpadModeIsInk[bubble.id] = false
            updateScratchpadModeVisibility(bubble.id)
            noteEditor.requestFocus()
        }
        scratchpadInkBtn = inkBtn
        scratchpadTextBtn = textBtn

        val spacer = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }

        val undoBtn = createButtonChip(label = "Undo", contentDesc = "Undo last ink stroke", inverted = false) {
            if (inkCanvas.undoLastStroke()) {
                persistLocalDraft(bubble.id, statusLabel)
            }
        }
        val clearBtn = createButtonChip(
            label = "Clear",
            contentDesc = "Clear scratchpad with 5-second undo",
            inverted = false,
            dashed = true,
        ) {
            val currentlyInk = scratchpadModeIsInk[bubble.id] != false
            if (currentlyInk) {
                val snapshot = inkCanvas.snapshotStrokes()
                if (snapshot.isNotEmpty()) {
                    clearedStrokesBackup = snapshot
                    clearedTextBackup = null
                    inkCanvas.clearStrokes()
                    persistLocalDraft(bubble.id, statusLabel)
                    showClearUndoBar("Cleared ${snapshot.size} stroke(s)")
                }
            } else {
                val existing = noteEditor.text?.toString().orEmpty()
                if (existing.isNotEmpty()) {
                    clearedTextBackup = existing
                    clearedStrokesBackup = null
                    noteEditor.setText("")
                    scratchpadNotesByBubble[bubble.id] = ""
                    persistLocalDraft(bubble.id, statusLabel)
                    showClearUndoBar("Note cleared")
                }
            }
        }
        val saveBtn = createButtonChip(label = "Save", contentDesc = "Save note on device", inverted = true) {
            flushPendingTextAutosave()
            val ok = persistLocalDraft(bubble.id, statusLabel)
            if (ok) {
                listener?.onActionTriggered(bubble.id, "save_note")
            }
        }

        scratchpadUndoBtn = undoBtn
        scratchpadClearBtn = clearBtn
        scratchpadSaveBtn = saveBtn

        toolbar.addView(inkBtn)
        toolbar.addView(textBtn)
        toolbar.addView(spacer)
        toolbar.addView(undoBtn)
        toolbar.addView(saveBtn)
        toolbar.addView(clearBtn)

        container.addView(toolbar)
        container.addView(createHairlineDivider())
        container.addView(undoBar)

        val canvasFrame = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        canvasFrame.addView(inkCanvas)
        canvasFrame.addView(noteEditor)
        container.addView(canvasFrame)
        container.addView(createHairlineDivider())
        container.addView(statusLabel)

        updateScratchpadModeVisibility(bubble.id)
        return container
    }

    private fun updateScratchpadModeVisibility(bubbleId: String) {
        val isInk = scratchpadModeIsInk[bubbleId] != false
        scratchpadInkCanvas?.visibility = if (isInk) View.VISIBLE else View.GONE
        scratchpadNoteEditor?.visibility = if (isInk) View.GONE else View.VISIBLE
        scratchpadUndoBtn?.visibility = if (isInk) View.VISIBLE else View.GONE
        scratchpadSaveBtn?.visibility = if (isInk) View.GONE else View.VISIBLE

        styleChipInPlace(scratchpadInkBtn, inverted = isInk)
        styleChipInPlace(scratchpadTextBtn, inverted = !isInk)
    }

    private fun buildUndoClearStrip(bubbleId: String): LinearLayout {
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(SolPalette.IntColors.OS_150)
            setPadding(
                SolPalette.dpToPxInt(context, 12f),
                SolPalette.dpToPxInt(context, 4f),
                SolPalette.dpToPxInt(context, 8f),
                SolPalette.dpToPxInt(context, 4f),
            )
            minimumHeight = SolPalette.dpToPxInt(context, 48f)
            visibility = View.GONE
        }
        val msg = TextView(context).apply {
            setTextColor(SolPalette.IntColors.OS_900)
            textSize = 13f
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        undoClearMessage = msg
        val undoBtn = createButtonChip(label = "Undo", contentDesc = "Restore cleared content", inverted = true) {
            val restoredStrokes = clearedStrokesBackup
            val restoredText = clearedTextBackup
            hideClearUndoBar()
            if (restoredStrokes != null) {
                scratchpadInkCanvas?.restoreStrokes(restoredStrokes)
                persistLocalDraft(bubbleId, scratchpadStatusView)
            } else if (restoredText != null) {
                scratchpadNotesByBubble[bubbleId] = restoredText
                scratchpadNoteEditor?.setText(restoredText)
                scratchpadNoteEditor?.setSelection(restoredText.length)
                quickCaptureEditor?.setText(restoredText)
                quickCaptureEditor?.setSelection(restoredText.length)
                persistLocalDraft(bubbleId, scratchpadStatusView ?: quickCaptureStatusView)
            }
        }
        bar.addView(msg)
        bar.addView(undoBtn)
        return bar
    }

    private fun showClearUndoBar(message: String) {
        clearUndoExpireRunnable?.let { mainHandler.removeCallbacks(it) }
        undoClearMessage?.text = message
        undoClearBar?.visibility = View.VISIBLE
        val expire = Runnable { hideClearUndoBar() }
        clearUndoExpireRunnable = expire
        mainHandler.postDelayed(expire, CLEAR_UNDO_WINDOW_MS)
    }

    private fun hideClearUndoBar() {
        clearUndoExpireRunnable?.let { mainHandler.removeCallbacks(it) }
        clearUndoExpireRunnable = null
        clearedStrokesBackup = null
        clearedTextBackup = null
        undoClearBar?.visibility = View.GONE
    }

    private fun buildAgentProgressView(bubble: BubbleState, spec: MicroToolSpec): View {
        val scroll = ScrollView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = SolPalette.dpToPxInt(context, 18f)
            setPadding(pad, pad, pad, pad)
        }

        val fraction = spec.progressFraction?.toFloat()?.coerceIn(0f, 1f)
        val pctLabel = fraction?.let { "${(it * 100).toInt()}%" } ?: "In progress"
        val statusTv = TextView(context).apply {
            text = "${bubble.shortCaption ?: "Agent working…"}  ·  $pctLabel"
            setTextColor(SolPalette.IntColors.OS_900)
            textSize = 14f
            typeface = Typeface.MONOSPACE
        }
        agentStatusText = statusTv
        content.addView(statusTv)

        val progressBar = MonochromeProgressBarView(context).apply {
            setProgress(fraction ?: 0.35f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                SolPalette.dpToPxInt(context, 14f),
            ).apply {
                topMargin = SolPalette.dpToPxInt(context, 10f)
                bottomMargin = SolPalette.dpToPxInt(context, 14f)
            }
        }
        agentProgressBar = progressBar
        content.addView(progressBar)

        val bodyTv = TextView(context).apply {
            val body = spec.body?.takeIf { it.isNotBlank() }
            text = body.orEmpty()
            visibility = if (body != null) View.VISIBLE else View.GONE
            setTextColor(SolPalette.IntColors.OS_800)
            textSize = 15f
            lineHeight = SolPalette.spToPx(context, 22f).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = SolPalette.dpToPxInt(context, 16f)
            }
        }
        agentBodyText = bodyTv
        content.addView(bodyTv)

        val actions = spec.actions.ifEmpty {
            listOf(
                MicroToolAction("approve", "Approve", MicroToolActionStyle.PRIMARY_INK),
                MicroToolAction("pause", "Pause", MicroToolActionStyle.SECONDARY_OUTLINE),
                MicroToolAction("dismiss", "Dismiss", MicroToolActionStyle.DESTRUCTIVE_OUTLINE),
            )
        }
        content.addView(buildActionRow(bubble.id, actions))

        scroll.addView(content)
        return scroll
    }

    private fun buildChecklistView(bubble: BubbleState, spec: MicroToolSpec): View {
        val scroll = ScrollView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = SolPalette.dpToPxInt(context, 14f)
            setPadding(pad, pad, pad, pad)
        }

        if (!spec.body.isNullOrBlank()) {
            content.addView(
                TextView(context).apply {
                    text = spec.body
                    setTextColor(SolPalette.IntColors.OS_400)
                    textSize = 14f
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        bottomMargin = SolPalette.dpToPxInt(context, 10f)
                    }
                },
            )
        }

        val itemsBox = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        checklistItemsHost = itemsBox
        content.addView(itemsBox)

        if (spec.actions.isNotEmpty()) {
            content.addView(
                buildActionRow(bubble.id, spec.actions).apply {
                    (layoutParams as? LinearLayout.LayoutParams)?.topMargin = SolPalette.dpToPxInt(context, 14f)
                },
            )
        }

        scroll.addView(content)
        return scroll
    }

    private fun buildChecklistRow(bubbleId: String, item: ChecklistItem): LinearLayout {
        val borderColor = if (highContrast) SolPalette.IntColors.OS_1000 else if (item.checked) SolPalette.IntColors.OS_400 else SolPalette.IntColors.OS_900
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = SolPalette.dpToPxInt(context, 48f)
            isFocusable = true
            isClickable = true
            contentDescription = "${item.text}, ${if (item.checked) "completed" else "not completed"}"
            setPadding(
                SolPalette.dpToPxInt(context, 10f),
                SolPalette.dpToPxInt(context, 8f),
                SolPalette.dpToPxInt(context, 10f),
                SolPalette.dpToPxInt(context, 8f),
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = SolPalette.dpToPxInt(context, 6f)
            }
            background = SolPalette.createFocusableButtonDrawable(
                context = context,
                fillColor = if (item.checked && !highContrast) SolPalette.IntColors.OS_50 else SolPalette.IntColors.OS_0,
                borderColor = borderColor,
                borderWidthDp = if (highContrast) 2f else 1.25f,
                cornerRadiusDp = 8f,
            )
            setOnClickListener {
                listener?.onChecklistToggled(bubbleId, item.id, !item.checked)
            }

            val box = TextView(context).apply {
                text = if (item.checked) "✓" else ""
                gravity = Gravity.CENTER
                textSize = 14f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                setTextColor(SolPalette.IntColors.OS_0)
                val size = SolPalette.dpToPxInt(context, 24f)
                layoutParams = LinearLayout.LayoutParams(size, size).apply {
                    marginEnd = SolPalette.dpToPxInt(context, 12f)
                }
                background = SolPalette.createBorderedCardDrawable(
                    fillColor = if (item.checked) SolPalette.IntColors.OS_900 else SolPalette.IntColors.OS_0,
                    borderColor = SolPalette.IntColors.OS_900,
                    borderWidthPx = SolPalette.dpToPx(context, 1.5f),
                    cornerRadiusPx = SolPalette.dpToPx(context, 4f),
                )
            }
            addView(box)

            val label = TextView(context).apply {
                text = item.text
                // WCAG AA+ fix: use --os-400 (#535353, 7.16:1 on Os50) instead of --os-300 (3.44:1)
                setTextColor(
                    when {
                        highContrast -> SolPalette.IntColors.OS_1000
                        item.checked -> SolPalette.IntColors.OS_400
                        else -> SolPalette.IntColors.OS_900
                    },
                )
                textSize = 15f
                if (item.checked) {
                    paintFlags = paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            addView(label)
        }
    }

    private fun buildTimerView(bubble: BubbleState, spec: MicroToolSpec): View {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val pad = SolPalette.dpToPxInt(context, 20f)
            setPadding(pad, pad, pad, pad)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        val display = TextView(context).apply {
            text = formatSeconds(timerSecondsRemaining)
            setTextColor(SolPalette.IntColors.OS_1000)
            textSize = 44f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = SolPalette.dpToPxInt(context, 14f)
                bottomMargin = SolPalette.dpToPxInt(context, 14f)
            }
        }
        timerDisplayView = display
        container.addView(display)

        val progress = MonochromeProgressBarView(context).apply {
            val frac = if (timerTotalSeconds > 0) {
                1f - (timerSecondsRemaining.toFloat() / timerTotalSeconds.toFloat())
            } else 0f
            setProgress(frac)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                SolPalette.dpToPxInt(context, 14f),
            ).apply {
                bottomMargin = SolPalette.dpToPxInt(context, 18f)
            }
        }
        timerProgressView = progress
        container.addView(progress)

        if (!spec.body.isNullOrBlank()) {
            container.addView(
                TextView(context).apply {
                    text = spec.body
                    setTextColor(SolPalette.IntColors.OS_400)
                    textSize = 14f
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        bottomMargin = SolPalette.dpToPxInt(context, 16f)
                    }
                },
            )
        }

        val controls = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val startPauseBtn = createButtonChip(
            label = if (timerRunning) "Pause" else "Start",
            contentDesc = if (timerRunning) "Pause timer" else "Start timer",
            inverted = true,
        ) {
            timerRunning = !timerRunning
            mainHandler.removeCallbacks(timerTicker)
            if (timerRunning) {
                mainHandler.postDelayed(timerTicker, 1000L)
            }
            updateTimerWidgets()
        }
        timerStartPauseBtn = startPauseBtn
        controls.addView(startPauseBtn)
        controls.addView(
            createButtonChip(label = "Reset", contentDesc = "Reset timer", inverted = false) {
                timerRunning = false
                mainHandler.removeCallbacks(timerTicker)
                timerSecondsRemaining = timerTotalSeconds
                updateTimerWidgets()
            },
        )
        controls.addView(
            createButtonChip(label = "+5m", contentDesc = "Add 5 minutes", inverted = false) {
                timerSecondsRemaining += 5 * 60
                timerTotalSeconds = maxOf(timerTotalSeconds, timerSecondsRemaining)
                updateTimerWidgets()
            },
        )
        container.addView(controls)

        return container
    }

    private fun updateTimerWidgets() {
        timerDisplayView?.text = formatSeconds(timerSecondsRemaining)
        val frac = if (timerTotalSeconds > 0) {
            1f - (timerSecondsRemaining.toFloat() / timerTotalSeconds.toFloat())
        } else 0f
        timerProgressView?.setProgress(frac)
        timerStartPauseBtn?.text = if (timerRunning) "Pause" else "Start"
    }

    private fun formatSeconds(totalSec: Int): String {
        val m = (totalSec / 60).coerceAtLeast(0)
        val s = (totalSec % 60).coerceAtLeast(0)
        return "%02d:%02d".format(m, s)
    }

    private fun buildQuickCaptureView(bubble: BubbleState, spec: MicroToolSpec): View {
        ensureLocalDraftLoaded(bubble, spec)

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = SolPalette.dpToPxInt(context, 16f)
            setPadding(pad, pad, pad, pad)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        val statusLabel = TextView(context).apply {
            text = if (strictPrivacy) "Private · Saved on device" else "Saved on device"
            setTextColor(SolPalette.IntColors.OS_400)
            textSize = 12f
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = SolPalette.dpToPxInt(context, 8f)
            }
        }
        quickCaptureStatusView = statusLabel

        val undoBar = buildUndoClearStrip(bubble.id)
        undoClearBar = undoBar
        container.addView(undoBar)

        val initialText = scratchpadNotesByBubble.getOrPut(bubble.id) { "" }
        val input = EditText(context).apply {
            setText(initialText)
            hint = "Capture a thought, quote, or task…"
            setHintTextColor(SolPalette.IntColors.OS_400)
            setTextColor(SolPalette.IntColors.OS_900)
            textSize = 16f
            lineHeight = SolPalette.spToPx(context, 24f).toInt()
            gravity = Gravity.TOP or Gravity.START
            val innerPad = SolPalette.dpToPxInt(context, 12f)
            setPadding(innerPad, innerPad, innerPad, innerPad)
            background = SolPalette.createBorderedCardDrawable(
                fillColor = SolPalette.IntColors.OS_50,
                borderColor = SolPalette.IntColors.OS_900,
                borderWidthPx = SolPalette.dpToPx(context, 1.25f),
                cornerRadiusPx = SolPalette.dpToPx(context, 8f),
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ).apply {
                bottomMargin = SolPalette.dpToPxInt(context, 10f)
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val value = s?.toString().orEmpty()
                    scratchpadNotesByBubble[bubble.id] = value
                    scheduleTextAutosave(bubble.id, statusLabel)
                    if (!strictPrivacy) {
                        listener?.onTextUpdated(bubble.id, value)
                    }
                }
            })
        }
        quickCaptureEditor = input
        container.addView(input)
        container.addView(statusLabel)

        val actionsRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        actionsRow.addView(
            createButtonChip(
                label = "Clear",
                contentDesc = "Clear capture with 5-second undo",
                inverted = false,
                dashed = true,
            ) {
                val existing = input.text?.toString().orEmpty()
                if (existing.isNotEmpty()) {
                    clearedTextBackup = existing
                    clearedStrokesBackup = null
                    input.setText("")
                    scratchpadNotesByBubble[bubble.id] = ""
                    persistLocalDraft(bubble.id, statusLabel)
                    listener?.onClearLocalNote(bubble.id)
                    listener?.onActionTriggered(bubble.id, "capture_clear")
                    showClearUndoBar("Capture cleared")
                }
            },
        )
        actionsRow.addView(
            createButtonChip(
                label = "Save Capture",
                contentDesc = "Save capture on device",
                inverted = true,
            ) {
                flushPendingTextAutosave()
                val ok = persistLocalDraft(bubble.id, statusLabel)
                if (ok) {
                    listener?.onActionTriggered(bubble.id, "capture_save")
                }
            },
        )
        container.addView(actionsRow)
        return container
    }

    private fun buildCustomCardView(bubble: BubbleState, spec: MicroToolSpec): View {
        val scroll = ScrollView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = SolPalette.dpToPxInt(context, 18f)
            setPadding(pad, pad, pad, pad)
        }

        if (spec.progressFraction != null) {
            val pb = MonochromeProgressBarView(context).apply {
                setProgress(spec.progressFraction!!.toFloat())
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    SolPalette.dpToPxInt(context, 14f),
                ).apply {
                    bottomMargin = SolPalette.dpToPxInt(context, 12f)
                }
            }
            customProgressBar = pb
            content.addView(pb)
        }

        val body = spec.body ?: bubble.shortCaption
        val bodyTv = TextView(context).apply {
            text = body.orEmpty()
            visibility = if (!body.isNullOrBlank()) View.VISIBLE else View.GONE
            setTextColor(SolPalette.IntColors.OS_900)
            textSize = 16f
            typeface = Typeface.SERIF
            lineHeight = SolPalette.spToPx(context, 24f).toInt()
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = SolPalette.dpToPxInt(context, 14f)
            }
        }
        customBodyText = bodyTv
        content.addView(bodyTv)

        if (spec.checklistItems.isNotEmpty()) {
            for (item in spec.checklistItems) {
                content.addView(buildChecklistRow(bubble.id, item))
            }
        }

        if (spec.actions.isNotEmpty()) {
            content.addView(buildActionRow(bubble.id, spec.actions))
        }

        scroll.addView(content)
        return scroll
    }

    private fun buildActionRow(bubbleId: String, actions: List<MicroToolAction>): LinearLayout {
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
            for (action in actions) {
                val inverted = action.style == MicroToolActionStyle.PRIMARY_INK
                val dashed = action.style == MicroToolActionStyle.DESTRUCTIVE_OUTLINE
                addView(
                    createButtonChip(
                        label = action.label,
                        contentDesc = action.label,
                        inverted = inverted,
                        dashed = dashed,
                    ) {
                        if (action.id == "dismiss") {
                            listener?.onDismiss(bubbleId)
                        } else {
                            listener?.onActionTriggered(bubbleId, action.id)
                        }
                    },
                )
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createFloatingCardDragListener(): View.OnTouchListener {
        return object : View.OnTouchListener {
            private var startRawX = 0f
            private var startRawY = 0f
            private var startWinX = 0
            private var startWinY = 0
            private var dragging = false

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                if (currentPresentation != PresentationMode.EXPANDED_FLOATING) return false
                val params = layoutParams ?: return false
                val host = rootFrame ?: return false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startRawX = event.rawX
                        startRawY = event.rawY
                        startWinX = params.x
                        startWinY = params.y
                        dragging = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - startRawX
                        val dy = event.rawY - startRawY
                        if (!dragging && (abs(dx) > touchSlopPx || abs(dy) > touchSlopPx)) {
                            dragging = true
                        }
                        if (dragging) {
                            val dm = context.resources.displayMetrics
                            val minMargin = SolPalette.dpToPxInt(context, 12f)
                            val maxX = (dm.widthPixels - params.width - minMargin).coerceAtLeast(minMargin)
                            val maxY = (dm.heightPixels - params.height - minMargin).coerceAtLeast(minMargin)
                            params.gravity = Gravity.TOP or Gravity.START
                            params.x = (startWinX + dx.toInt()).coerceIn(minMargin, maxX)
                            params.y = (startWinY + dy.toInt()).coerceIn(SolPalette.dpToPxInt(context, 28f), maxY)
                            customFloatingX = params.x
                            customFloatingY = params.y
                            try {
                                windowManager?.updateViewLayout(host, params)
                            } catch (_: Exception) {
                                // Ignored
                            }
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        dragging = false
                        return true
                    }
                }
                return false
            }
        }
    }

    private fun computeImeOverlapPx(view: View, imeBottomPx: Int): Int {
        if (imeBottomPx <= 0) return 0
        val screenH = context.resources.displayMetrics.heightPixels
        val loc = IntArray(2)
        view.getLocationOnScreen(loc)
        val viewBottom = loc[1] + view.height
        val imeTop = screenH - imeBottomPx
        return (viewBottom - imeTop).coerceAtLeast(0)
    }

    private fun buildCardLayoutParams(
        bubble: BubbleState,
        presentation: PresentationMode,
    ): WindowManager.LayoutParams {
        val dm = context.resources.displayMetrics
        val screenW = dm.widthPixels
        val screenH = dm.heightPixels
        val edgeMargin = SolPalette.dpToPxInt(context, 16f)
        val topInset = SolPalette.dpToPxInt(context, 32f)
        val bottomInset = SolPalette.dpToPxInt(context, 28f)
        val usableH = (screenH - topInset - bottomInset).coerceAtLeast(SolPalette.dpToPxInt(context, 300f))

        val widthPx: Int
        val heightPx: Int
        val gravity: Int
        val offsetX: Int
        val offsetY: Int

        if (presentation == PresentationMode.EXPANDED_SIDE_SHEET) {
            val railClearance = SolPalette.dpToPxInt(context, 72f)
            widthPx = (screenW * sideSheetWidthFraction).toInt().coerceIn(
                SolPalette.dpToPxInt(context, 280f),
                (screenW - railClearance - edgeMargin).coerceAtLeast(280),
            )
            heightPx = usableH
            val isLeft = bubble.geometry.anchorEdge == AnchorEdge.LEFT
            gravity = Gravity.TOP or if (isLeft) Gravity.START else Gravity.END
            offsetX = railClearance
            offsetY = topInset
        } else {
            val desiredW = SolPalette.dpToPxInt(context, bubble.geometry.widthDp.toFloat().coerceAtLeast(350f))
            val desiredH = SolPalette.dpToPxInt(context, bubble.geometry.heightDp.toFloat().coerceAtLeast(420f))
            widthPx = desiredW.coerceAtMost((screenW * 0.76f).toInt()).coerceAtMost(screenW - edgeMargin * 2)
            heightPx = desiredH.coerceAtMost((usableH * 0.76f).toInt())
            gravity = Gravity.TOP or Gravity.START
            val defaultX = ((screenW - widthPx) / 2).coerceAtLeast(edgeMargin)
            val defaultY = topInset + ((usableH - heightPx) / 3).coerceAtLeast(0)
            offsetX = (customFloatingX ?: defaultX).coerceIn(edgeMargin, (screenW - widthPx - edgeMargin).coerceAtLeast(edgeMargin))
            offsetY = (customFloatingY ?: defaultY).coerceIn(topInset, (screenH - heightPx - bottomInset).coerceAtLeast(topInset))
        }

        // Focusable for hardware keyboard <Esc>, Tab, and text editing
        val flags = WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

        return WindowManager.LayoutParams(
            widthPx,
            heightPx,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            flags,
            PixelFormat.TRANSLUCENT,
        ).apply {
            this.gravity = gravity
            this.x = offsetX
            this.y = offsetY
            softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
            title = "SolOsMicroToolCard:${bubble.id}"
        }
    }

    private fun createHeaderIconButton(
        label: String,
        contentDesc: String,
        onClick: () -> Unit,
    ): TextView {
        val sizePx = SolPalette.dpToPxInt(context, 48f)
        return TextView(context).apply {
            text = label
            contentDescription = contentDesc
            gravity = Gravity.CENTER
            textSize = 15f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(SolPalette.IntColors.OS_900)
            minimumWidth = sizePx
            minimumHeight = sizePx
            isFocusable = true
            isClickable = true
            background = SolPalette.createFocusableButtonDrawable(
                context = context,
                fillColor = SolPalette.IntColors.OS_0,
                borderColor = SolPalette.IntColors.OS_900,
                borderWidthDp = 1.25f,
                cornerRadiusDp = 8f,
            )
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                marginStart = SolPalette.dpToPxInt(context, 4f)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun createMenuRow(label: String, onClick: () -> Unit): TextView {
        return TextView(context).apply {
            text = label
            contentDescription = label
            gravity = Gravity.CENTER_VERTICAL or Gravity.START
            textSize = 14f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
            setTextColor(SolPalette.IntColors.OS_900)
            minimumHeight = SolPalette.dpToPxInt(context, 48f)
            setPadding(SolPalette.dpToPxInt(context, 10f), 0, SolPalette.dpToPxInt(context, 10f), 0)
            isFocusable = true
            isClickable = true
            background = SolPalette.createFocusableButtonDrawable(
                context = context,
                fillColor = SolPalette.IntColors.OS_0,
                borderColor = SolPalette.IntColors.OS_100,
                borderWidthDp = 1f,
                cornerRadiusDp = 8f,
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = SolPalette.dpToPxInt(context, 4f)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun createButtonChip(
        label: String,
        contentDesc: String = label,
        inverted: Boolean,
        dashed: Boolean = false,
        onClick: () -> Unit,
    ): TextView {
        val minSize = SolPalette.dpToPxInt(context, 48f)
        return TextView(context).apply {
            text = label
            contentDescription = contentDesc
            gravity = Gravity.CENTER
            textSize = 13f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(if (inverted) SolPalette.IntColors.OS_0 else SolPalette.IntColors.OS_900)
            minimumHeight = minSize
            minimumWidth = minSize
            val padH = SolPalette.dpToPxInt(context, 12f)
            setPadding(padH, 0, padH, 0)
            isFocusable = true
            isClickable = true
            background = SolPalette.createFocusableButtonDrawable(
                context = context,
                fillColor = if (inverted) SolPalette.IntColors.OS_900 else SolPalette.IntColors.OS_0,
                borderColor = SolPalette.IntColors.OS_900,
                borderWidthDp = 1.5f,
                cornerRadiusDp = 8f,
                dashed = dashed,
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                minSize,
            ).apply {
                marginStart = SolPalette.dpToPxInt(context, 6f)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun styleChipInPlace(chip: TextView?, inverted: Boolean, dashed: Boolean = false) {
        chip ?: return
        chip.setTextColor(if (inverted) SolPalette.IntColors.OS_0 else SolPalette.IntColors.OS_900)
        chip.background = SolPalette.createFocusableButtonDrawable(
            context = context,
            fillColor = if (inverted) SolPalette.IntColors.OS_900 else SolPalette.IntColors.OS_0,
            borderColor = SolPalette.IntColors.OS_900,
            borderWidthDp = 1.5f,
            cornerRadiusDp = 8f,
            dashed = dashed,
        )
    }

    private fun createHairlineDivider(): View = View(context).apply {
        setBackgroundColor(if (highContrast) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_100)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            SolPalette.dpToPxInt(context, 1f),
        )
    }

    private fun safeAddView(view: View, params: WindowManager.LayoutParams): Boolean {
        return try {
            windowManager?.addView(view, params)
            isShowing = true
            true
        } catch (_: Exception) {
            isShowing = false
            false
        }
    }

    private fun safeRemoveView(view: View) {
        try {
            windowManager?.removeViewImmediate(view)
        } catch (_: IllegalArgumentException) {
            // Already detached
        }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    /**
     * Pressure-sensitive stroke data for the Wacom EMR Scratchpad canvas.
     */
    internal data class InkPoint(val x: Float, val y: Float, val pressure: Float)
    internal data class InkStroke(val points: MutableList<InkPoint> = mutableListOf()) {
        fun deepCopy(): InkStroke = InkStroke(points.mapTo(mutableListOf()) { it.copy() })
    }

    @Serializable
    private data class PersistedInkPoint(val x: Float, val y: Float, val p: Float)

    @Serializable
    private data class PersistedInkStroke(val points: List<PersistedInkPoint>)

    @Serializable
    private data class PersistedScratchpadDocument(
        val version: Int = 1,
        val text: String = "",
        val strokes: List<PersistedInkStroke> = emptyList(),
        val updatedAtEpochMs: Long = 0L,
    )

    /**
     * App-private atomic file store (`filesDir/scratchpad_store/<safeId>.json`) for human-authored
     * Scratchpad/QuickCapture notes and vector ink strokes — strictly separated from AI snapshots.
     */
    private class LocalScratchpadStore(context: Context) {
        private val dir = File(context.filesDir, "scratchpad_store")
        private val json = Json { ignoreUnknownKeys = true }

        fun load(bubbleId: String): PersistedScratchpadDocument? {
            return try {
                val file = fileFor(bubbleId)
                if (!file.exists()) return null
                json.decodeFromString<PersistedScratchpadDocument>(file.readText())
            } catch (_: Exception) {
                null
            }
        }

        fun save(bubbleId: String, text: String, strokes: List<InkStroke>): Boolean {
            return try {
                if (!dir.exists()) dir.mkdirs()
                val doc = PersistedScratchpadDocument(
                    version = 1,
                    text = text,
                    strokes = strokes.map { s ->
                        PersistedInkStroke(s.points.map { PersistedInkPoint(it.x, it.y, it.pressure) })
                    },
                    updatedAtEpochMs = System.currentTimeMillis(),
                )
                val target = fileFor(bubbleId)
                val tmp = File(dir, "${target.name}.tmp")
                tmp.writeText(json.encodeToString(doc))
                if (!tmp.renameTo(target)) {
                    target.writeText(tmp.readText())
                    tmp.delete()
                }
                true
            } catch (_: Exception) {
                false
            }
        }

        private fun fileFor(bubbleId: String): File {
            val safe = bubbleId.replace(Regex("[^A-Za-z0-9._-]"), "_").take(80)
            return File(dir, "$safe.json")
        }
    }

    /**
     * Calm monochrome LivePaper ink canvas supporting:
     * - Multi-pointer tracking by `pointerId` (never hardcodes pointer index 0).
     * - Full `ACTION_POINTER_DOWN` / `ACTION_POINTER_UP` / `ACTION_CANCEL` / `FLAG_CANCELED` rollback
     *   so canceled palm strokes are NEVER committed into `strokes`.
     * - Guaranteed `stylusActive` reset on pen-up / cancel / hover-exit / detach with 350ms post-pen
     *   palm-grace timer (finger input is never permanently locked out).
     * - O(1) committed-stroke backing `Bitmap` cache for silky-smooth 60-120Hz sketching.
     */
    @SuppressLint("ClickableViewAccessibility")
    internal class MonochromeInkCanvasView(
        context: Context,
        private val strokes: MutableList<InkStroke>,
        private val onInkingStateChanged: (Boolean) -> Unit = {},
        private val onStrokesCommitted: () -> Unit = {},
    ) : View(context) {

        private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = SolPalette.IntColors.OS_200
            style = Paint.Style.FILL
        }
        private val inkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = SolPalette.IntColors.OS_1000
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val hintPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            // WCAG AA+ contrast: --os-400 (#535353, 7.69:1 on #FFFFFF)
            color = SolPalette.IntColors.OS_400
            textSize = SolPalette.spToPx(context, 13.5f)
            typeface = Typeface.MONOSPACE
        }
        private val hintPadPx = SolPalette.dpToPxInt(context, 20f)
        private val minStrokePx = SolPalette.dpToPx(context, 1.2f)
        private val maxStrokePx = SolPalette.dpToPx(context, 4.8f)
        private val eraseRadiusPx = SolPalette.dpToPx(context, 18f)
        private val dotSpacingPx = SolPalette.dpToPx(context, 20f)
        private val palmThresholdPx = SolPalette.dpToPx(context, 40f)

        // O(1) committed-stroke backing bitmap
        private var committedBitmap: Bitmap? = null
        private var committedCanvas: Canvas? = null

        // Active stroke kept separate from `strokes` until clean pen-up (guarantees clean rollback on cancel!)
        private var activePointerId: Int = MotionEvent.INVALID_POINTER_ID
        private var activeStroke: InkStroke? = null
        private var activeToolIsStylus: Boolean = false

        // Palm rejection state: ALWAYS reset on pen-up/cancel/hover-exit with 350ms post-pen grace
        private var stylusActive: Boolean = false
        private var lastStylusUptimeMs: Long = 0L
        private var reportedInking: Boolean = false

        init {
            setBackgroundColor(SolPalette.IntColors.OS_0)
        }

        fun snapshotStrokes(): List<InkStroke> = strokes.map { it.deepCopy() }

        fun restoreStrokes(restored: List<InkStroke>) {
            strokes.clear()
            strokes.addAll(restored.map { it.deepCopy() })
            activeStroke = null
            activePointerId = MotionEvent.INVALID_POINTER_ID
            rebuildCommittedBitmap()
            invalidate()
        }

        fun undoLastStroke(): Boolean {
            if (strokes.isEmpty()) return false
            strokes.removeAt(strokes.lastIndex)
            rebuildCommittedBitmap()
            invalidate()
            return true
        }

        fun clearStrokes() {
            strokes.clear()
            activeStroke = null
            activePointerId = MotionEvent.INVALID_POINTER_ID
            rebuildCommittedBitmap()
            invalidate()
        }

        fun releaseBitmap() {
            committedBitmap?.recycle()
            committedBitmap = null
            committedCanvas = null
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0 && h > 0) {
                rebuildCommittedBitmap()
            }
        }

        override fun onDetachedFromWindow() {
            super.onDetachedFromWindow()
            rollbackActiveStroke()
            resetStylusState()
            releaseBitmap()
        }

        override fun onHoverEvent(event: MotionEvent): Boolean {
            val idx = event.actionIndex.coerceIn(0, (event.pointerCount - 1).coerceAtLeast(0))
            val tool = if (event.pointerCount > 0) event.getToolType(idx) else MotionEvent.TOOL_TYPE_UNKNOWN
            if (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                        stylusActive = true
                        lastStylusUptimeMs = SystemClock.uptimeMillis()
                    }
                    MotionEvent.ACTION_HOVER_EXIT -> {
                        stylusActive = false
                        lastStylusUptimeMs = SystemClock.uptimeMillis()
                        if (activePointerId == MotionEvent.INVALID_POINTER_ID) {
                            notifyInking(false)
                        }
                    }
                }
            }
            return super.onHoverEvent(event)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            val action = event.actionMasked
            val actionIndex = event.actionIndex
            val isEventCanceled = (event.flags and MotionEvent.FLAG_CANCELED) != 0

            if (action == MotionEvent.ACTION_CANCEL || isEventCanceled) {
                rollbackActiveStroke()
                resetStylusState()
                invalidate()
                return true
            }

            // Record any stylus pointer presence and reject palm pointers cleanly
            var anyStylusDown = false
            for (i in 0 until event.pointerCount) {
                val t = event.getToolType(i)
                if (t == MotionEvent.TOOL_TYPE_STYLUS || t == MotionEvent.TOOL_TYPE_ERASER) {
                    anyStylusDown = true
                    stylusActive = true
                    lastStylusUptimeMs = SystemClock.uptimeMillis()
                }
            }

            when (action) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                    val pointerId = event.getPointerId(actionIndex)
                    val toolType = event.getToolType(actionIndex)

                    if (toolType == SolPalette.MOTION_EVENT_TOOL_TYPE_PALM) {
                        return true
                    }

                    val isStylusOrEraser = toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER
                    if (!isStylusOrEraser) {
                        // Reject large palm touches or finger rest during active stylus or 350ms post-pen grace
                        val inPalmGrace = stylusActive || anyStylusDown || isWithinPostPenGrace()
                        if (inPalmGrace || event.getTouchMajor(actionIndex) > palmThresholdPx) {
                            return true
                        }
                        // If a stroke is already in progress, ignore secondary finger touches
                        if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                            return true
                        }
                    } else {
                        // Stylus takes priority: if an accidental finger stroke had started before stylus arrived, roll it back!
                        if (activePointerId != MotionEvent.INVALID_POINTER_ID && !activeToolIsStylus) {
                            rollbackActiveStroke()
                        }
                        stylusActive = true
                        lastStylusUptimeMs = SystemClock.uptimeMillis()
                        notifyInking(true)
                    }

                    if (toolType == MotionEvent.TOOL_TYPE_ERASER) {
                        if (eraseNear(event.getX(actionIndex), event.getY(actionIndex))) {
                            rebuildCommittedBitmap()
                            onStrokesCommitted()
                        }
                        activePointerId = pointerId
                        activeToolIsStylus = true
                        activeStroke = null
                        invalidate()
                        return true
                    }

                    // Begin new tracked stroke by pointerId
                    activePointerId = pointerId
                    activeToolIsStylus = isStylusOrEraser
                    val s = InkStroke()
                    s.points.add(
                        InkPoint(
                            x = event.getX(actionIndex),
                            y = event.getY(actionIndex),
                            pressure = event.getPressure(actionIndex).coerceIn(0.1f, 1f),
                        ),
                    )
                    activeStroke = s
                    invalidate()
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    val idx = if (activePointerId != MotionEvent.INVALID_POINTER_ID) {
                        event.findPointerIndex(activePointerId)
                    } else {
                        -1
                    }
                    if (idx < 0) return true

                    val toolType = event.getToolType(idx)
                    if (toolType == SolPalette.MOTION_EVENT_TOOL_TYPE_PALM) {
                        rollbackActiveStroke()
                        invalidate()
                        return true
                    }
                    if (toolType == MotionEvent.TOOL_TYPE_FINGER && event.getTouchMajor(idx) > palmThresholdPx) {
                        // Finger grew into a palm contact mid-stroke -> roll back!
                        rollbackActiveStroke()
                        invalidate()
                        return true
                    }
                    if (toolType == MotionEvent.TOOL_TYPE_ERASER) {
                        if (eraseNear(event.getX(idx), event.getY(idx))) {
                            rebuildCommittedBitmap()
                            invalidate()
                        }
                        return true
                    }

                    val s = activeStroke ?: return true
                    for (h in 0 until event.historySize) {
                        s.points.add(
                            InkPoint(
                                x = event.getHistoricalX(idx, h),
                                y = event.getHistoricalY(idx, h),
                                pressure = event.getHistoricalPressure(idx, h).coerceIn(0.1f, 1f),
                            ),
                        )
                    }
                    s.points.add(
                        InkPoint(
                            x = event.getX(idx),
                            y = event.getY(idx),
                            pressure = event.getPressure(idx).coerceIn(0.1f, 1f),
                        ),
                    )
                    invalidate()
                    return true
                }

                MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                    val pointerId = event.getPointerId(actionIndex)
                    val toolType = event.getToolType(actionIndex)
                    val pointerCanceled = (event.flags and MotionEvent.FLAG_CANCELED) != 0

                    if (pointerId == activePointerId) {
                        if (pointerCanceled) {
                            rollbackActiveStroke()
                        } else if (toolType == MotionEvent.TOOL_TYPE_ERASER) {
                            activePointerId = MotionEvent.INVALID_POINTER_ID
                            activeStroke = null
                            onStrokesCommitted()
                        } else {
                            commitActiveStroke()
                        }
                    }

                    if (toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER || action == MotionEvent.ACTION_UP) {
                        resetStylusState()
                    }
                    invalidate()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        private fun isWithinPostPenGrace(): Boolean =
            lastStylusUptimeMs > 0L && (SystemClock.uptimeMillis() - lastStylusUptimeMs) < POST_PEN_PALM_GRACE_MS

        private fun commitActiveStroke() {
            val s = activeStroke
            activeStroke = null
            activePointerId = MotionEvent.INVALID_POINTER_ID
            activeToolIsStylus = false
            if (s != null && s.points.isNotEmpty()) {
                strokes.add(s)
                val c = committedCanvas
                if (c != null) {
                    drawStroke(c, s)
                } else {
                    rebuildCommittedBitmap()
                }
                onStrokesCommitted()
            }
        }

        private fun rollbackActiveStroke() {
            activeStroke = null
            activePointerId = MotionEvent.INVALID_POINTER_ID
            activeToolIsStylus = false
        }

        private fun resetStylusState() {
            if (stylusActive) {
                lastStylusUptimeMs = SystemClock.uptimeMillis()
            }
            stylusActive = false
            notifyInking(false)
        }

        private fun notifyInking(inking: Boolean) {
            if (reportedInking != inking) {
                reportedInking = inking
                onInkingStateChanged(inking)
            }
        }

        private fun eraseNear(x: Float, y: Float): Boolean {
            return strokes.removeAll { stroke ->
                stroke.points.any { pt -> hypot((pt.x - x).toDouble(), (pt.y - y).toDouble()) <= eraseRadiusPx }
            }
        }

        private fun rebuildCommittedBitmap() {
            if (width <= 0 || height <= 0) return
            val existing = committedBitmap
            val bmp = if (existing != null && !existing.isRecycled && existing.width == width && existing.height == height) {
                existing.eraseColor(SolPalette.IntColors.OS_0)
                existing
            } else {
                existing?.recycle()
                Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888).also {
                    committedBitmap = it
                    committedCanvas = Canvas(it)
                }
            }
            val canvas = committedCanvas ?: Canvas(bmp).also { committedCanvas = it }
            canvas.drawColor(SolPalette.IntColors.OS_0)

            // Draw calm paper dot grid ONCE into cached backing bitmap
            var gx = dotSpacingPx
            while (gx < width) {
                var gy = dotSpacingPx
                while (gy < height) {
                    canvas.drawCircle(gx, gy, 1.3f, gridPaint)
                    gy += dotSpacingPx
                }
                gx += dotSpacingPx
            }

            // Draw all committed strokes once
            for (stroke in strokes) {
                drawStroke(canvas, stroke)
            }
        }

        private fun drawStroke(canvas: Canvas, stroke: InkStroke) {
            val pts = stroke.points
            if (pts.isEmpty()) return
            if (pts.size == 1) {
                val p = pts[0]
                inkPaint.strokeWidth = minStrokePx + (maxStrokePx - minStrokePx) * p.pressure
                canvas.drawPoint(p.x, p.y, inkPaint)
            } else {
                for (i in 1 until pts.size) {
                    val a = pts[i - 1]
                    val b = pts[i]
                    val avgP = (a.pressure + b.pressure) * 0.5f
                    inkPaint.strokeWidth = minStrokePx + (maxStrokePx - minStrokePx) * avgP
                    canvas.drawLine(a.x, a.y, b.x, b.y, inkPaint)
                }
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (committedBitmap == null && width > 0 && height > 0) {
                rebuildCommittedBitmap()
            }
            val bmp = committedBitmap
            if (bmp != null && !bmp.isRecycled) {
                // O(1) GPU blit of dot grid + all committed strokes
                canvas.drawBitmap(bmp, 0f, 0f, null)
            }

            val active = activeStroke
            if (active != null) {
                drawStroke(canvas, active)
            }

            if (strokes.isEmpty() && active == null) {
                val availW = (width - hintPadPx * 2).coerceAtLeast(1)
                val hintText = "Sketch with Wacom EMR stylus\nor switch to Text"
                val layout = StaticLayout.Builder
                    .obtain(hintText, 0, hintText.length, hintPaint, availW)
                    .setAlignment(Layout.Alignment.ALIGN_CENTER)
                    .setLineSpacing(SolPalette.dpToPx(context, 4f), 1.15f)
                    .setIncludePad(false)
                    .build()
                canvas.save()
                canvas.translate(hintPadPx.toFloat(), (height - layout.height) * 0.5f)
                layout.draw(canvas)
                canvas.restore()
            }
        }

        companion object {
            private const val POST_PEN_PALM_GRACE_MS = 350L
        }
    }

    /**
     * Crisp monochrome progress bar: diagonal hatch background track + solid `--os-900` fill.
     */
    internal class MonochromeProgressBarView(context: Context) : View(context) {
        private var fraction: Float = 0f
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = SolPalette.IntColors.OS_900
            style = Paint.Style.FILL
        }
        private val trackDrawable = SolPalette.createDiagonalHatchDrawable(
            backgroundColor = SolPalette.IntColors.OS_50,
            stripeColor = SolPalette.IntColors.OS_200,
            stripeWidthPx = SolPalette.dpToPx(context, 1f),
            stripeSpacingPx = SolPalette.dpToPx(context, 7f),
            cornerRadiusPx = SolPalette.dpToPx(context, 6f),
            borderColor = SolPalette.IntColors.OS_900,
            borderWidthPx = SolPalette.dpToPx(context, 1.25f),
        )

        fun setProgress(value: Float) {
            fraction = value.coerceIn(0f, 1f)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            trackDrawable.setBounds(0, 0, width, height)
            trackDrawable.draw(canvas)

            val fillW = (width * fraction).toInt().coerceIn(0, width)
            if (fillW > 0) {
                val r = SolPalette.dpToPx(context, 5f)
                canvas.drawRoundRect(0f, 0f, fillW.toFloat(), height.toFloat(), r, r, fillPaint)
            }
        }
    }

    companion object {
        private const val TEXT_AUTOSAVE_DEBOUNCE_MS = 300L
        private const val CLEAR_UNDO_WINDOW_MS = 5_000L
    }
}
