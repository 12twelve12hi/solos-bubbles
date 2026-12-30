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
import android.security.NetworkSecurityPolicy
import android.view.View
import android.view.ViewGroup
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.daylight.solos.bubbles.core.model.LinkLoadState
import com.daylight.solos.bubbles.core.model.LinkTarget
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.ceil

/**
 * Structured content block kind extracted for calm Sol:OS Monochrome Reader typography.
 */
@Serializable
enum class ReaderBlockKind {
    @SerialName("heading") HEADING,
    @SerialName("subheading") SUBHEADING,
    @SerialName("paragraph") PARAGRAPH,
    @SerialName("blockquote") BLOCKQUOTE,
    @SerialName("code") CODE,
    @SerialName("list_item") LIST_ITEM,
}

/**
 * Structured Reader block rendered natively by `LinkReaderCard`.
 */
@Serializable
data class ReaderBlock(
    val kind: ReaderBlockKind,
    val text: String,
)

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
    val blocks: List<ReaderBlock> = emptyList(),
    val wordCount: Int = 0,
    val readingTimeMin: Int = 1,
    val extractedAtEpochMs: Long = 0L,
) {
    /** Approximate heap footprint in bytes for bounded LRU article cache enforcement. */
    fun estimatedSizeBytes(): Int {
        var chars = url.length + finalUrl.length + title.length + (byline?.length ?: 0) +
            domain.length + textContent.length
        cleanParagraphs.forEach { chars += it.length + 16 }
        blocks.forEach { chars += it.text.length + 24 }
        return (chars * 2) + 256
    }
}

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
 * Battery-safe, crash-resilient background WebView preloader & LRU hibernation pool for
 * Flynx-style Link Bubbles on Daylight DC-1 (MT8781 / Android 13 / LivePaper reflective LCD).
 *
 * Hardened invariants:
 * - **Renderer-crash isolation**: overrides `WebViewClient.onRenderProcessGone()` on EVERY pooled
 *   WebView, detaching & destroying the crashed instance, marking affected link bubble(s) as
 *   recoverable `LinkLoadState.ERROR`, releasing capacity, and returning `true` so the host
 *   Sol:OS Bubbles process NEVER crashes.
 * - **Generation-safe single scheduler**: idempotent across `QUEUED`/`LOADING`/`EXTRACTING`/
 *   `READY`/`HIBERNATED`, correlates every WebView callback, timeout, and off-main JSON parse
 *   with `(bubbleId, slotToken, navGen)` so stale callbacks after eviction/hibernation are ignored.
 * - **Bounded memory**: caps live WebViews (`maxActiveWebViews = 3`), concurrent loads
 *   (`maxConcurrentLoads = 2`), pending queue depth, JS payload size, and total cached
 *   [ExtractedArticle] bytes (`maxArticleCacheBytes = 4 MB` LRU).
 * - **Honest HTTP/cleartext/extraction reporting**: handles `onReceivedHttpError`, cleartext
 *   HTTP policy blocks, load/extraction deadlines, and one bounded dynamic-content retry.
 * - **Safe external browser handoff**: queries `MATCH_ALL` external handlers excluding self so
 *   `openInExternalBrowser` never loops into [LinkInterceptActivity] even when Bubbles is the
 *   default browser, returning `true` ONLY if an external browser actually opened.
 */
class LinkPreloadPool(
    private val context: Context? = null,
    val maxActiveWebViews: Int = DEFAULT_MAX_ACTIVE_WEBVIEWS,
    val maxConcurrentLoads: Int = DEFAULT_MAX_CONCURRENT_LOADS,
    val maxArticleCacheBytes: Int = DEFAULT_MAX_ARTICLE_CACHE_BYTES,
    private val loadTimeoutMs: Long = DEFAULT_LOAD_TIMEOUT_MS,
    private val extractTimeoutMs: Long = DEFAULT_EXTRACT_TIMEOUT_MS,
) {
    private enum class SlotPhase {
        IDLE,
        LOADING,
        EXTRACTING,
        READY,
        HIBERNATED,
        ERROR,
        DESTROYED,
    }

    private data class PoolSlot(
        val bubbleId: String,
        val slotToken: Long,
        val webView: WebView,
        var phase: SlotPhase = SlotPhase.IDLE,
        var navGen: Long = 0L,
        var isAttached: Boolean = false,
        var monochromeCssEnabled: Boolean = true,
        var lastTouchedMs: Long = System.currentTimeMillis(),
        var terminalError: String? = null,
        var timeoutRunnable: Runnable? = null,
        var retryExtractRunnable: Runnable? = null,
    ) {
        val occupiesLoadSlot: Boolean
            get() = phase == SlotPhase.LOADING || phase == SlotPhase.EXTRACTING
    }

    private val mainHandler: Handler? = if (context != null) Handler(Looper.getMainLooper()) else null
    private val parseExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "solos-reader-parse").apply { isDaemon = true }
    }

    private val generationSeq = AtomicLong(1L)
    private val slotTokenSeq = AtomicLong(1L)
    private val preloadingEnabled = AtomicBoolean(true)

    private val pendingQueue = ArrayDeque<String>()
    private val linkStates = ConcurrentHashMap<String, LinkTarget>()
    private val activeNavGenByBubble = ConcurrentHashMap<String, Long>()
    private val slots = LinkedHashMap<String, PoolSlot>()
    private val listeners = CopyOnWriteArraySet<LinkPreloadListener>()

    // Byte-bounded access-ordered LRU cache for ExtractedArticle payloads.
    private val articleLock = Any()
    private val articleCache = LinkedHashMap<String, ExtractedArticle>(16, 0.75f, true)
    private var totalArticleBytes: Int = 0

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
     * Enables or suspends background preloading (e.g. when the Bubble Rail is stopped).
     */
    fun setPreloadingEnabled(enabled: Boolean) {
        val changed = preloadingEnabled.getAndSet(enabled) != enabled
        if (enabled && changed && context != null) {
            postToMain { pumpQueueOnMain() }
        }
    }

    /**
     * Updates the cached `readerMode` preference for [bubbleId] without restarting or re-enqueueing
     * an active load, ensuring network callbacks never revert a user's Reader/Web toggle.
     */
    fun syncReaderMode(bubbleId: String, readerMode: Boolean) {
        linkStates.computeIfPresent(bubbleId) { _, current ->
            if (current.readerMode == readerMode) current else current.copy(readerMode = readerMode)
        }
    }

    /**
     * Idempotently stages a URL into the background preload scheduler (`LinkLoadState.QUEUED`).
     *
     * If [bubbleId] is already `QUEUED`, `LOADING`, `READY`, or `HIBERNATED` for the same canonical
     * URL and [forceReload] is `false`, returns the existing [LinkTarget] without restarting.
     */
    fun enqueue(bubbleId: String, link: LinkTarget, forceReload: Boolean = false): LinkTarget {
        val incomingKey = LinkTarget.canonicalizeUrl(link.url)
        val existing = linkStates[bubbleId]
        if (!forceReload && existing != null) {
            val sameUrl = existing.canonicalUrlKey() == incomingKey ||
                incomingKey in existing.allCanonicalUrlKeys()
            if (sameUrl && existing.loadState != LinkLoadState.ERROR) {
                // Preserve any newer readerMode preference without duplicating the preload.
                if (existing.readerMode != link.readerMode) {
                    val synced = existing.copy(readerMode = link.readerMode)
                    linkStates[bubbleId] = synced
                    publishLinks()
                    return synced
                }
                return existing
            }
        }

        val domain = link.domain ?: extractDomain(link.finalUrl ?: link.url)
        val queued = link.copy(
            domain = domain,
            loadState = LinkLoadState.QUEUED,
            loadProgress = 0,
        )
        val newGen = generationSeq.incrementAndGet()
        activeNavGenByBubble[bubbleId] = newGen
        linkStates[bubbleId] = queued
        publishLinks()
        notifyListeners(bubbleId, queued, getCachedArticle(bubbleId), null)

        synchronized(pendingQueue) {
            if (!pendingQueue.contains(bubbleId)) {
                while (pendingQueue.size >= MAX_PENDING_QUEUE_SIZE) {
                    pendingQueue.removeFirst()
                }
                pendingQueue.addLast(bubbleId)
            }
        }

        if (context != null && preloadingEnabled.get()) {
            // Always post asynchronously to Main so cold WebView init NEVER blocks LinkInterceptActivity.
            postToMain { pumpQueueOnMain() }
        }
        return queued
    }

    /**
     * Convenience overload keying by canonical URL when a caller has not assigned a bubbleId yet.
     */
    fun enqueue(link: LinkTarget): LinkTarget = enqueue(link.canonicalUrlKey(), link)

    /**
     * Explicit user retry after `LinkLoadState.ERROR` (or renderer crash).
     */
    fun retry(bubbleId: String): LinkTarget? {
        val current = linkStates[bubbleId] ?: return null
        return enqueue(bubbleId, current, forceReload = true)
    }

    fun pendingCount(): Int = synchronized(pendingQueue) { pendingQueue.size }

    fun activeWebViewCount(): Int = synchronized(slots) { slots.size }

    fun articleCacheBytes(): Int = synchronized(articleLock) { totalArticleBytes }

    fun getLinkState(bubbleId: String): LinkTarget? = linkStates[bubbleId]

    fun getCachedArticle(bubbleId: String): ExtractedArticle? = synchronized(articleLock) {
        articleCache[bubbleId]
    }

    /**
     * Hibernates a Link Bubble's WebView (on bubble collapse or background completion):
     * cancels outstanding loads/timeouts, advances generation to drop stale callbacks, pauses
     * media + WebView, and sets `View.GONE` while retaining [ExtractedArticle] in the bounded LRU.
     */
    fun hibernate(bubbleId: String) {
        synchronized(pendingQueue) { pendingQueue.remove(bubbleId) }
        if (context == null) {
            linkStates[bubbleId]?.let { current ->
                if (current.loadState == LinkLoadState.READY || current.loadState == LinkLoadState.LOADING) {
                    activeNavGenByBubble[bubbleId] = generationSeq.incrementAndGet()
                    val updated = current.copy(loadState = LinkLoadState.HIBERNATED)
                    linkStates[bubbleId] = updated
                    publishLinks()
                    notifyListeners(bubbleId, updated, getCachedArticle(bubbleId), null)
                }
            }
            return
        }
        postToMain {
            val slot = synchronized(slots) { slots[bubbleId] }
            if (slot != null && !slot.isAttached) {
                hibernateSlotOnMain(slot, stopActiveLoad = true)
            }
            linkStates[bubbleId]?.let { current ->
                if (current.loadState == LinkLoadState.READY || current.loadState == LinkLoadState.LOADING) {
                    val updated = current.copy(loadState = LinkLoadState.HIBERNATED)
                    linkStates[bubbleId] = updated
                    publishLinks()
                    notifyListeners(bubbleId, updated, getCachedArticle(bubbleId), null)
                }
            }
            pumpQueueOnMain()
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

        val existingSlot = synchronized(slots) {
            slots[bubbleId]?.takeIf { it.phase != SlotPhase.DESTROYED }
                ?.also { it.lastTouchedMs = System.currentTimeMillis() }
        }
        val slot = existingSlot ?: createSlotOnMain(ctx, bubbleId)

        slot.isAttached = true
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

        val currentUrl = webView.url
        if (currentUrl.isNullOrBlank() || currentUrl == "about:blank" || slot.phase == SlotPhase.ERROR) {
            startLoadInSlotOnMain(slot, link)
        } else {
            if (slot.phase == SlotPhase.HIBERNATED) {
                slot.phase = SlotPhase.READY
            }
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
                hibernateSlotOnMain(slot, stopActiveLoad = false)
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
     * Permanently evicts a dismissed Link Bubble's WebView, invalidates its generation, and removes
     * its cached [ExtractedArticle].
     */
    fun evict(bubbleId: String) {
        synchronized(pendingQueue) { pendingQueue.remove(bubbleId) }
        activeNavGenByBubble.remove(bubbleId)
        linkStates.remove(bubbleId)
        removeCachedArticle(bubbleId)
        publishLinks()
        if (context == null) return
        postToMain {
            val removed = synchronized(slots) { slots.remove(bubbleId) }
            if (removed != null) {
                destroySlotOnMain(removed)
            }
            pumpQueueOnMain()
        }
    }

    /**
     * Releases idle unattached WebViews and shrinks cached articles under memory pressure.
     */
    fun trimMemory(aggressive: Boolean = false) {
        if (aggressive) {
            synchronized(articleLock) {
                val targetBytes = maxArticleCacheBytes / 4
                val iter = articleCache.entries.iterator()
                while (totalArticleBytes > targetBytes && iter.hasNext()) {
                    val victim = iter.next()
                    totalArticleBytes = (totalArticleBytes - victim.value.estimatedSizeBytes()).coerceAtLeast(0)
                    iter.remove()
                }
            }
            publishArticles()
        }
        if (context == null) return
        postToMain {
            val toDestroy = mutableListOf<PoolSlot>()
            synchronized(slots) {
                val iter = slots.entries.iterator()
                while (iter.hasNext()) {
                    val slot = iter.next().value
                    if (!slot.isAttached && !slot.occupiesLoadSlot) {
                        toDestroy.add(slot)
                        iter.remove()
                    }
                }
            }
            toDestroy.forEach { destroySlotOnMain(it) }
        }
    }

    /**
     * Opens [url] in an external browser while explicitly excluding our own [LinkInterceptActivity]
     * so the user NEVER loops back into Sol:OS Bubbles even when Bubbles is set as the default
     * browser.
     *
     * Returns `true` ONLY when an external non-self browser/handler actually opened, so
     * `LinkReaderCard` remains open if no external browser is installed or launch fails.
     */
    fun openInExternalBrowser(url: String): Boolean {
        val ctx = context ?: return false
        val normalizedUrl = LinkInterceptActivity.normalizeHttpUrl(url) ?: return false
        val uri = Uri.parse(normalizedUrl)

        val targetIntent = Intent(Intent.ACTION_VIEW, uri).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }

        // Broadly query ALL handlers (MATCH_ALL) for both the target URL and a standard HTTPS probe
        // so Android 13 does not collapse candidates to just our own default LinkInterceptActivity.
        val probeIntent = Intent(Intent.ACTION_VIEW, Uri.parse("https://example.com")).apply {
            addCategory(Intent.CATEGORY_BROWSABLE)
        }

        val targetCandidates = queryExternalCandidates(ctx, targetIntent)
        val browserCandidates = queryExternalCandidates(ctx, probeIntent)

        // Merge external candidates (target-specific handlers first, then general browsers), deduped by ComponentName.
        val externalComponents = LinkedHashMap<ComponentName, Unit>()
        for (cn in targetCandidates + browserCandidates) {
            externalComponents.putIfAbsent(cn, Unit)
        }
        val candidates = externalComponents.keys.toList()
        if (candidates.isEmpty()) {
            return false
        }

        // 1 external browser -> launch directly via explicit ComponentName (zero chooser friction).
        if (candidates.size == 1) {
            val explicit = Intent(Intent.ACTION_VIEW, uri).apply {
                component = candidates.first()
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            return runCatching {
                ctx.startActivity(explicit)
                true
            }.getOrDefault(false)
        }

        // Multiple external browsers -> present chooser explicitly excluding our own LinkInterceptActivity,
        // falling back to launching the first external browser directly if chooser creation fails.
        val selfInterceptor = ComponentName(ctx.packageName, LinkInterceptActivity::class.java.name)
        val chooser = Intent.createChooser(targetIntent, "Open in browser").apply {
            putExtra(Intent.EXTRA_EXCLUDE_COMPONENTS, arrayOf(selfInterceptor))
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val chooserLaunched = runCatching {
            ctx.startActivity(chooser)
            true
        }.getOrDefault(false)
        if (chooserLaunched) return true

        val fallbackExplicit = Intent(Intent.ACTION_VIEW, uri).apply {
            component = candidates.first()
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            ctx.startActivity(fallbackExplicit)
            true
        }.getOrDefault(false)
    }

    /**
     * Releases all pooled WebViews and background parser threads cleanly when the service stops.
     */
    fun shutdown() {
        preloadingEnabled.set(false)
        synchronized(pendingQueue) { pendingQueue.clear() }
        activeNavGenByBubble.clear()
        runCatching { parseExecutor.shutdownNow() }
        if (context == null) return
        runOnMain {
            val allSlots = synchronized(slots) {
                val copy = slots.values.toList()
                slots.clear()
                copy
            }
            allSlots.forEach { destroySlotOnMain(it) }
        }
    }

    private fun queryExternalCandidates(ctx: Context, intent: Intent): List<ComponentName> {
        val resolveInfos = runCatching {
            ctx.packageManager.queryIntentActivities(
                intent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()),
            )
        }.getOrDefault(emptyList())

        return resolveInfos.mapNotNull { ri ->
            val ai = ri.activityInfo ?: return@mapNotNull null
            if (ai.packageName.isNullOrBlank() || ai.packageName == ctx.packageName || !ai.exported) {
                return@mapNotNull null
            }
            ComponentName(ai.packageName, ai.name)
        }
    }

    private fun pumpQueueOnMain() {
        val ctx = context ?: return
        if (!preloadingEnabled.get()) return
        while (true) {
            val currentLoading = synchronized(slots) { slots.values.count { it.occupiesLoadSlot } }
            if (currentLoading >= maxConcurrentLoads) return

            val nextBubbleId = synchronized(pendingQueue) {
                if (pendingQueue.isEmpty()) null else pendingQueue.removeFirst()
            } ?: return

            val link = linkStates[nextBubbleId] ?: continue
            if (link.loadState != LinkLoadState.QUEUED) continue

            val slot = synchronized(slots) {
                slots[nextBubbleId]?.takeIf { it.phase != SlotPhase.DESTROYED }
            } ?: createSlotOnMain(ctx, nextBubbleId)

            startLoadInSlotOnMain(slot, link)
        }
    }

    private fun startLoadInSlotOnMain(slot: PoolSlot, link: LinkTarget) {
        val bubbleId = slot.bubbleId
        cancelSlotTimersOnMain(slot)

        // Check Android 13 cleartext traffic policy upfront for http:// URLs so we fail fast
        // with an honest, actionable error instead of stalling.
        if (isCleartextHttpBlocked(link.url)) {
            slot.phase = SlotPhase.ERROR
            slot.terminalError = CLEARTEXT_ERROR_MESSAGE
            val failed = link.copy(loadState = LinkLoadState.ERROR, loadProgress = 0)
            linkStates[bubbleId] = failed
            publishLinks()
            notifyListeners(bubbleId, failed, getCachedArticle(bubbleId), CLEARTEXT_ERROR_MESSAGE)
            if (!slot.isAttached) {
                hibernateSlotOnMain(slot, stopActiveLoad = false)
            }
            pumpQueueOnMain()
            return
        }

        val navGen = generationSeq.incrementAndGet()
        slot.navGen = navGen
        slot.phase = SlotPhase.LOADING
        slot.terminalError = null
        slot.lastTouchedMs = System.currentTimeMillis()
        activeNavGenByBubble[bubbleId] = navGen

        val loadingState = link.copy(
            loadState = LinkLoadState.LOADING,
            loadProgress = 5,
        )
        linkStates[bubbleId] = loadingState
        publishLinks()
        notifyListeners(bubbleId, loadingState, getCachedArticle(bubbleId), null)

        // Schedule load timeout deadline tied strictly to (bubbleId, slotToken, navGen).
        val timeout = Runnable {
            if (!isCurrentGeneration(bubbleId, slot, navGen)) return@Runnable
            if (slot.phase != SlotPhase.LOADING) return@Runnable
            slot.phase = SlotPhase.ERROR
            slot.terminalError = "Page timed out after ${loadTimeoutMs / 1000L}s — tap Retry or open in browser"
            runCatching { slot.webView.stopLoading() }
            val current = linkStates[bubbleId] ?: return@Runnable
            val failed = current.copy(loadState = LinkLoadState.ERROR, loadProgress = 0)
            linkStates[bubbleId] = failed
            publishLinks()
            notifyListeners(bubbleId, failed, getCachedArticle(bubbleId), slot.terminalError)
            if (!slot.isAttached) {
                hibernateSlotOnMain(slot, stopActiveLoad = false)
            }
            pumpQueueOnMain()
        }
        slot.timeoutRunnable = timeout
        mainHandler?.postDelayed(timeout, loadTimeoutMs)

        slot.webView.onResume()
        slot.webView.loadUrl(link.url)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun createSlotOnMain(ctx: Context, bubbleId: String): PoolSlot {
        evictLruIfNeededOnMain()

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
            slotToken = slotTokenSeq.incrementAndGet(),
            webView = webView,
            monochromeCssEnabled = true,
        )

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                val expectedGen = slot.navGen
                if (!isCurrentGeneration(bubbleId, slot, expectedGen)) return
                if (slot.terminalError != null || slot.phase == SlotPhase.ERROR || slot.phase == SlotPhase.HIBERNATED) return
                val current = linkStates[bubbleId] ?: return
                if (current.loadState == LinkLoadState.ERROR) return
                val clamped = newProgress.coerceIn(0, 100)
                val nextState = if (clamped < 100) LinkLoadState.LOADING else current.loadState
                if (current.loadProgress == clamped && current.loadState == nextState) return
                val updated = current.copy(loadState = nextState, loadProgress = clamped)
                linkStates[bubbleId] = updated
                publishLinks()
                notifyListeners(bubbleId, updated, getCachedArticle(bubbleId), null)
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                val expectedGen = slot.navGen
                if (!isCurrentGeneration(bubbleId, slot, expectedGen)) return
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
                val expectedGen = slot.navGen
                if (!isCurrentGeneration(bubbleId, slot, expectedGen)) return
                if (slot.terminalError != null) return
                val current = linkStates[bubbleId] ?: return
                val resolvedDomain = url?.let { extractDomain(it) } ?: current.domain
                val updatedAliases = appendRedirectAlias(current, url)
                val updated = current.copy(
                    finalUrl = url ?: current.finalUrl,
                    domain = resolvedDomain,
                    loadState = LinkLoadState.LOADING,
                    loadProgress = current.loadProgress?.coerceAtLeast(10) ?: 10,
                    redirectAliasKeys = updatedAliases,
                )
                linkStates[bubbleId] = updated
                publishLinks()
                notifyListeners(bubbleId, updated, getCachedArticle(bubbleId), null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                val expectedGen = slot.navGen
                if (!isCurrentGeneration(bubbleId, slot, expectedGen)) return
                cancelSlotTimersOnMain(slot)
                slot.lastTouchedMs = System.currentTimeMillis()

                // Preserve terminal HTTP / network errors; never overwrite ERROR with READY.
                if (slot.terminalError != null || slot.phase == SlotPhase.ERROR) {
                    pumpQueueOnMain()
                    return
                }

                val current = linkStates[bubbleId] ?: return
                val finalUrl = url?.takeIf { it.isNotBlank() && it != "about:blank" }
                    ?: current.finalUrl
                    ?: current.url
                val domain = extractDomain(finalUrl) ?: current.domain ?: "web"
                val updatedAliases = appendRedirectAlias(current, finalUrl)
                linkStates[bubbleId] = current.copy(
                    finalUrl = finalUrl,
                    domain = domain,
                    redirectAliasKeys = updatedAliases,
                )

                if (view != null) {
                    if (slot.monochromeCssEnabled) {
                        applyMonochromeCss(view, true)
                    }
                    // Transition to protected EXTRACTING state so LRU eviction cannot destroy
                    // this WebView while evaluateJavascript + background JSON parsing run.
                    slot.phase = SlotPhase.EXTRACTING
                    extractArticleFromWebViewOnMain(
                        webView = view,
                        bubbleId = bubbleId,
                        originalUrl = current.url,
                        finalUrl = finalUrl,
                        domain = domain,
                        slot = slot,
                        navGen = expectedGen,
                        attempt = 1,
                    )
                } else {
                    slot.phase = SlotPhase.ERROR
                    slot.terminalError = "Reader could not extract article content"
                    val failed = current.copy(
                        finalUrl = finalUrl,
                        domain = domain,
                        loadState = LinkLoadState.ERROR,
                        loadProgress = 0,
                        redirectAliasKeys = updatedAliases,
                    )
                    linkStates[bubbleId] = failed
                    publishLinks()
                    notifyListeners(bubbleId, failed, getCachedArticle(bubbleId), slot.terminalError)
                    pumpQueueOnMain()
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?,
            ) {
                if (request?.isForMainFrame != true) return
                val expectedGen = slot.navGen
                if (!isCurrentGeneration(bubbleId, slot, expectedGen)) return
                cancelSlotTimersOnMain(slot)

                val rawDesc = error?.description?.toString().orEmpty()
                val errMsg = if (rawDesc.contains("CLEARTEXT", ignoreCase = true)) {
                    CLEARTEXT_ERROR_MESSAGE
                } else {
                    rawDesc.ifBlank { "Page load failed" }
                }
                failSlotOnMain(slot, errMsg)
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?,
            ) {
                if (request?.isForMainFrame != true) return
                val statusCode = errorResponse?.statusCode ?: return
                if (statusCode < 400) return
                val expectedGen = slot.navGen
                if (!isCurrentGeneration(bubbleId, slot, expectedGen)) return
                cancelSlotTimersOnMain(slot)

                val reason = errorResponse.reasonPhrase?.takeIf { it.isNotBlank() }?.let { " $it" }.orEmpty()
                failSlotOnMain(slot, "HTTP $statusCode$reason — open in browser or tap Retry")
            }

            /**
             * CRITICAL P0 CRASH ISOLATION:
             * Never let a WebView renderer crash or OOM kill the host Sol:OS Bubbles process.
             * Detach & destroy the dead WebView, mark the link bubble as recoverable ERROR,
             * release the slot, pump the queue, and return `true`.
             */
            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?,
            ): Boolean {
                val didCrash = detail?.didCrash() == true
                val errMsg = if (didCrash) {
                    "Page renderer crashed — tap Retry or open in external browser"
                } else {
                    "Page renderer closed to free memory — tap Retry"
                }
                handleRenderProcessGoneOnMain(slot, view, errMsg)
                return true
            }
        }

        synchronized(slots) {
            slots[bubbleId] = slot
        }
        return slot
    }

    private fun handleRenderProcessGoneOnMain(
        affectedSlot: PoolSlot,
        crashedView: WebView?,
        errorMessage: String,
    ) {
        val bubbleId = affectedSlot.bubbleId
        // Detach & remove the crashed slot immediately so no further calls touch the dead renderer.
        synchronized(slots) {
            if (slots[bubbleId]?.slotToken == affectedSlot.slotToken) {
                slots.remove(bubbleId)
            }
        }
        cancelSlotTimersOnMain(affectedSlot)
        affectedSlot.phase = SlotPhase.DESTROYED
        affectedSlot.isAttached = false
        affectedSlot.terminalError = errorMessage
        activeNavGenByBubble[bubbleId] = generationSeq.incrementAndGet()

        val targetView = crashedView ?: affectedSlot.webView
        runCatching {
            (targetView.parent as? ViewGroup)?.removeView(targetView)
            targetView.destroy()
        }

        linkStates[bubbleId]?.let { current ->
            val failed = current.copy(
                loadState = LinkLoadState.ERROR,
                loadProgress = 0,
            )
            linkStates[bubbleId] = failed
            publishLinks()
            notifyListeners(bubbleId, failed, getCachedArticle(bubbleId), errorMessage)
        }
        pumpQueueOnMain()
    }

    private fun failSlotOnMain(slot: PoolSlot, errMsg: String) {
        val bubbleId = slot.bubbleId
        slot.phase = SlotPhase.ERROR
        slot.terminalError = errMsg
        val current = linkStates[bubbleId] ?: run {
            pumpQueueOnMain()
            return
        }
        val failed = current.copy(
            loadState = LinkLoadState.ERROR,
            loadProgress = 0,
        )
        linkStates[bubbleId] = failed
        publishLinks()
        notifyListeners(bubbleId, failed, getCachedArticle(bubbleId), errMsg)
        if (!slot.isAttached) {
            hibernateSlotOnMain(slot, stopActiveLoad = false)
        }
        pumpQueueOnMain()
    }

    private fun extractArticleFromWebViewOnMain(
        webView: WebView,
        bubbleId: String,
        originalUrl: String,
        finalUrl: String,
        domain: String,
        slot: PoolSlot,
        navGen: Long,
        attempt: Int,
    ) {
        if (!isCurrentGeneration(bubbleId, slot, navGen)) return
        cancelSlotTimersOnMain(slot)

        // Guard extraction with a bounded deadline so a hung renderer never locks a load slot.
        val extractTimeout = Runnable {
            if (!isCurrentGeneration(bubbleId, slot, navGen)) return@Runnable
            if (slot.phase != SlotPhase.EXTRACTING) return@Runnable
            failSlotOnMain(slot, "Reader extraction timed out — switch to Web view or open in browser")
        }
        slot.timeoutRunnable = extractTimeout
        mainHandler?.postDelayed(extractTimeout, extractTimeoutMs)

        val fallbackTitle = runCatching { webView.title }.getOrNull()
        runCatching {
            webView.evaluateJavascript(READABILITY_EXTRACTOR_JS) { rawResult ->
                if (!isCurrentGeneration(bubbleId, slot, navGen)) return@evaluateJavascript
                // Parse extracted JSON strictly off the Main thread to protect DC-1 60-120Hz frame budget.
                runCatching {
                    parseExecutor.execute {
                        val parsed = parseExtractedArticleJson(
                            rawJsResult = rawResult,
                            originalUrl = originalUrl,
                            finalUrl = finalUrl,
                            fallbackDomain = domain,
                            fallbackTitle = fallbackTitle,
                        )
                        postToMain {
                            onArticleParsedOnMain(
                                bubbleId = bubbleId,
                                originalUrl = originalUrl,
                                finalUrl = finalUrl,
                                domain = domain,
                                fallbackTitle = fallbackTitle,
                                slot = slot,
                                navGen = navGen,
                                attempt = attempt,
                                parsed = parsed,
                            )
                        }
                    }
                }.onFailure {
                    postToMain {
                        if (isCurrentGeneration(bubbleId, slot, navGen)) {
                            failSlotOnMain(slot, "Reader parser unavailable")
                        }
                    }
                }
            }
        }.onFailure {
            if (isCurrentGeneration(bubbleId, slot, navGen)) {
                failSlotOnMain(slot, "Unable to extract article from page")
            }
        }
    }

    private fun onArticleParsedOnMain(
        bubbleId: String,
        originalUrl: String,
        finalUrl: String,
        domain: String,
        fallbackTitle: String?,
        slot: PoolSlot,
        navGen: Long,
        attempt: Int,
        parsed: ExtractedArticle?,
    ) {
        if (!isCurrentGeneration(bubbleId, slot, navGen)) return
        cancelSlotTimersOnMain(slot)

        // If client-rendered SPA content has not settled yet, perform ONE bounded delayed retry.
        val hasUsableText = parsed != null && parsed.textContent.trim().length >= MIN_USABLE_ARTICLE_CHARS
        if (!hasUsableText && attempt < MAX_EXTRACTION_ATTEMPTS && slot.phase == SlotPhase.EXTRACTING) {
            val retryTask = Runnable {
                if (!isCurrentGeneration(bubbleId, slot, navGen)) return@Runnable
                if (slot.phase != SlotPhase.EXTRACTING) return@Runnable
                extractArticleFromWebViewOnMain(
                    webView = slot.webView,
                    bubbleId = bubbleId,
                    originalUrl = originalUrl,
                    finalUrl = finalUrl,
                    domain = domain,
                    slot = slot,
                    navGen = navGen,
                    attempt = attempt + 1,
                )
            }
            slot.retryExtractRunnable = retryTask
            mainHandler?.postDelayed(retryTask, DYNAMIC_CONTENT_RETRY_DELAY_MS)
            return
        }

        val current = linkStates[bubbleId] ?: run {
            pumpQueueOnMain()
            return
        }

        if (!hasUsableText || parsed == null) {
            // Honest reporting: do NOT claim READY when no readable article text was extracted.
            slot.phase = SlotPhase.ERROR
            slot.terminalError = "No readable article text found — switch to Web view or open in browser"
            val failed = current.copy(
                finalUrl = finalUrl,
                title = current.title ?: fallbackTitle?.take(160) ?: domain,
                domain = domain,
                loadState = LinkLoadState.ERROR,
                loadProgress = 100,
            )
            linkStates[bubbleId] = failed
            publishLinks()
            notifyListeners(bubbleId, failed, null, slot.terminalError)
            if (!slot.isAttached) {
                hibernateSlotOnMain(slot, stopActiveLoad = false)
            }
            pumpQueueOnMain()
            return
        }

        putCachedArticle(bubbleId, parsed)
        slot.phase = SlotPhase.READY
        slot.lastTouchedMs = System.currentTimeMillis()

        val ready = current.copy(
            finalUrl = finalUrl,
            title = parsed.title.take(160),
            domain = parsed.domain,
            loadState = LinkLoadState.READY,
            loadProgress = 100,
            readingTimeMin = parsed.readingTimeMin,
        )
        linkStates[bubbleId] = ready
        publishLinks()
        notifyListeners(bubbleId, ready, parsed, null)

        // Battery-safe MT8781 hibernation: pause background WebView once extracted unless
        // the user currently has Full WebView attached on screen.
        if (!slot.isAttached) {
            hibernateSlotOnMain(slot, stopActiveLoad = false)
            val hibernated = ready.copy(loadState = LinkLoadState.HIBERNATED)
            linkStates[bubbleId] = hibernated
            publishLinks()
            notifyListeners(bubbleId, hibernated, parsed, null)
        }
        pumpQueueOnMain()
    }

    private fun hibernateSlotOnMain(slot: PoolSlot, stopActiveLoad: Boolean) {
        cancelSlotTimersOnMain(slot)
        if (stopActiveLoad) {
            // Invalidate in-flight navigation callbacks and halt network/JS work cleanly.
            val bumped = generationSeq.incrementAndGet()
            slot.navGen = bumped
            if (activeNavGenByBubble.containsKey(slot.bubbleId)) {
                activeNavGenByBubble[slot.bubbleId] = bumped
            }
            runCatching { slot.webView.stopLoading() }
        }
        if (slot.phase != SlotPhase.DESTROYED) {
            slot.phase = SlotPhase.HIBERNATED
        }
        slot.webView.visibility = View.GONE
        runCatching { slot.webView.evaluateJavascript(JS_HIBERNATE_SCRIPT, null) }
        runCatching { slot.webView.onPause() }
    }

    private fun evictLruIfNeededOnMain() {
        val toDestroy = mutableListOf<PoolSlot>()
        synchronized(slots) {
            while (slots.size >= maxActiveWebViews) {
                // Protect attached, loading, AND extracting slots from LRU eviction.
                val victim = slots.entries
                    .filter { !it.value.isAttached && !it.value.occupiesLoadSlot }
                    .minByOrNull { it.value.lastTouchedMs }
                    ?: break
                slots.remove(victim.key)
                toDestroy.add(victim.value)
            }
        }
        toDestroy.forEach { destroySlotOnMain(it) }
    }

    private fun destroySlotOnMain(slot: PoolSlot) {
        cancelSlotTimersOnMain(slot)
        slot.phase = SlotPhase.DESTROYED
        slot.isAttached = false
        val webView = slot.webView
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

    private fun cancelSlotTimersOnMain(slot: PoolSlot) {
        slot.timeoutRunnable?.let { mainHandler?.removeCallbacks(it) }
        slot.timeoutRunnable = null
        slot.retryExtractRunnable?.let { mainHandler?.removeCallbacks(it) }
        slot.retryExtractRunnable = null
    }

    private fun isCurrentGeneration(bubbleId: String, slot: PoolSlot, expectedGen: Long): Boolean {
        if (slot.phase == SlotPhase.DESTROYED) return false
        if (slot.navGen != expectedGen) return false
        val activeGen = activeNavGenByBubble[bubbleId] ?: return false
        if (activeGen != expectedGen) return false
        val registered = synchronized(slots) { slots[bubbleId] } ?: return false
        return registered.slotToken == slot.slotToken
    }

    private fun isCleartextHttpBlocked(rawUrl: String): Boolean {
        if (!rawUrl.startsWith("http://", ignoreCase = true)) return false
        val host = runCatching { URI(rawUrl).host }.getOrNull()?.takeIf { it.isNotBlank() } ?: return false
        return runCatching {
            !NetworkSecurityPolicy.getInstance().isCleartextTrafficPermitted(host)
        }.getOrDefault(false)
    }

    private fun appendRedirectAlias(current: LinkTarget, observedUrl: String?): List<String> {
        if (observedUrl.isNullOrBlank() || observedUrl == "about:blank") return current.redirectAliasKeys
        val canonicalObserved = LinkTarget.canonicalizeUrl(observedUrl)
        if (canonicalObserved == current.canonicalUrlKey() || canonicalObserved in current.redirectAliasKeys) {
            return current.redirectAliasKeys
        }
        return (current.redirectAliasKeys + canonicalObserved).takeLast(MAX_REDIRECT_ALIASES)
    }

    private fun putCachedArticle(bubbleId: String, article: ExtractedArticle) {
        synchronized(articleLock) {
            articleCache.remove(bubbleId)?.let { old ->
                totalArticleBytes = (totalArticleBytes - old.estimatedSizeBytes()).coerceAtLeast(0)
            }
            val newSize = article.estimatedSizeBytes()
            articleCache[bubbleId] = article
            totalArticleBytes += newSize

            // Evict least-recently-used cached articles until within byte budget (keep newest entry).
            val iter = articleCache.entries.iterator()
            while (totalArticleBytes > maxArticleCacheBytes && articleCache.size > 1 && iter.hasNext()) {
                val oldest = iter.next()
                if (oldest.key == bubbleId) continue
                totalArticleBytes = (totalArticleBytes - oldest.value.estimatedSizeBytes()).coerceAtLeast(0)
                iter.remove()
            }
        }
        publishArticles()
    }

    private fun removeCachedArticle(bubbleId: String) {
        val removed = synchronized(articleLock) {
            val old = articleCache.remove(bubbleId)
            if (old != null) {
                totalArticleBytes = (totalArticleBytes - old.estimatedSizeBytes()).coerceAtLeast(0)
            }
            old != null
        }
        if (removed) publishArticles()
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

    private fun postToMain(block: () -> Unit) {
        mainHandler?.post(block)
    }

    private fun publishLinks() {
        _linksFlow.value = HashMap(linkStates)
    }

    private fun publishArticles() {
        val snapshot = synchronized(articleLock) { HashMap(articleCache) }
        _articlesFlow.value = snapshot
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
        const val DEFAULT_MAX_ARTICLE_CACHE_BYTES: Int = 4 * 1024 * 1024 // 4 MB LRU budget
        const val DEFAULT_LOAD_TIMEOUT_MS: Long = 25_000L
        const val DEFAULT_EXTRACT_TIMEOUT_MS: Long = 6_000L

        private const val MAX_PENDING_QUEUE_SIZE: Int = 24
        private const val MAX_REDIRECT_ALIASES: Int = 6
        private const val MAX_EXTRACTION_ATTEMPTS: Int = 2
        private const val DYNAMIC_CONTENT_RETRY_DELAY_MS: Long = 900L
        private const val MIN_USABLE_ARTICLE_CHARS: Int = 40
        private const val WORDS_PER_MINUTE: Double = 220.0
        private const val MAX_PARSED_TEXT_CHARS: Int = 32_000
        private const val MAX_PARSED_BLOCKS: Int = 120
        private const val MAX_SINGLE_BLOCK_CHARS: Int = 2_400

        private const val CLEARTEXT_ERROR_MESSAGE: String =
            "Unencrypted HTTP is blocked by Android security policy — open in external browser"

        private val parserJson = Json { ignoreUnknownKeys = true }

        /**
         * Bounded Readability-style DOM extractor returning BOTH structured Reader blocks
         * (headings, subheadings, blockquotes, code blocks, list items, paragraphs) AND plain
         * `cleanParagraphs`, capped at 32,000 total characters inside JS to protect memory.
         */
        internal val READABILITY_EXTRACTOR_JS: String = """
            (function() {
              try {
                var MAX_TOTAL = 32000;
                var MAX_BLOCKS = 120;
                var MAX_BLOCK_LEN = 2400;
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
                var blocks = [];
                var paragraphs = [];
                var totalChars = 0;
                if (root) {
                  var nodes = root.querySelectorAll('h1, h2, h3, h4, p, blockquote, pre, li');
                  for (var i = 0; i < nodes.length && blocks.length < MAX_BLOCKS && totalChars < MAX_TOTAL; i++) {
                    var el = nodes[i];
                    var tag = (el.tagName || '').toUpperCase();
                    if (el.closest('nav, footer, aside, header, .nav, .footer, .sidebar, .ad, [aria-hidden="true"]')) continue;
                    if (tag === 'P' && el.closest('blockquote, li, pre')) continue;
                    var raw = tag === 'PRE'
                      ? (el.innerText || '').replace(/\r\n/g, '\n').trim()
                      : (el.innerText || '').replace(/\s+/g, ' ').trim();
                    var minLen = (tag === 'H1' || tag === 'H2' || tag === 'H3' || tag === 'H4') ? 4 : (tag === 'PRE' ? 8 : 20);
                    if (raw.length < minLen) continue;
                    if (tag === 'H1' && title && raw === title) continue;
                    var clipped = raw.slice(0, Math.min(MAX_BLOCK_LEN, MAX_TOTAL - totalChars));
                    if (!clipped) continue;
                    var kind = 'paragraph';
                    if (tag === 'H1' || tag === 'H2') kind = 'heading';
                    else if (tag === 'H3' || tag === 'H4') kind = 'subheading';
                    else if (tag === 'BLOCKQUOTE') kind = 'blockquote';
                    else if (tag === 'PRE') kind = 'code';
                    else if (tag === 'LI') kind = 'list_item';
                    blocks.push({ kind: kind, text: clipped });
                    paragraphs.push(clipped);
                    totalChars += clipped.length;
                  }
                  if (blocks.length === 0) {
                    var fallbackText = (root.innerText || '').replace(/\s+/g, ' ').trim().slice(0, 8000);
                    if (fallbackText.length >= 40) {
                      blocks.push({ kind: 'paragraph', text: fallbackText });
                      paragraphs.push(fallbackText);
                    }
                  }
                }
                var textContent = paragraphs.join('\n\n').slice(0, MAX_TOTAL);
                var words = textContent ? textContent.split(/\s+/).filter(Boolean).length : 0;
                return JSON.stringify({
                  title: title.slice(0, 160),
                  byline: byline ? byline.slice(0, 96) : null,
                  domain: location.hostname || '',
                  textContent: textContent,
                  cleanParagraphs: paragraphs,
                  blocks: blocks,
                  wordCount: words,
                  readingTimeMin: Math.max(1, Math.ceil(words / 220))
                });
              } catch (e) {
                return JSON.stringify({ title: document.title || '', domain: location.hostname || '', textContent: '', cleanParagraphs: [], blocks: [], wordCount: 0, readingTimeMin: 1 });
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
         * JS string results in quotes with escaped JSON inside). Parses BOTH structured [ReaderBlock]s
         * and plain `cleanParagraphs`, enforcing strict total character bounds and rejecting empty pages.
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

            // Parse structured blocks with strict char & count caps.
            var remainingChars = MAX_PARSED_TEXT_CHARS
            val parsedBlocks = mutableListOf<ReaderBlock>()
            (unwrapped["blocks"] as? JsonArray)?.forEach { elem ->
                if (parsedBlocks.size >= MAX_PARSED_BLOCKS || remainingChars <= 0) return@forEach
                val obj = elem as? JsonObject ?: return@forEach
                val text = obj["text"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?.take(minOf(MAX_SINGLE_BLOCK_CHARS, remainingChars))
                    ?.takeIf { it.isNotEmpty() }
                    ?: return@forEach
                val kind = parseBlockKind(obj["kind"]?.jsonPrimitive?.contentOrNull)
                parsedBlocks.add(ReaderBlock(kind = kind, text = text))
                remainingChars -= text.length
            }

            // Parse cleanParagraphs (or derive from blocks if omitted), also bounded.
            val paragraphs: List<String> = if (parsedBlocks.isNotEmpty()) {
                parsedBlocks.map { it.text }
            } else {
                var paraBudget = MAX_PARSED_TEXT_CHARS
                val list = mutableListOf<String>()
                (unwrapped["cleanParagraphs"] as? JsonArray)?.forEach { elem ->
                    if (list.size >= MAX_PARSED_BLOCKS || paraBudget <= 0) return@forEach
                    val text = elem.jsonPrimitive.contentOrNull?.trim()
                        ?.take(minOf(MAX_SINGLE_BLOCK_CHARS, paraBudget))
                        ?.takeIf { it.isNotEmpty() }
                        ?: return@forEach
                    list.add(text)
                    paraBudget -= text.length
                }
                list
            }

            val finalBlocks = if (parsedBlocks.isNotEmpty()) {
                parsedBlocks
            } else {
                paragraphs.map { ReaderBlock(kind = ReaderBlockKind.PARAGRAPH, text = it) }
            }

            val textContent = unwrapped["textContent"]?.jsonPrimitive?.contentOrNull
                ?.trim()
                ?.take(MAX_PARSED_TEXT_CHARS)
                ?.takeIf { it.isNotBlank() }
                ?: paragraphs.joinToString("\n\n").take(MAX_PARSED_TEXT_CHARS)

            if (textContent.isBlank() && paragraphs.isEmpty() && finalBlocks.isEmpty()) {
                return null
            }

            val wordCount = unwrapped["wordCount"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
                ?: textContent.split(Regex("\\s+")).count { it.isNotBlank() }
            val readingTimeMin = unwrapped["readingTimeMin"]?.jsonPrimitive?.intOrNull?.takeIf { it > 0 }
                ?: ceil(wordCount / WORDS_PER_MINUTE).toInt().coerceAtLeast(1)

            return ExtractedArticle(
                url = originalUrl,
                finalUrl = finalUrl,
                title = title.take(160),
                byline = byline?.take(96),
                domain = domain.take(128),
                textContent = textContent,
                cleanParagraphs = paragraphs,
                blocks = finalBlocks,
                wordCount = wordCount,
                readingTimeMin = readingTimeMin.coerceAtLeast(1),
                extractedAtEpochMs = nowEpochMs,
            )
        }

        private fun parseBlockKind(raw: String?): ReaderBlockKind = when (raw?.lowercase()) {
            "heading", "h1", "h2" -> ReaderBlockKind.HEADING
            "subheading", "h3", "h4" -> ReaderBlockKind.SUBHEADING
            "blockquote", "quote" -> ReaderBlockKind.BLOCKQUOTE
            "code", "pre" -> ReaderBlockKind.CODE
            "list_item", "li" -> ReaderBlockKind.LIST_ITEM
            else -> ReaderBlockKind.PARAGRAPH
        }
    }
}
