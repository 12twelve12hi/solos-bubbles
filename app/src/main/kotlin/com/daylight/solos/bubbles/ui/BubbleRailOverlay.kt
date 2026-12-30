package com.daylight.solos.bubbles.ui

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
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
import com.daylight.solos.bubbles.core.model.PresentationMode
import com.daylight.solos.bubbles.core.model.RailState
import com.daylight.solos.bubbles.core.model.StatusGlyph
import com.daylight.solos.bubbles.core.model.WorkspaceSnapshot
import kotlin.math.abs
import kotlin.math.min

/**
 * Calm monochrome Edge-Docked Bubble Rail overlay (`TYPE_APPLICATION_OVERLAY`) for Daylight DC-1 LivePaper.
 *
 * Features:
 * - Left or right bezel docking with smooth vertical dragging along the bezel and cross-edge snap.
 * - Auto-Tuck into a subtle 5dp edge tab during deep reading/inking (expands cleanly on tap or stylus hover).
 * - Android 13 `View.setSystemGestureExclusionRects(...)` over rail bounds so taps/drags never conflict
 *   with edge-back gestures.
 * - Strict Wacom EMR Stylus Palm Rejection (filters TOOL_TYPE_PALM, FLAG_CANCELED, large touch majors,
 *   and finger touches while stylus pen proximity/hover is active).
 * - Up to 5 docked bubble slots (>=48dp touch targets) + Overflow Drawer (`+N`) + 1-tap Undo/Clear AI chip.
 * - Non-focusable `HoverPeekTooltip` driven by `TOOL_TYPE_STYLUS` hover events without stealing focus.
 * - Optional Tap-Outside Dismiss Scrim placed behind expanded floating/side-sheet cards.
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
        fun onRailStateChanged(railState: RailState) {}
        fun onAnchorEdgeChanged(anchorEdge: AnchorEdge, offsetY: Int) {}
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

    private var dockedBubbles: List<BubbleState> = emptyList()
    private var activeBubbles: List<BubbleState> = emptyList()
    private var overflowBubbles: List<BubbleState> = emptyList()

    private var isAttached: Boolean = false
    private var railRoot: FrameLayout? = null
    private var railParams: WindowManager.LayoutParams? = null
    private var railContainer: LinearLayout? = null
    private var tuckedTabView: AutoTuckTabView? = null
    private var slotsContainer: LinearLayout? = null
    private var overflowChip: View? = null
    private var clearAiChip: View? = null
    private var dragHandle: View? = null

    private var overflowDrawerView: View? = null
    private var isOverflowDrawerAttached: Boolean = false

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
            // Upper-middle band (~28% down) away from bottom thumb edge-back zones
            (context.resources.displayMetrics.heightPixels * 0.28f).toInt()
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
     */
    fun renderWorkspace(snapshot: WorkspaceSnapshot, anchorEdge: AnchorEdge = currentAnchorEdge) {
        val effectiveRailState = if (snapshot.stylusActive && autoTuckEnabled && snapshot.activeBubbles.isEmpty()) {
            RailState.AUTO_TUCKED_TAB
        } else {
            snapshot.railState
        }
        render(
            dockedBubbles = snapshot.dockedBubbles,
            activeBubbles = snapshot.activeBubbles,
            overflowBubbles = snapshot.overflowBubbles,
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
        check(windowManager != null) { "WindowManager unavailable" }
        this.dockedBubbles = dockedBubbles
        this.activeBubbles = activeBubbles
        this.overflowBubbles = overflowBubbles
        this.currentRailState = railState
        this.currentAnchorEdge = anchorEdge

        runOnMain {
            if (railState == RailState.HIDDEN) {
                detachRail()
                return@runOnMain
            }
            ensureRailAttached()
            refreshViews()
        }
    }

    /**
     * Shows or hides a transparent tap-outside dismiss scrim behind expanded cards so tapping
     * anywhere outside an expanded Link/Micro-Tool card collapses it cleanly to the rail.
     */
    fun setExpandedCardScrimVisible(visible: Boolean) {
        runOnMain {
            val wm = windowManager ?: return@runOnMain
            if (visible) {
                if (isScrimAttached) return@runOnMain
                val scrim = View(context).apply {
                    setBackgroundColor(0x0A000000) // Ultra-subtle 4% monochrome veil; zero blur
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
            detachRail()
            removeScrim()
        }
    }

    fun destroy() {
        runOnMain {
            stopSpinAnimator()
            hideOverflowDrawer()
            hoverTooltip.destroy()
            detachRail()
            removeScrim()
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

        // 1) Auto-tucked 5dp edge tab (hosted inside an ergonomic 20dp edge touch/hover sleeve)
        val tuckedTab = AutoTuckTabView(context).apply {
            val hitWidth = SolPalette.dpToPxInt(context, 18f)
            val hitHeight = SolPalette.dpToPxInt(context, 76f)
            layoutParams = FrameLayout.LayoutParams(hitWidth, hitHeight, Gravity.CENTER_VERTICAL)
            setOnTouchListener { _, event ->
                if (palmRejection.shouldRejectTouch(event)) return@setOnTouchListener true
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    expandFromTuck()
                }
                true
            }
            setOnHoverListener { _, event ->
                if (event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) {
                    palmRejection.recordStylusActivity()
                    if (event.actionMasked == MotionEvent.ACTION_HOVER_ENTER) {
                        listener?.onStylusHoverChanged(true, null)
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
        }

        // Top drag + tuck handle (min 48dp wide x 28dp tall drag grip; tap to tuck)
        val handle = RailDragHandleView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                SolPalette.dpToPxInt(context, 48f),
                SolPalette.dpToPxInt(context, 24f),
            )
            contentDescription = "Drag rail vertically or tap to tuck"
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

        // Overflow badge (+N)
        val overflowBtn = TextView(context).apply {
            val sizePx = SolPalette.dpToPxInt(context, SLOT_TOUCH_DP)
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                topMargin = SolPalette.dpToPxInt(context, 4f)
            }
            gravity = Gravity.CENTER
            textSize = 13f
            typeface = Typeface.MONOSPACE
            setTextColor(SolPalette.IntColors.OS_900)
            setOnTouchListener { _, event ->
                if (palmRejection.shouldRejectTouch(event)) return@setOnTouchListener true
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    toggleOverflowDrawer()
                }
                true
            }
        }
        railCard.addView(overflowBtn)

        // Undo / Clear AI chip (shown whenever any AI-staged bubble exists)
        val clearAiBtn = TextView(context).apply {
            val widthPx = SolPalette.dpToPxInt(context, SLOT_TOUCH_DP)
            val heightPx = SolPalette.dpToPxInt(context, 36f)
            layoutParams = LinearLayout.LayoutParams(widthPx, heightPx).apply {
                topMargin = SolPalette.dpToPxInt(context, 6f)
            }
            gravity = Gravity.CENTER
            text = "CLR\nAI"
            textSize = 9.5f
            setLineSpacing(0f, 0.9f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(SolPalette.IntColors.OS_0)
            contentDescription = "Undo and clear AI-staged bubbles"
            setOnTouchListener { _, event ->
                if (palmRejection.shouldRejectTouch(event)) return@setOnTouchListener true
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    hoverTooltip.hide()
                    hideOverflowDrawer()
                    listener?.onClearAiClicked()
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
        overflowChip = overflowBtn
        clearAiChip = clearAiBtn
    }

    private fun refreshViews() {
        val root = railRoot ?: return
        val railCard = railContainer ?: return
        val tuckedTab = tuckedTabView ?: return
        val slots = slotsContainer ?: return
        val overflowBtn = overflowChip as? TextView ?: return
        val clearAiBtn = clearAiChip as? TextView ?: return

        val borderColor = if (highContrastMode) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_900
        val borderWidthPx = SolPalette.dpToPx(context, if (highContrastMode) 2f else 1.5f)

        railCard.background = SolPalette.createBorderedCardDrawable(
            fillColor = SolPalette.IntColors.OS_50,
            borderColor = borderColor,
            borderWidthPx = borderWidthPx,
            cornerRadiusPx = SolPalette.dpToPx(context, 28f),
        )

        val combinedForSlots = buildVisibleRailSlots()
        val hasAiBubbles = (dockedBubbles + activeBubbles + overflowBubbles).any {
            it.origin.actor == ActorKind.AI
        }

        if (currentRailState == RailState.AUTO_TUCKED_TAB) {
            hideOverflowDrawer()
            hoverTooltip.hide()
            stopSpinAnimator()
            railCard.visibility = View.GONE
            tuckedTab.visibility = View.VISIBLE
            tuckedTab.anchorEdge = currentAnchorEdge
            tuckedTab.stagedCount = dockedBubbles.size + activeBubbles.size + overflowBubbles.size
            tuckedTab.hasNeedsHuman = (dockedBubbles + activeBubbles + overflowBubbles).any {
                it.statusGlyph == StatusGlyph.NEEDS_HUMAN
            }
            tuckedTab.invalidate()
        } else {
            tuckedTab.visibility = View.GONE
            railCard.visibility = View.VISIBLE

            slots.removeAllViews()
            animatedSlotViews.clear()

            if (combinedForSlots.isEmpty()) {
                // Calm empty-state rail button that opens settings/companion console
                val emptySlot = TextView(context).apply {
                    val sizePx = SolPalette.dpToPxInt(context, SLOT_TOUCH_DP)
                    layoutParams = LinearLayout.LayoutParams(sizePx, sizePx)
                    gravity = Gravity.CENTER
                    text = "+"
                    textSize = 20f
                    typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                    setTextColor(SolPalette.IntColors.OS_900)
                    background = SolPalette.createBorderedCardDrawable(
                        fillColor = SolPalette.IntColors.OS_0,
                        borderColor = SolPalette.IntColors.OS_200,
                        borderWidthPx = SolPalette.dpToPx(context, 1.25f),
                        cornerRadiusPx = SolPalette.dpToPx(context, 22f),
                        dashed = true,
                    )
                    contentDescription = "Open Sol:OS Bubbles Console"
                    setOnTouchListener { _, event ->
                        if (palmRejection.shouldRejectTouch(event)) return@setOnTouchListener true
                        if (event.actionMasked == MotionEvent.ACTION_UP) {
                            listener?.onOpenSettingsClicked()
                        }
                        true
                    }
                }
                slots.addView(emptySlot)
            } else {
                for (bubble in combinedForSlots) {
                    val isActive = activeBubbles.any { it.id == bubble.id }
                    val slotView = createBubbleSlotView(bubble, isActive)
                    slots.addView(slotView)
                    if (bubble.statusGlyph == StatusGlyph.LOADING || bubble.statusGlyph == StatusGlyph.RUNNING) {
                        animatedSlotViews.add(slotView)
                    }
                }
            }

            // Overflow chip
            if (overflowBubbles.isNotEmpty()) {
                overflowBtn.visibility = View.VISIBLE
                overflowBtn.text = "+${overflowBubbles.size}"
                overflowBtn.background = SolPalette.createBorderedCardDrawable(
                    fillColor = SolPalette.IntColors.OS_0,
                    borderColor = borderColor,
                    borderWidthPx = SolPalette.dpToPx(context, 1.5f),
                    cornerRadiusPx = SolPalette.dpToPx(context, 22f),
                    dashed = true,
                )
            } else {
                overflowBtn.visibility = View.GONE
                hideOverflowDrawer()
            }

            // Undo / Clear AI chip
            if (hasAiBubbles) {
                clearAiBtn.visibility = View.VISIBLE
                clearAiBtn.background = SolPalette.createBorderedCardDrawable(
                    fillColor = SolPalette.IntColors.OS_900,
                    borderColor = SolPalette.IntColors.OS_1000,
                    borderWidthPx = SolPalette.dpToPx(context, 1f),
                    cornerRadiusPx = SolPalette.dpToPx(context, 12f),
                )
            } else {
                clearAiBtn.visibility = View.GONE
            }

            if (animatedSlotViews.isNotEmpty()) {
                startSpinAnimator()
            } else {
                stopSpinAnimator()
            }
        }

        updateWindowGravityAndPosition()
        applyGestureExclusionRects(root)
    }

    private fun buildVisibleRailSlots(): List<BubbleState> {
        val seen = LinkedHashSet<String>()
        val result = ArrayList<BubbleState>(MAX_DOCKED_SLOTS)
        for (b in activeBubbles) {
            if (seen.add(b.id) && result.size < MAX_DOCKED_SLOTS) {
                result.add(b)
            }
        }
        for (b in dockedBubbles) {
            if (seen.add(b.id) && result.size < MAX_DOCKED_SLOTS) {
                result.add(b)
            }
        }
        return result
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createBubbleSlotView(bubble: BubbleState, isActive: Boolean): BubbleSlotView {
        val sizePx = SolPalette.dpToPxInt(context, SLOT_TOUCH_DP)
        val slot = BubbleSlotView(context).apply {
            layoutParams = LinearLayout.LayoutParams(sizePx, sizePx).apply {
                topMargin = SolPalette.dpToPxInt(context, 4f)
            }
            bind(bubble, isActive, highContrastMode, spinPhaseDeg)
            contentDescription = "${bubble.label} (${bubble.kind.name.lowercase()})"
        }

        // Wacom EMR Stylus Hover listener -> drives HoverPeekTooltip without stealing focus
        slot.setOnHoverListener { view, event ->
            val toolType = if (event.pointerCount > 0) event.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
            if (toolType != MotionEvent.TOOL_TYPE_STYLUS) return@setOnHoverListener false
            palmRejection.recordStylusActivity()
            when (event.actionMasked) {
                MotionEvent.ACTION_HOVER_ENTER, MotionEvent.ACTION_HOVER_MOVE -> {
                    val loc = IntArray(2)
                    view.getLocationOnScreen(loc)
                    val centerY = loc[1] + view.height / 2
                    val railW = (railRoot?.width ?: sizePx) + SolPalette.dpToPxInt(context, 6f)
                    hoverTooltip.show(bubble, currentAnchorEdge, centerY, railW)
                    listener?.onStylusHoverChanged(true, bubble)
                    true
                }
                MotionEvent.ACTION_HOVER_EXIT -> {
                    hoverTooltip.hide()
                    listener?.onStylusHoverChanged(false, null)
                    true
                }
                else -> false
            }
        }

        // Touch handling: tap to expand/toggle, long-press callback, horizontal swipe-off toward edge to dismiss
        slot.setOnTouchListener(object : View.OnTouchListener {
            private var downX = 0f
            private var downY = 0f
            private var startRawX = 0f
            private var startRawY = 0f
            private var swipingDismiss = false
            private var draggingRail = false
            private var longPressTriggered = false
            private var startWindowY = 0

            private val longPressRunnable = Runnable {
                longPressTriggered = true
                hoverTooltip.hide()
                listener?.onBubbleLongPressed(bubble)
            }

            override fun onTouch(v: View, event: MotionEvent): Boolean {
                if (palmRejection.shouldRejectTouch(event)) {
                    mainHandler.removeCallbacks(longPressRunnable)
                    return true
                }
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        downX = event.x
                        downY = event.y
                        startRawX = event.rawX
                        startRawY = event.rawY
                        swipingDismiss = false
                        draggingRail = false
                        longPressTriggered = false
                        startWindowY = railParams?.y ?: currentOffsetY
                        mainHandler.postDelayed(longPressRunnable, LONG_PRESS_MS)
                        v.animate().scaleX(0.94f).scaleY(0.94f).setDuration(80L).start()
                        return true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val dx = event.rawX - startRawX
                        val dy = event.rawY - startRawY
                        if (!swipingDismiss && !draggingRail) {
                            if (abs(dx) > touchSlopPx && abs(dx) > abs(dy) * 1.25f) {
                                swipingDismiss = true
                                mainHandler.removeCallbacks(longPressRunnable)
                            } else if (abs(dy) > touchSlopPx * 1.5f) {
                                draggingRail = true
                                mainHandler.removeCallbacks(longPressRunnable)
                            }
                        }
                        if (swipingDismiss) {
                            // Swipe toward docked edge to dismiss
                            val towardEdge = if (currentAnchorEdge == AnchorEdge.RIGHT) dx > 0f else dx < 0f
                            val translation = if (towardEdge) dx else dx * 0.2f
                            v.translationX = translation.coerceIn(-120f, 120f)
                            v.alpha = (1f - abs(translation) / 140f).coerceIn(0.35f, 1f)
                        } else if (draggingRail) {
                            updateRailVerticalPosition(startWindowY + dy.toInt())
                        }
                        return true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        mainHandler.removeCallbacks(longPressRunnable)
                        v.animate().scaleX(1f).scaleY(1f).setDuration(SolPalette.MOTION_FAST_MS).start()
                        val dx = event.rawX - startRawX
                        val dismissThreshold = SolPalette.dpToPx(context, 44f)
                        val swipedOff = swipingDismiss &&
                            event.actionMasked == MotionEvent.ACTION_UP &&
                            ((currentAnchorEdge == AnchorEdge.RIGHT && dx > dismissThreshold) ||
                                (currentAnchorEdge == AnchorEdge.LEFT && dx < -dismissThreshold))

                        if (swipedOff) {
                            hoverTooltip.hide()
                            listener?.onBubbleDismissed(bubble)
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
                                hoverTooltip.hide()
                                listener?.onBubbleClicked(bubble)
                            }
                        }
                        return true
                    }
                }
                return false
            }
        })

        return slot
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
                            currentRailState = RailState.AUTO_TUCKED_TAB
                            listener?.onRailStateChanged(RailState.AUTO_TUCKED_TAB)
                            refreshViews()
                        }
                        return true
                    }
                }
                return false
            }
        }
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

    /**
     * Registers Android 13 system gesture exclusion rects around the rail bounds (strictly capped
     * below Android's 200dp vertical exclusion budget) so edge-back never hijacks rail interaction.
     */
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
        if (overflowBubbles.isEmpty()) return
        hideOverflowDrawer()
        hoverTooltip.hide()

        val borderPx = SolPalette.dpToPx(context, 1.5f)
        val drawerWidth = SolPalette.dpToPxInt(context, 248f)
        val pad = SolPalette.dpToPxInt(context, 12f)

        val drawer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
            background = SolPalette.createBorderedCardDrawable(
                fillColor = SolPalette.IntColors.OS_0,
                borderColor = SolPalette.IntColors.OS_900,
                borderWidthPx = borderPx,
                cornerRadiusPx = SolPalette.dpToPx(context, 12f),
            )
            elevation = 0f
        }

        // Header
        val header = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(context).apply {
            text = "Overflow (${overflowBubbles.size})"
            setTextColor(SolPalette.IntColors.OS_900)
            textSize = 14f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val closeBtn = TextView(context).apply {
            text = "✕"
            setTextColor(SolPalette.IntColors.OS_900)
            textSize = 15f
            gravity = Gravity.CENTER
            val s = SolPalette.dpToPxInt(context, 36f)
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

        for (bubble in overflowBubbles) {
            val row = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = SolPalette.dpToPxInt(context, 48f)
                setPadding(
                    SolPalette.dpToPxInt(context, 8f),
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
                background = SolPalette.createBorderedCardDrawable(
                    fillColor = SolPalette.IntColors.OS_50,
                    borderColor = SolPalette.IntColors.OS_100,
                    borderWidthPx = SolPalette.dpToPx(context, 1f),
                    cornerRadiusPx = SolPalette.dpToPx(context, 8f),
                )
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
                text = bubble.label
                setTextColor(SolPalette.IntColors.OS_900)
                textSize = 13.5f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            }
            val subText = TextView(context).apply {
                val aiTag = if (bubble.origin.actor == ActorKind.AI) " · AI" else ""
                text = "${bubble.kind.name.lowercase()}$aiTag"
                setTextColor(SolPalette.IntColors.OS_400)
                textSize = 11f
                typeface = Typeface.MONOSPACE
            }
            labelCol.addView(labelText)
            labelCol.addView(subText)

            val dismissBtn = TextView(context).apply {
                text = "✕"
                setTextColor(SolPalette.IntColors.OS_400)
                textSize = 14f
                gravity = Gravity.CENTER
                val s = SolPalette.dpToPxInt(context, 40f)
                layoutParams = LinearLayout.LayoutParams(s, s)
                setOnClickListener {
                    listener?.onBubbleDismissed(bubble)
                }
            }
            row.addView(labelCol)
            row.addView(dismissBtn)
            listLayout.addView(row)
        }
        listScroll.addView(listLayout)
        drawer.addView(listScroll)

        val gravityHorizontal = if (currentAnchorEdge == AnchorEdge.LEFT) Gravity.START else Gravity.END
        val railW = (railRoot?.width ?: SolPalette.dpToPxInt(context, 62f)) + SolPalette.dpToPxInt(context, 14f)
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
            y = (currentOffsetY).coerceAtLeast(SolPalette.dpToPxInt(context, 48f))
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

    /**
     * Strict Wacom EMR Stylus Palm Rejection filter for the DC-1 edge rail.
     */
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
            // Suppress accidental resting hand / edge finger touches while Wacom EMR pen is hovering/writing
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
     * Subtle 5dp monochrome Auto-Tuck edge tab rendered flush against the DC-1 bezel.
     */
    private class AutoTuckTabView(context: Context) : View(context) {
        var anchorEdge: AnchorEdge = AnchorEdge.RIGHT
        var stagedCount: Int = 0
        var hasNeedsHuman: Boolean = false

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = SolPalette.IntColors.OS_900
            strokeWidth = SolPalette.dpToPx(context, 1.5f)
        }
        private val rect = RectF()
        private val tabWidthPx = SolPalette.dpToPx(context, 5.5f)
        private val radiusPx = SolPalette.dpToPx(context, 4f)

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val top = SolPalette.dpToPx(context, 6f)
            val bottom = height - top
            if (anchorEdge == AnchorEdge.RIGHT) {
                rect.set(width - tabWidthPx, top, width.toFloat() + radiusPx, bottom)
            } else {
                rect.set(-radiusPx, top, tabWidthPx, bottom)
            }
            fillPaint.color = if (hasNeedsHuman) SolPalette.IntColors.OS_900 else SolPalette.IntColors.OS_0
            canvas.drawRoundRect(rect, radiusPx, radiusPx, fillPaint)
            canvas.drawRoundRect(rect, radiusPx, radiusPx, borderPaint)

            if (stagedCount > 0) {
                fillPaint.color = if (hasNeedsHuman) SolPalette.IntColors.OS_0 else SolPalette.IntColors.OS_900
                val cx = if (anchorEdge == AnchorEdge.RIGHT) width - tabWidthPx * 0.5f else tabWidthPx * 0.5f
                canvas.drawCircle(cx, height * 0.5f, SolPalette.dpToPx(context, 1.5f), fillPaint)
            }
        }
    }

    /**
     * Compact monochrome horizontal grip bar at the top of the expanded Bubble Rail.
     */
    private class RailDragHandleView(context: Context) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = SolPalette.IntColors.OS_300
            style = Paint.Style.STROKE
            strokeWidth = SolPalette.dpToPx(context, 2f)
            strokeCap = Paint.Cap.ROUND
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val barHalfW = SolPalette.dpToPx(context, 10f)
            val cx = width * 0.5f
            val cy = height * 0.5f
            canvas.drawLine(cx - barHalfW, cy - 3f, cx + barHalfW, cy - 3f, paint)
            canvas.drawLine(cx - barHalfW, cy + 3f, cx + barHalfW, cy + 3f, paint)
        }
    }

    /**
     * Individual monochrome Bubble Slot (>=48dp touch target) rendering:
     * - Diagonal hatch fill for loading / AI-staged / needs_human
     * - Crisp 1.5-2dp border (solid for human/active, dashed for ephemeral AI-staged)
     * - Kind-distinct monochrome icon or crisp monogram
     * - Geometric status badge (top-right)
     * - Subtle AI 4-point diamond spark (bottom-left) when origin.actor == AI
     */
    private class BubbleSlotView(context: Context) : View(context) {
        private var bubble: BubbleState? = null
        private var isActive: Boolean = false
        private var highContrast: Boolean = false
        private var animationPhaseDeg: Float = 0f

        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
        private val hatchPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = SolPalette.IntColors.OS_200
            strokeWidth = SolPalette.dpToPx(context, 1f)
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        }
        private val kindBadgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textAlign = Paint.Align.CENTER
            typeface = Typeface.MONOSPACE
        }

        private val cardRect = RectF()

        fun bind(
            bubble: BubbleState,
            isActive: Boolean,
            highContrast: Boolean,
            phaseDeg: Float,
        ) {
            this.bubble = bubble
            this.isActive = isActive
            this.highContrast = highContrast
            this.animationPhaseDeg = phaseDeg
            invalidate()
        }

        fun updateAnimationPhase(phaseDeg: Float) {
            this.animationPhaseDeg = phaseDeg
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
            val isLoadingOrRunning = b.statusGlyph == StatusGlyph.LOADING ||
                b.statusGlyph == StatusGlyph.RUNNING ||
                b.target.link?.loadState == LinkLoadState.LOADING

            // Fill
            fillPaint.color = when {
                isActive -> SolPalette.IntColors.OS_900
                b.statusGlyph == StatusGlyph.NEEDS_HUMAN -> SolPalette.IntColors.OS_150
                else -> SolPalette.IntColors.OS_0
            }
            canvas.drawRoundRect(cardRect, cornerRadius, cornerRadius, fillPaint)

            // Subtle 45-deg diagonal hatch for loading / AI-staged / needs_human
            if (!isActive && (isLoadingOrRunning || b.statusGlyph == StatusGlyph.NEEDS_HUMAN)) {
                canvas.save()
                val clip = android.graphics.Path().apply {
                    addRoundRect(cardRect, cornerRadius, cornerRadius, android.graphics.Path.Direction.CW)
                }
                canvas.clipPath(clip)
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
                else -> SolPalette.IntColors.OS_900
            }
            borderPaint.strokeWidth = SolPalette.dpToPx(
                context,
                when {
                    isActive -> 2.2f
                    highContrast -> 2f
                    else -> 1.5f
                },
            )
            borderPaint.pathEffect = null
            canvas.drawRoundRect(cardRect, cornerRadius, cornerRadius, borderPaint)

            // Primary glyph or monogram inside pill
            val inkColor = if (isActive) SolPalette.IntColors.OS_0 else SolPalette.IntColors.OS_900
            val cx = cardRect.centerX()
            val cy = cardRect.centerY()

            val monogram = computeMonogram(b)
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
                // Draw monogram slightly raised + tiny kind indicator beneath
                textPaint.color = inkColor
                textPaint.textSize = SolPalette.dpToPx(context, if (monogram.length == 1) 15f else 12.5f)
                val fm = textPaint.fontMetrics
                val textY = cy - SolPalette.dpToPx(context, 2.5f) - (fm.ascent + fm.descent) * 0.5f
                canvas.drawText(monogram, cx, textY, textPaint)

                kindBadgePaint.color = if (isActive) SolPalette.IntColors.OS_200 else SolPalette.IntColors.OS_400
                kindBadgePaint.textSize = SolPalette.dpToPx(context, 7.5f)
                val kindCode = when (b.kind) {
                    BubbleKind.APP -> "APP"
                    BubbleKind.CONVERSATION -> "MSG"
                    BubbleKind.LINK -> "WEB"
                    BubbleKind.MICRO_TOOL -> "TL"
                }
                canvas.drawText(kindCode, cx, cardRect.bottom - SolPalette.dpToPx(context, 5.5f), kindBadgePaint)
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
                    radius = SolPalette.dpToPx(context, 6f),
                    fillColor = if (isActive) SolPalette.IntColors.OS_0 else SolPalette.IntColors.OS_900,
                    strokeColor = if (isActive) SolPalette.IntColors.OS_900 else SolPalette.IntColors.OS_0,
                )
            }
        }

        private fun computeMonogram(b: BubbleState): String {
            if (b.monochromeIcon.kind == MonochromeIconKind.INITIALS && b.monochromeIcon.value.isNotBlank()) {
                return b.monochromeIcon.value.trim().take(2).uppercase()
            }
            val source = when (b.kind) {
                BubbleKind.LINK -> b.target.link?.domain?.removePrefix("www.") ?: b.label
                else -> b.label
            }.trim()
            if (source.isEmpty()) return ""
            val words = source.split(Regex("[\\s._-]+")).filter { it.isNotEmpty() }
            return when {
                words.size >= 2 -> "${words[0].first()}${words[1].first()}".uppercase()
                else -> source.take(2).uppercase()
            }
        }
    }

    companion object {
        private const val MAX_DOCKED_SLOTS = 5
        private const val SLOT_TOUCH_DP = 52f
        private const val LONG_PRESS_MS = 450L
    }
}
