package com.daylight.solos.bubbles.bridge

import android.app.ActivityOptions
import android.app.Notification
import android.app.PendingIntent
import android.content.ComponentName
import android.graphics.Rect
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Privacy-filtered conversation target metadata extracted from Android 13 notifications.
 *
 * PRIVACY INVARIANT:
 * Stores ONLY conversation metadata (package, title, shortcutId, locusId, key, unread count,
 * timestamp). Message text payloads are NEVER populated unless
 * [BubbleNotificationListenerService.allowMessageTextPreview] is explicitly opted in by the user,
 * and all cached previews are scrubbed immediately when toggled back to `false`.
 */
data class ActiveConversationNotification(
    val notificationKey: String,
    val packageName: String,
    val conversationTitle: String,
    val shortcutId: String? = null,
    val locusId: String? = null,
    val unreadCount: Int = 1,
    val timestampEpochMs: Long = 0L,
    val hasBubbleMetadata: Boolean = false,
    val hasContentIntent: Boolean = false,
    val isActive: Boolean = true,
    val previewSnippet: String? = null,
    val hasBubbleIntent: Boolean = false,
    val bubbleShortcutId: String? = null,
    val unreadCountExact: Boolean = true,
) {
    /** True when either a live bubble PendingIntent or a live content PendingIntent is cached. */
    val hasLaunchableIntent: Boolean get() = hasBubbleIntent || hasContentIntent
}

/**
 * Listener interface for controlplane/UI consumers reacting to live conversation notifications.
 */
interface ConversationNotificationListener {
    fun onConversationUpdated(conversation: ActiveConversationNotification) = Unit
    fun onConversationRemoved(notificationKey: String, packageName: String) = Unit
    fun onSnapshotReconciled(active: List<ActiveConversationNotification>) = Unit
    fun onListenerConnectionChanged(connected: Boolean) = Unit
}

/**
 * Android 13 [NotificationListenerService] tracking MessagingStyle, BubbleMetadata, shortcutId,
 * LocusId, and activity PendingIntents to power Targeted Conversation Bubbles.
 */
class BubbleNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        _isConnected.value = true
        reconcileActiveNotificationsSnapshot()
        listeners.forEach { runCatching { it.onListenerConnectionChanged(true) } }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        _isConnected.value = false

        // Clear all stale live PendingIntents immediately and mark active entries inactive so
        // callers never attempt to launch cancelled intents or display stale unread counts.
        contentIntents.clear()
        bubbleIntents.clear()
        val previouslyActive = ArrayList(activeConversations.values)
        activeConversations.clear()
        for (conv in previouslyActive) {
            recordRecentConversation(
                conv.copy(
                    isActive = false,
                    hasContentIntent = false,
                    hasBubbleIntent = false,
                    unreadCount = 0,
                    previewSnippet = if (allowMessageTextPreview.get()) conv.previewSnippet else null,
                ),
            )
        }
        publishSnapshots()

        for (conv in previouslyActive) {
            listeners.forEach { runCatching { it.onConversationRemoved(conv.notificationKey, conv.packageName) } }
        }
        listeners.forEach { runCatching { it.onSnapshotReconciled(emptyList()) } }
        listeners.forEach { runCatching { it.onListenerConnectionChanged(false) } }

        // Ask Android 13 to rebind this NotificationListenerService cleanly when permitted.
        runCatching {
            requestRebind(ComponentName(this, BubbleNotificationListenerService::class.java))
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        val extracted = extractConversation(sbn)
        if (extracted == null) {
            // If an existing tracked conversation notification was replaced with a non-conversation
            // notification sharing the same key, invalidate the previous entry cleanly.
            removeActiveKey(sbn.key, notifyListeners = true)
            return
        }

        val (record, contentPi, bubblePi) = extracted
        activeConversations[sbn.key] = record
        if (contentPi != null) {
            contentIntents[sbn.key] = contentPi
        } else {
            contentIntents.remove(sbn.key)
        }
        if (bubblePi != null) {
            bubbleIntents[sbn.key] = bubblePi
        } else {
            bubbleIntents.remove(sbn.key)
        }
        recordRecentConversation(record)
        publishSnapshots()
        listeners.forEach { runCatching { it.onConversationUpdated(record) } }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn ?: return
        removeActiveKey(sbn.key, notifyListeners = true)
    }

    private fun removeActiveKey(notificationKey: String, notifyListeners: Boolean) {
        contentIntents.remove(notificationKey)
        bubbleIntents.remove(notificationKey)
        val removed = activeConversations.remove(notificationKey) ?: return
        recordRecentConversation(
            removed.copy(
                isActive = false,
                hasContentIntent = false,
                hasBubbleIntent = false,
                unreadCount = 0,
            ),
        )
        publishSnapshots()
        if (notifyListeners) {
            listeners.forEach { runCatching { it.onConversationRemoved(notificationKey, removed.packageName) } }
        }
    }

    /**
     * Reconciles the full active notification snapshot in a single batch on listener reconnect:
     * builds temporary maps once, retires disappeared keys, publishes once, and notifies listeners.
     */
    private fun reconcileActiveNotificationsSnapshot() {
        val currentSbns = runCatching { activeNotifications }.getOrNull() ?: return

        val previousActive = HashMap(activeConversations)
        val nextActive = LinkedHashMap<String, ActiveConversationNotification>(currentSbns.size)
        val nextContentIntents = HashMap<String, PendingIntent>()
        val nextBubbleIntents = HashMap<String, PendingIntent>()

        for (sbn in currentSbns) {
            val extracted = extractConversation(sbn) ?: continue
            val (record, contentPi, bubblePi) = extracted
            val existing = nextActive[sbn.key]
            if (existing == null || record.timestampEpochMs >= existing.timestampEpochMs) {
                nextActive[sbn.key] = record
                if (contentPi != null) nextContentIntents[sbn.key] = contentPi
                if (bubblePi != null) nextBubbleIntents[sbn.key] = bubblePi
            }
        }

        // Replace live registries cleanly.
        activeConversations.clear()
        activeConversations.putAll(nextActive)
        contentIntents.clear()
        contentIntents.putAll(nextContentIntents)
        bubbleIntents.clear()
        bubbleIntents.putAll(nextBubbleIntents)

        // Retire any previously active notifications that disappeared while disconnected.
        val removedList = mutableListOf<ActiveConversationNotification>()
        for ((oldKey, oldConv) in previousActive) {
            if (!nextActive.containsKey(oldKey)) {
                removedList.add(oldConv)
                recordRecentConversation(
                    oldConv.copy(
                        isActive = false,
                        hasContentIntent = false,
                        hasBubbleIntent = false,
                        unreadCount = 0,
                    ),
                )
            }
        }

        for (conv in nextActive.values) {
            recordRecentConversation(conv)
        }

        // Single sort & publish for the entire reconciled snapshot.
        val sortedSnapshot = publishSnapshots()

        for (removed in removedList) {
            listeners.forEach { runCatching { it.onConversationRemoved(removed.notificationKey, removed.packageName) } }
        }
        listeners.forEach { runCatching { it.onSnapshotReconciled(sortedSnapshot) } }
        for (conv in sortedSnapshot) {
            listeners.forEach { runCatching { it.onConversationUpdated(conv) } }
        }
    }

    private data class ExtractedNotification(
        val record: ActiveConversationNotification,
        val contentIntent: PendingIntent?,
        val bubbleIntent: PendingIntent?,
    )

    private fun extractConversation(sbn: StatusBarNotification): ExtractedNotification? {
        val notification = sbn.notification ?: return null
        val extras = notification.extras ?: Bundle.EMPTY

        val bubbleMeta = notification.bubbleMetadata
        val hasBubbleMeta = bubbleMeta != null
        val bubbleShortcutId = bubbleMeta?.shortcutId?.takeIf { it.isNotBlank() }
        val bubblePendingIntent = bubbleMeta?.intent?.takeIf { isActivityPendingIntent(it) }
        val contentPendingIntent = notification.contentIntent?.takeIf { isActivityPendingIntent(it) }

        val isMessagingStyle = isMessagingNotification(notification, extras)
        val shortcutId = notification.shortcutId?.takeIf { it.isNotBlank() } ?: bubbleShortcutId
        val locusId = notification.locusId?.id?.takeIf { it.isNotBlank() }

        // Only track conversation-capable notifications (MessagingStyle, BubbleMetadata, shortcutId, or LocusId).
        if (!isMessagingStyle && !hasBubbleMeta && shortcutId == null && locusId == null) {
            return null
        }

        val title = extractConversationTitle(extras) ?: return null
        val (unreadCount, unreadExact) = extractUnreadCount(notification, extras)

        // Privacy filter: message text is strictly omitted unless explicitly toggled on.
        val snippet = if (allowMessageTextPreview.get()) {
            extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.take(MAX_PREVIEW_CHARS)
        } else {
            null
        }

        val record = ActiveConversationNotification(
            notificationKey = sbn.key,
            packageName = sbn.packageName,
            conversationTitle = title,
            shortcutId = shortcutId,
            locusId = locusId,
            unreadCount = unreadCount,
            timestampEpochMs = sbn.postTime,
            hasBubbleMetadata = hasBubbleMeta,
            hasContentIntent = contentPendingIntent != null,
            isActive = true,
            previewSnippet = snippet,
            hasBubbleIntent = bubblePendingIntent != null,
            bubbleShortcutId = bubbleShortcutId,
            unreadCountExact = unreadExact,
        )
        return ExtractedNotification(record, contentPendingIntent, bubblePendingIntent)
    }

    private fun isMessagingNotification(notification: Notification, extras: Bundle): Boolean {
        val template = extras.getString(Notification.EXTRA_TEMPLATE)
        if (template != null && template.contains("MessagingStyle", ignoreCase = true)) {
            return true
        }
        if (extras.containsKey(Notification.EXTRA_MESSAGES) ||
            extras.containsKey(Notification.EXTRA_CONVERSATION_TITLE)
        ) {
            return true
        }
        return notification.category == Notification.CATEGORY_MESSAGE
    }

    private fun extractConversationTitle(extras: Bundle): String? {
        val convTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()?.trim()
        if (!convTitle.isNullOrBlank()) return convTitle.take(MAX_TITLE_CHARS)
        val title = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()?.trim()
        if (!title.isNullOrBlank()) return title.take(MAX_TITLE_CHARS)
        return null
    }

    private fun extractUnreadCount(notification: Notification, extras: Bundle): Pair<Int, Boolean> {
        if (notification.number > 0) return notification.number to true
        @Suppress("DEPRECATION")
        val messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        if (messages != null && messages.isNotEmpty()) {
            // EXTRA_MESSAGES can contain historical context messages; treat as approximate.
            return messages.size to false
        }
        return 1 to false
    }

    companion object {
        private const val MAX_RECENT_CONVERSATIONS: Int = 64
        private const val MAX_TITLE_CHARS: Int = 48
        private const val MAX_PREVIEW_CHARS: Int = 96

        /**
         * Explicit opt-in flag for message text preview snippets. Defaults to `false` so raw
         * message bodies are never stored or exposed over the AI Control Plane API.
         *
         * Prefer calling [setAllowMessageTextPreview] so disabling previews immediately scrubs
         * all cached snippets in memory.
         */
        val allowMessageTextPreview: AtomicBoolean = AtomicBoolean(false)

        val activeConversations: ConcurrentHashMap<String, ActiveConversationNotification> =
            ConcurrentHashMap()

        private val recentConversations: ConcurrentHashMap<String, ActiveConversationNotification> =
            ConcurrentHashMap()

        private val contentIntents: ConcurrentHashMap<String, PendingIntent> =
            ConcurrentHashMap()

        private val bubbleIntents: ConcurrentHashMap<String, PendingIntent> =
            ConcurrentHashMap()

        private val listeners: CopyOnWriteArraySet<ConversationNotificationListener> =
            CopyOnWriteArraySet()

        private val _isConnected = MutableStateFlow(false)
        val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

        private val _activeConversationsFlow = MutableStateFlow<List<ActiveConversationNotification>>(emptyList())
        val activeConversationsFlow: StateFlow<List<ActiveConversationNotification>> =
            _activeConversationsFlow.asStateFlow()

        fun addListener(listener: ConversationNotificationListener) {
            listeners.add(listener)
        }

        fun removeListener(listener: ConversationNotificationListener) {
            listeners.remove(listener)
        }

        /**
         * Updates [allowMessageTextPreview] and immediately scrubs all cached message previews
         * across active and recent conversation records when set to `false`.
         */
        fun setAllowMessageTextPreview(enabled: Boolean) {
            allowMessageTextPreview.set(enabled)
            if (!enabled) {
                clearCachedMessagePreviews()
            }
        }

        /**
         * Immediately clears cached `previewSnippet` strings from all active and recent records
         * and republishes [activeConversationsFlow].
         */
        fun clearCachedMessagePreviews() {
            var changed = false
            for ((key, conv) in activeConversations.entries.toList()) {
                if (conv.previewSnippet != null) {
                    activeConversations[key] = conv.copy(previewSnippet = null)
                    changed = true
                }
            }
            for ((key, conv) in recentConversations.entries.toList()) {
                if (conv.previewSnippet != null) {
                    recentConversations[key] = conv.copy(previewSnippet = null)
                    changed = true
                }
            }
            if (changed) {
                publishSnapshots()
            }
        }

        /**
         * Returns all currently active and recently observed conversation targets (active first,
         * retaining the newest record per stable identity by explicit timestamp comparison).
         */
        fun listKnownConversations(includeInactiveRecent: Boolean = true): List<ActiveConversationNotification> {
            val merged = LinkedHashMap<String, ActiveConversationNotification>()
            activeConversations.values
                .sortedByDescending { it.timestampEpochMs }
                .forEach { conv ->
                    val key = stableLookupKey(conv)
                    val existing = merged[key]
                    if (existing == null || conv.timestampEpochMs > existing.timestampEpochMs) {
                        merged[key] = conv
                    }
                }
            if (includeInactiveRecent) {
                recentConversations.values
                    .sortedByDescending { it.timestampEpochMs }
                    .forEach { conv ->
                        val key = stableLookupKey(conv)
                        val existing = merged[key]
                        if (existing == null) {
                            merged[key] = conv
                        } else if (!existing.isActive && conv.timestampEpochMs > existing.timestampEpochMs) {
                            merged[key] = conv
                        }
                    }
            }
            return merged.values.toList()
        }

        fun getContentIntent(notificationKey: String): PendingIntent? = contentIntents[notificationKey]

        fun getBubbleIntent(notificationKey: String): PendingIntent? = bubbleIntents[notificationKey]

        fun hasLiveLaunchIntent(notificationKey: String): Boolean =
            bubbleIntents.containsKey(notificationKey) || contentIntents.containsKey(notificationKey)

        /**
         * Launches a live notification's bubble or content activity [PendingIntent], optionally
         * requesting Android 13 [boundsPx] via [ActivityOptions].
         *
         * Automatically purges cancelled [PendingIntent]s so callers advance cleanly to fallback tiers.
         */
        fun launchContentIntent(notificationKey: String, boundsPx: Rect? = null): Boolean {
            val bubblePi = bubbleIntents[notificationKey]
            val contentPi = contentIntents[notificationKey]

            if (bubblePi != null) {
                if (sendActivityPendingIntent(bubblePi, notificationKey, isBubble = true, boundsPx = boundsPx)) {
                    return true
                }
            }
            if (contentPi != null) {
                if (sendActivityPendingIntent(contentPi, notificationKey, isBubble = false, boundsPx = boundsPx)) {
                    return true
                }
            }
            return false
        }

        private fun sendActivityPendingIntent(
            pendingIntent: PendingIntent,
            notificationKey: String,
            isBubble: Boolean,
            boundsPx: Rect?,
        ): Boolean {
            if (!isActivityPendingIntent(pendingIntent)) {
                purgeIntent(notificationKey, isBubble)
                return false
            }
            val options = if (boundsPx != null) {
                ActivityOptions.makeBasic().apply {
                    launchBounds = boundsPx
                    runCatching {
                        val method = ActivityOptions::class.java.getMethod(
                            "setLaunchWindowingMode",
                            Int::class.javaPrimitiveType,
                        )
                        method.invoke(this, FreeformTaskLauncher.WINDOWING_MODE_FREEFORM)
                    }
                }.toBundle()
            } else {
                null
            }
            return try {
                pendingIntent.send(
                    null,
                    0,
                    null,
                    null,
                    null,
                    null,
                    options,
                )
                true
            } catch (_: PendingIntent.CanceledException) {
                purgeIntent(notificationKey, isBubble)
                false
            } catch (_: Throwable) {
                false
            }
        }

        private fun purgeIntent(notificationKey: String, isBubble: Boolean) {
            if (isBubble) {
                bubbleIntents.remove(notificationKey)
            } else {
                contentIntents.remove(notificationKey)
            }
            activeConversations[notificationKey]?.let { existing ->
                val updated = existing.copy(
                    hasBubbleIntent = bubbleIntents.containsKey(notificationKey),
                    hasContentIntent = contentIntents.containsKey(notificationKey),
                )
                activeConversations[notificationKey] = updated
                publishSnapshots()
            }
        }

        internal fun isActivityPendingIntent(pi: PendingIntent): Boolean {
            return runCatching {
                if (pi.isActivity) return@runCatching true
                // Guard for JVM/Robolectric mocks where all boolean getters return false by default.
                !pi.isBroadcast && !pi.isService && !pi.isForegroundService
            }.getOrDefault(true)
        }

        /**
         * Allows tests or local provisioning to seed/clear conversation entries cleanly.
         */
        internal fun putForTesting(
            conversation: ActiveConversationNotification,
            contentIntent: PendingIntent? = null,
            bubbleIntent: PendingIntent? = null,
        ) {
            val sanitized = if (allowMessageTextPreview.get()) {
                conversation
            } else {
                conversation.copy(previewSnippet = null)
            }
            activeConversations[sanitized.notificationKey] = sanitized
            if (contentIntent != null) contentIntents[sanitized.notificationKey] = contentIntent
            if (bubbleIntent != null) bubbleIntents[sanitized.notificationKey] = bubbleIntent
            recordRecentConversation(sanitized)
            publishSnapshots()
        }

        internal fun clearForTesting() {
            activeConversations.clear()
            recentConversations.clear()
            contentIntents.clear()
            bubbleIntents.clear()
            publishSnapshots()
        }

        private fun stableLookupKey(conv: ActiveConversationNotification): String {
            return buildString {
                append(conv.packageName)
                when {
                    !conv.shortcutId.isNullOrBlank() -> append(":sc:").append(conv.shortcutId)
                    !conv.locusId.isNullOrBlank() -> append(":locus:").append(conv.locusId)
                    else -> append(":title:").append(conv.conversationTitle.lowercase())
                }
            }
        }

        private fun recordRecentConversation(conv: ActiveConversationNotification) {
            val key = stableLookupKey(conv)
            recentConversations.compute(key) { _, existing ->
                when {
                    existing == null -> conv
                    conv.timestampEpochMs >= existing.timestampEpochMs -> conv
                    // Still allow an active->inactive state transition to clear stale unread counts.
                    existing.isActive && !conv.isActive -> existing.copy(
                        isActive = false,
                        hasContentIntent = false,
                        hasBubbleIntent = false,
                        unreadCount = 0,
                        previewSnippet = if (allowMessageTextPreview.get()) existing.previewSnippet else null,
                    )
                    else -> existing
                }
            }
            if (recentConversations.size > MAX_RECENT_CONVERSATIONS) {
                val oldestKey = recentConversations.entries
                    .minByOrNull { it.value.timestampEpochMs }
                    ?.key
                if (oldestKey != null) {
                    recentConversations.remove(oldestKey)
                }
            }
        }

        private fun publishSnapshots(): List<ActiveConversationNotification> {
            val sorted = activeConversations.values.sortedByDescending { it.timestampEpochMs }
            _activeConversationsFlow.value = sorted
            return sorted
        }
    }
}
