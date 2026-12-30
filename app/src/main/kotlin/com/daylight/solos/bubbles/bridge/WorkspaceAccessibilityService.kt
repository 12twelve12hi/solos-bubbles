package com.daylight.solos.bubbles.bridge

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import com.daylight.solos.bubbles.core.model.ForegroundAppMetadata
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet

/**
 * Keyboard shortcuts supported by focused Sol:OS Bubbles overlay surfaces on the Daylight DC-1
 * physical keyboard (`Meta+B`, `Meta+1..5`, `Esc`).
 */
sealed class WorkspaceShortcut {
    data object ToggleRail : WorkspaceShortcut()
    data class SummonSlot(val slotIndex: Int) : WorkspaceShortcut() // 1..5
    data object CollapseActiveBubble : WorkspaceShortcut()
}

/**
 * Honest runtime capability report for [WorkspaceAccessibilityService].
 */
data class AccessibilityCapabilityStatus(
    val serviceConnected: Boolean,
    val observesWindowStateChanged: Boolean,
    val canRetrieveWindowContent: Boolean = false,
    val globalKeyFilteringSupported: Boolean = false,
    val imeWindowHeuristicActive: Boolean = false,
    val note: String,
)

/**
 * Listener for privacy-filtered foreground app changes and service lifecycle updates.
 */
interface WorkspaceObserverListener {
    fun onForegroundAppChanged(app: ForegroundAppMetadata) = Unit
    fun onImeWindowChanged(imeVisible: Boolean) = Unit
    fun onServiceConnectedChanged(connected: Boolean) = Unit
}

/**
 * Listener handling DC-1 physical keyboard shortcuts (`Meta+B`, `Meta+1..5`, `Esc`) dispatched
 * from focused overlay roots via [WorkspaceAccessibilityService.dispatchOverlayKeyEvent].
 */
fun interface KeyboardShortcutListener {
    fun onShortcut(shortcut: WorkspaceShortcut): Boolean
}

/**
 * Minimal, zero-typing-latency Android 13 [AccessibilityService] observing ONLY
 * [AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED] with `canRetrieveWindowContent="false"`.
 *
 * CRITICAL DC-1 LIVEPAPER INVARIANT:
 * - Never declares or enables `FLAG_REQUEST_TOUCH_EXPLORATION_MODE` or
 *   `FLAG_REQUEST_FILTER_KEY_EVENTS`, guaranteeing zero overhead on physical keyboard typing
 *   and zero risk of splitting key down/up sequences in foreground apps.
 * - Keyboard shortcuts (`Meta+B`, `Meta+1..5`, `Esc`) are dispatched solely from genuinely
 *   focused overlay views via [dispatchOverlayKeyEvent], or via OEM/Sol:OS system keybindings.
 */
class WorkspaceAccessibilityService : AccessibilityService() {

    private data class CachedAppMeta(
        val appLabel: String?,
        val category: String,
    )

    private val appMetaCache = ConcurrentHashMap<String, CachedAppMeta>()

    override fun onServiceConnected() {
        super.onServiceConnected()
        serviceRef = WeakReference(this)
        _isConnected.value = true
        observerListeners.forEach { runCatching { it.onServiceConnectedChanged(true) } }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        event ?: return
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString()?.takeIf { it.isNotBlank() } ?: return

        // Heuristic soft-IME window detection without inspecting any window content or keystrokes.
        if (isInputMethodPackage(pkg)) {
            if (!_imeWindowVisible.value) {
                _imeWindowVisible.value = true
                observerListeners.forEach { runCatching { it.onImeWindowChanged(true) } }
            }
            return
        }

        // Ignore our own overlay shell & SystemUI chrome when computing foreground user app.
        if (pkg == packageName || pkg == "com.android.systemui") {
            return
        }

        val activityClass = event.className?.toString()?.takeIf { it.isNotBlank() }
        val current = _foregroundApp.value

        // If the user switched to a different app package, reset soft-IME heuristic;
        // do not clear IME merely because the SAME foreground app emitted a dialog/window event.
        if (_imeWindowVisible.value && current != null && current.packageName != pkg) {
            _imeWindowVisible.value = false
            observerListeners.forEach { runCatching { it.onImeWindowChanged(false) } }
        }

        // Suppress duplicate emissions when both package and activity class are unchanged.
        if (current != null && current.packageName == pkg && current.activityClass == activityClass) {
            return
        }

        if (current != null && current.packageName != pkg) {
            _previousForegroundApp.value = current
        }

        val meta = resolveCachedAppMeta(pkg)
        val metadata = ForegroundAppMetadata(
            packageName = pkg,
            appLabel = meta.appLabel,
            activityClass = activityClass,
            category = meta.category,
            isPrivacyFiltered = true,
        )
        _foregroundApp.value = metadata
        observerListeners.forEach { runCatching { it.onForegroundAppChanged(metadata) } }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        if (serviceRef.get() === this) {
            serviceRef = WeakReference(null)
        }
        _isConnected.value = false
        if (_imeWindowVisible.value) {
            _imeWindowVisible.value = false
            observerListeners.forEach { runCatching { it.onImeWindowChanged(false) } }
        }
        observerListeners.forEach { runCatching { it.onServiceConnectedChanged(false) } }
        super.onDestroy()
    }

    /**
     * Performs a clean Android 13 global Back action.
     */
    fun performBackAction(): Boolean = performGlobalAction(GLOBAL_ACTION_BACK)

    /**
     * Performs a clean Android 13 global Home action.
     */
    fun performHomeAction(): Boolean = performGlobalAction(GLOBAL_ACTION_HOME)

    /**
     * Returns focus cleanly to the previous foreground app when a bubble collapses to dock.
     */
    fun collapseToPreviousAppInternal(fallbackToBack: Boolean = false): Boolean {
        val prev = _previousForegroundApp.value
        if (prev != null && prev.packageName != packageName) {
            val intent = packageManager.getLaunchIntentForPackage(prev.packageName)
            if (intent != null) {
                intent.addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
                if (runCatching { startActivity(intent) }.isSuccess) {
                    return true
                }
            }
        }
        return if (fallbackToBack) performGlobalAction(GLOBAL_ACTION_BACK) else false
    }

    private fun resolveCachedAppMeta(pkg: String): CachedAppMeta {
        appMetaCache[pkg]?.let { return it }
        if (appMetaCache.size >= MAX_APP_META_CACHE) {
            appMetaCache.clear()
        }
        val appInfo = runCatching {
            packageManager.getApplicationInfo(
                pkg,
                PackageManager.ApplicationInfoFlags.of(0L),
            )
        }.getOrNull()
        val label = appInfo?.let {
            runCatching { packageManager.getApplicationLabel(it)?.toString()?.take(48) }.getOrNull()
        }
        val category = inferPrivacySafeCategory(pkg, appInfo)
        return CachedAppMeta(appLabel = label, category = category).also {
            appMetaCache[pkg] = it
        }
    }

    private fun inferPrivacySafeCategory(pkg: String, appInfo: ApplicationInfo?): String {
        val lower = pkg.lowercase()
        return when {
            lower.contains("kindle") || lower.contains("readwise") || lower.contains("reader") ||
                lower.contains("koreader") || lower.contains("feedly") || lower.contains("pocket") ||
                lower.contains("moonreader") -> "reading"
            lower.contains("obsidian") || lower.contains("notion") || lower.contains("notes") ||
                lower.contains("logseq") || lower.contains("keep") || lower.contains("joplin") -> "notes"
            lower.contains("docs") || lower.contains("iawriter") || lower.contains("writer") ||
                lower.contains("markdown") -> "writing"
            lower.contains("telegram") || lower.contains("signal") || lower.contains("whatsapp") ||
                lower.contains("messaging") || lower.contains("slack") || lower.contains("discord") ||
                lower.contains("mail") || lower.contains("gm") -> "messaging"
            lower.contains("chrome") || lower.contains("firefox") || lower.contains("browser") ||
                lower.contains("brave") || lower.contains("duckduckgo") || lower.contains("vivaldi") -> "browser"
            lower.startsWith("com.android.") || lower.startsWith("android") -> "system"
            appInfo != null -> when (appInfo.category) {
                ApplicationInfo.CATEGORY_NEWS -> "reading"
                ApplicationInfo.CATEGORY_SOCIAL -> "messaging"
                ApplicationInfo.CATEGORY_PRODUCTIVITY -> "notes"
                else -> "other"
            }
            else -> "other"
        }
    }

    private fun isInputMethodPackage(pkg: String): Boolean {
        val lower = pkg.lowercase()
        return lower.contains("inputmethod") ||
            lower.contains("virtualkeyboard") ||
            lower.contains("keyboard") ||
            lower.contains(".ime")
    }

    companion object {
        private const val MAX_APP_META_CACHE: Int = 128

        private var serviceRef: WeakReference<WorkspaceAccessibilityService> = WeakReference(null)

        private val observerListeners: CopyOnWriteArraySet<WorkspaceObserverListener> =
            CopyOnWriteArraySet()

        private val shortcutListeners: CopyOnWriteArraySet<KeyboardShortcutListener> =
            CopyOnWriteArraySet()

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _foregroundApp = MutableStateFlow<ForegroundAppMetadata?>(null)
        val foregroundApp: StateFlow<ForegroundAppMetadata?> = _foregroundApp.asStateFlow()

        private val _previousForegroundApp = MutableStateFlow<ForegroundAppMetadata?>(null)
        val previousForegroundApp: StateFlow<ForegroundAppMetadata?> = _previousForegroundApp.asStateFlow()

        private val _imeWindowVisible = MutableStateFlow(false)
        val imeWindowVisible: StateFlow<Boolean> = _imeWindowVisible.asStateFlow()

        fun addObserverListener(listener: WorkspaceObserverListener) {
            observerListeners.add(listener)
        }

        fun removeObserverListener(listener: WorkspaceObserverListener) {
            observerListeners.remove(listener)
        }

        fun addShortcutListener(listener: KeyboardShortcutListener) {
            shortcutListeners.add(listener)
        }

        fun removeShortcutListener(listener: KeyboardShortcutListener) {
            shortcutListeners.remove(listener)
        }

        /**
         * Returns an honest capability report for `/health`, diagnostics, and the Companion Console.
         */
        fun capabilityStatus(): AccessibilityCapabilityStatus {
            val connected = _isConnected.value
            return AccessibilityCapabilityStatus(
                serviceConnected = connected,
                observesWindowStateChanged = connected,
                canRetrieveWindowContent = false,
                globalKeyFilteringSupported = false,
                imeWindowHeuristicActive = connected && _imeWindowVisible.value,
                note = if (connected) {
                    "Zero-key-latency TYPE_WINDOW_STATE_CHANGED observer active; shortcuts apply inside focused overlay surfaces."
                } else {
                    "Accessibility observer not connected; foreground app tracking inactive."
                },
            )
        }

        /**
         * Pure O(1) shortcut matcher for genuinely focused overlay views (`BubbleRailOverlay`,
         * `LinkReaderCard`, `MicroToolCard`). Never installed as a global accessibility key filter.
         */
        fun matchShortcut(event: KeyEvent): WorkspaceShortcut? {
            if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount > 0) return null
            val keyCode = event.keyCode
            if (keyCode == KeyEvent.KEYCODE_ESCAPE) {
                if (!event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed) {
                    return WorkspaceShortcut.CollapseActiveBubble
                }
                return null
            }
            if (!event.isMetaPressed) return null
            return when (keyCode) {
                KeyEvent.KEYCODE_B -> WorkspaceShortcut.ToggleRail
                KeyEvent.KEYCODE_1 -> WorkspaceShortcut.SummonSlot(1)
                KeyEvent.KEYCODE_2 -> WorkspaceShortcut.SummonSlot(2)
                KeyEvent.KEYCODE_3 -> WorkspaceShortcut.SummonSlot(3)
                KeyEvent.KEYCODE_4 -> WorkspaceShortcut.SummonSlot(4)
                KeyEvent.KEYCODE_5 -> WorkspaceShortcut.SummonSlot(5)
                else -> null
            }
        }

        /**
         * Allows focused overlay views (`BubbleRailOverlay`, `LinkReaderCard`, `MicroToolCard`)
         * to dispatch DC-1 keyboard shortcuts through the registered [KeyboardShortcutListener] pipeline.
         */
        fun dispatchOverlayKeyEvent(event: KeyEvent): Boolean {
            val shortcut = matchShortcut(event) ?: return false
            return dispatchShortcut(shortcut)
        }

        fun performBack(): Boolean = serviceRef.get()?.performBackAction() ?: false

        fun performHome(): Boolean = serviceRef.get()?.performHomeAction() ?: false

        fun collapseToPreviousApp(fallbackToBack: Boolean = false): Boolean =
            serviceRef.get()?.collapseToPreviousAppInternal(fallbackToBack) ?: false

        private fun dispatchShortcut(shortcut: WorkspaceShortcut): Boolean {
            for (listener in shortcutListeners) {
                val handled = runCatching { listener.onShortcut(shortcut) }.getOrDefault(false)
                if (handled) return true
            }
            return false
        }
    }
}
