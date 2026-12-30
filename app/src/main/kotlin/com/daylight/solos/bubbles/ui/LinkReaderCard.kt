package com.daylight.solos.bubbles.ui

import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.webkit.WebView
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
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.model.AnchorEdge
import com.daylight.solos.bubbles.core.model.BubbleState
import com.daylight.solos.bubbles.core.model.LinkLoadState
import com.daylight.solos.bubbles.core.model.PinPolicy
import com.daylight.solos.bubbles.core.model.PresentationMode

/**
 * Decoupled UI article content for Flynx-style Monochrome Reader Mode.
 * `@controlplane-dev` maps `LinkPreloadPool`'s extracted article into this immutable model.
 */
data class LinkArticleContent(
    val title: String,
    val byline: String? = null,
    val domain: String,
    val finalUrl: String,
    val paragraphs: List<String> = emptyList(),
    val readingTimeMin: Int? = null,
    val loadState: LinkLoadState = LinkLoadState.READY,
    val loadProgress: Int? = null,
    val errorMessage: String? = null,
)

/**
 * Callback interface for both `LinkReaderOverlay` and `LinkReaderCard`.
 */
interface LinkReaderListener {
    fun onToggleReaderMode(bubbleId: String, readerMode: Boolean) {}
    fun onTogglePresentation(bubbleId: String, nextMode: PresentationMode) {}
    fun onOpenExternalBrowser(bubbleId: String, url: String) {}
    fun onTogglePin(bubbleId: String, nextPolicy: PinPolicy) {}
    fun onCollapseToRail(bubbleId: String) {}
    fun onDismiss(bubbleId: String) {}
    fun onUndoAiStage(bubbleId: String) {}
    fun onAttachWebView(bubbleId: String): WebView? = null
    fun onDetachWebView(bubbleId: String, webView: WebView) {}
}

/**
 * Flynx-style Monochrome Floating Card / 4:3 Side Sheet overlay (`TYPE_APPLICATION_OVERLAY`)
 * for `BubbleKind.LINK` bubbles on Daylight DC-1 LivePaper.
 *
 * - Defaults to calm Sol:OS Monochrome Reader Mode (`--os-0` paper, `--os-900` readable typography).
 * - One-tap toggles for Reader <-> Full WebView (mounts preloaded `WebView`), Floating <-> Side Sheet,
 *   Open in External Browser, Pin/Unpin, Collapse to Rail, and Dismiss.
 * - Shows AI attribution banner (`Staged by [Agent] · [reason]` + Undo) when `origin.actor == AI`.
 */
class LinkReaderOverlay(
    private val context: Context,
    listener: LinkReaderListener? = null,
) {
    private val windowManager: WindowManager? = context.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var listener: LinkReaderListener? = listener

    private var rootFrame: FrameLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var isShowing: Boolean = false
    private var currentBubble: BubbleState? = null
    private var currentArticle: LinkArticleContent? = null
    private var attachedWebView: WebView? = null
    private var webViewContainer: FrameLayout? = null
    private var readerScrollView: ScrollView? = null
    private var highContrast: Boolean = false

    fun setListener(newListener: LinkReaderListener?) {
        this.listener = newListener
    }

    fun setHighContrast(enabled: Boolean) {
        if (highContrast == enabled) return
        highContrast = enabled
        currentBubble?.let { show(it, currentArticle) }
    }

    fun isShowing(): Boolean = isShowing

    fun currentBubbleId(): String? = currentBubble?.id

    fun show(bubble: BubbleState, article: LinkArticleContent? = null) {
        currentBubble = bubble
        currentArticle = article
        runOnMain {
            val wm = windowManager ?: return@runOnMain
            detachCurrentWebView()

            val presentation = when (bubble.presentation) {
                PresentationMode.EXPANDED_SIDE_SHEET -> PresentationMode.EXPANDED_SIDE_SHEET
                else -> PresentationMode.EXPANDED_FLOATING
            }
            val readerMode = bubble.target.link?.readerMode != false
            val params = buildCardLayoutParams(bubble, presentation, focusable = !readerMode)
            val contentView = buildOverlayView(bubble, article, presentation, readerMode)

            if (isShowing && rootFrame != null) {
                val host = rootFrame!!
                host.removeAllViews()
                host.addView(contentView)
                layoutParams = params
                try {
                    wm.updateViewLayout(host, params)
                } catch (_: Exception) {
                    // Fallback re-add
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

    fun updateArticle(bubble: BubbleState, article: LinkArticleContent) {
        if (isShowing && currentBubble?.id == bubble.id) {
            show(bubble, article)
        }
    }

    fun hide() {
        runOnMain {
            detachCurrentWebView()
            val host = rootFrame
            if (isShowing && host != null) {
                safeRemoveView(host)
            }
            isShowing = false
            currentBubble = null
            currentArticle = null
        }
    }

    fun destroy() {
        hide()
        runOnMain {
            rootFrame = null
            layoutParams = null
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
        val usableH = (screenH - topInset - bottomInset).coerceAtLeast(SolPalette.dpToPxInt(context, 320f))

        val widthPx: Int
        val heightPx: Int
        val gravity: Int
        val offsetX: Int
        val offsetY: Int

        if (presentation == PresentationMode.EXPANDED_SIDE_SHEET) {
            // Ideal 4:3 split side sheet (~47% width, full usable height)
            widthPx = (screenW * 0.47f).toInt().coerceIn(
                SolPalette.dpToPxInt(context, 300f),
                (screenW - SolPalette.dpToPxInt(context, 64f)).coerceAtLeast(300),
            )
            heightPx = usableH
            val isLeft = bubble.geometry.anchorEdge == AnchorEdge.LEFT
            gravity = Gravity.TOP or if (isLeft) Gravity.START else Gravity.END
            offsetX = SolPalette.dpToPxInt(context, 64f) // Clear of the docked rail
            offsetY = topInset
        } else {
            val desiredW = SolPalette.dpToPxInt(context, bubble.geometry.widthDp.toFloat().coerceAtLeast(360f))
            val desiredH = SolPalette.dpToPxInt(context, bubble.geometry.heightDp.toFloat().coerceAtLeast(460f))
            widthPx = desiredW.coerceAtMost((screenW * 0.78f).toInt()).coerceAtMost(screenW - edgeMargin * 2)
            heightPx = desiredH.coerceAtMost((usableH * 0.78f).toInt())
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
            title = "SolOsLinkReaderCard:${bubble.id}"
        }
    }

    private fun buildOverlayView(
        bubble: BubbleState,
        article: LinkArticleContent?,
        presentation: PresentationMode,
        readerMode: Boolean,
    ): View {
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

        // 1) Top Action Header Bar (min 48dp touch targets)
        val header = buildHeaderBar(bubble, presentation, readerMode)
        card.addView(header)
        card.addView(createHairlineDivider())

        // 2) AI Attribution Banner (when origin.actor == AI)
        if (bubble.origin.actor == ActorKind.AI) {
            card.addView(buildAiAttributionBanner(bubble))
            card.addView(createHairlineDivider())
        }

        // 3) Body Container (Monochrome Reader Mode OR Preloaded WebView)
        val bodyHost = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }

        val readerView = buildReaderModeView(bubble, article)
        readerScrollView = readerView
        bodyHost.addView(readerView)

        val webContainer = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            visibility = View.GONE
        }
        webViewContainer = webContainer
        bodyHost.addView(webContainer)

        if (!readerMode) {
            val webView = listener?.onAttachWebView(bubble.id)
            if (webView != null) {
                (webView.parent as? ViewGroup)?.removeView(webView)
                webContainer.addView(
                    webView,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT,
                    ),
                )
                attachedWebView = webView
                readerView.visibility = View.GONE
                webContainer.visibility = View.VISIBLE
            }
        }

        card.addView(bodyHost)
        return card
    }

    private fun buildHeaderBar(
        bubble: BubbleState,
        presentation: PresentationMode,
        readerMode: Boolean,
    ): LinearLayout {
        val bar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(SolPalette.IntColors.OS_50)
            setPadding(
                SolPalette.dpToPxInt(context, 10f),
                SolPalette.dpToPxInt(context, 4f),
                SolPalette.dpToPxInt(context, 8f),
                SolPalette.dpToPxInt(context, 4f),
            )
            minimumHeight = SolPalette.dpToPxInt(context, 52f)
        }

        val domainLabel = TextView(context).apply {
            text = bubble.target.link?.domain ?: extractDomainFromUrl(bubble.target.link?.url) ?: bubble.label
            setTextColor(SolPalette.IntColors.OS_900)
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = SolPalette.dpToPxInt(context, 6f)
            }
        }
        bar.addView(domainLabel)

        // Reader / Web toggle
        bar.addView(
            createHeaderActionButton(
                label = if (readerMode) "Web" else "Reader",
                contentDesc = if (readerMode) "Switch to Full WebView" else "Switch to Monochrome Reader Mode",
                inverted = !readerMode,
            ) {
                listener?.onToggleReaderMode(bubble.id, !readerMode)
            },
        )

        // Float / Side Sheet toggle
        val nextPres = if (presentation == PresentationMode.EXPANDED_SIDE_SHEET) {
            PresentationMode.EXPANDED_FLOATING
        } else {
            PresentationMode.EXPANDED_SIDE_SHEET
        }
        bar.addView(
            createHeaderActionButton(
                label = if (presentation == PresentationMode.EXPANDED_SIDE_SHEET) "Float" else "Side",
                contentDesc = "Toggle Floating Card and 4:3 Side Sheet",
            ) {
                listener?.onTogglePresentation(bubble.id, nextPres)
            },
        )

        // External Browser
        bar.addView(
            createHeaderActionButton(
                label = "↗",
                contentDesc = "Open in External Browser",
            ) {
                val url = bubble.target.link?.finalUrl ?: bubble.target.link?.url.orEmpty()
                if (url.isNotBlank()) {
                    listener?.onOpenExternalBrowser(bubble.id, url)
                }
            },
        )

        // Pin / Unpin
        val isPinned = bubble.pinPolicy != PinPolicy.EPHEMERAL
        bar.addView(
            createHeaderActionButton(
                label = if (isPinned) "Pinned" else "Pin",
                contentDesc = if (isPinned) "Unpin bubble" else "Pin bubble",
                inverted = isPinned,
            ) {
                val nextPolicy = if (isPinned) PinPolicy.EPHEMERAL else PinPolicy.SESSION_PINNED
                listener?.onTogglePin(bubble.id, nextPolicy)
            },
        )

        // Collapse to Rail
        bar.addView(
            createHeaderActionButton(
                label = "—",
                contentDesc = "Collapse to Bubble Rail",
            ) {
                listener?.onCollapseToRail(bubble.id)
            },
        )

        // Dismiss
        bar.addView(
            createHeaderActionButton(
                label = "✕",
                contentDesc = "Dismiss Link Bubble",
            ) {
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

            val label = TextView(context).apply {
                text = "✦ $bannerText"
                setTextColor(SolPalette.IntColors.OS_800)
                textSize = 12f
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = SolPalette.dpToPxInt(context, 8f)
                }
            }
            addView(label)

            val undoBtn = createHeaderActionButton(
                label = "Undo",
                contentDesc = "Undo AI-staged link bubble",
                inverted = true,
            ) {
                listener?.onUndoAiStage(bubble.id)
            }
            addView(undoBtn)
        }
    }

    private fun buildReaderModeView(bubble: BubbleState, article: LinkArticleContent?): ScrollView {
        val link = bubble.target.link
        val title = article?.title?.takeIf { it.isNotBlank() }
            ?: link?.title?.takeIf { it.isNotBlank() }
            ?: bubble.label
        val domain = article?.domain?.takeIf { it.isNotBlank() }
            ?: link?.domain
            ?: extractDomainFromUrl(link?.url)
            ?: ""
        val byline = article?.byline?.takeIf { it.isNotBlank() }
        val readingMin = article?.readingTimeMin ?: link?.readingTimeMin
        val loadState = article?.loadState ?: link?.loadState ?: LinkLoadState.READY
        val progress = article?.loadProgress ?: link?.loadProgress

        val scroll = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            setBackgroundColor(SolPalette.IntColors.OS_0)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }

        val content = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            val padH = SolPalette.dpToPxInt(context, 22f)
            val padV = SolPalette.dpToPxInt(context, 18f)
            setPadding(padH, padV, padH, padV + SolPalette.dpToPxInt(context, 16f))
        }

        // Article Title
        content.addView(
            TextView(context).apply {
                text = title
                setTextColor(SolPalette.IntColors.OS_1000)
                textSize = 21f
                typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
                setLineSpacing(SolPalette.dpToPx(context, 4f), 1.15f)
            },
        )

        // Meta line: domain · byline · reading time
        val metaParts = buildList {
            if (domain.isNotBlank()) add(domain)
            if (byline != null) add(byline)
            if (readingMin != null && readingMin > 0) add("$readingMin min read")
            add("Reader")
        }
        content.addView(
            TextView(context).apply {
                text = metaParts.joinToString(" · ")
                setTextColor(SolPalette.IntColors.OS_400)
                textSize = 12.5f
                typeface = Typeface.MONOSPACE
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = SolPalette.dpToPxInt(context, 6f)
                    bottomMargin = SolPalette.dpToPxInt(context, 14f)
                }
            },
        )

        content.addView(createHairlineDivider())

        when (loadState) {
            LinkLoadState.QUEUED, LinkLoadState.LOADING -> {
                val loadingBox = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(
                        SolPalette.dpToPxInt(context, 16f),
                        SolPalette.dpToPxInt(context, 18f),
                        SolPalette.dpToPxInt(context, 16f),
                        SolPalette.dpToPxInt(context, 18f),
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        topMargin = SolPalette.dpToPxInt(context, 16f)
                    }
                    background = SolPalette.createDiagonalHatchDrawable(
                        backgroundColor = SolPalette.IntColors.OS_50,
                        stripeColor = SolPalette.IntColors.OS_200,
                        stripeWidthPx = SolPalette.dpToPx(context, 1f),
                        stripeSpacingPx = SolPalette.dpToPx(context, 9f),
                        cornerRadiusPx = SolPalette.dpToPx(context, 10f),
                        borderColor = SolPalette.IntColors.OS_900,
                        borderWidthPx = SolPalette.dpToPx(context, 1.25f),
                    )
                }
                val pct = progress?.let { " ($it%)" }.orEmpty()
                loadingBox.addView(
                    TextView(context).apply {
                        text = if (loadState == LinkLoadState.QUEUED) {
                            "Queued for calm monochrome preload…"
                        } else {
                            "Extracting clean monochrome article$pct…"
                        }
                        setTextColor(SolPalette.IntColors.OS_900)
                        textSize = 14f
                        typeface = Typeface.MONOSPACE
                    },
                )
                content.addView(loadingBox)
            }
            LinkLoadState.ERROR -> {
                val errBox = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(
                        SolPalette.dpToPxInt(context, 14f),
                        SolPalette.dpToPxInt(context, 14f),
                        SolPalette.dpToPxInt(context, 14f),
                        SolPalette.dpToPxInt(context, 14f),
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        topMargin = SolPalette.dpToPxInt(context, 16f)
                    }
                    background = SolPalette.createBorderedCardDrawable(
                        fillColor = SolPalette.IntColors.OS_50,
                        borderColor = SolPalette.IntColors.OS_1000,
                        borderWidthPx = SolPalette.dpToPx(context, 1.5f),
                        cornerRadiusPx = SolPalette.dpToPx(context, 10f),
                    )
                }
                errBox.addView(
                    TextView(context).apply {
                        text = article?.errorMessage ?: "Unable to extract Reader Mode for this page. Switch to Full WebView or open in your external browser."
                        setTextColor(SolPalette.IntColors.OS_900)
                        textSize = 14.5f
                    },
                )
                content.addView(errBox)
            }
            LinkLoadState.READY, LinkLoadState.HIBERNATED -> {
                val paragraphs = article?.paragraphs?.filter { it.isNotBlank() }.orEmpty()
                if (paragraphs.isEmpty()) {
                    content.addView(
                        TextView(context).apply {
                            text = link?.url?.let {
                                "Article ready at $it. Tap \"Web\" in the header to view the preloaded full page, or wait for extracted text."
                            } ?: "No article content extracted yet."
                            setTextColor(SolPalette.IntColors.OS_400)
                            textSize = 15.5f
                            typeface = Typeface.SERIF
                            setLineSpacing(SolPalette.dpToPx(context, 5f), 1.35f)
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ).apply {
                                topMargin = SolPalette.dpToPxInt(context, 14f)
                            }
                        },
                    )
                } else {
                    for (para in paragraphs) {
                        content.addView(
                            TextView(context).apply {
                                text = para
                                setTextColor(SolPalette.IntColors.OS_900)
                                textSize = 16.5f
                                typeface = Typeface.SERIF
                                setLineSpacing(SolPalette.dpToPx(context, 5f), 1.38f)
                                setTextIsSelectable(true)
                                layoutParams = LinearLayout.LayoutParams(
                                    LinearLayout.LayoutParams.MATCH_PARENT,
                                    LinearLayout.LayoutParams.WRAP_CONTENT,
                                ).apply {
                                    topMargin = SolPalette.dpToPxInt(context, 14f)
                                }
                            },
                        )
                    }
                }
            }
        }

        scroll.addView(content)
        return scroll
    }

    private fun createHeaderActionButton(
        label: String,
        contentDesc: String,
        inverted: Boolean = false,
        onClick: () -> Unit,
    ): TextView {
        val minW = SolPalette.dpToPxInt(context, 40f)
        val minH = SolPalette.dpToPxInt(context, 40f)
        return TextView(context).apply {
            text = label
            contentDescription = contentDesc
            gravity = Gravity.CENTER
            textSize = 12f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(if (inverted) SolPalette.IntColors.OS_0 else SolPalette.IntColors.OS_900)
            minimumWidth = minW
            minimumHeight = minH
            val padH = SolPalette.dpToPxInt(context, 8f)
            setPadding(padH, 0, padH, 0)
            background = SolPalette.createBorderedCardDrawable(
                fillColor = if (inverted) SolPalette.IntColors.OS_900 else SolPalette.IntColors.OS_0,
                borderColor = SolPalette.IntColors.OS_900,
                borderWidthPx = SolPalette.dpToPx(context, 1.25f),
                cornerRadiusPx = SolPalette.dpToPx(context, 8f),
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                minH,
            ).apply {
                marginStart = SolPalette.dpToPxInt(context, 4f)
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

    private fun detachCurrentWebView() {
        val wv = attachedWebView ?: return
        val bubbleId = currentBubble?.id
        (wv.parent as? ViewGroup)?.removeView(wv)
        if (bubbleId != null) {
            listener?.onDetachWebView(bubbleId, wv)
        }
        attachedWebView = null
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

    private fun extractDomainFromUrl(url: String?): String? {
        if (url.isNullOrBlank()) return null
        return url.substringAfter("://", url)
            .substringBefore('/')
            .substringBefore('?')
            .removePrefix("www.")
            .takeIf { it.isNotBlank() }
    }

    private fun runOnMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            mainHandler.post(block)
        }
    }
}

/**
 * Calm Sol:OS Monochrome Reader Mode Composable card for Flynx-style Link Bubbles
 * (usable inside previews, embedded panes, or Settings demos).
 * Preserves the original 2-arg call signature `LinkReaderCard(bubble, modifier)`.
 */
@Composable
fun LinkReaderCard(
    bubble: BubbleState,
    modifier: Modifier = Modifier,
    article: LinkArticleContent? = null,
    onToggleReaderMode: ((Boolean) -> Unit)? = null,
    onTogglePresentation: ((PresentationMode) -> Unit)? = null,
    onOpenExternalBrowser: ((String) -> Unit)? = null,
    onTogglePin: ((PinPolicy) -> Unit)? = null,
    onCollapse: (() -> Unit)? = null,
    onDismiss: (() -> Unit)? = null,
    onUndoAiStage: (() -> Unit)? = null,
) {
    val tokens = LocalSolTokens.current
    val link = bubble.target.link
    val isReaderMode = link?.readerMode != false
    val isSideSheet = bubble.presentation == PresentationMode.EXPANDED_SIDE_SHEET
    val isPinned = bubble.pinPolicy != PinPolicy.EPHEMERAL

    Surface(
        modifier = modifier,
        shape = RoundedCornerShape(12.dp),
        color = tokens.ground,
        border = BorderStroke(tokens.borderWidthDp.dp, tokens.strongBorder),
        shadowElevation = 0.dp,
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            // Header bar
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(tokens.surface)
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = article?.domain ?: link?.domain ?: link?.url.orEmpty(),
                    color = tokens.primaryInk,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                if (onToggleReaderMode != null) {
                    MonoCompactChip(
                        label = if (isReaderMode) "Web" else "Reader",
                        inverted = !isReaderMode,
                        onClick = { onToggleReaderMode(!isReaderMode) },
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
                if (onOpenExternalBrowser != null && !link?.url.isNullOrBlank()) {
                    MonoCompactChip(
                        label = "↗",
                        onClick = { onOpenExternalBrowser(link.finalUrl ?: link.url) },
                    )
                }
                if (onTogglePin != null) {
                    MonoCompactChip(
                        label = if (isPinned) "Pinned" else "Pin",
                        inverted = isPinned,
                        onClick = {
                            onTogglePin(if (isPinned) PinPolicy.EPHEMERAL else PinPolicy.SESSION_PINNED)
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
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    val agent = bubble.origin.creatorAgentId ?: "AI"
                    val reason = bubble.origin.reason?.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                    Text(
                        text = "✦ Staged by $agent$reason",
                        color = tokens.primaryInk,
                        fontSize = 12.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (onUndoAiStage != null) {
                        MonoCompactChip(label = "Undo", inverted = true, onClick = onUndoAiStage)
                    }
                }
                HorizontalDivider(thickness = 1.dp, color = tokens.hairline)
            }

            // Reader content
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(max = 380.dp)
                    .verticalScroll(rememberScrollState())
                    .padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = article?.title ?: link?.title ?: bubble.label,
                    color = tokens.maxInk,
                    fontFamily = FontFamily.Serif,
                    fontSize = 20.sp,
                    fontWeight = FontWeight.Bold,
                    lineHeight = 26.sp,
                )
                val modeLabel = if (isReaderMode) "Reader" else "Web"
                val minLabel = (article?.readingTimeMin ?: link?.readingTimeMin)?.let { " · ${it}m read" }.orEmpty()
                val byline = article?.byline?.let { " · $it" }.orEmpty()
                Text(
                    text = "$modeLabel$minLabel$byline",
                    color = tokens.secondaryInk,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                )
                val paragraphs = article?.paragraphs.orEmpty()
                if (paragraphs.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    paragraphs.forEach { para ->
                        Text(
                            text = para,
                            color = tokens.primaryInk,
                            fontFamily = FontFamily.Serif,
                            fontSize = 15.5.sp,
                            lineHeight = 24.sp,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun MonoCompactChip(
    label: String,
    onClick: () -> Unit,
    inverted: Boolean = false,
) {
    val tokens = LocalSolTokens.current
    Box(
        modifier = Modifier
            .heightIn(min = 36.dp)
            .background(
                color = if (inverted) tokens.primaryInk else tokens.ground,
                shape = RoundedCornerShape(8.dp),
            )
            .border(
                width = 1.dp,
                color = tokens.strongBorder,
                shape = RoundedCornerShape(8.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (inverted) tokens.ground else tokens.primaryInk,
            fontFamily = FontFamily.Monospace,
            fontSize = 11.5.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}
