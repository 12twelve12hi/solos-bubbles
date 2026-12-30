package com.daylight.solos.bubbles.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.VelocityTracker
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.accessibility.AccessibilityNodeInfo
import android.view.animation.LinearInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.model.AnchorEdge
import com.daylight.solos.bubbles.core.model.BubbleKind
import com.daylight.solos.bubbles.core.model.BubbleState
import com.daylight.solos.bubbles.core.model.LinkLoadState
import com.daylight.solos.bubbles.core.model.MonochromeIconKind
import com.daylight.solos.bubbles.core.model.PinPolicy
import com.daylight.solos.bubbles.core.model.PresentationMode
import com.daylight.solos.bubbles.core.model.RailLayout
import com.daylight.solos.bubbles.core.model.RailState
import com.daylight.solos.bubbles.core.model.StatusGlyph
import com.daylight.solos.bubbles.core.model.WorkspaceSnapshot
import com.daylight.solos.bubbles.core.model.computeRailLayout
import kotlin.math.abs
import kotlin.math.min

/**
 * Calm monochrome Edge-Docked Bubble Rail overlay (`TYPE_APPLICATION_OVERLAY`) for Daylight DC-1 LivePaper.
 *
 * Refactored features:
 * - Single authoritative layout via `:core-state`'s `computeRailLayout(snapshot, 5)`: 6th+ bubbles
 *   ALWAYS render a crisp `+N` overflow badge and open the Overflow Drawer.
 * - Non-destructive keyed slot updates (`slotViewsByBubbleId`): never wipes views mid-gesture or mid-hover.
 * - Separated `hoveringRail` vs `inking` state: Wacom EMR stylus hovering over the rail NEVER triggers
 *   auto-tuck; 100ms hover dwell + 120ms exit grace in `HoverPeekTooltip`.
 * - Inward horizontal swipe/flick to dismiss (away from bezel edge) with inline Dismiss cue and
 *   5-second monochrome Undo banner.
 * - Crisp 12x64dp resting bezel tab (`2dp` `#1A1A1A` border, monochrome inward chevron, pending count/dot).
 * - Distinct title-word monograms (collision-disambiguated) + recognizable monochrome kind glyph.
 * - Full TalkBack accessibility: clickable/focusable slots, `2dp` `--os-1000` focus rings, and custom
 *   accessibility actions (`Pin`, `Dock`, `Dismiss`).
 */
class BubbleRailOverlay(
    private val context: Context,
    private val hoverTooltip: HoverPeekTooltip = HoverPeekTooltip(context),
    listener: Listener? = null,
) {
    interface Listener {
        fun onBubbleClicked(bubble: BubbleState) {}
        fun onBubbleLongPressed(bubble: BubbleState) {}
        fun onBubbleDismissed(bubble: BubbleState) {}
        fun onBubbleUndoDismiss(bubble: BubbleState) {}
        fun onBubblePinToggled(bubble: BubbleState, nextPolicy: PinPolicy) {}
        fun onBubbleDockToggled(bubble: BubbleState) {}
        fun onRailStateChanged(railState: RailState) {}
        fun onAnchorEdgeChanged(anchorEdge: AnchorEdge, offsetY: Int) {}
        fun onRailBoundsChanged(occupiedWidthDp: Int, anchorEdge: AnchorEdge, railState: RailState) {}
        fun onClearAiClicked() {}
        fun onTapOutsideExpanded() {}
        fun onStylusHoverChanged(active: Boolean, hoveredBubble: BubbleState?) {}
        fun onOpenSettingsClicked() {}
    }

    private val windowManager: WindowManager? = context.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchSlopPx: Int = ViewConfiguration.get(context).scaledTouchSlop
    private val palmRejection = PalmRejectionFilter(context)

    @Volatile
    private var listener: Listener? = listener

    private var currentAnchorEdge: AnchorEdge = AnchorEdge.RIGHT
    private var currentRailState: RailState = RailState.EXPANDED_PILL
    private var currentOffsetY: Int = -1
    private var highContrastMode: Boolean = false
    private var autoTuckEnabled: Boolean = true

    // Strictly separate rail hover exploration from active canvas inking so hover NEVER auto-tucks.
    private var hoveringRail: Boolean = false
    private var inkingActive: Boolean = false
    private var hoverExitResetRunnable: Runnable? = null

    private var currentLayout: RailLayout = RailLayout()
    private var activeBubbleIds: Set<String> = emptySet()
    private var allBubbles: List<BubbleState> = emptyList()

    // Keyed views for non-destructive updates
    private val slotViewsByBubbleId = LinkedHashMap<String, BubbleSlotView>()
    private var lastVisibleSlotIds: List<String> = emptyList()
    private var isSlotGestureInProgress: Boolean = false
    private var deferredRefreshPending: Boolean = false

    private var isAttached: Boolean = false
    private var railRoot: FrameLayout? = null
    private var railParams: WindowManager.LayoutParams? = null
    private var railContainer: LinearLayout? = null
    private var tuckedTabView: AutoTuckTabView? = null
    private var slotsContainer: LinearLayout? = null
    private var emptySlotView: TextView? = null
    private var overflowChip: TextView? = null
    private var clearAiChip: TextView? = null
    private var dragHandle: RailDragHandleView? = null

    private var overflowDrawerView: View? = null
    private var isOverflowDrawerAttached: Boolean = false

    private var swipeDismissCueView: TextView? = null
    private var isSwipeDismissCueAttached: Boolean = false

    private var undoBannerView: View? = null
    private var isUndoBannerAttached: Boolean = false
    private var undoBannerDismissRunnable: Runnable? = null
    private var lastDismissedBubble: BubbleState? = null

    private var scrimView: View? = null
    private var isScrimAttached: Boolean = false

    private var spinAnimator: ValueAnimator? = null
    private var spinPhaseDeg: Float = 0f
    private val animatedSlotViews = mutableListOf<BubbleSlotView>()

    fun setListener(newListener: Listener?) {
        this.listener = newListener
    }

    fun setHighContrast(enabled: Boolean) {
        if (highContrastMode == enabled) return
        highContrastMode = enabled
        hoverTooltip.setHighContrast(enabled)
        runOnMain { refreshViews() }
    }

    fun setAutoTuckEnabled(enabled: Boolean) {
        autoTuckEnabled = enabled
        if (!enabled && currentRailState == RailState.AUTO_TUCKED_TAB) {
            currentRailState = RailState.EXPANDED_PILL
            listener?.onRailStateChanged(RailState.EXPANDED_PILL)
            runOnMain { refreshViews() }
        }
    }

    /**
     * Reports whether the user is actively writing/inking with the Wacom EMR stylus on a canvas.
     * Distinct from hovering over the rail (which suspends auto-tuck).
     */
    fun setInkingActive(inking: Boolean) {
        inkingActive = inking
        if (inking) {
            palmRejection.recordStylusActivity()
        }
    }

    fun setAnchorEdge(edge: AnchorEdge) {
        if (currentAnchorEdge == edge) return
        currentAnchorEdge = edge
        runOnMain {
            updateWindowGravityAndPosition()
            refreshViews()
        }
    }

    fun getAnchorEdge(): AnchorEdge = currentAnchorEdge

    fun getRailState(): RailState = currentRailState

    fun isOverlayShowing(): Boolean = isAttached

    fun createRailLayoutParams(anchorEdge: AnchorEdge, railState: RailState): WindowManager.LayoutParams {
        val gravityHorizontal = if (anchorEdge == AnchorEdge.LEFT) Gravity.START else Gravity.END
        val defaultY = if (currentOffsetY >= 0) {
            currentOffsetY
        } else {
            (context.resources.displayMetrics.heightPixels * 0.26f).toInt()
        }
        return WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or gravityHorizontal
            x = if (railState == RailState.AUTO_TUCKED_TAB) 0 else SolPalette.dpToPxInt(context, 6f)
            y = defaultY
            title = "SolOsBubbleRail:${railState.name}"
        }
    }

    /**
     * Backward-compatible render entry point.
     */
    fun render(bubbles: List<BubbleState>, railState: RailState) {
        val active = bubbles.filter {
            it.presentation == PresentationMode.EXPANDED_FLOATING ||
                it.presentation == PresentationMode.EXPANDED_SIDE_SHEET
        }
        val docked = bubbles.filter { it.presentation == PresentationMode.COLLAPSED_DOCK }
        val overflow = bubbles.filter { it.presentation == PresentationMode.OVERFLOW }
        render(
            dockedBubbles = docked,
            activeBubbles = active,
            overflowBubbles = overflow,
            railState = railState,
            anchorEdge = currentAnchorEdge,
        )
    }

    /**
     * Full WorkspaceSnapshot render entry point for BubblesControlPlaneService.
     * Uses `:core-state`'s `computeRailLayout(snapshot, 5)` and never auto-tucks while hovering the rail.
     */
    fun renderWorkspace(snapshot: WorkspaceSnapshot, anchorEdge: AnchorEdge = currentAnchorEdge) {
        val shouldAutoTuck = autoTuckEnabled &&
            !hoveringRail &&
            (inkingActive || snapshot.stylusActive) &&
            snapshot.activeBubbles.isEmpty()

        val effectiveRailState = if (shouldAutoTuck && snapshot.railState != RailState.HIDDEN) {
            RailState.AUTO_TUCKED_TAB
        } else {
            snapshot.railState
        }

        val layout = computeRailLayout(snapshot, MAX_DOCKED_SLOTS)
        applyLayoutAndRender(
            layout = layout,
            activeIds = snapshot.activeBubbles.mapTo(HashSet()) { it.id },
            railState = effectiveRailState,
            anchorEdge = anchorEdge,
        )
    }

    fun render(
        dockedBubbles: List<BubbleState>,
        activeBubbles: List<BubbleState>,
        overflowBubbles: List<BubbleState>,
        railState: RailState,
        anchorEdge: AnchorEdge = currentAnchorEdge,
    ) {
        val syntheticSnapshot = WorkspaceSnapshot(
            dockedBubbles = dockedBubbles,
            activeBubbles = activeBubbles,
            overflowBubbles = overflowBubbles,
            railState = railState,
        )
        val layout = computeRailLayout(syntheticSnapshot, MAX_DOCKED_SLOTS)
        applyLayoutAndRender(
            layout = layout,
            activeIds = activeBubbles.mapTo(HashSet()) { it.id },
            railState = railState,
            anchorEdge = anchorEdge,
        )
    }

    private fun applyLayoutAndRender(
        layout: RailLayout,
        activeIds: Set<String>,
        railState: RailState,
        anchorEdge: AnchorEdge,
    ) {
        check(windowManager != null) { "WindowManager unavailable" }
        this.currentLayout = layout
        this.activeBubbleIds = activeIds
        this.allBubbles = layout.visible + layout.overflow
        this.currentRailState = railState
        this.currentAnchorEdge = anchorEdge

        runOnMain {
            if (railState == RailState.HIDDEN) {
                detachRail()
                notifyBoundsChanged(0)
                return@runOnMain
            }
            ensureRailAttached()
            if (isSlotGestureInProgress) {
                deferredRefreshPending = true
            } else {
                refreshViews()
            }
        }
    }

    fun setExpandedCardScrimVisible(visible: Boolean) {
        runOnMain {
            val wm = windowManager ?: return@runOnMain
            if (visible) {
                if (isScrimAttached) return@runOnMain
                val scrim = View(context).apply {
                    setBackgroundColor(0x0A000000)
                    setOnTouchListener { _, event ->
                        if (palmRejection.shouldRejectTouch(event)) return@setOnTouchListener true
                        if (event.actionMasked == MotionEvent.ACTION_UP) {
                            listener?.onTapOutsideExpanded()
                        }
                        true
                    }
                }
                val params = WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    PixelFormat.TRANSLUCENT,
                ).apply {
                    title = "SolOsExpandedDismissScrim"
                }
                try {
                    wm.addView(scrim, params)
                    scrimView = scrim
                    isScrimAttached = true
                } catch (_: Exception) {
                    isScrimAttached = false
                }
            } else {
                removeScrim()
            }
        }
    }

    fun hide() {
        runOnMain {
            hideSwipeDismissCue()
            hideUndoBanner()
            detachRail()
            removeScrim()
            notifyBoundsChanged(0)
        }
    }

    fun destroy() {
        runOnMain {
            hoverExitResetRunnable?.let { mainHandler.removeCallbacks(it) }
            hoverExitResetRunnable = null
            stopSpinAnimator()
            hideSwipeDismissCue()
            hideUndoBanner()
            hideOverflowDrawer()
            hoverTooltip.destroy()
            detachRail()
            removeScrim()
            slotViewsByBubbleId.clear()
            lastVisibleSlotIds = emptyList()
            railRoot = null
            railParams = null
        }
    }

    private fun ensureRailAttached() {
        val wm = windowManager ?: return
        if (railRoot == null) {
            buildRailViewHierarchy()
        }
        val root = railRoot ?: return
        val params = railParams ?: createRailLayoutParams(currentAnchorEdge, currentRailState).also {
            railParams = it
            currentOffsetY = it.y
        }
        if (!isAttached) {
            try {
                wm.addView(root, params)
                isAttached = true
                root.alpha = 0f
                root.animate()
                    .alpha(1f)
                    .setDuration(SolPalette.MOTION_FAST_MS)
                    .setInterpolator(SolPalette.easeOutInterpolator())
                    .start()
            } catch (_: SecurityException) {
                isAttached = false
            } catch (_: IllegalStateException) {
                isAttached = false
            } catch (_: WindowManager.BadTokenException) {
                isAttached = false
            }
        }
    }

    private fun detachRail() {
        hideOverflowDrawer()
        hoverTooltip.hide()
        stopSpinAnimator()
        val root = railRoot
        if (isAttached && root != null) {
            try {
                windowManager?.removeViewImmediate(root)
            } catch (_: IllegalArgumentException) {
                // Already removed
            }
        }
        isAttached = false
    }

    private fun removeScrim() {
        val scrim = scrimView
        if (isScrimAttached && scrim != null) {
            try {
                windowManager?.removeViewImmediate(scrim)
            } catch (_: IllegalArgumentException) {
                // Already removed
            }
        }
        scrimView = null
        isScrimAttached = false
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun buildRailViewHierarchy() {
        val root = object : FrameLayout(context) {
            override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
                super.onLayout(changed, left, top, right, bottom)
                applyGestureExclusionRects(this)
            }
        }

        // 1) Crisp 12x64dp resting bezel tab inside an ergonomic 28x76dp touch/hover sleeve
        val tuckedTab = AutoTuckTabView(context).apply {
            val hitWidth = SolPalette.dpToPxInt(context, 28f)
            val hitHeight = SolPalette.dpToPxInt(context, 76f)
            layoutParams = FrameLayout.LayoutParams(hitWidth, hitHeight, Gravity.CENTER_VERTICAL)
            isClickable = true
            isFocusable = true
            contentDescription = "Bubbles tucked on edge. Tap to expand."
            setOnClickListener { expandFromTuck() }
            setOnTouchListener { v, event ->
                if (palmRejection.shouldRejectTouch(event)) return@setOnTouchListener true
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    v.performClick()
                }
                true
            }
            setOnHoverListener { _, event ->
                if (event.pointerCount > 0 && event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) {
                    palmRejection.recordStylusActivity()
                    if (event.actionMasked == MotionEvent.ACTION_HOVER_ENTER) {
                        markRailHoverActive(null)
                        expandFromTuck()
                        return@setOnHoverListener true
                    }
                }
                false
            }
        }

        // 2) Expanded Monochrome Bubble Rail pill container
        val railCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            val padH = SolPalette.dpToPxInt(context, 4f)
            val padV = SolPalette.dpToPxInt(context, 6f)
            setPadding(padH, padV, padH, padV)
            elevation = 0f
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
            )
            setOnHoverListener { _, event ->
                if (event.pointerCount > 0 && event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) {
                    palmRejection.recordStylusActivity()
                    when (event.actionMasked) {
                        MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                            markRailHoverActive(null)
                        }
                        MotionEvent.ACTION_HOVER_EXIT -> {
                            scheduleRailHoverExit()
                        }
                    }
                }
                false
            }
        }

        // Top drag + tuck handle (48x36dp ergonomic grip)
        val handle = RailDragHandleView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                SolPalette.dpToPxInt(context, 48f),
                SolPalette.dpToPxInt(context, 36f),
            )
            isClickable = true
            isFocusable = true
            contentDescription = "Drag rail vertically or tap to tuck to edge"
            setOnClickListener {
                if (autoTuckEnabled) {
                    tuckRail()
                }
            }
            setOnTouchListener(createRailDragTouchListener(tapTucks = true))
        }
        railCard.addView(handle)

        val slots = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        railCard.addView(slots)

        // Cached empty-state slot button
        val emptySlot = TextView(context).apply {
            val sizePx = SolPalette.dpToPxInt(context, SLOT_TOUCH_DP)
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
            gravity = Gravity.CENTER
            text = "+"
            textSize = 20f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            setTextColor(SolPalette.IntColors.OS_900)
            isClickable = true
            isFocusable = true
            contentDescription = "No bubbles staged. Open Sol:OS Bubbles Console"
            setOnClickListener { listener?.onOpenSettingsClicked() }
            setOnTouchListener { v, event ->
                if (palmRejection.shouldRejectTouch(event)) return@setOnTouchListener true
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    v.performClick()
                }
                true
            }
        }

        // Overflow badge (+N) — >=48dp touch target
        val overflowBtn = TextView(context).apply {
            val sizePx = SolPalette.dpToPxInt(context, SLOT_TOUCH_DP)
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                topMargin = SolPalette.dpToPxInt(context, 4f)
            }
            gravity = Gravity.CENTER
            textSize = 13f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(SolPalette.IntColors.OS_900)
            isClickable = true
            isFocusable = true
            setOnClickListener { toggleOverflowDrawer() }
            setOnTouchListener { v, event ->
                if (palmRejection.shouldRejectTouch(event)) return@setOnTouchListener true
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    v.performClick()
                }
                true
            }
        }
        railCard.addView(overflowBtn)

        // Clear unpinned AI chip — distinct destructive_outline hierarchy (>=48dp touch target)
        val clearAiBtn = TextView(context).apply {
            val widthPx = SolPalette.dpToPxInt(context, SLOT_TOUCH_DP)
            val heightPx = SolPalette.dpToPxInt(context, 48f)
            layoutParams = LinearLayout.LayoutParams(widthPx, heightPx).apply {
                topMargin = SolPalette.dpToPxInt(context, 6f)
            }
            gravity = Gravity.CENTER
            text = "CLR\nAI"
            textSize = 10f
            setLineSpacing(0f, 0.95f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(SolPalette.IntColors.OS_900)
            isClickable = true
            isFocusable = true
            contentDescription = "Clear unpinned AI-staged bubbles"
            setOnClickListener {
                hoverTooltip.hide()
                hideOverflowDrawer()
                listener?.onClearAiClicked()
            }
            setOnTouchListener { v, event ->
                if (palmRejection.shouldRejectTouch(event)) return@setOnTouchListener true
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    v.performClick()
                }
                true
            }
        }
        railCard.addView(clearAiBtn)

        root.addView(tuckedTab)
        root.addView(railCard)

        railRoot = root
        tuckedTabView = tuckedTab
        railContainer = railCard
        dragHandle = handle
        slotsContainer = slots
        emptySlotView = emptySlot
        overflowChip = overflowBtn
        clearAiChip = clearAiBtn
    }

    private fun refreshViews() {
        val root = railRoot ?: return
        val railCard = railContainer ?: return
        val tuckedTab = tuckedTabView ?: return
        val slots = slotsContainer ?: return
        val emptySlot = emptySlotView ?: return
        val overflowBtn = overflowChip ?: return
        val clearAiBtn = clearAiChip ?: return

        val borderColor = if (highContrastMode) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_900
        val borderWidthPx = SolPalette.dpToPx(context, if (highContrastMode) 2f else 1.5f)
        val primaryInk = if (highContrastMode) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_900

        railCard.background = SolPalette.createBorderedCardDrawable(
            fillColor = if (highContrastMode) SolPalette.IntColors.OS_0 else SolPalette.IntColors.OS_50,
            borderColor = borderColor,
            borderWidthPx = borderWidthPx,
            cornerRadiusPx = SolPalette.dpToPx(context, 28f),
        )
        dragHandle?.setHighContrast(highContrastMode)

        val unpinnedAiCount = allBubbles.count {
            it.origin.actor == ActorKind.AI && it.pinPolicy == PinPolicy.EPHEMERAL
        }
        val aiStagedCount = allBubbles.count { it.origin.actor == ActorKind.AI }

        if (currentRailState == RailState.AUTO_TUCKED_TAB) {
            hideOverflowDrawer()
            hoverTooltip.hide()
            stopSpinAnimator()
            railCard.visibility = View.GONE
            tuckedTab.visibility = View.VISIBLE
            tuckedTab.anchorEdge = currentAnchorEdge
            tuckedTab.stagedCount = allBubbles.size
            tuckedTab.aiStagedCount = aiStagedCount
            tuckedTab.highContrast = highContrastMode
            tuckedTab.hasNeedsHuman = allBubbles.any { it.statusGlyph == StatusGlyph.NEEDS_HUMAN }
            tuckedTab.contentDescription = buildString {
                append("Bubbles tucked on ")
                append(if (currentAnchorEdge == AnchorEdge.LEFT) "left" else "right")
                append(" edge. ")
                if (allBubbles.isEmpty()) {
                    append("No bubbles staged.")
                } else {
                    append("${allBubbles.size} bubbles ready.")
                }
                append(" Tap to expand.")
            }
            tuckedTab.invalidate()
            notifyBoundsChanged(TUCKED_OCCUPIED_DP)
        } else {
            tuckedTab.visibility = View.GONE
            railCard.visibility = View.VISIBLE

            val visibleBubbles = currentLayout.visible
            val visibleIds = visibleBubbles.map { it.id }
            val monograms = computeDistinctMonograms(visibleBubbles)

            animatedSlotViews.clear()

            if (visibleBubbles.isEmpty()) {
                // Remove any bubble slots, keep cached emptySlot
                if (lastVisibleSlotIds.isNotEmpty() || slots.childCount == 0 || slots.getChildAt(0) !== emptySlot) {
                    slots.removeAllViews()
                    slotViewsByBubbleId.clear()
                    lastVisibleSlotIds = emptyList()
                    emptySlot.setTextColor(primaryInk)
                    emptySlot.background = SolPalette.createFocusableButtonDrawable(
                        context = context,
                        fillColor = SolPalette.IntColors.OS_0,
                        borderColor = if (highContrastMode) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_400,
                        borderWidthDp = if (highContrastMode) 2f else 1.25f,
                        cornerRadiusDp = 22f,
                        dashed = true,
                    )
                    slots.addView(emptySlot)
                }
            } else {
                // Remove emptySlot if present
                if (emptySlot.parent === slots) {
                    slots.removeView(emptySlot)
                }

                // Prune removed bubble slots
                val visibleIdSet = visibleIds.toHashSet()
                val removedIds = slotViewsByBubbleId.keys.filter { it !in visibleIdSet }
                for (rid in removedIds) {
                    slotViewsByBubbleId.remove(rid)?.let { slots.removeView(it) }
                }

                val orderChanged = visibleIds != lastVisibleSlotIds
                visibleBubbles.forEachIndexed { index, bubble ->
                    val isActive = bubble.id in activeBubbleIds
                    val monogram = monograms[bubble.id].orEmpty()
                    val existing = slotViewsByBubbleId[bubble.id]
                    val slotView = if (existing != null) {
                        existing.bind(bubble, isActive, highContrastMode, spinPhaseDeg, monogram)
                        existing
                    } else {
                        createBubbleSlotView(bubble, isActive, monogram).also {
                            slotViewsByBubbleId[bubble.id] = it
                        }
                    }

                    if (orderChanged) {
                        val currentParentIndex = slots.indexOfChild(slotView)
                        if (currentParentIndex != index) {
                            if (currentParentIndex >= 0) {
                                slots.removeView(slotView)
                            }
                            slots.addView(slotView, index.coerceAtMost(slots.childCount))
                        }
                    }

                    if (bubble.statusGlyph == StatusGlyph.LOADING ||
                        bubble.statusGlyph == StatusGlyph.RUNNING ||
                        bubble.target.link?.loadState == LinkLoadState.LOADING
                    ) {
                        animatedSlotViews.add(slotView)
                    }
                }
                lastVisibleSlotIds = visibleIds
            }

            // Overflow chip (+N) driven directly by RailLayout.hiddenCount
            if (currentLayout.hiddenCount > 0) {
                overflowBtn.visibility = View.VISIBLE
                overflowBtn.text = "+${currentLayout.hiddenCount}"
                overflowBtn.setTextColor(primaryInk)
                overflowBtn.contentDescription = "${currentLayout.hiddenCount} more bubbles in overflow drawer"
                overflowBtn.background = SolPalette.createFocusableButtonDrawable(
                    context = context,
                    fillColor = SolPalette.IntColors.OS_0,
                    borderColor = borderColor,
                    borderWidthDp = if (highContrastMode) 2f else 1.5f,
                    cornerRadiusDp = 22f,
                    dashed = true,
                )
                if (isOverflowDrawerAttached) {
                    showOverflowDrawer()
                }
            } else {
                overflowBtn.visibility = View.GONE
                hideOverflowDrawer()
            }

            // Clear unpinned AI chip — distinct destructive_outline hierarchy (never inverted black)
            if (unpinnedAiCount > 0) {
                clearAiBtn.visibility = View.VISIBLE
                clearAiBtn.text = "CLR\nAI $unpinnedAiCount"
                clearAiBtn.setTextColor(primaryInk)
                clearAiBtn.contentDescription = "Clear $unpinnedAiCount unpinned AI-suggested bubbles"
                clearAiBtn.background = SolPalette.createFocusableButtonDrawable(
                    context = context,
                    fillColor = SolPalette.IntColors.OS_0,
                    borderColor = borderColor,
                    borderWidthDp = if (highContrastMode) 2f else 1.5f,
                    cornerRadiusDp = 12f,
                    dashed = true,
                )
            } else {
                clearAiBtn.visibility = View.GONE
            }

            if (animatedSlotViews.isNotEmpty()) {
                startSpinAnimator()
            } else {
                stopSpinAnimator()
            }
            notifyBoundsChanged(EXPANDED_OCCUPIED_DP)
        }

        updateWindowGravityAndPosition()
        applyGestureExclusionRects(root)
    }

    private fun notifyBoundsChanged(occupiedDp: Int) {
        listener?.onRailBoundsChanged(occupiedDp, currentAnchorEdge, currentRailState)
    }

    private fun markRailHoverActive(hoveredBubble: BubbleState?) {
        hoverExitResetRunnable?.let { mainHandler.removeCallbacks(it) }
        hoverExitResetRunnable = null
        if (!hoveringRail) {
            hoveringRail = true
        }
        listener?.onStylusHoverChanged(false, hoveredBubble)
    }

    private fun scheduleRailHoverExit() {
        hoverExitResetRunnable?.let { mainHandler.removeCallbacks(it) }
        val task = Runnable {
            hoverExitResetRunnable = null
            hoveringRail = false
            listener?.onStylusHoverChanged(false, null)
        }
        hoverExitResetRunnable = task
        mainHandler.postDelayed(task, HOVER_EXIT_GRACE_MS)
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createBubbleSlotView(
        initialBubble: BubbleState,
        isActive: Boolean,
        monogram: String,
    ): BubbleSlotView {
        val sizePx = SolPalette.dpToPxInt(context, SLOT_TOUCH_DP)
        val slot = BubbleSlotView(context).apply {
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                topMargin = SolPalette.dpToPxInt(context, 4f)
            }
            isClickable = true
            isLongClickable = true
            isFocusable = true
            bind(initialBubble, isActive, highContrastMode, spinPhaseDeg, monogram)
        }

        // Standard Click + LongClick for TalkBack & Hardware Keyboard activation
        slot.setOnClickListener {
            val b = slot.currentBubble() ?: return@setOnClickListener
            hoverTooltip.hide()
            listener?.onBubbleClicked(b)
        }
        slot.setOnLongClickListener {
            val b = slot.currentBubble() ?: return@setOnLongClickListener false
            hoverTooltip.hide()
            listener?.onBubbleLongPressed(b)
            true
        }

        // Custom TalkBack Accessibility Actions: Pin/Unpin, Dock/Expand, Dismiss
        slot.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                val b = slot.currentBubble() ?: return
                val pinned = b.pinPolicy != PinPolicy.EPHEMERAL
                val expanded = b.id in activeBubbleIds
                info.addAction(
                    AccessibilityNodeInfo.AccessibilityAction(
                        A11Y_ACTION_PIN,
                        if (pinned) "Unpin bubble" else "Pin bubble",
                    ),
                )
                info.addAction(
                    AccessibilityNodeInfo.AccessibilityAction(
                        A11Y_ACTION_DOCK,
                        if (expanded) "Dock to rail" else "Open bubble",
                    ),
                )
                info.addAction(
                    AccessibilityNodeInfo.AccessibilityAction(
                        A11Y_ACTION_DISMISS,
                        "Dismiss bubble",
                    ),
                )
            }

            override fun performAccessibilityAction(host: View, action: Int, args: Bundle?): Boolean {
                val b = slot.currentBubble() ?: return super.performAccessibilityAction(host, action, args)
                return when (action) {
                    A11Y_ACTION_PIN -> {
                        val nextPolicy = if (b.pinPolicy == PinPolicy.EPHEMERAL) {
                            PinPolicy.SESSION_PINNED
                        } else {
                            PinPolicy.EPHEMERAL
                        }
                        listener?.onBubblePinToggled(b, nextPolicy)
                        listener?.onBubbleLongPressed(b)
                        true
                    }
                    A11Y_ACTION_DOCK -> {
                        listener?.onBubbleDockToggled(b)
                        listener?.onBubbleClicked(b)
                        true
                    }
                    A11Y_ACTION_DISMISS -> {
                        triggerDismissWithUndo(b)
                        true
                    }
                    else -> super.performAccessibilityAction(host, action, args)
                }
            }
        }

        // Wacom EMR Stylus Hover -> 100ms dwell / 120ms exit grace tooltip WITHOUT triggering auto-tuck
        slot.setOnHoverListener { view, event ->
            val toolType = if (event.pointerCount > 0) event.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
            if (toolType != MotionEvent.TOOL_TYPE_STYLUS) return@setOnHoverListener false
            palmRejection.recordStylusActivity()
            val b = slot.currentBubble() ?: return@setOnHoverListener false
            when (event.actionMasked) {
                MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                    markRailHoverActive(b)
                    val loc = IntArray(2)
                    view.getLocationOnScreen(loc)
                    val centerY = loc[1] + view.height / 2
                    val railW = (railRoot?.width ?: sizePx) + SolPalette.dpToPxInt(context, 6f)
                    hoverTooltip.requestShow(b, currentAnchorEdge, centerY, railW)
                    true
                }
                MotionEvent.ACTION_HOVER_EXIT -> {
                    hoverTooltip.requestHide()
                    scheduleRailHoverExit()
                    true
                }
                else -> false
            }
        }

        // Touch handling: tap to toggle, long-press to pin/preview, INWARD swipe/flick to dismiss, vertical drag to move rail
        slot.setOnTouchListener(object : View.OnTouchListener {
            private var startRawX = 0f
            private var startRawY = 0f
            private var swipingDismiss = false
            private var draggingRail = false
            private var longPressTriggered = false
            private var startWindowY = 0
            private var velocityTracker: VelocityTracker? = null

            private val longPressRunnable = Runnable {
                longPressTriggered = true
                hoverTooltip.hide()
                slot.performLongClick()
            }

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                if (palmRejection.shouldRejectTouch(event)) {
                    mainHandler.removeCallbacks(longPressRunnable)
                    recycleTracker()
                    return true
                }
                val b = slot.currentBubble() ?: return false
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startRawX = event.rawX
                        startRawY = event.rawY
                        swipingDismiss = false
                        draggingRail = false
                        longPressTriggered = false
                        startWindowY = railParams?.y ?: currentOffsetY
                        isSlotGestureInProgress = true
                        velocityTracker?.recycle()
                        velocityTracker = VelocityTracker.obtain().apply { addMovement(event) }
                        mainHandler.postDelayed(longPressRunnable, LONG_PRESS_MS)
                        v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(80L).start()
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        velocityTracker?.addMovement(event)
                        val dx = event.rawX - startRawX
                        val dy = event.rawY - startRawY
                        // Inward direction: away from bezel edge (negative dx on RIGHT, positive dx on LEFT)
                        val inwardDx = if (currentAnchorEdge == AnchorEdge.RIGHT) -dx else dx
                        if (!swipingDismiss && !draggingRail) {
                            if (inwardDx > touchSlopPx && abs(dx) > abs(dy) * 1.2f) {
                                swipingDismiss = true
                                mainHandler.removeCallbacks(longPressRunnable)
                            } else if (abs(dy) > touchSlopPx * 1.4f) {
                                draggingRail = true
                                mainHandler.removeCallbacks(longPressRunnable)
                            }
                        }
                        if (swipingDismiss) {
                            val clampedInward = inwardDx.coerceIn(0f, SolPalette.dpToPx(context, 76f))
                            val translation = if (currentAnchorEdge == AnchorEdge.RIGHT) -clampedInward else clampedInward
                            v.translationX = translation
                            v.alpha = (1f - clampedInward / SolPalette.dpToPx(context, 110f)).coerceIn(0.45f, 1f)
                            if (clampedInward >= SolPalette.dpToPx(context, 18f)) {
                                val loc = IntArray(2)
                                v.getLocationOnScreen(loc)
                                showSwipeDismissCue(
                                    anchorY = loc[1] + v.height / 2,
                                    armed = clampedInward >= SolPalette.dpToPx(context, DISMISS_DRAG_DP),
                                )
                            } else {
                                hideSwipeDismissCue()
                            }
                        } else if (draggingRail) {
                            updateRailVerticalPosition(startWindowY + dy.toInt())
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        mainHandler.removeCallbacks(longPressRunnable)
                        hideSwipeDismissCue()
                        v.animate().scaleX(1f).scaleY(1f).setDuration(SolPalette.MOTION_FAST_MS).start()

                        velocityTracker?.addMovement(event)
                        velocityTracker?.computeCurrentVelocity(1000)
                        val vx = velocityTracker?.xVelocity ?: 0f
                        recycleTracker()

                        val dx = event.rawX - startRawX
                        val inwardDx = if (currentAnchorEdge == AnchorEdge.RIGHT) -dx else dx
                        val inwardVx = if (currentAnchorEdge == AnchorEdge.RIGHT) -vx else vx

                        val dragThreshold = SolPalette.dpToPx(context, DISMISS_DRAG_DP)
                        val flickDistance = SolPalette.dpToPx(context, DISMISS_FLICK_MIN_DP)
                        val flickVelocity = SolPalette.dpToPx(context, DISMISS_FLICK_VEL_DP_PER_SEC)

                        val swipedInward = swipingDismiss &&
                            event.actionMasked == MotionEvent.ACTION_UP &&
                            (inwardDx >= dragThreshold || (inwardDx >= flickDistance && inwardVx >= flickVelocity))

                        isSlotGestureInProgress = false
                        if (swipedInward) {
                            v.translationX = 0f
                            v.alpha = 1f
                            hoverTooltip.hide()
                            triggerDismissWithUndo(b)
                        } else {
                            v.animate()
                                .translationX(0f)
                                .alpha(1f)
                                .setDuration(SolPalette.MOTION_FAST_MS)
                                .setInterpolator(SolPalette.easeOutInterpolator())
                                .start()
                            if (draggingRail) {
                                listener?.onAnchorEdgeChanged(currentAnchorEdge, currentOffsetY)
                            } else if (!swipingDismiss && !longPressTriggered && event.actionMasked == MotionEvent.ACTION_UP) {
                                v.performClick()
                            }
                        }
                        if (deferredRefreshPending) {
                            deferredRefreshPending = false
                            refreshViews()
                        }
                        return true
                    }
                }
                return false
            }

            private fun recycleTracker() {
                velocityTracker?.recycle()
                velocityTracker = null
            }
        })

        return slot
    }

    private fun triggerDismissWithUndo(bubble: BubbleState) {
        lastDismissedBubble = bubble
        listener?.onBubbleDismissed(bubble)
        showUndoDismissBanner(bubble)
    }

    private fun showSwipeDismissCue(anchorY: Int, armed: Boolean) {
        val wm = windowManager ?: return
        val cue = swipeDismissCueView ?: TextView(context).apply {
            textSize = 12f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            val padH = SolPalette.dpToPxInt(context, 12f)
            val padV = SolPalette.dpToPxInt(context, 6f)
            setPadding(padH, padV, padH, padV)
            swipeDismissCueView = this
        }
        cue.text = if (armed) "Release to dismiss" else "← Dismiss"
        cue.setTextColor(if (armed) SolPalette.IntColors.OS_0 else SolPalette.IntColors.OS_900)
        cue.background = SolPalette.createBorderedCardDrawable(
            fillColor = if (armed) SolPalette.IntColors.OS_900 else SolPalette.IntColors.OS_0,
            borderColor = SolPalette.IntColors.OS_1000,
            borderWidthPx = SolPalette.dpToPx(context, 1.5f),
            cornerRadiusPx = SolPalette.dpToPx(context, 10f),
        )

        val gravityH = if (currentAnchorEdge == AnchorEdge.LEFT) Gravity.START else Gravity.END
        val railW = (railRoot?.width ?: SolPalette.dpToPxInt(context, 64f)) + SolPalette.dpToPxInt(context, 14f)
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or gravityH
            x = railW
            y = (anchorY - SolPalette.dpToPxInt(context, 18f)).coerceAtLeast(SolPalette.dpToPxInt(context, 36f))
            title = "SolOsDismissCue"
        }

        try {
            if (!isSwipeDismissCueAttached) {
                wm.addView(cue, params)
                isSwipeDismissCueAttached = true
            } else {
                wm.updateViewLayout(cue, params)
            }
        } catch (_: Exception) {
            isSwipeDismissCueAttached = false
        }
    }

    private fun hideSwipeDismissCue() {
        val view = swipeDismissCueView ?: return
        if (isSwipeDismissCueAttached) {
            try {
                windowManager?.removeViewImmediate(view)
            } catch (_: IllegalArgumentException) {
                // Already detached
            }
        }
        isSwipeDismissCueAttached = false
    }

    private fun showUndoDismissBanner(bubble: BubbleState) {
        val wm = windowManager ?: return
        hideUndoBanner()

        val borderColor = if (highContrastMode) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_900
        val banner = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(
                SolPalette.dpToPxInt(context, 14f),
                SolPalette.dpToPxInt(context, 6f),
                SolPalette.dpToPxInt(context, 8f),
                SolPalette.dpToPxInt(context, 6f),
            )
            background = SolPalette.createBorderedCardDrawable(
                fillColor = SolPalette.IntColors.OS_0,
                borderColor = borderColor,
                borderWidthPx = SolPalette.dpToPx(context, 2f),
                cornerRadiusPx = SolPalette.dpToPx(context, 12f),
            )
        }

        val label = TextView(context).apply {
            text = "Dismissed \"${bubble.label}\""
            setTextColor(SolPalette.IntColors.OS_900)
            textSize = 13.5f
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = SolPalette.dpToPxInt(context, 10f)
            }
        }
        val undoBtn = TextView(context).apply {
            text = "Undo"
            contentDescription = "Undo dismissing ${bubble.label}"
            setTextColor(SolPalette.IntColors.OS_0)
            textSize = 13f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            gravity = Gravity.CENTER
            minimumWidth = SolPalette.dpToPxInt(context, 64f)
            minimumHeight = SolPalette.dpToPxInt(context, 48f)
            setPadding(SolPalette.dpToPxInt(context, 12f), 0, SolPalette.dpToPxInt(context, 12f), 0)
            background = SolPalette.createFocusableButtonDrawable(
                context = context,
                fillColor = SolPalette.IntColors.OS_900,
                borderColor = SolPalette.IntColors.OS_1000,
                borderWidthDp = 1.5f,
                cornerRadiusDp = 8f,
            )
            setOnClickListener {
                val restored = lastDismissedBubble
                hideUndoBanner()
                if (restored != null) {
                    listener?.onBubbleUndoDismiss(restored)
                }
            }
        }
        banner.addView(label)
        banner.addView(undoBtn)

        val widthPx = SolPalette.dpToPxInt(context, 310f)
            .coerceAtMost(context.resources.displayMetrics.widthPixels - SolPalette.dpToPxInt(context, 32f))
        val params = WindowManager.LayoutParams(
            widthPx,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = SolPalette.dpToPxInt(context, 36f)
            title = "SolOsDismissUndoBanner"
        }

        try {
            wm.addView(banner, params)
            undoBannerView = banner
            isUndoBannerAttached = true
            banner.alpha = 0f
            banner.animate().alpha(1f).setDuration(SolPalette.MOTION_FAST_MS).start()
            val dismissTask = Runnable { hideUndoBanner() }
            undoBannerDismissRunnable = dismissTask
            mainHandler.postDelayed(dismissTask, UNDO_BANNER_DURATION_MS)
        } catch (_: Exception) {
            isUndoBannerAttached = false
        }
    }

    private fun hideUndoBanner() {
        undoBannerDismissRunnable?.let { mainHandler.removeCallbacks(it) }
        undoBannerDismissRunnable = null
        val view = undoBannerView
        if (isUndoBannerAttached && view != null) {
            try {
                windowManager?.removeViewImmediate(view)
            } catch (_: IllegalArgumentException) {
                // Already detached
            }
        }
        undoBannerView = null
        isUndoBannerAttached = false
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createRailDragTouchListener(tapTucks: Boolean): View.OnTouchListener {
        return object : View.OnTouchListener {
            private var startRawX = 0f
            private var startRawY = 0f
            private var startWindowY = 0
            private var moved = false

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                if (palmRejection.shouldRejectTouch(event)) return true
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        startRawX = event.rawX
                        startRawY = event.rawY
                        startWindowY = railParams?.y ?: currentOffsetY
                        moved = false
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - startRawX
                        val dy = event.rawY - startRawY
                        if (abs(dx) > touchSlopPx || abs(dy) > touchSlopPx) {
                            moved = true
                        }
                        if (moved) {
                            updateRailVerticalPosition(startWindowY + dy.toInt())
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (moved) {
                            val screenW = context.resources.displayMetrics.widthPixels
                            val newEdge = if (event.rawX < screenW * 0.45f) {
                                AnchorEdge.LEFT
                            } else if (event.rawX > screenW * 0.55f) {
                                AnchorEdge.RIGHT
                            } else {
                                currentAnchorEdge
                            }
                            if (newEdge != currentAnchorEdge) {
                                currentAnchorEdge = newEdge
                                updateWindowGravityAndPosition()
                            }
                            listener?.onAnchorEdgeChanged(currentAnchorEdge, currentOffsetY)
                        } else if (tapTucks && autoTuckEnabled) {
                            v.performClick()
                        }
                        return true
                    }
                }
                return false
            }
        }
    }

    private fun tuckRail() {
        currentRailState = RailState.AUTO_TUCKED_TAB
        listener?.onRailStateChanged(RailState.AUTO_TUCKED_TAB)
        refreshViews()
    }

    private fun expandFromTuck() {
        currentRailState = RailState.EXPANDED_PILL
        listener?.onRailStateChanged(RailState.EXPANDED_PILL)
        refreshViews()
        railContainer?.apply {
            alpha = 0f
            translationX = if (currentAnchorEdge == AnchorEdge.RIGHT) {
                SolPalette.dpToPx(context, 12f)
            } else {
                -SolPalette.dpToPx(context, 12f)
            }
            animate()
                .alpha(1f)
                .translationX(0f)
                .setDuration(SolPalette.MOTION_FAST_MS)
                .setInterpolator(SolPalette.easeOutInterpolator())
                .start()
        }
    }

    private fun updateRailVerticalPosition(proposedY: Int) {
        val params = railParams ?: return
        val root = railRoot ?: return
        val screenH = context.resources.displayMetrics.heightPixels
        val marginTop = SolPalette.dpToPxInt(context, 36f)
        val marginBottom = SolPalette.dpToPxInt(context, 48f)
        val maxH = (screenH - root.height - marginBottom).coerceAtLeast(marginTop)
        val clampedY = proposedY.coerceIn(marginTop, maxH)
        currentOffsetY = clampedY
        params.y = clampedY
        if (isAttached) {
            try {
                windowManager?.updateViewLayout(root, params)
            } catch (_: IllegalArgumentException) {
                // Ignored
            }
        }
    }

    private fun updateWindowGravityAndPosition() {
        val root = railRoot ?: return
        val params = railParams ?: return
        val gravityHorizontal = if (currentAnchorEdge == AnchorEdge.LEFT) Gravity.START else Gravity.END
        params.gravity = Gravity.TOP or gravityHorizontal
        params.x = if (currentRailState == RailState.AUTO_TUCKED_TAB) 0 else SolPalette.dpToPxInt(context, 6f)
        params.title = "SolOsBubbleRail:${currentRailState.name}"
        if (currentOffsetY >= 0) {
            params.y = currentOffsetY
        }
        if (isAttached) {
            try {
                windowManager?.updateViewLayout(root, params)
            } catch (_: IllegalArgumentException) {
                // Ignored
            }
        }
    }

    private fun applyGestureExclusionRects(view: View) {
        val w = view.width
        val h = view.height
        if (w <= 0 || h <= 0) return
        val maxExclHeightPx = SolPalette.dpToPxInt(context, 190f)
        val rect = if (h <= maxExclHeightPx) {
            Rect(0, 0, w, h)
        } else {
            val top = (h - maxExclHeightPx) / 2
            Rect(0, top, w, top + maxExclHeightPx)
        }
        view.systemGestureExclusionRects = listOf(rect)
    }

    private fun toggleOverflowDrawer() {
        if (isOverflowDrawerAttached) {
            hideOverflowDrawer()
        } else {
            showOverflowDrawer()
        }
    }

    private fun showOverflowDrawer() {
        val wm = windowManager ?: return
        val overflowItems = currentLayout.overflow
        if (overflowItems.isEmpty()) {
            hideOverflowDrawer()
            return
        }
        hideOverflowDrawer()
        hoverTooltip.hide()

        val borderColor = if (highContrastMode) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_900
        val borderPx = SolPalette.dpToPx(context, if (highContrastMode) 2f else 1.5f)
        val drawerWidth = SolPalette.dpToPxInt(context, 260f)
        val pad = SolPalette.dpToPxInt(context, 12f)

        val drawer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = SolPalette.createBorderedCardDrawable(
                fillColor = SolPalette.IntColors.OS_0,
                borderColor = borderColor,
                borderWidthPx = borderPx,
                cornerRadiusPx = SolPalette.dpToPx(context, 12f),
            )
            elevation = 0f
        }

        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            text = "More bubbles (${overflowItems.size})"
            setTextColor(if (highContrastMode) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_900)
            textSize = 15f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = TextView(context).apply {
            text = "✕"
            contentDescription = "Close overflow drawer"
            setTextColor(if (highContrastMode) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_900)
            textSize = 16f
            gravity = Gravity.CENTER
            val s = SolPalette.dpToPxInt(context, 48f)
            layoutParams = LinearLayout.LayoutParams(s, s)
            setOnClickListener { hideOverflowDrawer() }
        }
        header.addView(title)
        header.addView(closeBtn)
        drawer.addView(header)

        val listScroll = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val listLayout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }

        for (bubble in overflowItems) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = SolPalette.dpToPxInt(context, 52f)
                setPadding(
                    SolPalette.dpToPxInt(context, 10f),
                    SolPalette.dpToPxInt(context, 6f),
                    SolPalette.dpToPxInt(context, 4f),
                    SolPalette.dpToPxInt(context, 6f),
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = SolPalette.dpToPxInt(context, 6f)
                }
                background = SolPalette.createFocusableButtonDrawable(
                    context = context,
                    fillColor = if (highContrastMode) SolPalette.IntColors.OS_0 else SolPalette.IntColors.OS_50,
                    borderColor = if (highContrastMode) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_100,
                    borderWidthDp = if (highContrastMode) 1.5f else 1f,
                    cornerRadiusDp = 8f,
                )
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    hideOverflowDrawer()
                    listener?.onBubbleClicked(bubble)
                }
            }

            val labelCol = LinearLayout(context).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            val labelText = TextView(context).apply {
                text = bubble.target.link?.title?.takeIf { it.isNotBlank() } ?: bubble.label
                setTextColor(if (highContrastMode) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_900)
                textSize = 14f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val subText = TextView(context).apply {
                val kindName = humanKindLabel(bubble.kind)
                val aiTag = if (bubble.origin.actor == ActorKind.AI) " · Suggested" else ""
                text = "$kindName$aiTag"
                setTextColor(if (highContrastMode) SolPalette.IntColors.OS_900 else SolPalette.IntColors.OS_400)
                textSize = 12f
                typeface = Typeface.MONOSPACE
            }
            labelCol.addView(labelText)
            labelCol.addView(subText)

            val dismissBtn = TextView(context).apply {
                text = "✕"
                contentDescription = "Dismiss ${bubble.label}"
                setTextColor(if (highContrastMode) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_400)
                textSize = 15f
                gravity = Gravity.CENTER
                val s = SolPalette.dpToPxInt(context, 48f)
                layoutParams = LinearLayout.LayoutParams(s, s)
                setOnClickListener {
                    triggerDismissWithUndo(bubble)
                }
            }
            row.addView(labelCol)
            row.addView(dismissBtn)
            listLayout.addView(row)
        }
        listScroll.addView(listLayout)
        drawer.addView(listScroll)

        val gravityHorizontal = if (currentAnchorEdge == AnchorEdge.LEFT) Gravity.START else Gravity.END
        val railW = (railRoot?.width ?: SolPalette.dpToPxInt(context, 62f)) + SolPalette.dpToPxInt(context, 12f)
        val params = WindowManager.LayoutParams(
            drawerWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or gravityHorizontal
            x = railW
            y = currentOffsetY.coerceAtLeast(SolPalette.dpToPxInt(context, 48f))
            this.title = "SolOsOverflowDrawer"
        }

        try {
            wm.addView(drawer, params)
            overflowDrawerView = drawer
            isOverflowDrawerAttached = true
        } catch (_: Exception) {
            isOverflowDrawerAttached = false
        }
    }

    private fun hideOverflowDrawer() {
        val view = overflowDrawerView
        if (isOverflowDrawerAttached && view != null) {
            try {
                windowManager?.removeViewImmediate(view)
            } catch (_: IllegalArgumentException) {
                // Already detached
            }
        }
        overflowDrawerView = null
        isOverflowDrawerAttached = false
    }

    private fun startSpinAnimator() {
        if (spinAnimator?.isRunning == true) return
        spinAnimator = ValueAnimator.ofFloat(0f, 360f).apply {
            duration = 1200L
            repeatCount = ValueAnimator.INFINITE
            interpolator = LinearInterpolator()
            addUpdateListener { anim ->
                spinPhaseDeg = anim.animatedValue as Float
                for (slot in animatedSlotViews) {
                    slot.updateAnimationPhase(spinPhaseDeg)
                }
            }
            start()
        }
    }

    private fun stopSpinAnimator() {
        spinAnimator?.cancel()
        spinAnimator = null
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    internal class PalmRejectionFilter(context: Context) {
        private val palmMajorThresholdPx: Float = SolPalette.dpToPx(context, 42f)
        private var lastStylusActivityUptimeMs: Long = 0L

        fun recordStylusActivity() {
            lastStylusActivityUptimeMs = SystemClock.uptimeMillis()
        }

        fun isStylusProximityActive(): Boolean =
            (SystemClock.uptimeMillis() - lastStylusActivityUptimeMs) < STYLUS_PROXIMITY_GRACE_MS

        fun shouldRejectTouch(event: MotionEvent): Boolean {
            if ((event.flags and MotionEvent.FLAG_CANCELED) != 0) {
                return true
            }
            var hasStylus = false
            for (i in 0 until event.pointerCount) {
                val tool = event.getToolType(i)
                if (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER) {
                    hasStylus = true
                    recordStylusActivity()
                }
                if (tool == SolPalette.MOTION_EVENT_TOOL_TYPE_PALM) {
                    return true
                }
                if (tool == MotionEvent.TOOL_TYPE_FINGER && event.getTouchMajor(i) > palmMajorThresholdPx) {
                    return true
                }
            }
            if (!hasStylus && isStylusProximityActive()) {
                return true
            }
            return false
        }

        companion object {
            private const val STYLUS_PROXIMITY_GRACE_MS = 350L
        }
    }

    /**
     * Calm, legible 12x64dp resting bezel tab with `2dp` `#1A1A1A` (`--os-900` / `--os-1000` in HC)
     * border, subtle monochrome inward chevron (`‹` on right / `›` on left), and pending badge dot/count
     * or `!` indicator when AI stages items or needs human input.
     */
    private class AutoTuckTabView(context: Context) : View(context) {
        var anchorEdge: AnchorEdge = AnchorEdge.RIGHT
        var stagedCount: Int = 0
        var aiStagedCount: Int = 0
        var hasNeedsHuman: Boolean = false
        var highContrast: Boolean = false

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = SolPalette.IntColors.OS_900
            strokeWidth = SolPalette.dpToPx(context, 2f)
        }
        private val chevronPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = SolPalette.dpToPx(context, 1.5f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val badgeTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            textSize = SolPalette.spToPx(context, 9f)
        }
        private val rect = RectF()
        private val chevronPath = Path()
        private val tabWidthPx = SolPalette.dpToPx(context, 12f)
        private val tabHeightPx = SolPalette.dpToPx(context, 64f)
        private val radiusPx = SolPalette.dpToPx(context, 8f)

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val top = ((height - tabHeightPx) * 0.5f).coerceAtLeast(SolPalette.dpToPx(context, 2f))
            val bottom = (top + tabHeightPx).coerceAtMost(height - SolPalette.dpToPx(context, 2f))
            if (anchorEdge == AnchorEdge.RIGHT) {
                rect.set(width - tabWidthPx, top, width.toFloat() + radiusPx, bottom)
            } else {
                rect.set(-radiusPx, top, tabWidthPx, bottom)
            }

            val borderColor = if (highContrast) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_900
            borderPaint.color = borderColor
            fillPaint.color = if (hasNeedsHuman) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_0
            canvas.drawRoundRect(rect, radiusPx, radiusPx, fillPaint)
            canvas.drawRoundRect(rect, radiusPx, radiusPx, borderPaint)

            val cx = if (anchorEdge == AnchorEdge.RIGHT) {
                width - tabWidthPx * 0.52f
            } else {
                tabWidthPx * 0.52f
            }
            val cy = (top + bottom) * 0.5f
            val fgColor = if (hasNeedsHuman) SolPalette.IntColors.OS_0 else borderColor

            // Draw crisp inward chevron (‹ on right bezel, › on left bezel)
            val chevY = if (stagedCount > 0) cy - SolPalette.dpToPx(context, 9f) else cy
            val cw = SolPalette.dpToPx(context, 2.5f)
            val ch = SolPalette.dpToPx(context, 4.2f)
            chevronPaint.color = fgColor
            chevronPath.reset()
            if (anchorEdge == AnchorEdge.RIGHT) {
                chevronPath.moveTo(cx + cw, chevY - ch)
                chevronPath.lineTo(cx - cw, chevY)
                chevronPath.lineTo(cx + cw, chevY + ch)
            } else {
                chevronPath.moveTo(cx - cw, chevY - ch)
                chevronPath.lineTo(cx + cw, chevY)
                chevronPath.lineTo(cx - cw, chevY + ch)
            }
            canvas.drawPath(chevronPath, chevronPaint)

            // Pending count / AI dot / urgent exclamation mark
            if (hasNeedsHuman) {
                badgeTextPaint.color = SolPalette.IntColors.OS_0
                val fm = badgeTextPaint.fontMetrics
                canvas.drawText("!", cx, cy + SolPalette.dpToPx(context, 10f) - (fm.ascent + fm.descent) * 0.5f, badgeTextPaint)
            } else if (stagedCount > 0) {
                val badgeY = cy + SolPalette.dpToPx(context, 10f)
                if (stagedCount <= 9) {
                    badgeTextPaint.color = borderColor
                    val fm = badgeTextPaint.fontMetrics
                    canvas.drawText(stagedCount.toString(), cx, badgeY - (fm.ascent + fm.descent) * 0.5f, badgeTextPaint)
                } else {
                    fillPaint.color = borderColor
                    canvas.drawCircle(cx, badgeY, SolPalette.dpToPx(context, 2.5f), fillPaint)
                }
                if (aiStagedCount > 0) {
                    // Subtle AI dot below count
                    fillPaint.color = SolPalette.IntColors.OS_400
                    canvas.drawCircle(cx, bottom - SolPalette.dpToPx(context, 8f), SolPalette.dpToPx(context, 1.8f), fillPaint)
                }
            }
        }
    }

    /**
     * Compact monochrome horizontal grip bar at the top of the expanded Bubble Rail (48x36dp hit area).
     */
    private class RailDragHandleView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = SolPalette.IntColors.OS_400
            style = Paint.Style.STROKE
            strokeWidth = SolPalette.dpToPx(context, 2f)
            strokeCap = Paint.Cap.ROUND
        }

        fun setHighContrast(hc: Boolean) {
            paint.color = if (hc) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_400
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val barHalfW = SolPalette.dpToPx(context, 10f)
            val cx = width * 0.5f
            val cy = height * 0.5f
            val sep = SolPalette.dpToPx(context, 2.5f)
            canvas.drawLine(cx - barHalfW, cy - sep, cx + barHalfW, cy - sep, paint)
            canvas.drawLine(cx - barHalfW, cy + sep, cx + barHalfW, cy + sep, paint)
        }
    }

    /**
     * Individual monochrome Bubble Slot (52x52dp touch target, 44dp visual pill) rendering:
     * - Clean active (`--os-900` fill) vs inactive (`--os-0` paper, `1.25-1.5dp` outline) hierarchy
     * - 2dp `--os-1000` focus ring separated by 2dp white gap when keyboard-focused
     * - Distinct collision-free title-word monogram (SP-scaled) + crisp 10dp kind glyph
     * - Geometric status badge (top-right) & AI origin 4-point diamond (bottom-left)
     */
    private class BubbleSlotView(context: Context) : View(context) {
        private var bubble: BubbleState? = null
        private var isActive: Boolean = false
        private var highContrast: Boolean = false
        private var animationPhaseDeg: Float = 0f
        private var monogram: String = ""

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val focusGapPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = SolPalette.IntColors.OS_0
            strokeWidth = SolPalette.dpToPx(context, 2f)
        }
        private val focusRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = SolPalette.IntColors.OS_1000
            strokeWidth = SolPalette.dpToPx(context, 2f)
        }
        private val hatchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = SolPalette.IntColors.OS_200
            strokeWidth = SolPalette.dpToPx(context, 1f)
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        private val dashedEffect = DashPathEffect(
            floatArrayOf(SolPalette.dpToPx(context, 4f), SolPalette.dpToPx(context, 2.5f)),
            0f,
        )

        private val cardRect = RectF()
        private val focusRect = RectF()
        private val clipPath = Path()

        fun currentBubble(): BubbleState? = bubble

        fun bind(
            bubble: BubbleState,
            isActive: Boolean,
            highContrast: Boolean,
            phaseDeg: Float,
            monogram: String,
        ) {
            this.bubble = bubble
            this.isActive = isActive
            this.highContrast = highContrast
            this.animationPhaseDeg = phaseDeg
            this.monogram = monogram
            contentDescription = buildAccessibilityDescription(bubble, isActive)
            invalidate()
        }

        fun updateAnimationPhase(phaseDeg: Float) {
            this.animationPhaseDeg = phaseDeg
            invalidate()
        }

        override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: Rect?) {
            super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val b = bubble ?: return
            val inset = SolPalette.dpToPx(context, 4f)
            cardRect.set(inset, inset, width - inset, height - inset)
            val pillSize = min(cardRect.width(), cardRect.height())
            val cornerRadius = when (b.kind) {
                BubbleKind.APP -> pillSize * 0.30f
                BubbleKind.CONVERSATION -> pillSize * 0.50f
                BubbleKind.LINK -> pillSize * 0.24f
                BubbleKind.MICRO_TOOL -> pillSize * 0.20f
            }

            val isAi = b.origin.actor == ActorKind.AI

            // Fill
            fillPaint.color = when {
                isActive -> if (highContrast) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_900
                b.statusGlyph == StatusGlyph.NEEDS_HUMAN -> SolPalette.IntColors.OS_150
                else -> SolPalette.IntColors.OS_0
            }
            canvas.drawRoundRect(cardRect, cornerRadius, cornerRadius, fillPaint)

            // Reserve subtle diagonal hatch for NEEDS_HUMAN only (clean loading arc without noisy hatch)
            if (!isActive && b.statusGlyph == StatusGlyph.NEEDS_HUMAN) {
                canvas.save()
                clipPath.reset()
                clipPath.addRoundRect(cardRect, cornerRadius, cornerRadius, Path.Direction.CW)
                canvas.clipPath(clipPath)
                val step = SolPalette.dpToPx(context, 6f)
                var x = cardRect.left - cardRect.height()
                while (x <= cardRect.right + cardRect.height()) {
                    canvas.drawLine(x, cardRect.bottom, x + cardRect.height(), cardRect.top, hatchPaint)
                    x += step
                }
                canvas.restore()
            }

            // Border
            borderPaint.color = when {
                isActive || highContrast -> SolPalette.IntColors.OS_1000
                else -> SolPalette.IntColors.OS_400
            }
            borderPaint.strokeWidth = SolPalette.dpToPx(
                context,
                when {
                    isActive -> 2f
                    highContrast -> 2f
                    else -> 1.35f
                },
            )
            borderPaint.pathEffect = if (!isActive && isAi && b.pinPolicy == PinPolicy.EPHEMERAL) dashedEffect else null
            canvas.drawRoundRect(cardRect, cornerRadius, cornerRadius, borderPaint)

            // 2dp --os-1000 keyboard focus ring separated by 2dp white gap
            if (isFocused) {
                val gapInset = SolPalette.dpToPx(context, 2f)
                focusRect.set(gapInset, gapInset, width - gapInset, height - gapInset)
                canvas.drawRoundRect(focusRect, cornerRadius + gapInset * 0.5f, cornerRadius + gapInset * 0.5f, focusGapPaint)
                val ringInset = SolPalette.dpToPx(context, 1f)
                focusRect.set(ringInset, ringInset, width - ringInset, height - ringInset)
                canvas.drawRoundRect(focusRect, cornerRadius + gapInset, cornerRadius + gapInset, focusRingPaint)
            }

            // Primary glyph or distinct monogram + crisp 10dp kind glyph
            val inkColor = if (isActive) SolPalette.IntColors.OS_0 else if (highContrast) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_900
            val cx = cardRect.centerX()
            val cy = cardRect.centerY()

            if (b.monochromeIcon.kind == MonochromeIconKind.GLYPH_NAME || monogram.isEmpty()) {
                SolPalette.drawBubbleKindGlyph(
                    canvas = canvas,
                    kind = b.kind,
                    cx = cx,
                    cy = cy,
                    radius = pillSize * 0.27f,
                    inkColor = inkColor,
                    strokeWidthPx = SolPalette.dpToPx(context, 1.6f),
                )
            } else {
                // SP-scaled monogram (clamped to fit cleanly at up to 200% font scale)
                textPaint.color = inkColor
                val maxTextPx = SolPalette.dpToPx(context, 15.5f)
                val desiredSp = if (monogram.length == 1) 14f else 12.5f
                textPaint.textSize = SolPalette.spToPx(context, desiredSp).coerceAtMost(maxTextPx)
                val fm = textPaint.fontMetrics
                val textY = cy - SolPalette.dpToPx(context, 4.5f) - (fm.ascent + fm.descent) * 0.5f
                canvas.drawText(monogram, cx, textY, textPaint)

                // Recognizable geometric kind glyph beneath monogram (replaces illegible 7.5dp "WEB" text)
                val glyphColor = if (isActive) SolPalette.IntColors.OS_200 else SolPalette.IntColors.OS_400
                SolPalette.drawBubbleKindGlyph(
                    canvas = canvas,
                    kind = b.kind,
                    cx = cx,
                    cy = cardRect.bottom - SolPalette.dpToPx(context, 8.5f),
                    radius = SolPalette.dpToPx(context, 4.6f),
                    inkColor = glyphColor,
                    strokeWidthPx = SolPalette.dpToPx(context, 1.15f),
                )
            }

            // Geometric status glyph badge (top-right corner)
            val linkProgress = b.target.link?.loadProgress?.let { it / 100f }
            val effectiveGlyph = if (b.target.link?.loadState == LinkLoadState.LOADING && b.statusGlyph == StatusGlyph.IDLE) {
                StatusGlyph.LOADING
            } else {
                b.statusGlyph
            }
            if (effectiveGlyph != StatusGlyph.IDLE || b.unreadCount > 0) {
                SolPalette.drawStatusGlyphBadge(
                    canvas = canvas,
                    statusGlyph = effectiveGlyph,
                    unreadCount = b.unreadCount,
                    progressFraction = linkProgress,
                    animationPhaseDeg = animationPhaseDeg,
                    cx = cardRect.right - SolPalette.dpToPx(context, 2f),
                    cy = cardRect.top + SolPalette.dpToPx(context, 2f),
                    radius = SolPalette.dpToPx(context, 8.5f),
                )
            }

            // Subtle corner AI origin 4-point diamond/spark (bottom-left)
            if (isAi) {
                SolPalette.drawAiOriginDiamond(
                    canvas = canvas,
                    cx = cardRect.left + SolPalette.dpToPx(context, 3f),
                    cy = cardRect.bottom - SolPalette.dpToPx(context, 3f),
                    radius = SolPalette.dpToPx(context, 5.5f),
                    fillColor = if (isActive) SolPalette.IntColors.OS_0 else SolPalette.IntColors.OS_900,
                    strokeColor = if (isActive) SolPalette.IntColors.OS_900 else SolPalette.IntColors.OS_0,
                )
            }
        }

        private fun buildAccessibilityDescription(b: BubbleState, active: Boolean): String = buildString {
            val title = b.target.link?.title?.takeIf { it.isNotBlank() } ?: b.label
            append(title)
            append(", ")
            append(humanKindLabel(b.kind))
            if (active) append(", open")
            if (b.pinPolicy != PinPolicy.EPHEMERAL) append(", pinned")
            if (b.origin.actor == ActorKind.AI) {
                append(", suggested by ")
                append(b.origin.creatorAgentId ?: "AI")
            }
            if (b.unreadCount > 0) append(", ${b.unreadCount} unread")
            when (b.statusGlyph) {
                StatusGlyph.LOADING -> append(", loading")
                StatusGlyph.RUNNING -> append(", running")
                StatusGlyph.NEEDS_HUMAN -> append(", needs your attention")
                StatusGlyph.ERROR -> append(", error")
                StatusGlyph.DONE -> append(", done")
                else -> Unit
            }
        }
    }

    companion object {
        private const val MAX_DOCKED_SLOTS = 5
        private const val SLOT_TOUCH_DP = 52f
        private const val LONG_PRESS_MS = 450L
        private const val HOVER_EXIT_GRACE_MS = 120L
        private const val DISMISS_DRAG_DP = 36f
        private const val DISMISS_FLICK_MIN_DP = 16f
        private const val DISMISS_FLICK_VEL_DP_PER_SEC = 900f
        private const val UNDO_BANNER_DURATION_MS = 5_000L
        private const val EXPANDED_OCCUPIED_DP = 66
        private const val TUCKED_OCCUPIED_DP = 16

        private const val A11Y_ACTION_PIN = 0x7f0b0001
        private const val A11Y_ACTION_DOCK = 0x7f0b0002
        private const val A11Y_ACTION_DISMISS = 0x7f0b0003

        private val STOP_WORDS = setOf(
            "the", "a", "an", "of", "in", "on", "to", "for", "and", "or", "with", "at", "by", "from",
            "www", "en", "m", "com", "org", "net", "io", "html", "htm", "http", "https",
        )

        private val SITE_SUFFIX_SEPARATORS = listOf(" — ", " – ", " - ", " | ", " :: ")

        internal fun humanKindLabel(kind: BubbleKind): String = when (kind) {
            BubbleKind.APP -> "App"
            BubbleKind.CONVERSATION -> "Message"
            BubbleKind.LINK -> "Article"
            BubbleKind.MICRO_TOOL -> "Tool"
        }

        /**
         * Derives distinct 2-character monograms from meaningful title words (never identical "EN" for
         * multiple Wikipedia articles or punctuation like "A("), disambiguating collisions with ordinals.
         */
        internal fun computeDistinctMonograms(bubbles: List<BubbleState>): Map<String, String> {
            val rawById = LinkedHashMap<String, String>(bubbles.size)
            for (b in bubbles) {
                rawById[b.id] = computeSingleMonogram(b)
            }
            val counts = HashMap<String, Int>()
            rawById.values.forEach { m ->
                if (m.isNotEmpty()) counts[m] = (counts[m] ?: 0) + 1
            }
            val seenOrdinal = HashMap<String, Int>()
            val result = LinkedHashMap<String, String>(bubbles.size)
            for ((id, m) in rawById) {
                if (m.isNotEmpty() && (counts[m] ?: 0) > 1) {
                    val ord = (seenOrdinal[m] ?: 0) + 1
                    seenOrdinal[m] = ord
                    result[id] = "${m.first()}$ord"
                } else {
                    result[id] = m
                }
            }
            return result
        }

        private fun computeSingleMonogram(b: BubbleState): String {
            if (b.monochromeIcon.kind == MonochromeIconKind.INITIALS && b.monochromeIcon.value.isNotBlank()) {
                val cleaned = b.monochromeIcon.value.filter { it.isLetterOrDigit() }
                if (cleaned.isNotEmpty()) return cleaned.take(2).uppercase()
            }
            var source = when (b.kind) {
                BubbleKind.LINK -> {
                    b.target.link?.title?.takeIf { it.isNotBlank() }
                        ?: b.label.takeIf { it.isNotBlank() }
                        ?: b.target.link?.domain.orEmpty()
                }
                else -> b.label
            }.trim()

            // Strip trailing publication/site suffixes ("Transflective LCD - Wikipedia" -> "Transflective LCD")
            for (sep in SITE_SUFFIX_SEPARATORS) {
                val idx = source.indexOf(sep)
                if (idx >= 3) {
                    source = source.substring(0, idx).trim()
                }
            }

            // Extract clean alphanumeric words, excluding punctuation like "(" or "["
            val allWords = Regex("[A-Za-z0-9]+")
                .findAll(source)
                .map { it.value }
                .filter { it.isNotEmpty() }
                .toList()

            if (allWords.isEmpty()) return ""

            val meaningful = allWords.filter { it.lowercase() !in STOP_WORDS }
            val chosen = meaningful.ifEmpty { allWords }

            return when {
                chosen.size >= 2 -> "${chosen[0].first()}${chosen[1].first()}".uppercase()
                chosen[0].length >= 2 -> chosen[0].take(2).uppercase()
                else -> chosen[0].uppercase()
            }
        }
    }
}
