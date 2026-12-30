package com.daylight.solos.bubbles.ui

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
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
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
import kotlin.math.hypot

/**
 * Callback interface for `MicroToolOverlay` and `MicroToolCard`.
 */
interface MicroToolListener {
    fun onActionTriggered(bubbleId: String, actionId: String) {}
    fun onChecklistToggled(bubbleId: String, itemId: String, checked: Boolean) {}
    fun onTextUpdated(bubbleId: String, text: String) {}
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
 * Built-in monochrome modes:
 * - `SCRATCHPAD`: calm paper canvas supporting BOTH pressure-sensitive Wacom EMR stylus ink sketching
 *   (with eraser & palm rejection) AND quick note text editing.
 * - `AGENT_PROGRESS`: live AI agent status monitor with crisp monochrome progress bar, status caption,
 *   and action buttons (`Approve`, `Pause`, `Dismiss`).
 * - `CHECKLIST`: interactive monochrome checklist with >=48dp touch targets.
 * - `TIMER`: interactive monospace countdown/focus timer with Start / Pause / Reset.
 * - `QUICK_CAPTURE` / `CUSTOM_CARD`: focused text input, clean typography, and styled action buttons.
 */
class MicroToolOverlay(
    private val context: Context,
    listener: MicroToolListener? = null,
) {
    private val windowManager: WindowManager? = context.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var listener: MicroToolListener? = listener

    private var rootFrame: FrameLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var isShowing: Boolean = false
    private var currentBubble: BubbleState? = null
    private var highContrast: Boolean = false

    // Per-bubble local scratchpad state preserved across collapses
    private val scratchpadStrokesByBubble = mutableMapOf<String, MutableList<InkStroke>>()
    private val scratchpadNotesByBubble = mutableMapOf<String, String>()
    private val scratchpadModeIsInk = mutableMapOf<String, Boolean>()

    // Local focus timer state
    private var timerSecondsRemaining: Int = 25 * 60
    private var timerTotalSeconds: Int = 25 * 60
    private var timerRunning: Boolean = false
    private var timerDisplayView: TextView? = null
    private var timerProgressView: MonochromeProgressBarView? = null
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

    fun setHighContrast(enabled: Boolean) {
        if (highContrast == enabled) return
        highContrast = enabled
        currentBubble?.let { show(it) }
    }

    fun isShowing(): Boolean = isShowing

    fun currentBubbleId(): String? = currentBubble?.id

    fun show(bubble: BubbleState) {
        currentBubble = bubble
        runOnMain {
            val wm = windowManager ?: return@runOnMain
            val presentation = when (bubble.presentation) {
                PresentationMode.EXPANDED_SIDE_SHEET -> PresentationMode.EXPANDED_SIDE_SHEET
                else -> PresentationMode.EXPANDED_FLOATING
            }
            val toolType = bubble.microToolSpec?.toolType ?: MicroToolType.CUSTOM_CARD
            val needsKeyboardFocus = toolType == MicroToolType.QUICK_CAPTURE ||
                (toolType == MicroToolType.SCRATCHPAD && scratchpadModeIsInk[bubble.id] == false)
            val params = buildCardLayoutParams(bubble, presentation, focusable = needsKeyboardFocus)
            val contentView = buildOverlayView(bubble, presentation)

            if (isShowing && rootFrame != null) {
                val host = rootFrame!!
                host.removeAllViews()
                host.addView(contentView)
                layoutParams = params
                try {
                    wm.updateViewLayout(host, params)
                } catch (_: Exception) {
                    safeRemoveView(host)
                    safeAddView(host, params)
                }
            } else {
                val host = object : FrameLayout(context) {
                    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
                        if (event.keyCode == KeyEvent.KEYCODE_ESCAPE && event.action == KeyEvent.ACTION_UP) {
                            currentBubble?.id?.let { listener?.onCollapseToRail(it) }
                            return true
                        }
                        return super.dispatchKeyEvent(event)
                    }
                }.apply {
                    isFocusableInTouchMode = true
                    setOnApplyWindowInsetsListener { v, insets ->
                        val imeBottom = insets.getInsets(WindowInsets.Type.ime()).bottom
                        v.setPadding(0, 0, 0, imeBottom)
                        insets
                    }
                    addView(contentView)
                }
                rootFrame = host
                layoutParams = params
                if (safeAddView(host, params)) {
                    host.alpha = 0f
                    host.translationY = SolPalette.dpToPx(context, 10f)
                    host.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .setDuration(SolPalette.MOTION_MEDIUM_MS)
                        .setInterpolator(SolPalette.easeOutInterpolator())
                        .start()
                }
            }
        }
    }

    fun hide() {
        runOnMain {
            timerRunning = false
            mainHandler.removeCallbacks(timerTicker)
            timerDisplayView = null
            timerProgressView = null
            val host = rootFrame
            if (isShowing && host != null) {
                safeRemoveView(host)
            }
            isShowing = false
            currentBubble = null
        }
    }

    fun destroy() {
        hide()
        runOnMain {
            rootFrame = null
            layoutParams = null
            scratchpadStrokesByBubble.clear()
            scratchpadNotesByBubble.clear()
            scratchpadModeIsInk.clear()
        }
    }

    private fun setWindowFocusable(focusable: Boolean) {
        val host = rootFrame ?: return
        val params = layoutParams ?: return
        val hasNotFocusable = (params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE) != 0
        if (focusable && !hasNotFocusable) return
        if (!focusable && hasNotFocusable) return

        params.flags = if (focusable) {
            params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        } else {
            params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        }
        if (isShowing) {
            try {
                windowManager?.updateViewLayout(host, params)
            } catch (_: Exception) {
                // Ignored
            }
        }
    }

    private fun buildCardLayoutParams(
        bubble: BubbleState,
        presentation: PresentationMode,
        focusable: Boolean,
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
            widthPx = (screenW * 0.45f).toInt().coerceIn(
                SolPalette.dpToPxInt(context, 290f),
                (screenW - SolPalette.dpToPxInt(context, 64f)).coerceAtLeast(290),
            )
            heightPx = usableH
            val isLeft = bubble.geometry.anchorEdge == AnchorEdge.LEFT
            gravity = Gravity.TOP or if (isLeft) Gravity.START else Gravity.END
            offsetX = SolPalette.dpToPxInt(context, 64f)
            offsetY = topInset
        } else {
            val desiredW = SolPalette.dpToPxInt(context, bubble.geometry.widthDp.toFloat().coerceAtLeast(350f))
            val desiredH = SolPalette.dpToPxInt(context, bubble.geometry.heightDp.toFloat().coerceAtLeast(420f))
            widthPx = desiredW.coerceAtMost((screenW * 0.74f).toInt()).coerceAtMost(screenW - edgeMargin * 2)
            heightPx = desiredH.coerceAtMost((usableH * 0.74f).toInt())
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            offsetX = 0
            offsetY = topInset + ((usableH - heightPx) / 3).coerceAtLeast(0)
        }

        val flags = if (focusable) {
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        } else {
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED
        }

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

    private fun buildOverlayView(bubble: BubbleState, presentation: PresentationMode): View {
        val spec = bubble.microToolSpec ?: MicroToolSpec(
            toolType = MicroToolType.CUSTOM_CARD,
            title = bubble.label,
            body = bubble.shortCaption,
        )
        val borderColor = if (highContrast) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_900
        val borderWidthPx = SolPalette.dpToPx(context, if (highContrast) 2.5f else 2f)
        val cornerRadiusPx = SolPalette.dpToPx(context, 12f)

        val card = MonochromeBorderedCardLayout(
            context = context,
            fillColor = SolPalette.IntColors.OS_0,
            borderColor = borderColor,
            borderWidthPx = borderWidthPx,
            cornerRadiusPx = cornerRadiusPx,
        ).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        // 1) Shared monochrome header bar
        card.addView(buildHeaderBar(bubble, spec, presentation))
        card.addView(createHairlineDivider())

        // 2) AI Attribution Banner (when origin.actor == AI)
        if (bubble.origin.actor == ActorKind.AI) {
            card.addView(buildAiAttributionBanner(bubble))
            card.addView(createHairlineDivider())
        }

        // 3) Mode-specific body
        val bodyContainer = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }
        val modeView = when (spec.toolType) {
            MicroToolType.SCRATCHPAD -> buildScratchpadView(bubble, spec)
            MicroToolType.AGENT_PROGRESS -> buildAgentProgressView(bubble, spec)
            MicroToolType.CHECKLIST -> buildChecklistView(bubble, spec)
            MicroToolType.TIMER -> buildTimerView(bubble, spec)
            MicroToolType.QUICK_CAPTURE -> buildQuickCaptureView(bubble, spec)
            MicroToolType.CUSTOM_CARD -> buildCustomCardView(bubble, spec)
        }
        bodyContainer.addView(modeView)
        card.addView(bodyContainer)

        return card
    }

    private fun buildHeaderBar(
        bubble: BubbleState,
        spec: MicroToolSpec,
        presentation: PresentationMode,
    ): LinearLayout {
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(SolPalette.IntColors.OS_50)
            setPadding(
                SolPalette.dpToPxInt(context, 12f),
                SolPalette.dpToPxInt(context, 4f),
                SolPalette.dpToPxInt(context, 8f),
                SolPalette.dpToPxInt(context, 4f),
            )
            minimumHeight = SolPalette.dpToPxInt(context, 52f)
        }

        val titleCol = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = SolPalette.dpToPxInt(context, 6f)
            }
        }
        titleCol.addView(
            TextView(context).apply {
                text = spec.title.ifBlank { bubble.label }
                setTextColor(SolPalette.IntColors.OS_900)
                textSize = 14.5f
                typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
            },
        )
        titleCol.addView(
            TextView(context).apply {
                text = "${spec.toolType.name.lowercase().replace('_', ' ')} · ${bubble.statusGlyph.name.lowercase()}"
                setTextColor(SolPalette.IntColors.OS_400)
                textSize = 10.5f
                typeface = Typeface.MONOSPACE
            },
        )
        bar.addView(titleCol)

        val nextPres = if (presentation == PresentationMode.EXPANDED_SIDE_SHEET) {
            PresentationMode.EXPANDED_FLOATING
        } else {
            PresentationMode.EXPANDED_SIDE_SHEET
        }
        bar.addView(
            createButtonChip(
                label = if (presentation == PresentationMode.EXPANDED_SIDE_SHEET) "Float" else "Side",
                inverted = false,
            ) {
                listener?.onTogglePresentation(bubble.id, nextPres)
            },
        )

        val isPinned = bubble.pinPolicy != PinPolicy.EPHEMERAL
        bar.addView(
            createButtonChip(
                label = if (isPinned) "Pinned" else "Pin",
                inverted = isPinned,
            ) {
                listener?.onTogglePin(
                    bubble.id,
                    if (isPinned) PinPolicy.EPHEMERAL else PinPolicy.SESSION_PINNED,
                )
            },
        )

        bar.addView(
            createButtonChip(label = "—", inverted = false) {
                listener?.onCollapseToRail(bubble.id)
            },
        )
        bar.addView(
            createButtonChip(label = "✕", inverted = false) {
                listener?.onDismiss(bubble.id)
            },
        )

        return bar
    }

    private fun buildAiAttributionBanner(bubble: BubbleState): LinearLayout {
        val agent = bubble.origin.creatorAgentId?.takeIf { it.isNotBlank() } ?: "AI"
        val reason = bubble.origin.reason?.takeIf { it.isNotBlank() }
        val bannerText = if (reason != null) "Staged by $agent · $reason" else "Staged by $agent"

        return LinearLayout(context).apply {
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

            addView(
                TextView(context).apply {
                    text = "✦ $bannerText"
                    setTextColor(SolPalette.IntColors.OS_800)
                    textSize = 12f
                    maxLines = 2
                    ellipsize = TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = SolPalette.dpToPxInt(context, 8f)
                    }
                },
            )
            addView(
                createButtonChip(label = "Undo", inverted = true) {
                    listener?.onUndoAiStage(bubble.id)
                },
            )
        }
    }

    /**
     * SCRATCHPAD mode: Wacom EMR pressure-sensitive Ink Canvas + Quick Note Text toggle.
     */
    private fun buildScratchpadView(bubble: BubbleState, spec: MicroToolSpec): View {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        val strokes = scratchpadStrokesByBubble.getOrPut(bubble.id) { mutableListOf() }
        val initialText = scratchpadNotesByBubble.getOrPut(bubble.id) { spec.body.orEmpty() }
        val isInk = scratchpadModeIsInk.getOrPut(bubble.id) { true }

        val inkCanvas = MonochromeInkCanvasView(context, strokes).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            visibility = if (isInk) View.VISIBLE else View.GONE
        }

        val noteEditor = EditText(context).apply {
            setText(initialText)
            hint = "Write a quick note…"
            setHintTextColor(SolPalette.IntColors.OS_300)
            setTextColor(SolPalette.IntColors.OS_900)
            textSize = 15.5f
            typeface = Typeface.SERIF
            gravity = Gravity.TOP or Gravity.START
            background = null
            val pad = SolPalette.dpToPxInt(context, 16f)
            setPadding(pad, pad, pad, pad)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            visibility = if (isInk) View.GONE else View.VISIBLE
            setOnFocusChangeListener { _, hasFocus ->
                setWindowFocusable(hasFocus)
            }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val value = s?.toString().orEmpty()
                    scratchpadNotesByBubble[bubble.id] = value
                    listener?.onTextUpdated(bubble.id, value)
                }
            })
        }

        // Toolbar row: Ink | Text | Undo Stroke | Clear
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

        toolbar.addView(
            createButtonChip(label = "Ink", inverted = isInk) {
                scratchpadModeIsInk[bubble.id] = true
                setWindowFocusable(false)
                show(bubble)
            },
        )
        toolbar.addView(
            createButtonChip(label = "Text", inverted = !isInk) {
                scratchpadModeIsInk[bubble.id] = false
                setWindowFocusable(true)
                show(bubble)
            },
        )

        val spacer = View(context).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        }
        toolbar.addView(spacer)

        if (isInk) {
            toolbar.addView(
                createButtonChip(label = "Undo", inverted = false) {
                    inkCanvas.undoLastStroke()
                },
            )
            toolbar.addView(
                createButtonChip(label = "Clear", inverted = false) {
                    inkCanvas.clearStrokes()
                },
            )
        } else {
            toolbar.addView(
                createButtonChip(label = "Save", inverted = true) {
                    listener?.onActionTriggered(bubble.id, "save_note")
                },
            )
        }

        container.addView(toolbar)
        container.addView(createHairlineDivider())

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

        return container
    }

    /**
     * AGENT_PROGRESS mode: monochrome progress bar + status caption + Approve / Pause / Dismiss actions.
     */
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
        content.addView(
            TextView(context).apply {
                text = "${bubble.shortCaption ?: "Agent working…"}  ·  $pctLabel"
                setTextColor(SolPalette.IntColors.OS_900)
                textSize = 14f
                typeface = Typeface.MONOSPACE
            },
        )

        val progressBar = MonochromeProgressBarView(context).apply {
            setProgress(fraction ?: 0.35f)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                SolPalette.dpToPxInt(context, 16f),
            ).apply {
                topMargin = SolPalette.dpToPxInt(context, 10f)
                bottomMargin = SolPalette.dpToPxInt(context, 14f)
            }
        }
        content.addView(progressBar)

        val bodyText = spec.body?.takeIf { it.isNotBlank() }
        if (bodyText != null) {
            content.addView(
                TextView(context).apply {
                    text = bodyText
                    setTextColor(SolPalette.IntColors.OS_800)
                    textSize = 14.5f
                    setLineSpacing(SolPalette.dpToPx(context, 4f), 1.25f)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        bottomMargin = SolPalette.dpToPxInt(context, 16f)
                    }
                },
            )
        }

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

    /**
     * CHECKLIST mode: interactive >=48dp monochrome checklist rows.
     */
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
                    textSize = 13.5f
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        bottomMargin = SolPalette.dpToPxInt(context, 10f)
                    }
                },
            )
        }

        val items = spec.checklistItems
        if (items.isEmpty()) {
            content.addView(
                TextView(context).apply {
                    text = "No checklist items."
                    setTextColor(SolPalette.IntColors.OS_400)
                    textSize = 14f
                },
            )
        } else {
            for (item in items) {
                content.addView(buildChecklistRow(bubble.id, item))
            }
        }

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
        return LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = SolPalette.dpToPxInt(context, 48f)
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
            background = SolPalette.createBorderedCardDrawable(
                fillColor = if (item.checked) SolPalette.IntColors.OS_50 else SolPalette.IntColors.OS_0,
                borderColor = if (item.checked) SolPalette.IntColors.OS_200 else SolPalette.IntColors.OS_900,
                borderWidthPx = SolPalette.dpToPx(context, 1.25f),
                cornerRadiusPx = SolPalette.dpToPx(context, 8f),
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
                setTextColor(if (item.checked) SolPalette.IntColors.OS_300 else SolPalette.IntColors.OS_900)
                textSize = 15f
                if (item.checked) {
                    paintFlags = paintFlags or Paint.STRIKE_THRU_TEXT_FLAG
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            addView(label)
        }
    }

    /**
     * TIMER mode: calm tabular monospace focus timer with Start / Pause / Reset.
     */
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
                    textSize = 13.5f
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
        controls.addView(
            createButtonChip(label = if (timerRunning) "Pause" else "Start", inverted = true) {
                timerRunning = !timerRunning
                mainHandler.removeCallbacks(timerTicker)
                if (timerRunning) {
                    mainHandler.postDelayed(timerTicker, 1000L)
                }
                show(bubble)
            },
        )
        controls.addView(
            createButtonChip(label = "Reset", inverted = false) {
                timerRunning = false
                mainHandler.removeCallbacks(timerTicker)
                timerSecondsRemaining = timerTotalSeconds
                updateTimerWidgets()
                show(bubble)
            },
        )
        controls.addView(
            createButtonChip(label = "+5m", inverted = false) {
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
    }

    private fun formatSeconds(totalSec: Int): String {
        val m = (totalSec / 60).coerceAtLeast(0)
        val s = (totalSec % 60).coerceAtLeast(0)
        return "%02d:%02d".format(m, s)
    }

    private fun buildQuickCaptureView(bubble: BubbleState, spec: MicroToolSpec): View {
        val container = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val pad = SolPalette.dpToPxInt(context, 16f)
            setPadding(pad, pad, pad, pad)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        val initialText = scratchpadNotesByBubble.getOrPut(bubble.id) { spec.body.orEmpty() }
        val input = EditText(context).apply {
            setText(initialText)
            hint = "Capture a thought, quote, or task…"
            setHintTextColor(SolPalette.IntColors.OS_300)
            setTextColor(SolPalette.IntColors.OS_900)
            textSize = 15.5f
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
                bottomMargin = SolPalette.dpToPxInt(context, 12f)
            }
            setOnFocusChangeListener { _, hasFocus -> setWindowFocusable(hasFocus) }
            addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    val value = s?.toString().orEmpty()
                    scratchpadNotesByBubble[bubble.id] = value
                    listener?.onTextUpdated(bubble.id, value)
                }
            })
        }
        container.addView(input)

        val actions = spec.actions.ifEmpty {
            listOf(
                MicroToolAction("capture_save", "Save Capture", MicroToolActionStyle.PRIMARY_INK),
                MicroToolAction("capture_clear", "Clear", MicroToolActionStyle.SECONDARY_OUTLINE),
            )
        }
        container.addView(buildActionRow(bubble.id, actions))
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
            content.addView(
                MonochromeProgressBarView(context).apply {
                    setProgress(spec.progressFraction!!.toFloat())
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        SolPalette.dpToPxInt(context, 14f),
                    ).apply {
                        bottomMargin = SolPalette.dpToPxInt(context, 12f)
                    }
                },
            )
        }

        val body = spec.body ?: bubble.shortCaption
        if (!body.isNullOrBlank()) {
            content.addView(
                TextView(context).apply {
                    text = body
                    setTextColor(SolPalette.IntColors.OS_900)
                    textSize = 15.5f
                    typeface = Typeface.SERIF
                    setLineSpacing(SolPalette.dpToPx(context, 4f), 1.3f)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        bottomMargin = SolPalette.dpToPxInt(context, 14f)
                    }
                },
            )
        }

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

    private fun createButtonChip(
        label: String,
        inverted: Boolean,
        dashed: Boolean = false,
        onClick: () -> Unit,
    ): TextView {
        val minH = SolPalette.dpToPxInt(context, 44f)
        val minW = SolPalette.dpToPxInt(context, 44f)
        return TextView(context).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 12.5f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(if (inverted) SolPalette.IntColors.OS_0 else SolPalette.IntColors.OS_900)
            minimumHeight = minH
            minimumWidth = minW
            val padH = SolPalette.dpToPxInt(context, 10f)
            setPadding(padH, 0, padH, 0)
            background = SolPalette.createBorderedCardDrawable(
                fillColor = if (inverted) SolPalette.IntColors.OS_900 else SolPalette.IntColors.OS_0,
                borderColor = SolPalette.IntColors.OS_900,
                borderWidthPx = SolPalette.dpToPx(context, 1.5f),
                cornerRadiusPx = SolPalette.dpToPx(context, 8f),
                dashed = dashed,
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                minH,
            ).apply {
                marginStart = SolPalette.dpToPxInt(context, 6f)
            }
            setOnClickListener { onClick() }
        }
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
    internal data class InkStroke(val points: MutableList<InkPoint> = mutableListOf())

    /**
     * Calm monochrome LivePaper ink canvas supporting Wacom EMR pressure-sensitive sketching
     * (60-120Hz zero-latency rendering), rubber eraser (`TOOL_TYPE_ERASER`), and palm rejection.
     */
    @SuppressLint("ClickableViewAccessibility")
    internal class MonochromeInkCanvasView(
        context: Context,
        private val strokes: MutableList<InkStroke>,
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
            color = SolPalette.IntColors.OS_300
            textSize = SolPalette.dpToPx(context, 13f)
            typeface = Typeface.MONOSPACE
        }
        private val hintPadPx = SolPalette.dpToPxInt(context, 20f)
        private val minStrokePx = SolPalette.dpToPx(context, 1.2f)
        private val maxStrokePx = SolPalette.dpToPx(context, 4.8f)
        private val eraseRadiusPx = SolPalette.dpToPx(context, 18f)
        private val dotSpacingPx = SolPalette.dpToPx(context, 20f)
        private val palmThresholdPx = SolPalette.dpToPx(context, 40f)

        private var activeStroke: InkStroke? = null
        private var stylusActive: Boolean = false

        init {
            setBackgroundColor(SolPalette.IntColors.OS_0)
        }

        fun undoLastStroke() {
            if (strokes.isNotEmpty()) {
                strokes.removeAt(strokes.lastIndex)
                invalidate()
            }
        }

        fun clearStrokes() {
            strokes.clear()
            activeStroke = null
            invalidate()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if ((event.flags and MotionEvent.FLAG_CANCELED) != 0) {
                activeStroke = null
                return true
            }
            val toolType = if (event.pointerCount > 0) event.getToolType(0) else MotionEvent.TOOL_TYPE_UNKNOWN
            if (toolType == SolPalette.MOTION_EVENT_TOOL_TYPE_PALM) {
                return true
            }
            if (toolType == MotionEvent.TOOL_TYPE_STYLUS || toolType == MotionEvent.TOOL_TYPE_ERASER) {
                stylusActive = true
            } else if (toolType == MotionEvent.TOOL_TYPE_FINGER) {
                // Reject large palm touches or accidental finger rest while using stylus
                if (event.getTouchMajor(0) > palmThresholdPx || stylusActive) {
                    return true
                }
            }

            if (toolType == MotionEvent.TOOL_TYPE_ERASER) {
                eraseNear(event.x, event.y)
                invalidate()
                return true
            }

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    val s = InkStroke()
                    s.points.add(InkPoint(event.x, event.y, event.pressure.coerceIn(0.1f, 1f)))
                    strokes.add(s)
                    activeStroke = s
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val s = activeStroke ?: return true
                    // Capture batched historical stylus samples for ultra-smooth 60-120Hz curves
                    for (h in 0 until event.historySize) {
                        s.points.add(
                            InkPoint(
                                event.getHistoricalX(h),
                                event.getHistoricalY(h),
                                event.getHistoricalPressure(h).coerceIn(0.1f, 1f),
                            ),
                        )
                    }
                    s.points.add(InkPoint(event.x, event.y, event.pressure.coerceIn(0.1f, 1f)))
                    invalidate()
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    activeStroke = null
                    invalidate()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        private fun eraseNear(x: Float, y: Float) {
            strokes.removeAll { stroke ->
                stroke.points.any { pt -> hypot((pt.x - x).toDouble(), (pt.y - y).toDouble()) <= eraseRadiusPx }
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            // Subtle calm paper dot grid
            var gx = dotSpacingPx
            while (gx < width) {
                var gy = dotSpacingPx
                while (gy < height) {
                    canvas.drawCircle(gx, gy, 1.3f, gridPaint)
                    gy += dotSpacingPx
                }
                gx += dotSpacingPx
            }

            if (strokes.isEmpty()) {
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
                return
            }

            for (stroke in strokes) {
                val pts = stroke.points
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
}

/**
 * Native monochrome floating Composable card for Ephemeral Micro-Tool / Agent Bubbles.
 * Preserves backward-compatible 2-arg signature `MicroToolCard(bubble, modifier)`.
 */
@Composable
fun MicroToolCard(
    bubble: BubbleState,
    modifier: Modifier = Modifier,
    onActionTriggered: ((String) -> Unit)? = null,
    onChecklistToggled: ((itemId: String, checked: Boolean) -> Unit)? = null,
    onTogglePresentation: ((PresentationMode) -> Unit)? = null,
    onCollapse: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
    onUndoAiStage: (() -> Unit)? = null,
) {
    val tokens = LocalSolTokens.current
    val spec = bubble.microToolSpec
    val isSideSheet = bubble.presentation == PresentationMode.EXPANDED_SIDE_SHEET

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = tokens.ground,
        border = BorderStroke(tokens.borderWidthDp.dp, tokens.strongBorder),
        shadowElevation = 0.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(tokens.surface)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = spec?.title ?: bubble.label,
                        color = tokens.primaryInk,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        text = "${spec?.toolType?.name?.lowercase()?.replace('_', ' ') ?: "tool"} · ${bubble.statusGlyph.name.lowercase()}",
                        color = tokens.secondaryInk,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                    )
                }
                if (onTogglePresentation != null) {
                    MonoCompactChip(
                        label = if (isSideSheet) "Float" else "Side",
                        onClick = {
                            onTogglePresentation(
                                if (isSideSheet) PresentationMode.EXPANDED_FLOATING else PresentationMode.EXPANDED_SIDE_SHEET,
                            )
                        },
                    )
                }
                if (onCollapse != null) {
                    MonoCompactChip(label = "—", onClick = onCollapse)
                }
                if (onDismiss != null) {
                    MonoCompactChip(label = "✕", onClick = onDismiss)
                }
            }

            HorizontalDivider(thickness = 1.dp, color = tokens.hairline)

            // AI Attribution Banner
            if (bubble.origin.actor == ActorKind.AI) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(tokens.recessed)
                        .padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    val agent = bubble.origin.creatorAgentId ?: "AI"
                    val reason = bubble.origin.reason?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                    Text(
                        text = "✦ Staged by $agent$reason",
                        color = tokens.primaryInk,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f),
                    )
                    if (onUndoAiStage != null) {
                        MonoCompactChip(label = "Undo", inverted = true, onClick = onUndoAiStage)
                    }
                }
                HorizontalDivider(thickness = 1.dp, color = tokens.hairline)
            }

            // Body
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val progress = spec?.progressFraction?.toFloat()?.coerceIn(0f, 1f)
                if (progress != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(12.dp)
                            .background(tokens.recessed, RoundedCornerShape(6.dp))
                            .border(1.dp, tokens.strongBorder, RoundedCornerShape(6.dp)),
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth(progress)
                                .height(12.dp)
                                .background(tokens.primaryInk, RoundedCornerShape(6.dp)),
                        )
                    }
                }

                val body = spec?.body ?: bubble.shortCaption
                if (!body.isNullOrBlank()) {
                    Text(
                        text = body,
                        color = tokens.primaryInk,
                        fontSize = 14.5.sp,
                        lineHeight = 21.sp,
                    )
                }

                val items = spec?.checklistItems.orEmpty()
                if (items.isNotEmpty()) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        items.forEach { item ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(
                                        if (item.checked) tokens.surface else tokens.ground,
                                        RoundedCornerShape(8.dp),
                                    )
                                    .border(1.dp, tokens.strongBorder, RoundedCornerShape(8.dp))
                                    .clickable(enabled = onChecklistToggled != null) {
                                        onChecklistToggled?.invoke(item.id, !item.checked)
                                    }
                                    .padding(horizontal = 10.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(20.dp)
                                        .background(
                                            if (item.checked) tokens.primaryInk else tokens.ground,
                                            RoundedCornerShape(4.dp),
                                        )
                                        .border(1.5.dp, tokens.strongBorder, RoundedCornerShape(4.dp)),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    if (item.checked) {
                                        Text(
                                            text = "✓",
                                            color = tokens.ground,
                                            fontSize = 12.sp,
                                            fontWeight = FontWeight.Bold,
                                        )
                                    }
                                }
                                Text(
                                    text = item.text,
                                    color = if (item.checked) tokens.tertiaryInk else tokens.primaryInk,
                                    fontSize = 14.sp,
                                    textDecoration = if (item.checked) TextDecoration.LineThrough else TextDecoration.None,
                                )
                            }
                        }
                    }
                }

                val actions = spec?.actions.orEmpty()
                if (actions.isNotEmpty() && onActionTriggered != null) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                    ) {
                        actions.forEach { action ->
                            MonoCompactChip(
                                label = action.label,
                                inverted = action.style == MicroToolActionStyle.PRIMARY_INK,
                                onClick = { onActionTriggered(action.id) },
                            )
                        }
                    }
                }
            }
        }
    }
}
