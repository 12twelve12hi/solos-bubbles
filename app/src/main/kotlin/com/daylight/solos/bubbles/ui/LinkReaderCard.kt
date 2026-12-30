package com.daylight.solos.bubbles.ui

import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.PixelFormat
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.webkit.WebView
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.model.AnchorEdge
import com.daylight.solos.bubbles.core.model.BubbleState
import com.daylight.solos.bubbles.core.model.LinkLoadState
import com.daylight.solos.bubbles.core.model.PinPolicy
import com.daylight.solos.bubbles.core.model.PresentationMode
import kotlin.math.abs

/**
 * Semantic block type for structured Monochrome Reader extraction.
 */
enum class ReaderBlockType {
    HEADING,
    PARAGRAPH,
    QUOTE,
    CODE,
    LIST_ITEM,
}

/**
 * Typed article block rendered natively in `LinkReaderOverlay`.
 */
data class ReaderBlock(
    val type: ReaderBlockType,
    val text: String,
    val level: Int = 2,
)

/**
 * Decoupled UI article content for Flynx-style Monochrome Reader Mode.
 * `BubblesControlPlaneService` maps `LinkPreloadPool`'s extracted article into this immutable model.
 */
data class LinkArticleContent(
    val title: String,
    val byline: String? = null,
    val domain: String,
    val finalUrl: String,
    val paragraphs: List<String> = emptyList(),
    val blocks: List<ReaderBlock> = emptyList(),
    val readingTimeMin: Int? = null,
    val loadState: LinkLoadState = LinkLoadState.READY,
    val loadProgress: Int? = null,
    val errorMessage: String? = null,
    val isPartial: Boolean = false,
    val queuePosition: Int? = null,
    val queueTotal: Int? = null,
)

/**
 * Callback interface for `LinkReaderOverlay`.
 * `onOpenExternalBrowser` returns `true` ONLY if an external browser actually opened;
 * returning `false` keeps the Reader Card open with a calm inline notice + Copy Link action.
 */
interface LinkReaderListener {
    fun onToggleReaderMode(bubbleId: String, readerMode: Boolean) {}
    fun onTogglePresentation(bubbleId: String, nextMode: PresentationMode) {}
    fun onOpenExternalBrowser(bubbleId: String, url: String): Boolean = false
    fun onRetryLoad(bubbleId: String) {}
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
 * Refactored features:
 * - Non-destructive keyed updates (`renderedBubbleId`): updates ONLY changed title/meta/status/body
 *   in place, preserving `ScrollView` scroll position and mounted `WebView` across workspace emissions.
 * - Crisp `17sp` serif / `26sp` line-height typography with structured blocks (headings, quotes, code,
 *   lists, paragraphs) and clean publication-suffix stripping.
 * - Adaptive `56dp` header with `>=48dp` touch targets, `⋯` overflow menu (so titles/domains never clip),
 *   and a clean drag handle for repositioning Floating Cards.
 * - Keeps card open with a calm inline notice + Copy Link action when `onOpenExternalBrowser` returns `false`.
 * - Hardware-keyboard focusable (`<Esc>` collapses, Tab/Shift+Tab with `2dp` `--os-1000` focus rings).
 */
class LinkReaderOverlay(
    private val context: Context,
    listener: LinkReaderListener? = null,
) {
    private val windowManager: WindowManager? = context.getSystemService(WindowManager::class.java)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val touchSlopPx: Int = ViewConfiguration.get(context).scaledTouchSlop

    @Volatile
    private var listener: LinkReaderListener? = listener

    private var rootFrame: FrameLayout? = null
    private var cardLayout: MonochromeBorderedCardLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var isShowing: Boolean = false

    private var renderedBubbleId: String? = null
    private var currentBubble: BubbleState? = null
    private var currentArticle: LinkArticleContent? = null
    private var currentPresentation: PresentationMode = PresentationMode.EXPANDED_FLOATING
    private var currentReaderMode: Boolean = true
    private var highContrast: Boolean = false
    private var sideSheetWidthFraction: Float = 0.45f
    private var overflowMenuVisible: Boolean = false

    // Preserved per-bubble scroll Y and user-dragged floating position
    private val scrollYByBubble = mutableMapOf<String, Int>()
    private var customFloatingX: Int? = null
    private var customFloatingY: Int? = null

    // Retained view references for non-destructive in-place updates
    private var headerBar: LinearLayout? = null
    private var dragGripView: View? = null
    private var headerTitleView: TextView? = null
    private var headerMetaView: TextView? = null
    private var collapseBtn: TextView? = null
    private var moreBtn: TextView? = null
    private var dismissBtn: TextView? = null
    private var headerDivider: View? = null

    private var overflowMenuPanel: LinearLayout? = null
    private var menuReaderToggleItem: TextView? = null
    private var menuPresentationItem: TextView? = null
    private var menuPinItem: TextView? = null
    private var menuExternalItem: TextView? = null
    private var menuCopyItem: TextView? = null
    private var menuWidthItem: TextView? = null

    private var aiBannerRow: LinearLayout? = null
    private var aiBannerLabel: TextView? = null
    private var aiBannerUndoBtn: TextView? = null
    private var aiBannerDivider: View? = null

    private var inlineNoticeRow: LinearLayout? = null
    private var inlineNoticeText: TextView? = null
    private var inlineNoticeCopyBtn: TextView? = null
    private var inlineNoticeDivider: View? = null

    private var readerScrollView: ScrollView? = null
    private var readerContentLayout: LinearLayout? = null
    private var articleTitleView: TextView? = null
    private var articleMetaView: TextView? = null
    private var articleDividerView: View? = null
    private var articleBodyContainer: LinearLayout? = null

    private var webViewContainer: FrameLayout? = null
    private var attachedWebView: WebView? = null

    private var lastBodySignature: String? = null
    private var lastBodyNarrow: Boolean? = null
    private var lastLayoutKey: String? = null

    fun setListener(newListener: LinkReaderListener?) {
        this.listener = newListener
    }

    fun setHighContrast(enabled: Boolean) {
        if (highContrast == enabled) return
        highContrast = enabled
        runOnMain {
            if (isShowing && cardLayout != null) {
                applyThemeStyling()
                lastBodySignature = null
                currentBubble?.let { updateInPlace(it, currentArticle) }
            }
        }
    }

    fun isShowing(): Boolean = isShowing

    fun currentBubbleId(): String? = currentBubble?.id

    fun show(bubble: BubbleState, article: LinkArticleContent? = null) {
        runOnMain {
            val wm = windowManager ?: return@runOnMain
            val isSameBubble = isShowing && renderedBubbleId == bubble.id && rootFrame != null && cardLayout != null

            if (isSameBubble) {
                currentBubble = bubble
                if (article != null) {
                    currentArticle = article
                }
                updateInPlace(bubble, currentArticle)
                return@runOnMain
            }

            // Switching to a new bubble: save previous scroll Y & detach old WebView
            renderedBubbleId?.let { prevId ->
                readerScrollView?.let { scrollYByBubble[prevId] = it.scrollY }
            }
            detachCurrentWebView()

            currentBubble = bubble
            currentArticle = article
            renderedBubbleId = bubble.id
            overflowMenuVisible = false
            lastBodySignature = null

            val presentation = resolvePresentation(bubble.presentation)
            val readerMode = bubble.target.link?.readerMode != false
            currentPresentation = presentation
            currentReaderMode = readerMode

            val params = buildCardLayoutParams(bubble, presentation)
            val host = ensureHostAndHierarchyCreated()
            layoutParams = params
            lastLayoutKey = computeLayoutKey(bubble, presentation)

            updateInPlace(bubble, article)

            // Restore scroll position for this bubble after layout
            val savedY = scrollYByBubble[bubble.id] ?: 0
            readerScrollView?.post { readerScrollView?.scrollTo(0, savedY) }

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

    fun updateArticle(bubble: BubbleState, article: LinkArticleContent) {
        runOnMain {
            if (isShowing && renderedBubbleId == bubble.id) {
                currentBubble = bubble
                currentArticle = article
                updateInPlace(bubble, article)
            }
        }
    }

    fun hide() {
        runOnMain {
            renderedBubbleId?.let { prevId ->
                readerScrollView?.let { scrollYByBubble[prevId] = it.scrollY }
            }
            detachCurrentWebView()
            val host = rootFrame
            if (isShowing && host != null) {
                safeRemoveView(host)
            }
            isShowing = false
            renderedBubbleId = null
            currentBubble = null
            currentArticle = null
            overflowMenuVisible = false
            lastBodySignature = null
            lastLayoutKey = null
        }
    }

    fun destroy() {
        hide()
        runOnMain {
            rootFrame = null
            cardLayout = null
            layoutParams = null
            scrollYByBubble.clear()
        }
    }

    private fun resolvePresentation(mode: PresentationMode): PresentationMode = when (mode) {
        PresentationMode.EXPANDED_SIDE_SHEET -> PresentationMode.EXPANDED_SIDE_SHEET
        else -> PresentationMode.EXPANDED_FLOATING
    }

    private fun computeLayoutKey(bubble: BubbleState, presentation: PresentationMode): String =
        "${presentation.name}:${bubble.geometry.anchorEdge.name}:${bubble.geometry.widthDp}:${bubble.geometry.heightDp}:$sideSheetWidthFraction"

    private fun updateInPlace(bubble: BubbleState, article: LinkArticleContent?) {
        val presentation = resolvePresentation(bubble.presentation)
        val readerMode = bubble.target.link?.readerMode != false
        val layoutKey = computeLayoutKey(bubble, presentation)

        // Update WindowManager params ONLY if presentation/geometry actually changed
        if (layoutKey != lastLayoutKey && isShowing && rootFrame != null) {
            val savedY = readerScrollView?.scrollY ?: 0
            scrollYByBubble[bubble.id] = savedY
            currentPresentation = presentation
            val newParams = buildCardLayoutParams(bubble, presentation)
            layoutParams = newParams
            lastLayoutKey = layoutKey
            try {
                windowManager?.updateViewLayout(rootFrame, newParams)
            } catch (_: Exception) {
                // Ignored
            }
            readerScrollView?.post { readerScrollView?.scrollTo(0, savedY) }
        } else {
            currentPresentation = presentation
        }

        // Update header in place (never clips domain/title)
        val link = bubble.target.link
        val cleanTitle = cleanArticleTitle(
            article?.title?.takeIf { it.isNotBlank() }
                ?: link?.title?.takeIf { it.isNotBlank() }
                ?: bubble.label,
        )
        val domain = article?.domain?.takeIf { it.isNotBlank() }
            ?: link?.domain
            ?: extractDomainFromUrl(link?.finalUrl ?: link?.url)
            ?: ""
        val readingMin = article?.readingTimeMin ?: link?.readingTimeMin

        headerTitleView?.text = cleanTitle
        val headerMetaParts = buildList {
            if (domain.isNotBlank()) add(domain)
            if (readingMin != null && readingMin > 0) add("$readingMin min")
            if (article?.queuePosition != null && article.queueTotal != null && article.queueTotal > 1) {
                add("${article.queuePosition} of ${article.queueTotal}")
            }
            if (!readerMode) add("Web")
        }
        headerMetaView?.apply {
            val textStr = headerMetaParts.joinToString(" · ")
            text = textStr
            visibility = if (textStr.isNotEmpty()) View.VISIBLE else View.GONE
        }
        dragGripView?.visibility = if (presentation == PresentationMode.EXPANDED_FLOATING) View.VISIBLE else View.GONE

        // Update overflow menu labels in place
        val isPinned = bubble.pinPolicy != PinPolicy.EPHEMERAL
        menuReaderToggleItem?.text = if (readerMode) "Switch to Full WebView" else "Switch to Reader Mode"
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

        // Update AI Attribution Banner in place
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

        // Handle Reader <-> WebView mode without unnecessary detach/reattach
        if (currentReaderMode != readerMode || (!readerMode && attachedWebView == null)) {
            currentReaderMode = readerMode
            if (readerMode) {
                detachCurrentWebView()
                webViewContainer?.visibility = View.GONE
                readerScrollView?.visibility = View.VISIBLE
            } else {
                val webView = attachedWebView ?: listener?.onAttachWebView(bubble.id)
                if (webView != null) {
                    if (webView.parent !== webViewContainer) {
                        (webView.parent as? ViewGroup)?.removeView(webView)
                        webViewContainer?.removeAllViews()
                        webViewContainer?.addView(
                            webView,
                            FrameLayout.LayoutParams(
                                FrameLayout.LayoutParams.MATCH_PARENT,
                                FrameLayout.LayoutParams.MATCH_PARENT,
                            ),
                        )
                    }
                    attachedWebView = webView
                    readerScrollView?.visibility = View.GONE
                    webViewContainer?.visibility = View.VISIBLE
                } else {
                    readerScrollView?.visibility = View.VISIBLE
                    webViewContainer?.visibility = View.GONE
                }
            }
        }

        // Update Reader Mode article content ONLY when content/loadState/width actually changed
        if (readerMode) {
            updateReaderBodyInPlace(bubble, article, cleanTitle, domain, readingMin, presentation)
        }
    }

    private fun updateReaderBodyInPlace(
        bubble: BubbleState,
        article: LinkArticleContent?,
        cleanTitle: String,
        domain: String,
        readingMin: Int?,
        presentation: PresentationMode,
    ) {
        val link = bubble.target.link
        val byline = article?.byline?.takeIf { it.isNotBlank() }
        val loadState = article?.loadState ?: link?.loadState ?: LinkLoadState.READY
        val progress = article?.loadProgress ?: link?.loadProgress
        val isNarrow = presentation == PresentationMode.EXPANDED_SIDE_SHEET

        val padH = SolPalette.dpToPxInt(context, if (isNarrow) 16f else 24f)
        val padV = SolPalette.dpToPxInt(context, 16f)
        if (lastBodyNarrow != isNarrow) {
            readerContentLayout?.setPadding(padH, padV, padH, padV + SolPalette.dpToPxInt(context, 16f))
            lastBodyNarrow = isNarrow
        }

        articleTitleView?.text = cleanTitle
        val metaParts = buildList {
            if (domain.isNotBlank()) add(domain)
            if (byline != null) add(byline)
            if (readingMin != null && readingMin > 0) add("$readingMin min read")
        }
        articleMetaView?.text = metaParts.joinToString(" · ")

        val blocks = resolveRenderBlocks(article)
        val signature = buildString {
            append(loadState.name).append('|')
            append(progress ?: -1).append('|')
            append(article?.errorMessage.orEmpty()).append('|')
            append(article?.isPartial ?: false).append('|')
            append(blocks.size).append('|')
            append(blocks.hashCode()).append('|')
            append(highContrast)
        }
        if (signature == lastBodySignature) {
            // Zero body rebuilds -> ScrollView scrollY is 100% untouched!
            return
        }
        lastBodySignature = signature

        val bodyBox = articleBodyContainer ?: return
        val savedScrollY = readerScrollView?.scrollY ?: 0
        bodyBox.removeAllViews()

        val primaryInk = if (highContrast) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_900
        val secondaryInk = if (highContrast) SolPalette.IntColors.OS_900 else SolPalette.IntColors.OS_400
        val borderColor = if (highContrast) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_900

        when (loadState) {
            LinkLoadState.QUEUED, LinkLoadState.LOADING -> {
                val loadingBox = LinearLayout(context).apply {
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
                        topMargin = SolPalette.dpToPxInt(context, 12f)
                    }
                    background = SolPalette.createBorderedCardDrawable(
                        fillColor = SolPalette.IntColors.OS_50,
                        borderColor = borderColor,
                        borderWidthPx = SolPalette.dpToPx(context, 1.25f),
                        cornerRadiusPx = SolPalette.dpToPx(context, 10f),
                    )
                }
                val pct = progress?.let { " ($it%)" }.orEmpty()
                loadingBox.addView(
                    TextView(context).apply {
                        text = if (loadState == LinkLoadState.QUEUED) {
                            "Queued for calm monochrome reading…"
                        } else {
                            "Extracting clean article$pct…"
                        }
                        setTextColor(primaryInk)
                        textSize = 14f
                        typeface = Typeface.MONOSPACE
                    },
                )
                // Clean 2dp monochrome progress bar
                val track = FrameLayout(context).apply {
                    setBackgroundColor(SolPalette.IntColors.OS_200)
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        SolPalette.dpToPxInt(context, 3f),
                    ).apply {
                        topMargin = SolPalette.dpToPxInt(context, 10f)
                    }
                }
                val pctFraction = ((progress ?: 20).coerceIn(8, 100)) / 100f
                val fill = View(context).apply {
                    setBackgroundColor(SolPalette.IntColors.OS_900)
                    layoutParams = FrameLayout.LayoutParams(
                        (SolPalette.dpToPxInt(context, 240f) * pctFraction).toInt().coerceAtLeast(16),
                        FrameLayout.LayoutParams.MATCH_PARENT,
                    )
                }
                track.addView(fill)
                loadingBox.addView(track)
                bodyBox.addView(loadingBox)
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
                        topMargin = SolPalette.dpToPxInt(context, 12f)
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
                        text = article?.errorMessage
                            ?: "Couldn't extract Reader Mode for this page. Retry, view the original page, or open in your browser."
                        setTextColor(primaryInk)
                        textSize = 15f
                        lineHeight = SolPalette.spToPx(context, 22f).toInt()
                    },
                )
                val actionsRow = LinearLayout(context).apply {
                    orientation = LinearLayout.HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply {
                        topMargin = SolPalette.dpToPxInt(context, 12f)
                    }
                }
                actionsRow.addView(
                    createInlineActionButton("Retry", inverted = true) {
                        currentBubble?.id?.let { listener?.onRetryLoad(it) }
                    },
                )
                actionsRow.addView(
                    createInlineActionButton("View original", inverted = false) {
                        currentBubble?.id?.let { listener?.onToggleReaderMode(it, false) }
                    },
                )
                errBox.addView(actionsRow)
                bodyBox.addView(errBox)
            }
            LinkLoadState.READY, LinkLoadState.HIBERNATED -> {
                if (blocks.isEmpty()) {
                    val emptyBox = LinearLayout(context).apply {
                        orientation = LinearLayout.VERTICAL
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            topMargin = SolPalette.dpToPxInt(context, 12f)
                        }
                    }
                    emptyBox.addView(
                        TextView(context).apply {
                            text = "Reader view isn't available for this page."
                            setTextColor(secondaryInk)
                            textSize = 16f
                            typeface = Typeface.SERIF
                            lineHeight = SolPalette.spToPx(context, 24f).toInt()
                        },
                    )
                    val actionsRow = LinearLayout(context).apply {
                        orientation = LinearLayout.HORIZONTAL
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.MATCH_PARENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                        ).apply {
                            topMargin = SolPalette.dpToPxInt(context, 12f)
                        }
                    }
                    actionsRow.addView(
                        createInlineActionButton("View original page", inverted = true) {
                            currentBubble?.id?.let { listener?.onToggleReaderMode(it, false) }
                        },
                    )
                    actionsRow.addView(
                        createInlineActionButton("Open in browser", inverted = false) {
                            triggerExternalBrowser()
                        },
                    )
                    emptyBox.addView(actionsRow)
                    bodyBox.addView(emptyBox)
                } else {
                    for (block in blocks) {
                        bodyBox.addView(buildReaderBlockView(block, primaryInk, secondaryInk))
                    }
                    if (article?.isPartial == true) {
                        val partialBar = LinearLayout(context).apply {
                            orientation = LinearLayout.HORIZONTAL
                            gravity = Gravity.CENTER_VERTICAL
                            setPadding(
                                SolPalette.dpToPxInt(context, 12f),
                                SolPalette.dpToPxInt(context, 8f),
                                SolPalette.dpToPxInt(context, 8f),
                                SolPalette.dpToPxInt(context, 8f),
                            )
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                LinearLayout.LayoutParams.WRAP_CONTENT,
                            ).apply {
                                topMargin = SolPalette.dpToPxInt(context, 14f)
                            }
                            background = SolPalette.createBorderedCardDrawable(
                                fillColor = SolPalette.IntColors.OS_50,
                                borderColor = borderColor,
                                borderWidthPx = SolPalette.dpToPx(context, 1f),
                                cornerRadiusPx = SolPalette.dpToPx(context, 8f),
                            )
                        }
                        partialBar.addView(
                            TextView(context).apply {
                                text = "Partial article"
                                setTextColor(secondaryInk)
                                textSize = 13f
                                typeface = Typeface.MONOSPACE
                                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                            },
                        )
                        partialBar.addView(
                            createInlineActionButton("Open original", inverted = false) {
                                currentBubble?.id?.let { listener?.onToggleReaderMode(it, false) }
                            },
                        )
                        bodyBox.addView(partialBar)
                    }
                }
            }
        }

        if (savedScrollY > 0) {
            readerScrollView?.post { readerScrollView?.scrollTo(0, savedScrollY) }
        }
    }

    private fun resolveRenderBlocks(article: LinkArticleContent?): List<ReaderBlock> {
        if (article == null) return emptyList()
        if (article.blocks.isNotEmpty()) {
            return article.blocks.filter { it.text.isNotBlank() }
        }
        return article.paragraphs
            .filter { it.isNotBlank() }
            .map { text ->
                val trimmed = text.trim()
                when {
                    trimmed.startsWith("## ") -> ReaderBlock(ReaderBlockType.HEADING, trimmed.removePrefix("## ").trim(), level = 2)
                    trimmed.startsWith("# ") -> ReaderBlock(ReaderBlockType.HEADING, trimmed.removePrefix("# ").trim(), level = 1)
                    trimmed.startsWith("> ") -> ReaderBlock(ReaderBlockType.QUOTE, trimmed.removePrefix("> ").trim())
                    trimmed.startsWith("• ") || trimmed.startsWith("- ") ->
                        ReaderBlock(ReaderBlockType.LIST_ITEM, trimmed.drop(2).trim())
                    trimmed.startsWith("```") -> ReaderBlock(ReaderBlockType.CODE, trimmed.removePrefix("```").removeSuffix("```").trim())
                    else -> ReaderBlock(ReaderBlockType.PARAGRAPH, trimmed)
                }
            }
    }

    private fun buildReaderBlockView(block: ReaderBlock, primaryInk: Int, secondaryInk: Int): View {
        val bodyLineHeightPx = SolPalette.spToPx(context, 26f).toInt()
        return when (block.type) {
            ReaderBlockType.HEADING -> TextView(context).apply {
                text = block.text
                setTextColor(SolPalette.IntColors.OS_1000)
                textSize = if (block.level <= 2) 18.5f else 17f
                typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
                lineHeight = SolPalette.spToPx(context, 24f).toInt()
                setTextIsSelectable(true)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = SolPalette.dpToPxInt(context, 16f)
                    bottomMargin = SolPalette.dpToPxInt(context, 4f)
                }
            }
            ReaderBlockType.QUOTE -> LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                setBackgroundColor(SolPalette.IntColors.OS_50)
                setPadding(
                    0,
                    SolPalette.dpToPxInt(context, 8f),
                    SolPalette.dpToPxInt(context, 12f),
                    SolPalette.dpToPxInt(context, 8f),
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = SolPalette.dpToPxInt(context, 10f)
                }
                addView(
                    View(context).apply {
                        setBackgroundColor(primaryInk)
                        layoutParams = LinearLayout.LayoutParams(
                            SolPalette.dpToPxInt(context, 3f),
                            LinearLayout.LayoutParams.MATCH_PARENT,
                        ).apply {
                            marginEnd = SolPalette.dpToPxInt(context, 12f)
                        }
                    },
                )
                addView(
                    TextView(context).apply {
                        text = block.text
                        setTextColor(secondaryInk)
                        textSize = 16.5f
                        typeface = Typeface.create(Typeface.SERIF, Typeface.ITALIC)
                        lineHeight = bodyLineHeightPx
                        setTextIsSelectable(true)
                        layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                    },
                )
            }
            ReaderBlockType.CODE -> HorizontalScrollView(context).apply {
                isHorizontalScrollBarEnabled = true
                background = SolPalette.createBorderedCardDrawable(
                    fillColor = SolPalette.IntColors.OS_50,
                    borderColor = if (highContrast) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_100,
                    borderWidthPx = SolPalette.dpToPx(context, 1f),
                    cornerRadiusPx = SolPalette.dpToPx(context, 6f),
                )
                setPadding(
                    SolPalette.dpToPxInt(context, 12f),
                    SolPalette.dpToPxInt(context, 10f),
                    SolPalette.dpToPxInt(context, 12f),
                    SolPalette.dpToPxInt(context, 10f),
                )
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = SolPalette.dpToPxInt(context, 10f)
                }
                addView(
                    TextView(context).apply {
                        text = block.text
                        setTextColor(primaryInk)
                        textSize = 13.5f
                        typeface = Typeface.MONOSPACE
                        lineHeight = SolPalette.spToPx(context, 20f).toInt()
                        setTextIsSelectable(true)
                    },
                )
            }
            ReaderBlockType.LIST_ITEM -> TextView(context).apply {
                text = "•  ${block.text}"
                setTextColor(primaryInk)
                textSize = 17f
                typeface = Typeface.SERIF
                lineHeight = bodyLineHeightPx
                setTextIsSelectable(true)
                setPadding(SolPalette.dpToPxInt(context, 10f), 0, 0, 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = SolPalette.dpToPxInt(context, 6f)
                }
            }
            ReaderBlockType.PARAGRAPH -> TextView(context).apply {
                text = block.text
                setTextColor(primaryInk)
                textSize = 17f
                typeface = Typeface.SERIF
                lineHeight = bodyLineHeightPx
                setTextIsSelectable(true)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    topMargin = SolPalette.dpToPxInt(context, 9f)
                }
            }
        }
    }

    private fun triggerExternalBrowser() {
        val bubble = currentBubble ?: return
        val url = currentArticle?.finalUrl?.takeIf { it.isNotBlank() }
            ?: bubble.target.link?.finalUrl?.takeIf { it.isNotBlank() }
            ?: bubble.target.link?.url.orEmpty()
        if (url.isBlank()) return
        val opened = listener?.onOpenExternalBrowser(bubble.id, url) ?: false
        if (!opened) {
            showInlineNotice("Couldn't open an external browser. You can keep reading here or copy the link.")
        }
    }

    private fun showInlineNotice(message: String) {
        inlineNoticeText?.text = message
        inlineNoticeRow?.visibility = View.VISIBLE
        inlineNoticeDivider?.visibility = View.VISIBLE
    }

    private fun hideInlineNotice() {
        inlineNoticeRow?.visibility = View.GONE
        inlineNoticeDivider?.visibility = View.GONE
    }

    private fun copyCurrentUrlToClipboard() {
        val bubble = currentBubble ?: return
        val url = currentArticle?.finalUrl?.takeIf { it.isNotBlank() }
            ?: bubble.target.link?.finalUrl?.takeIf { it.isNotBlank() }
            ?: bubble.target.link?.url.orEmpty()
        if (url.isBlank()) return
        val cm = context.getSystemService(ClipboardManager::class.java)
        cm?.setPrimaryClip(ClipData.newPlainText("Link URL", url))
        showInlineNotice("Link copied to clipboard.")
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun ensureHostAndHierarchyCreated(): FrameLayout {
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
        val borderWidthPx = SolPalette.dpToPx(context, if (highContrast) 2.5f else 1.5f)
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

        // 1) Adaptive 56dp Header Bar with drag handle + priority title + 3 essential >=48dp actions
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

        // Drag handle region (title + subtle grip bar) for repositioning Floating Card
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
            textSize = 15.5f
            typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
            maxLines = 2
            ellipsize = TextUtils.TruncateAt.END
        }
        val hMeta = TextView(context).apply {
            setTextColor(SolPalette.IntColors.OS_400)
            textSize = 12f
            typeface = Typeface.MONOSPACE
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
        }
        dragRegion.addView(grip)
        dragRegion.addView(hTitle)
        dragRegion.addView(hMeta)
        bar.addView(dragRegion)

        val btnCollapse = createHeaderIconButton("—", "Collapse article to rail") {
            currentBubble?.id?.let { listener?.onCollapseToRail(it) }
        }
        val btnMore = createHeaderIconButton("⋯", "More article actions") {
            overflowMenuVisible = !overflowMenuVisible
            overflowMenuPanel?.visibility = if (overflowMenuVisible) View.VISIBLE else View.GONE
        }
        val btnDismiss = createHeaderIconButton("✕", "Dismiss article") {
            currentBubble?.id?.let { listener?.onDismiss(it) }
        }
        bar.addView(btnCollapse)
        bar.addView(btnMore)
        bar.addView(btnDismiss)

        val hDiv = createHairlineDivider()
        card.addView(bar)
        card.addView(hDiv)

        // 2) Collapsible Overflow Menu Panel (all secondary actions with >=48dp touch targets)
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
        val mReaderToggle = createMenuRow("Switch to Full WebView") {
            overflowMenuVisible = false
            menuPanel.visibility = View.GONE
            currentBubble?.id?.let { listener?.onToggleReaderMode(it, !currentReaderMode) }
        }
        val mPresToggle = createMenuRow("Switch to Side Sheet") {
            overflowMenuVisible = false
            menuPanel.visibility = View.GONE
            val next = if (currentPresentation == PresentationMode.EXPANDED_SIDE_SHEET) {
                PresentationMode.EXPANDED_FLOATING
            } else {
                PresentationMode.EXPANDED_SIDE_SHEET
            }
            currentBubble?.id?.let { listener?.onTogglePresentation(it, next) }
        }
        val mWidthToggle = createMenuRow("Side Sheet width: 45%") {
            sideSheetWidthFraction = when {
                sideSheetWidthFraction < 0.40f -> 0.45f
                sideSheetWidthFraction < 0.50f -> 0.55f
                else -> 0.35f
            }
            currentBubble?.let { updateInPlace(it, currentArticle) }
        }
        val mPinToggle = createMenuRow("Pin bubble") {
            overflowMenuVisible = false
            menuPanel.visibility = View.GONE
            val b = currentBubble ?: return@createMenuRow
            val nextPolicy = if (b.pinPolicy != PinPolicy.EPHEMERAL) PinPolicy.EPHEMERAL else PinPolicy.SESSION_PINNED
            listener?.onTogglePin(b.id, nextPolicy)
        }
        val mExternal = createMenuRow("Open in external browser ↗") {
            overflowMenuVisible = false
            menuPanel.visibility = View.GONE
            triggerExternalBrowser()
        }
        val mCopy = createMenuRow("Copy link") {
            overflowMenuVisible = false
            menuPanel.visibility = View.GONE
            copyCurrentUrlToClipboard()
        }
        menuPanel.addView(mReaderToggle)
        menuPanel.addView(mPresToggle)
        menuPanel.addView(mWidthToggle)
        menuPanel.addView(mPinToggle)
        menuPanel.addView(mExternal)
        menuPanel.addView(mCopy)
        card.addView(menuPanel)

        // 3) AI Attribution Banner (reusable, visibility toggled in place)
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
        val aiUndo = createInlineActionButton("Undo", inverted = true) {
            currentBubble?.id?.let { listener?.onUndoAiStage(it) }
        }
        aiRow.addView(aiLabel)
        aiRow.addView(aiUndo)
        val aiDiv = createHairlineDivider().apply { visibility = View.GONE }
        card.addView(aiRow)
        card.addView(aiDiv)

        // 4) Inline Notice Banner (e.g. external browser unavailable + Copy link)
        val noticeRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(SolPalette.IntColors.OS_50)
            setPadding(
                SolPalette.dpToPxInt(context, 12f),
                SolPalette.dpToPxInt(context, 4f),
                SolPalette.dpToPxInt(context, 8f),
                SolPalette.dpToPxInt(context, 4f),
            )
            minimumHeight = SolPalette.dpToPxInt(context, 48f)
            visibility = View.GONE
        }
        val noticeLabel = TextView(context).apply {
            setTextColor(SolPalette.IntColors.OS_900)
            textSize = 12.5f
            maxLines = 2
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = SolPalette.dpToPxInt(context, 8f)
            }
        }
        val noticeCopy = createInlineActionButton("Copy link", inverted = false) {
            copyCurrentUrlToClipboard()
        }
        val noticeClose = createHeaderIconButton("✕", "Dismiss notice") {
            hideInlineNotice()
        }
        noticeRow.addView(noticeLabel)
        noticeRow.addView(noticeCopy)
        noticeRow.addView(noticeClose)
        val noticeDiv = createHairlineDivider().apply { visibility = View.GONE }
        card.addView(noticeRow)
        card.addView(noticeDiv)

        // 5) Persistent Body Container (Retained ScrollView + WebView Container)
        val bodyHost = FrameLayout(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                0,
                1f,
            )
        }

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
            val padH = SolPalette.dpToPxInt(context, 20f)
            val padV = SolPalette.dpToPxInt(context, 16f)
            setPadding(padH, padV, padH, padV + SolPalette.dpToPxInt(context, 16f))
        }
        val aTitle = TextView(context).apply {
            setTextColor(SolPalette.IntColors.OS_1000)
            textSize = 20f
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
            lineHeight = SolPalette.spToPx(context, 26f).toInt()
        }
        val aMeta = TextView(context).apply {
            setTextColor(SolPalette.IntColors.OS_400)
            textSize = 12.5f
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                topMargin = SolPalette.dpToPxInt(context, 6f)
                bottomMargin = SolPalette.dpToPxInt(context, 10f)
            }
        }
        val aDiv = createHairlineDivider()
        val aBody = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        content.addView(aTitle)
        content.addView(aMeta)
        content.addView(aDiv)
        content.addView(aBody)
        scroll.addView(content)
        bodyHost.addView(scroll)

        val webContainer = FrameLayout(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            visibility = View.GONE
        }
        bodyHost.addView(webContainer)
        card.addView(bodyHost)
        host.addView(card)

        rootFrame = host
        cardLayout = card
        headerBar = bar
        dragGripView = grip
        headerTitleView = hTitle
        headerMetaView = hMeta
        collapseBtn = btnCollapse
        moreBtn = btnMore
        dismissBtn = btnDismiss
        headerDivider = hDiv
        overflowMenuPanel = menuPanel
        menuReaderToggleItem = mReaderToggle
        menuPresentationItem = mPresToggle
        menuPinItem = mPinToggle
        menuExternalItem = mExternal
        menuCopyItem = mCopy
        menuWidthItem = mWidthToggle
        aiBannerRow = aiRow
        aiBannerLabel = aiLabel
        aiBannerUndoBtn = aiUndo
        aiBannerDivider = aiDiv
        inlineNoticeRow = noticeRow
        inlineNoticeText = noticeLabel
        inlineNoticeCopyBtn = noticeCopy
        inlineNoticeDivider = noticeDiv
        readerScrollView = scroll
        readerContentLayout = content
        articleTitleView = aTitle
        articleMetaView = aMeta
        articleDividerView = aDiv
        articleBodyContainer = aBody
        webViewContainer = webContainer

        applyThemeStyling()
        return host
    }

    private fun applyThemeStyling() {
        val primaryInk = if (highContrast) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_900
        val secondaryInk = if (highContrast) SolPalette.IntColors.OS_900 else SolPalette.IntColors.OS_400
        val borderColor = if (highContrast) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_900
        val divColor = if (highContrast) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_100

        cardLayout?.updateStyle(
            fillColor = SolPalette.IntColors.OS_0,
            borderColor = borderColor,
            newBorderWidthPx = SolPalette.dpToPx(context, if (highContrast) 2.5f else 1.5f),
        )
        headerBar?.setBackgroundColor(if (highContrast) SolPalette.IntColors.OS_0 else SolPalette.IntColors.OS_50)
        headerTitleView?.setTextColor(primaryInk)
        headerMetaView?.setTextColor(secondaryInk)
        headerDivider?.setBackgroundColor(divColor)
        aiBannerDivider?.setBackgroundColor(divColor)
        inlineNoticeDivider?.setBackgroundColor(divColor)
        articleDividerView?.setBackgroundColor(divColor)
        articleMetaView?.setTextColor(secondaryInk)
        aiBannerLabel?.setTextColor(primaryInk)
        inlineNoticeText?.setTextColor(primaryInk)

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
        val usableH = (screenH - topInset - bottomInset).coerceAtLeast(SolPalette.dpToPxInt(context, 320f))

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
            val desiredW = SolPalette.dpToPxInt(context, bubble.geometry.widthDp.toFloat().coerceAtLeast(360f))
            val desiredH = SolPalette.dpToPxInt(context, bubble.geometry.heightDp.toFloat().coerceAtLeast(460f))
            widthPx = desiredW.coerceAtMost((screenW * 0.78f).toInt()).coerceAtMost(screenW - edgeMargin * 2)
            heightPx = desiredH.coerceAtMost((usableH * 0.80f).toInt())
            gravity = Gravity.TOP or Gravity.START
            val defaultX = ((screenW - widthPx) / 2).coerceAtLeast(edgeMargin)
            val defaultY = topInset + ((usableH - heightPx) / 3).coerceAtLeast(0)
            offsetX = (customFloatingX ?: defaultX).coerceIn(edgeMargin, (screenW - widthPx - edgeMargin).coerceAtLeast(edgeMargin))
            offsetY = (customFloatingY ?: defaultY).coerceIn(topInset, (screenH - heightPx - bottomInset).coerceAtLeast(topInset))
        }

        // Focusable on user-invoked overlay so hardware keyboard <Esc>, Tab, and Enter work reliably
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
            title = "SolOsLinkReaderCard:${bubble.id}"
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

    private fun createInlineActionButton(
        label: String,
        inverted: Boolean,
        onClick: () -> Unit,
    ): TextView {
        val minH = SolPalette.dpToPxInt(context, 48f)
        return TextView(context).apply {
            text = label
            contentDescription = label
            gravity = Gravity.CENTER
            textSize = 13f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setTextColor(if (inverted) SolPalette.IntColors.OS_0 else SolPalette.IntColors.OS_900)
            minimumHeight = minH
            val padH = SolPalette.dpToPxInt(context, 12f)
            setPadding(padH, 0, padH, 0)
            isFocusable = true
            isClickable = true
            background = SolPalette.createFocusableButtonDrawable(
                context = context,
                fillColor = if (inverted) SolPalette.IntColors.OS_900 else SolPalette.IntColors.OS_0,
                borderColor = SolPalette.IntColors.OS_900,
                borderWidthDp = 1.25f,
                cornerRadiusDp = 8f,
            )
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                minH,
            ).apply {
                marginEnd = SolPalette.dpToPxInt(context, 8f)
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

    private fun createHairlineDivider(): View = View(context).apply {
        setBackgroundColor(if (highContrast) SolPalette.IntColors.OS_1000 else SolPalette.IntColors.OS_100)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            SolPalette.dpToPxInt(context, 1f),
        )
    }

    private fun detachCurrentWebView() {
        val wv = attachedWebView ?: return
        val bubbleId = renderedBubbleId ?: currentBubble?.id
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

    private fun cleanArticleTitle(raw: String): String {
        var title = raw.trim()
        for (sep in listOf(" — Wikipedia", " – Wikipedia", " - Wikipedia", " | Wikipedia")) {
            if (title.endsWith(sep, ignoreCase = true) && title.length > sep.length + 2) {
                title = title.dropLast(sep.length).trim()
            }
        }
        return title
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
