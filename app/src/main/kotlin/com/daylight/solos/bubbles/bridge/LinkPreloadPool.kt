package com.daylight.solos.bubbles.bridge

import android.annotation.SuppressLint
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.daylight.solos.bubbles.core.model.LinkLoadState
import com.daylight.solos.bubbles.core.model.LinkTarget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import kotlin.math.ceil

/**
 * Clean Readability-style article payload extracted once a Link Bubble finishes background loading.
 * Rendered natively by `LinkReaderCard` in calm Sol:OS Monochrome Reader Mode.
 */
@Serializable
data class ExtractedArticle(
    val url: String,
    val finalUrl: String,
    val title: String,
    val byline: String? = null,
    val domain: String,
    val textContent: String,
    val cleanParagraphs: List<String> = emptyList(),
    val wordCount: Int = 0,
    val readingTimeMin: Int = 1,
    val extractedAtEpochMs: Long = 0L,
)

/**
 * Callback interface emitted whenever a preloaded link transitions through
 * `QUEUED -> LOADING (progress 0..100) -> READY -> HIBERNATED / ERROR`.
 */
fun interface LinkPreloadListener {
    fun onLinkStateChanged(
        bubbleId: String,
        link: LinkTarget,
        article: ExtractedArticle?,
        errorMessage: String?,
    )
}

/**
 * Battery-safe background WebView preloader & LRU hibernation pool for Flynx-style Link Bubbles
 * on Daylight DC-1 (MT8781 / Android 13 / LivePaper reflective LCD).
 *
 * Architecture highlights:
 * - Bounded pool: at most [maxActiveWebViews] (default 3) live WebViews kept in memory, with at
 *   most [maxConcurrentLoads] (default 2) concurrent network preloads to protect MT8781 battery.
 * - Automatic Readability-style JS extraction on `onPageFinished` -> populates [ExtractedArticle]
 *   cache for native Sol:OS Monochrome Reader Mode.
 * - Automatic hibernation when background preload completes or a bubble collapses: calls
 *   `webView.onPause()`, freezes JS media/animations, and sets `View.GONE` while keeping the
 *   WebView warm/attachable for instant one-tap toggle to Full WebView mode.
 * - Optional calm grayscale CSS injection (`applyMonochromeCss`) for Full WebView rendering on
 *   the 8-bit grayscale LivePaper display.
 */
class LinkPreloadPool(
    private val context: Context? = null,
    val maxActiveWebViews: Int = DEFAULT_MAX_ACTIVE_WEBVIEWS,
    val maxConcurrentLoads: Int = DEFAULT_MAX_CONCURRENT_LOADS,
) {
    private data class PoolSlot(
        val bubbleId: String,
        val webView: WebView,
        var isAttached: Boolean = false,
        var isLoading: Boolean = false,
        var isHibernated: Boolean = false,
        var monochromeCssEnabled: Boolean = true,
        var lastTouchedMs: Long = System.currentTimeMillis(),
    )

    private val mainHandler: Handler? = if (context != null) Handler(Looper.getMainLooper()) else null
    private val pendingQueue = ArrayDeque<String>()
    private val linkStates = ConcurrentHashMap<String, LinkTarget>()
    private val articles = ConcurrentHashMap<String, ExtractedArticle>()
    private val slots = LinkedHashMap<String, PoolSlot>()
    private val listeners = CopyOnWriteArraySet<LinkPreloadListener>()

    private val _linksFlow = MutableStateFlow<Map<String, LinkTarget>>(emptyMap())
    val linksFlow: StateFlow<Map<String, LinkTarget>> = _linksFlow.asStateFlow()

    private val _articlesFlow = MutableStateFlow<Map<String, ExtractedArticle>>(emptyMap())
    val articlesFlow: StateFlow<Map<String, ExtractedArticle>> = _articlesFlow.asStateFlow()

    fun addListener(listener: LinkPreloadListener) {
        listeners.add(listener)
    }

    fun removeListener(listener: LinkPreloadListener) {
        listeners.remove(listener)
    }

    /**
     * Stages a URL into the background preload queue (`LinkLoadState.QUEUED`).
     */
    fun enqueue(bubbleId: String, link: LinkTarget): LinkTarget {
        val domain = link.domain ?: extractDomain(link.finalUrl ?: link.url)
        val queued = link.copy(
            domain = domain,
            loadState = LinkLoadState.QUEUED,
            loadProgress = 0,
        )
        linkStates[bubbleId] = queued
        publishLinks()
        notifyListeners(bubbleId, queued, articles[bubbleId], null)

        if (context == null) {
            synchronized(pendingQueue) {
                if (!pendingQueue.contains(bubbleId)) pendingQueue.addLast(bubbleId)
            }
            return queued
        }

        runOnMain {
            synchronized(pendingQueue) {
                if (!pendingQueue.contains(bubbleId)) pendingQueue.addLast(bubbleId)
            }
            pumpQueueLocked()
        }
        return queued
    }

    /**
     * Convenience overload keying by canonical URL when a caller has not assigned a bubbleId yet.
     */
    fun enqueue(link: LinkTarget): LinkTarget = enqueue(link.canonicalUrlKey(), link)

    fun pendingCount(): Int = synchronized(pendingQueue) { pendingQueue.size }

    fun activeWebViewCount(): Int = synchronized(slots) { slots.size }

    fun getLinkState(bubbleId: String): LinkTarget? = linkStates[bubbleId]

    fun getCachedArticle(bubbleId: String): ExtractedArticle? = articles[bubbleId]

    /**
     * Hibernates a Link Bubble's WebView (on bubble collapse or background completion) via
     * `webView.onPause()`, JS media/timer pause, and `View.GONE` while retaining [ExtractedArticle].
     */
    fun hibernate(bubbleId: String) {
        if (context == null) {
            linkStates[bubbleId]?.let { current ->
                if (current.loadState == LinkLoadState.READY || current.loadState == LinkLoadState.LOADING) {
                    val updated = current.copy(loadState = LinkLoadState.HIBERNATED)
                    linkStates[bubbleId] = updated
                    publishLinks()
                    notifyListeners(bubbleId, updated, articles[bubbleId], null)
                }
            }
            return
        }
        runOnMain {
            val slot = synchronized(slots) { slots[bubbleId] }
            if (slot != null && !slot.isAttached) {
                hibernateSlot(slot)
            }
            linkStates[bubbleId]?.let { current ->
                if (current.loadState == LinkLoadState.READY || current.loadState == LinkLoadState.LOADING) {
                    val updated = current.copy(loadState = LinkLoadState.HIBERNATED)
                    linkStates[bubbleId] = updated
                    publishLinks()
                    notifyListeners(bubbleId, updated, articles[bubbleId], null)
                }
            }
            pumpQueueLocked()
        }
    }

    /**
     * Attaches the live (or freshly recreated) WebView into [container] for one-tap switching
     * from Monochrome Reader Mode to Full WebView, optionally applying a calm grayscale CSS filter.
     */
    fun attachWebView(
        bubbleId: String,
        container: ViewGroup,
        monochromeCss: Boolean = true,
    ): WebView? {
        val ctx = context ?: return null
        val link = linkStates[bubbleId] ?: return null
        if (Looper.myLooper() != Looper.getMainLooper()) {
            throw IllegalStateException("attachWebView must be called on the main thread")
        }

        val slot = synchronized(slots) {
            slots[bubbleId]?.also { it.lastTouchedMs = System.currentTimeMillis() }
        } ?: createSlotFor(ctx, bubbleId, link)

        slot.isAttached = true
        slot.isHibernated = false
        slot.monochromeCssEnabled = monochromeCss
        slot.lastTouchedMs = System.currentTimeMillis()

        val webView = slot.webView
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.visibility = View.VISIBLE
        webView.onResume()
        container.removeAllViews()
        container.addView(
            webView,
            ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        if (webView.url.isNullOrBlank() || webView.url == "about:blank") {
            webView.loadUrl(link.finalUrl ?: link.url)
        } else {
            applyMonochromeCss(webView, monochromeCss)
        }
        return webView
    }

    /**
     * Detaches a live WebView from the UI (e.g. when returning to Reader Mode or collapsing to dock)
     * and optionally hibernates it immediately to save battery.
     */
    fun detachWebView(bubbleId: String, hibernateAfterDetach: Boolean = true) {
        if (context == null) return
        runOnMain {
            val slot = synchronized(slots) { slots[bubbleId] } ?: return@runOnMain
            slot.isAttached = false
            (slot.webView.parent as? ViewGroup)?.removeView(slot.webView)
            if (hibernateAfterDetach) {
                hibernateSlot(slot)
            }
        }
    }

    /**
     * Toggles the LivePaper grayscale CSS filter on an active WebView without reloading the page.
     */
    fun setMonochromeFilterEnabled(bubbleId: String, enabled: Boolean) {
        if (context == null) return
        runOnMain {
            val slot = synchronized(slots) { slots[bubbleId] } ?: return@runOnMain
            slot.monochromeCssEnabled = enabled
            applyMonochromeCss(slot.webView, enabled)
        }
    }

    /**
     * Permanently evicts a dismissed Link Bubble's WebView and cached article.
     */
    fun evict(bubbleId: String) {
        synchronized(pendingQueue) { pendingQueue.remove(bubbleId) }
        linkStates.remove(bubbleId)
        articles.remove(bubbleId)
        publishLinks()
        publishArticles()
        if (context == null) return
        runOnMain {
            val removed = synchronized(slots) { slots.remove(bubbleId) }
            if (removed != null) {
                destroyWebView(removed.webView)
            }
            pumpQueueLocked()
        }
    }

    /**
     * Opens [url] in an external browser while excluding our own [LinkInterceptActivity] so the
     * user never loops back into Sol:OS Bubbles.
     */
    fun openInExternalBrowser(url: String): Boolean {
        val ctx = context ?: return false
        val baseIntent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val candidates = runCatching {
            ctx.packageManager.queryIntentActivities(
                baseIntent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
            )
        }.getOrDefault(emptyList())

        val external = candidates.firstOrNull { ri ->
            ri.activityInfo?.packageName != null && ri.activityInfo.packageName != ctx.packageName
        }
        if (external != null) {
            baseIntent.component = ComponentName(external.activityInfo.packageName, external.activityInfo.name)
            return runCatching {
                ctx.startActivity(baseIntent)
                true
            }.getOrDefault(false)
        }
        return false
    }

    /**
     * Releases all pooled WebViews cleanly when `BubblesControlPlaneService` stops.
     */
    fun shutdown() {
        synchronized(pendingQueue) { pendingQueue.clear() }
        if (context == null) return
        runOnMain {
            val allSlots = synchronized(slots) {
                val copy = slots.values.toList()
                slots.clear()
                copy
            }
            allSlots.forEach { destroyWebView(it.webView) }
        }
    }

    private fun pumpQueueLocked() {
        val ctx = context ?: return
        while (true) {
            val currentLoading = synchronized(slots) { slots.values.count { it.isLoading } }
            if (currentLoading >= maxConcurrentLoads) return

            val nextBubbleId = synchronized(pendingQueue) {
                if (pendingQueue.isEmpty()) null else pendingQueue.removeFirst()
            } ?: return

            val link = linkStates[nextBubbleId] ?: continue
            val slot = synchronized(slots) { slots[nextBubbleId] } ?: createSlotFor(ctx, nextBubbleId, link)
            slot.isLoading = true
            slot.isHibernated = false
            slot.lastTouchedMs = System.currentTimeMillis()

            val loadingState = link.copy(
                loadState = LinkLoadState.LOADING,
                loadProgress = 5,
            )
            linkStates[nextBubbleId] = loadingState
            publishLinks()
            notifyListeners(nextBubbleId, loadingState, articles[nextBubbleId], null)

            slot.webView.onResume()
            slot.webView.loadUrl(link.url)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createSlotFor(ctx: Context, bubbleId: String, link: LinkTarget): PoolSlot {
        evictLruIfNeeded()

        val webView = WebView(ctx.applicationContext).apply {
            visibility = View.GONE
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                cacheMode = WebSettings.LOAD_DEFAULT
                loadsImagesAutomatically = true
                mediaPlaybackRequiresUserGesture = true
                useWideViewPort = true
                loadWithOverviewMode = true
                builtInZoomControls = true
                displayZoomControls = false
                setSupportMultipleWindows(false)
            }
        }

        val slot = PoolSlot(
            bubbleId = bubbleId,
            webView = webView,
            monochromeCssEnabled = true,
        )

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                val current = linkStates[bubbleId] ?: return
                if (current.loadState == LinkLoadState.ERROR) return
                val clamped = newProgress.coerceIn(0, 100)
                val nextState = if (clamped < 100) LinkLoadState.LOADING else current.loadState
                val updated = current.copy(loadState = nextState, loadProgress = clamped)
                linkStates[bubbleId] = updated
                publishLinks()
                notifyListeners(bubbleId, updated, articles[bubbleId], null)
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                val clean = title?.trim()?.take(160)?.takeIf { it.isNotBlank() } ?: return
                val current = linkStates[bubbleId] ?: return
                if (current.title.isNullOrBlank()) {
                    val updated = current.copy(title = clean)
                    linkStates[bubbleId] = updated
                    publishLinks()
                }
            }
        }

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                val current = linkStates[bubbleId] ?: return
                val resolvedDomain = url?.let { extractDomain(it) } ?: current.domain
                val updated = current.copy(
                    finalUrl = url ?: current.finalUrl,
                    domain = resolvedDomain,
                    loadState = LinkLoadState.LOADING,
                    loadProgress = current.loadProgress?.coerceAtLeast(10) ?: 10,
                )
                linkStates[bubbleId] = updated
                publishLinks()
                notifyListeners(bubbleId, updated, articles[bubbleId], null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                slot.isLoading = false
                slot.lastTouchedMs = System.currentTimeMillis()
                val current = linkStates[bubbleId] ?: return
                val finalUrl = url ?: current.finalUrl ?: current.url
                val domain = extractDomain(finalUrl) ?: current.domain ?: "web"

                if (view != null) {
                    if (slot.monochromeCssEnabled) {
                        applyMonochromeCss(view, true)
                    }
                    extractArticleFromWebView(view, bubbleId, current.url, finalUrl, domain, slot)
                } else {
                    val ready = current.copy(
                        finalUrl = finalUrl,
                        domain = domain,
                        loadState = LinkLoadState.READY,
                        loadProgress = 100,
                    )
                    linkStates[bubbleId] = ready
                    publishLinks()
                    notifyListeners(bubbleId, ready, articles[bubbleId], null)
                }
                pumpQueueLocked()
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                if (request?.isForMainFrame != true) return
                slot.isLoading = false
                val current = linkStates[bubbleId] ?: return
                val errMsg = error?.description?.toString() ?: "Page load failed"
                val failed = current.copy(
                    loadState = LinkLoadState.ERROR,
                    loadProgress = 0,
                )
                linkStates[bubbleId] = failed
                publishLinks()
                notifyListeners(bubbleId, failed, articles[bubbleId], errMsg)
                if (!slot.isAttached) {
                    hibernateSlot(slot)
                }
                pumpQueueLocked()
            }
        }

        synchronized(slots) {
            slots[bubbleId] = slot
        }
        return slot
    }

    private fun extractArticleFromWebView(
        webView: WebView,
        bubbleId: String,
        originalUrl: String,
        finalUrl: String,
        domain: String,
        slot: PoolSlot,
    ) {
        webView.evaluateJavascript(READABILITY_EXTRACTOR_JS) { rawResult ->
            val parsed = parseExtractedArticleJson(
                rawJsResult = rawResult,
                originalUrl = originalUrl,
                finalUrl = finalUrl,
                fallbackDomain = domain,
                fallbackTitle = webView.title,
            )
            if (parsed != null) {
                articles[bubbleId] = parsed
                publishArticles()
            }

            val current = linkStates[bubbleId] ?: return@evaluateJavascript
            val ready = current.copy(
                finalUrl = finalUrl,
                title = parsed?.title?.take(160) ?: current.title ?: webView.title?.take(160) ?: domain,
                domain = parsed?.domain ?: domain,
                loadState = LinkLoadState.READY,
                loadProgress = 100,
                readingTimeMin = parsed?.readingTimeMin ?: current.readingTimeMin ?: 1,
            )
            linkStates[bubbleId] = ready
            publishLinks()
            notifyListeners(bubbleId, ready, parsed, null)

            // Battery-safe MT8781 hibernation: immediately pause background WebView once extracted
            // unless the user currently has Full WebView attached on screen.
            if (!slot.isAttached) {
                hibernateSlot(slot)
                val hibernated = ready.copy(loadState = LinkLoadState.HIBERNATED)
                linkStates[bubbleId] = hibernated
                publishLinks()
                notifyListeners(bubbleId, hibernated, parsed, null)
            }
        }
    }

    private fun hibernateSlot(slot: PoolSlot) {
        slot.isHibernated = true
        slot.webView.visibility = View.GONE
        runCatching {
            slot.webView.evaluateJavascript(JS_HIBERNATE_SCRIPT, null)
        }
        runCatching { slot.webView.onPause() }
    }

    private fun evictLruIfNeeded() {
        val toDestroy = mutableListOf<WebView>()
        synchronized(slots) {
            while (slots.size >= maxActiveWebViews) {
                val victim = slots.entries
                    .filter { !it.value.isAttached && !it.value.isLoading }
                    .minByOrNull { it.value.lastTouchedMs }
                    ?: slots.entries
                        .filter { !it.value.isAttached }
                        .minByOrNull { it.value.lastTouchedMs }
                    ?: break
                slots.remove(victim.key)
                toDestroy.add(victim.value.webView)
            }
        }
        toDestroy.forEach { destroyWebView(it) }
    }

    private fun destroyWebView(webView: WebView) {
        runCatching {
            (webView.parent as? ViewGroup)?.removeView(webView)
            webView.stopLoading()
            webView.onPause()
            webView.loadUrl("about:blank")
            webView.clearHistory()
            webView.removeAllViews()
            webView.destroy()
        }
    }

    private fun applyMonochromeCss(webView: WebView, enabled: Boolean) {
        val js = if (enabled) {
            """
            (function() {
              var id = '__solos_livepaper_mono';
              var el = document.getElementById(id);
              if (!el) {
                el = document.createElement('style');
                el.id = id;
                el.textContent = 'html { filter: grayscale(100%) contrast(1.06) !important; background-color: #FFFFFF !important; }';
                (document.head || document.documentElement).appendChild(el);
              }
            })();
            """.trimIndent()
        } else {
            """
            (function() {
              var el = document.getElementById('__solos_livepaper_mono');
              if (el && el.parentNode) el.parentNode.removeChild(el);
            })();
            """.trimIndent()
        }
        runCatching { webView.evaluateJavascript(js, null) }
    }

    private fun runOnMain(block: () -> Unit) {
        val handler = mainHandler ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            block()
        } else {
            handler.post(block)
        }
    }

    private fun publishLinks() {
        _linksFlow.value = HashMap(linkStates)
    }

    private fun publishArticles() {
        _articlesFlow.value = HashMap(articles)
    }

    private fun notifyListeners(
        bubbleId: String,
        link: LinkTarget,
        article: ExtractedArticle?,
        errorMessage: String?,
    ) {
        listeners.forEach { listener ->
            runCatching { listener.onLinkStateChanged(bubbleId, link, article, errorMessage) }
        }
    }

    companion object {
        const val DEFAULT_MAX_ACTIVE_WEBVIEWS: Int = 3
        const val DEFAULT_MAX_CONCURRENT_LOADS: Int = 2
        private const val WORDS_PER_MINUTE: Double = 220.0

        private val parserJson = Json { ignoreUnknownKeys = true }

        /**
         * Lightweight Readability-style DOM extractor injected once `onPageFinished` fires.
         * Strips nav/footer/aside/script/style boilerplate and returns clean paragraphs + byline.
         */
        internal val READABILITY_EXTRACTOR_JS: String = """
            (function() {
              try {
                var title = (document.querySelector('meta[property="og:title"]')?.content
                  || document.querySelector('article h1')?.innerText
                  || document.querySelector('h1')?.innerText
                  || document.title || '').trim();
                var byline = (document.querySelector('meta[name="author"]')?.content
                  || document.querySelector('[rel="author"]')?.innerText
                  || document.querySelector('.byline, .author')?.innerText || '').trim() || null;
                var root = document.querySelector('article')
                  || document.querySelector('main')
                  || document.querySelector('[role="main"]')
                  || document.body;
                var paragraphs = [];
                if (root) {
                  var nodes = root.querySelectorAll('p, h2, h3, blockquote, li');
                  for (var i = 0; i < nodes.length && paragraphs.length < 120; i++) {
                    var el = nodes[i];
                    if (el.closest('nav, footer, aside, header, .nav, .footer, .sidebar, .ad, [aria-hidden="true"]')) continue;
                    var txt = (el.innerText || '').replace(/\s+/g, ' ').trim();
                    if (txt.length >= 24) paragraphs.push(txt);
                  }
                  if (paragraphs.length === 0) {
                    var fallbackText = (root.innerText || '').replace(/\s+/g, ' ').trim();
                    if (fallbackText.length > 0) paragraphs.push(fallbackText.slice(0, 8000));
                  }
                }
                var textContent = paragraphs.join('\n\n');
                var words = textContent ? textContent.split(/\s+/).filter(Boolean).length : 0;
                return JSON.stringify({
                  title: title,
                  byline: byline,
                  domain: location.hostname || '',
                  textContent: textContent.slice(0, 24000),
                  cleanParagraphs: paragraphs,
                  wordCount: words,
                  readingTimeMin: Math.max(1, Math.ceil(words / 220))
                });
              } catch (e) {
                return JSON.stringify({ title: document.title || '', domain: location.hostname || '', textContent: '', cleanParagraphs: [], wordCount: 0, readingTimeMin: 1 });
              }
            })();
        """.trimIndent()

        private val JS_HIBERNATE_SCRIPT: String = """
            (function() {
              try {
                document.querySelectorAll('video, audio').forEach(function(m) { m.pause(); });
              } catch (e) {}
            })();
        """.trimIndent()

        fun extractDomain(url: String): String? {
            return runCatching {
                val host = URI(url).host?.lowercase()?.removePrefix("www.")
                host?.takeIf { it.isNotBlank() }?.take(128)
            }.getOrNull()
        }

        /**
         * Pure parser for the JSON string returned by [WebView.evaluateJavascript] (which wraps
         * JS string results in quotes with escaped JSON inside).
         */
        fun parseExtractedArticleJson(
            rawJsResult: String?,
            originalUrl: String,
            finalUrl: String,
            fallbackDomain: String,
            fallbackTitle: String? = null,
            nowEpochMs: Long = System.currentTimeMillis(),
        ): ExtractedArticle? {
            if (rawJsResult.isNullOrBlank() || rawJsResult == "null") return null
            val unwrapped = runCatching {
                val firstPass = parserJson.parseToJsonElement(rawJsResult)
                if (firstPass is JsonObject) {
                    firstPass
                } else {
                    val innerStr = firstPass.jsonPrimitive.contentOrNull ?: return null
                    parserJson.parseToJsonElement(innerStr).jsonObject
                }
            }.getOrNull() ?: return null

            val title = unwrapped["title"]?.jsonPrimitive?.contentOrNull?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?: fallbackTitle?.trim()?.takeIf { it.isNotEmpty() }
                ?: fallbackDomain
            val byline = unwrapped["byline"]?.jsonPrimitive?.contentOrNull?.trim()?.takeIf { it.isNotEmpty() }
            val domain = unwrapped["domain"]?.jsonPrimitive?.contentOrNull?.trim()
                ?.removePrefix("www.")
                ?.takeIf { it.isNotEmpty() }
                ?: fallbackDomain
            val paragraphs: List<String> = (unwrapped["cleanParagraphs"] as? JsonArray)
                ?.mapNotNull { it.jsonPrimitive.contentOrNull?.trim()?.takeIf { s -> s.isNotEmpty() } }
                ?: emptyList()
            val textContent = unwrapped["textContent"]?.jsonPrimitive?.contentOrNull
                ?.takeIf { it.isNotBlank() }
                ?: paragraphs.joinToString("\n\n")
            val wordCount = unwrapped["wordCount"]?.jsonPrimitive?.intOrNull
                ?: textContent.split(Regex("\\s+")).count { it.isNotBlank() }
            val readingTimeMin = unwrapped["readingTimeMin"]?.jsonPrimitive?.intOrNull
                ?: ceil(wordCount / WORDS_PER_MINUTE).toInt().coerceAtLeast(1)

            return ExtractedArticle(
                url = originalUrl,
                finalUrl = finalUrl,
                title = title.take(160),
                byline = byline?.take(96),
                domain = domain.take(128),
                textContent = textContent,
                cleanParagraphs = paragraphs,
                wordCount = wordCount,
                readingTimeMin = readingTimeMin.coerceAtLeast(1),
                extractedAtEpochMs = nowEpochMs,
            )
        }
    }
}
