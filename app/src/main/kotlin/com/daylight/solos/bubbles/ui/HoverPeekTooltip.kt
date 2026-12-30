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
    val attributionFooter: String = "Opened by Human",
    val statusGlyph: StatusGlyph = StatusGlyph.IDLE,
    val unreadCount: Int = 0,
    val loadProgress: Int? = null,
)

/**
 * Non-focusable, non-touchable monochrome hover-peek tooltip overlay (`TYPE_APPLICATION_OVERLAY`)
 * anchored cleanly beside the hovered Bubble Rail slot for Daylight DC-1 LivePaper.
 * Zero shadows, zero blurs: 1.5dp --os-900 border on --os-0 paper, 140ms fluid ease-out.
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
    private var footerIconView: AiOriginSparkView? = null
    private var footerTextView: TextView? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    @Volatile
    var isShowing: Boolean = false
        private set

    private var currentBubbleId: String? = null

    fun show(
        bubble: BubbleState,
        anchorEdge: AnchorEdge,
        anchorCenterY: Int,
        railWidthPx: Int,
    ) {
        val model = fromBubble(bubble)
        runOnMain {
            val wm = windowManager ?: return@runOnMain
            ensureViewCreated()
            bindModel(model)

            val view = rootView ?: return@runOnMain
            val widthPx = SolPalette.dpToPxInt(context, TOOLTIP_WIDTH_DP)
            val gapPx = SolPalette.dpToPxInt(context, 10f)
            val displayMetrics = context.resources.displayMetrics
            val screenHeight = displayMetrics.heightPixels

            view.measure(
                View.MeasureSpec.makeMeasureSpec(widthPx, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(screenHeight / 2, View.MeasureSpec.AT_MOST),
            )
            val measuredHeight = view.measuredHeight.coerceAtLeast(SolPalette.dpToPxInt(context, 84f))
            val marginY = SolPalette.dpToPxInt(context, 24f)
            val clampedY = (anchorCenterY - measuredHeight / 2)
                .coerceIn(marginY, (screenHeight - measuredHeight - marginY).coerceAtLeast(marginY))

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
            params.x = railWidthPx + gapPx
            params.y = clampedY

            val wasShowing = isShowing
            val switchingBubble = currentBubbleId != bubble.id
            currentBubbleId = bubble.id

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
                        view.alpha = 0.85f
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
    }

    fun hide() {
        runOnMain {
            val view = rootView ?: return@runOnMain
            if (!isShowing) return@runOnMain
            view.animate().cancel()
            try {
                windowManager?.removeViewImmediate(view)
            } catch (_: IllegalArgumentException) {
                // Already detached
            }
            isShowing = false
            currentBubbleId = null
        }
    }

    fun destroy() {
        hide()
        runOnMain {
            rootView = null
            layoutParams = null
        }
    }

    private fun ensureViewCreated() {
        if (rootView != null) return
        val padH = SolPalette.dpToPxInt(context, 14f)
        val padV = SolPalette.dpToPxInt(context, 12f)
        val radiusPx = SolPalette.dpToPx(context, 12f)
        val borderPx = SolPalette.dpToPx(context, 1.5f)

        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padH, padV, padH, padV)
            background = SolPalette.createBorderedCardDrawable(
                fillColor = SolPalette.IntColors.OS_0,
                borderColor = SolPalette.IntColors.OS_900,
                borderWidthPx = borderPx,
                cornerRadiusPx = radiusPx,
            )
            elevation = 0f
        }

        // Top row: title + kind tag pill
        val topRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val title = TextView(context).apply {
            setTextColor(SolPalette.IntColors.OS_900)
            textSize = 15f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = SolPalette.dpToPxInt(context, 8f)
            }
        }

        val kindTag = TextView(context).apply {
            setTextColor(SolPalette.IntColors.OS_900)
            textSize = 10f
            typeface = Typeface.MONOSPACE
            setPadding(
                SolPalette.dpToPxInt(context, 6f),
                SolPalette.dpToPxInt(context, 2f),
                SolPalette.dpToPxInt(context, 6f),
                SolPalette.dpToPxInt(context, 2f),
            )
            background = SolPalette.createBorderedCardDrawable(
                fillColor = SolPalette.IntColors.OS_50,
                borderColor = SolPalette.IntColors.OS_900,
                borderWidthPx = SolPalette.dpToPx(context, 1f),
                cornerRadiusPx = SolPalette.dpToPx(context, 6f),
            )
        }

        topRow.addView(title)
        topRow.addView(kindTag)
        container.addView(topRow)

        val metaRow = TextView(context).apply {
            setTextColor(SolPalette.IntColors.OS_400)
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
            setTextColor(SolPalette.IntColors.OS_800)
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

        // Hairline divider
        val divider = View(context).apply {
            setBackgroundColor(SolPalette.IntColors.OS_100)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                SolPalette.dpToPxInt(context, 1f),
            ).apply {
                topMargin = SolPalette.dpToPxInt(context, 8f)
                bottomMargin = SolPalette.dpToPxInt(context, 6f)
            }
        }
        container.addView(divider)

        // Attribution footer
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
            setTextColor(SolPalette.IntColors.OS_400)
            textSize = 11.5f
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
        footerIconView = spark
        footerTextView = footerText
    }

    private fun bindModel(model: HoverPeekModel) {
        titleView?.text = model.title
        kindTagView?.text = model.kindTag

        val metaParts = buildList {
            model.subtitle?.takeIf { it.isNotBlank() }?.let { add(it) }
            model.loadState?.let { state ->
                if (state == "loading" && model.loadProgress != null) {
                    add("loading ${model.loadProgress}%")
                } else {
                    add(state)
                }
            }
            model.readingTimeMin?.takeIf { it > 0 }?.let { add("${it}m read") }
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
                BubbleKind.APP -> bubble.target.packageName
            }
            val kindTag = when (bubble.kind) {
                BubbleKind.APP -> "APP"
                BubbleKind.CONVERSATION -> "THREAD"
                BubbleKind.LINK -> "LINK"
                BubbleKind.MICRO_TOOL -> "TOOL"
            }
            val isAi = bubble.origin.actor == ActorKind.AI
            val agentLabel = bubble.origin.creatorAgentId?.takeIf { it.isNotBlank() } ?: "AI"
            val attribution = if (isAi) {
                val reason = bubble.origin.reason?.takeIf { it.isNotBlank() }
                if (reason != null) "Staged by $agentLabel · $reason" else "Staged by $agentLabel"
            } else if (bubble.pinPolicy == PinPolicy.PERSISTENT || bubble.pinPolicy == PinPolicy.SESSION_PINNED) {
                "Pinned by Human"
            } else {
                "Opened by Human"
            }

            val caption = bubble.shortCaption
                ?: bubble.microToolSpec?.body?.take(80)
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
            LinkLoadState.QUEUED -> "queued"
            LinkLoadState.LOADING -> "loading"
            LinkLoadState.READY -> "ready"
            LinkLoadState.HIBERNATED -> "ready"
            LinkLoadState.ERROR -> "error"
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
