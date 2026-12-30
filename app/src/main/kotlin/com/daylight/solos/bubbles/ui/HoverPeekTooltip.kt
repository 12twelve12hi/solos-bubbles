package com.daylight.solos.bubbles.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.model.AnchorEdge
import com.daylight.solos.bubbles.core.model.BubbleKind
import com.daylight.solos.bubbles.core.model.BubbleState
import com.daylight.solos.bubbles.core.model.LinkLoadState
import com.daylight.solos.bubbles.core.model.PinPolicy
import com.daylight.solos.bubbles.core.model.StatusGlyph

/**
 * Wacom EMR stylus hover-peek tooltip descriptor (triggered by MotionEvent.ACTION_HOVER_ENTER
 * when toolType == MotionEvent.TOOL_TYPE_STYLUS without stealing touch/IME focus).
 * For Link Bubbles, surfaces {title, domain, loadState, readingTimeEstimate?, origin}.
 */
data class HoverPeekModel(
    val bubbleId: String,
    val title: String,
    val subtitle: String?,
    val caption: String?,
    val loadState: String?,
    val readingTimeMin: Int?,
    val originBadge: String,
    val kindTag: String = "APP",
    val isAiOrigin: Boolean = false,
    val attributionFooter: String = "Opened by you",
    val statusGlyph: StatusGlyph = StatusGlyph.IDLE,
    val unreadCount: Int = 0,
    val loadProgress: Int? = null,
)

/**
 * Non-focusable, non-touchable monochrome hover-peek tooltip overlay (`TYPE_APPLICATION_OVERLAY`)
 * anchored cleanly beside the hovered Bubble Rail slot for Daylight DC-1 LivePaper.
 *
 * Features:
 * - 100ms initial hover dwell to avoid accidental tooltip flicker during pen sweeps.
 * - 120ms exit grace so crossing between adjacent rail slots reuses the tooltip smoothly.
 * - Rebinds views only when bubble identity or content changes.
 * - Viewport WindowInsets clamping (12dp safe margin, 10dp rail gap, adaptive width).
 * - System-wide High Contrast propagation.
 */
class HoverPeekTooltip(
    private val context: Context,
) {
    private val windowManager: WindowManager? = context.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var rootView: LinearLayout? = null
    private var titleView: TextView? = null
    private var kindTagView: TextView? = null
    private var metaRowView: TextView? = null
    private var captionView: TextView? = null
    private var dividerView: View? = null
    private var footerIconView: AiOriginSparkView? = null
    private var footerTextView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    @Volatile
    var isShowing: Boolean = false
        private set

    private var currentBubbleId: String? = null
    private var lastBoundModel: HoverPeekModel? = null
    private var lastAnchorY: Int = -1
    private var lastAnchorEdge: AnchorEdge? = null
    private var highContrast: Boolean = false

    private var pendingShowRunnable: Runnable? = null
    private var pendingHideRunnable: Runnable? = null

    fun setHighContrast(enabled: Boolean) {
        if (highContrast == enabled) return
        highContrast = enabled
        runOnMain {
            applyThemeStyling()
        }
    }

    /**
     * Debounced hover-peek show:
     * - Cancels any pending exit-grace hide.
     * - If not yet showing, waits [HOVER_DWELL_MS] (100ms) before displaying.
     * - If already showing (e.g. sliding across adjacent slots), updates immediately without flicker.
     */
    fun requestShow(
        bubble: BubbleState,
        anchorEdge: AnchorEdge,
        anchorCenterY: Int,
        railWidthPx: Int,
    ) {
        runOnMain {
            cancelPendingHide()
            if (isShowing) {
                cancelPendingShow()
                showNow(bubble, anchorEdge, anchorCenterY, railWidthPx)
            } else {
                cancelPendingShow()
                val task = Runnable {
                    pendingShowRunnable = null
                    showNow(bubble, anchorEdge, anchorCenterY, railWidthPx)
                }
                pendingShowRunnable = task
                mainHandler.postDelayed(task, HOVER_DWELL_MS)
            }
        }
    }

    /**
     * Schedules tooltip dismissal after [EXIT_GRACE_MS] (120ms) so moving the stylus between
     * neighboring rail bubbles does not flicker or tear down the tooltip window.
     */
    fun requestHide() {
        runOnMain {
            cancelPendingShow()
            if (!isShowing || pendingHideRunnable != null) return@runOnMain
            val task = Runnable {
                pendingHideRunnable = null
                hideNow()
            }
            pendingHideRunnable = task
            mainHandler.postDelayed(task, EXIT_GRACE_MS)
        }
    }

    /** Immediate show (for direct callers or finger-accessible preview). */
    fun show(
        bubble: BubbleState,
        anchorEdge: AnchorEdge,
        anchorCenterY: Int,
        railWidthPx: Int,
    ) {
        runOnMain {
            cancelPendingShow()
            cancelPendingHide()
            showNow(bubble, anchorEdge, anchorCenterY, railWidthPx)
        }
    }

    /** Immediate hide (e.g., on tap, detach, or rail tuck). */
    fun hide() {
        runOnMain {
            cancelPendingShow()
            cancelPendingHide()
            hideNow()
        }
    }

    fun destroy() {
        hide()
        runOnMain {
            rootView = null
            layoutParams = null
            lastBoundModel = null
        }
    }

    private fun cancelPendingShow() {
        pendingShowRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingShowRunnable = null
    }

    private fun cancelPendingHide() {
        pendingHideRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingHideRunnable = null
    }

    private fun showNow(
        bubble: BubbleState,
        anchorEdge: AnchorEdge,
        anchorCenterY: Int,
        railWidthPx: Int,
    ) {
        val wm = windowManager ?: return
        val model = fromBubble(bubble)
        ensureViewCreated()

        val modelChanged = model != lastBoundModel
        val positionChanged = !isShowing || anchorEdge != lastAnchorEdge || kotlin.math.abs(anchorCenterY - lastAnchorY) > 4
        if (!modelChanged && !positionChanged) return

        if (modelChanged) {
            bindModel(model)
            lastBoundModel = model
        }

        val view = rootView ?: return
        val safeMarginPx = SolPalette.dpToPxInt(context, SAFE_MARGIN_DP)
        val gapPx = SolPalette.dpToPxInt(context, RAIL_GAP_DP)

        val (screenW, screenH, insetTop, insetBottom, insetLeft, insetRight) = readViewportAndInsets(wm)
        val edgeInset = if (anchorEdge == AnchorEdge.LEFT) insetLeft else insetRight
        val oppositeInset = if (anchorEdge == AnchorEdge.LEFT) insetRight else insetLeft
        val xOffset = (railWidthPx + gapPx).coerceAtLeast(edgeInset + gapPx)
        val availableWidth = (screenW - xOffset - oppositeInset - safeMarginPx).coerceAtLeast(SolPalette.dpToPxInt(context, 160f))
        val widthPx = SolPalette.dpToPxInt(context, TOOLTIP_WIDTH_DP).coerceAtMost(availableWidth)

        view.measure(
            View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec((screenH - insetTop - insetBottom) / 2, View.MeasureSpec.AT_MOST),
        )
        val measuredHeight = view.measuredHeight.coerceAtLeast(SolPalette.dpToPxInt(context, 84f))
        val minY = insetTop + safeMarginPx
        val maxY = (screenH - insetBottom - measuredHeight - safeMarginPx).coerceAtLeast(minY)
        val clampedY = (anchorCenterY - measuredHeight / 2).coerceIn(minY, maxY)

        val gravityHorizontal = if (anchorEdge == AnchorEdge.LEFT) Gravity.START else Gravity.END
        val params = layoutParams ?: WindowManager.LayoutParams(
            widthPx,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            PixelFormat.TRANSLUCENT,
        ).also {
            it.title = "SolOsHoverPeekTooltip"
            layoutParams = it
        }

        params.width = widthPx
        params.gravity = Gravity.TOP or gravityHorizontal
        params.x = xOffset
        params.y = clampedY

        val wasShowing = isShowing
        val switchingBubble = currentBubbleId != bubble.id
        currentBubbleId = bubble.id
        lastAnchorY = anchorCenterY
        lastAnchorEdge = anchorEdge

        try {
            if (!wasShowing) {
                view.alpha = 0f
                view.translationX = if (anchorEdge == AnchorEdge.RIGHT) {
                    SolPalette.dpToPx(context, 8f)
                } else {
                    -SolPalette.dpToPx(context, 8f)
                }
                wm.addView(view, params)
                isShowing = true
                view.animate()
                    .alpha(1f)
                    .translationX(0f)
                    .setDuration(SolPalette.MOTION_FAST_MS)
                    .setInterpolator(SolPalette.easeOutInterpolator())
                    .start()
            } else {
                wm.updateViewLayout(view, params)
                if (switchingBubble) {
                    view.alpha = 0.9f
                    view.animate()
                        .alpha(1f)
                        .setDuration(SolPalette.MOTION_FAST_MS / 2)
                        .setInterpolator(SolPalette.easeOutInterpolator())
                        .start()
                }
            }
        } catch (_: SecurityException) {
            isShowing = false
        } catch (_: IllegalStateException) {
            isShowing = false
        } catch (_: WindowManager.BadTokenException) {
            isShowing = false
        }
    }

    private fun hideNow() {
        val view = rootView ?: return
        if (!isShowing) return
        view.animate().cancel()
        try {
            windowManager?.removeViewImmediate(view)
        } catch (_: IllegalArgumentException) {
            // Already detached
        }
        isShowing = false
        currentBubbleId = null
        lastBoundModel = null
        lastAnchorY = -1
    }

    private data class ViewportInsets(
        val width: Int,
        val height: Int,
        val top: Int,
        val bottom: Int,
        val left: Int,
        val right: Int,
    )

    private fun readViewportAndInsets(wm: WindowManager): ViewportInsets {
        return try {
            val metrics = wm.currentWindowMetrics
            val bounds = metrics.bounds
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout(),
            )
            ViewportInsets(
                width = bounds.width(),
                height = bounds.height(),
                top = insets.top,
                bottom = insets.bottom,
                left = insets.left,
                right = insets.right,
            )
        } catch (_: Exception) {
            val dm = context.resources.displayMetrics
            ViewportInsets(
                width = dm.widthPixels,
                height = dm.heightPixels,
                top = SolPalette.dpToPxInt(context, 24f),
                bottom = SolPalette.dpToPxInt(context, 24f),
                left = 0,
                right = 0,
            )
        }
    }

    private fun ensureViewCreated() {
        if (rootView != null) return
        val padH = SolPalette.dpToPxInt(context, 14f)
        val padV = SolPalette.dpToPxInt(context, 12f)

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, padV)
            elevation = 0f
        }

        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val title = TextView(context).apply {
            textSize = 15f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = SolPalette.dpToPxInt(context, 8f)
            }
        }

        val kindTag = TextView(context).apply {
            textSize = 10.5f
            typeface = Typeface.MONOSPACE
            setPadding(
                SolPalette.dpToPxInt(context, 6f),
                SolPalette.dpToPxInt(context, 2f),
                SolPalette.dpToPxInt(context, 6f),
                SolPalette.dpToPxInt(context, 2f),
            )
        }

        topRow.addView(title)
        topRow.addView(kindTag)
        container.addView(topRow)

        val metaRow = TextView(context).apply {
            textSize = 12f
            typeface = Typeface.MONOSPACE
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = SolPalette.dpToPxInt(context, 4f)
            }
        }
        container.addView(metaRow)

        val caption = TextView(context).apply {
            textSize = 13f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = SolPalette.dpToPxInt(context, 6f)
            }
        }
        container.addView(caption)

        val divider = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                SolPalette.dpToPxInt(context, 1f),
            ).apply {
                topMargin = SolPalette.dpToPxInt(context, 8f)
                bottomMargin = SolPalette.dpToPxInt(context, 6f)
            }
        }
        container.addView(divider)

        val footerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val spark = AiOriginSparkView(context).apply {
            val size = SolPalette.dpToPxInt(context, 12f)
            layoutParams = LinearLayout.LayoutParams(size, size).apply {
                marginEnd = SolPalette.dpToPxInt(context, 6f)
            }
        }

        val footerText = TextView(context).apply {
            textSize = 12f
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        footerRow.addView(spark)
        footerRow.addView(footerText)
        container.addView(footerRow)

        rootView = container
        titleView = title
        kindTagView = kindTag
        metaRowView = metaRow
        captionView = caption
        dividerView = divider
        footerIconView = spark
        footerTextView = footerText

        applyThemeStyling()
    }

    private fun applyThemeStyling() {
        val primaryInk = if (highContrast) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_900
        val secondaryInk = if (highContrast) SolPalette.IntColors.OS_900 else SolPalette.IntColors.OS_400
        val borderColor = if (highContrast) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_900
        val borderWidth = SolPalette.dpToPx(context, if (highContrast) 2f else 1.5f)
        val radiusPx = SolPalette.dpToPx(context, 12f)

        rootView?.background = SolPalette.createBorderedCardDrawable(
            fillColor = SolPalette.IntColors.OS_0,
            borderColor = borderColor,
            borderWidthPx = borderWidth,
            cornerRadiusPx = radiusPx,
        )
        titleView?.setTextColor(primaryInk)
        kindTagView?.apply {
            setTextColor(primaryInk)
            background = SolPalette.createBorderedCardDrawable(
                fillColor = if (highContrast) SolPalette.IntColors.OS_0 else SolPalette.IntColors.OS_50,
                borderColor = borderColor,
                borderWidthPx = SolPalette.dpToPx(context, if (highContrast) 1.5f else 1f),
                cornerRadiusPx = SolPalette.dpToPx(context, 6f),
            )
        }
        metaRowView?.setTextColor(secondaryInk)
        captionView?.setTextColor(if (highContrast) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_800)
        dividerView?.setBackgroundColor(if (highContrast) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_100)
        footerTextView?.setTextColor(secondaryInk)
    }

    private fun bindModel(model: HoverPeekModel) {
        titleView?.text = model.title
        kindTagView?.text = model.kindTag

        val metaParts = buildList {
            model.subtitle?.takeIf { it.isNotBlank() }?.let { add(it) }
            model.loadState?.let { state ->
                if (state == "Loading" && model.loadProgress != null) {
                    add("Loading ${model.loadProgress}%")
                } else {
                    add(state)
                }
            }
            model.readingTimeMin?.takeIf { it > 0 }?.let { add("${it} min read") }
            if (model.unreadCount > 0) {
                add("${model.unreadCount} unread")
            }
        }
        val metaText = metaParts.joinToString(" · ")
        metaRowView?.apply {
            text = metaText
            visibility = if (metaText.isNotEmpty()) View.VISIBLE else View.GONE
        }

        captionView?.apply {
            val cap = model.caption?.takeIf { it.isNotBlank() }
            text = cap.orEmpty()
            visibility = if (cap != null) View.VISIBLE else View.GONE
        }

        footerIconView?.visibility = if (model.isAiOrigin) View.VISIBLE else View.GONE
        footerTextView?.text = model.attributionFooter
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }

    private class AiOriginSparkView(context: Context) : View(context) {
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width * 0.5f
            val cy = height * 0.5f
            val r = minOf(width, height) * 0.44f
            SolPalette.drawAiOriginDiamond(
                canvas = canvas,
                cx = cx,
                cy = cy,
                radius = r,
                fillColor = SolPalette.IntColors.OS_900,
                strokeColor = SolPalette.IntColors.OS_0,
            )
        }
    }

    companion object {
        private const val TOOLTIP_WIDTH_DP = 252f
        private const val SAFE_MARGIN_DP = 12f
        private const val RAIL_GAP_DP = 10f
        private const val HOVER_DWELL_MS = 100L
        private const val EXIT_GRACE_MS = 120L

        fun fromBubble(bubble: BubbleState): HoverPeekModel {
            val link = bubble.target.link
            val title = if (bubble.kind == BubbleKind.LINK) {
                link?.title?.takeIf { it.isNotBlank() } ?: bubble.label
            } else {
                bubble.label
            }
            val subtitle = when (bubble.kind) {
                BubbleKind.LINK -> link?.domain ?: extractDomain(link?.finalUrl ?: link?.url)
                BubbleKind.CONVERSATION -> bubble.target.conversationKey ?: bubble.target.packageName
                BubbleKind.MICRO_TOOL -> bubble.microToolSpec?.toolType?.name?.lowercase()?.replace('_', ' ')
                    ?.replaceFirstChar { it.uppercase() }
                BubbleKind.APP -> bubble.target.packageName
            }
            val kindTag = when (bubble.kind) {
                BubbleKind.APP -> "APP"
                BubbleKind.CONVERSATION -> "CHAT"
                BubbleKind.LINK -> "LINK"
                BubbleKind.MICRO_TOOL -> "TOOL"
            }
            val isAi = bubble.origin.actor == ActorKind.AI
            val agentLabel = bubble.origin.creatorAgentId?.takeIf { it.isNotBlank() } ?: "AI"
            val attribution = if (isAi) {
                val reason = bubble.origin.reason?.takeIf { it.isNotBlank() }
                if (reason != null) "Suggested by $agentLabel · $reason" else "Suggested by $agentLabel"
            } else if (bubble.pinPolicy == PinPolicy.PERSISTENT || bubble.pinPolicy == PinPolicy.SESSION_PINNED) {
                "Pinned"
            } else {
                "Saved by you"
            }

            val caption = bubble.shortCaption
                ?: if (bubble.kind == BubbleKind.MICRO_TOOL &&
                    bubble.microToolSpec?.toolType?.name !in setOf("SCRATCHPAD", "QUICK_CAPTURE")
                ) {
                    bubble.microToolSpec?.body?.take(80)
                } else {
                    null
                }
                ?: if (!isAi) bubble.origin.reason else null

            return HoverPeekModel(
                bubbleId = bubble.id,
                title = title,
                subtitle = subtitle,
                caption = caption,
                loadState = link?.loadState?.toDisplayLabel(),
                readingTimeMin = link?.readingTimeMin,
                originBadge = bubble.origin.creatorAgentId ?: bubble.origin.actor.name.lowercase(),
                kindTag = kindTag,
                isAiOrigin = isAi,
                attributionFooter = attribution,
                statusGlyph = bubble.statusGlyph,
                unreadCount = bubble.unreadCount,
                loadProgress = link?.loadProgress,
            )
        }

        private fun LinkLoadState.toDisplayLabel(): String = when (this) {
            LinkLoadState.QUEUED -> "Queued"
            LinkLoadState.LOADING -> "Loading"
            LinkLoadState.READY -> "Ready"
            LinkLoadState.HIBERNATED -> "Ready"
            LinkLoadState.ERROR -> "Couldn't load"
        }

        private fun extractDomain(url: String?): String? {
            if (url.isNullOrBlank()) return null
            val stripped = url.substringAfter("://", url)
                .substringBefore('/')
                .substringBefore('?')
                .removePrefix("www.")
            return stripped.takeIf { it.isNotBlank() }
        }
    }
}
