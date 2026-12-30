package com.daylight.solos.bubbles.bridge

import android.app.ActivityOptions
import android.app.Notification
import android.app.PendingIntent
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
 * timestamp). Message text payloads are NEVER populated unless [BubbleNotificationListenerService.allowMessageTextPreview]
 * is explicitly opted in by the user.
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
)

/**
 * Listener interface for controlplane/UI consumers reacting to live conversation notifications.
 */
interface ConversationNotificationListener {
    fun onConversationUpdated(conversation: ActiveConversationNotification) = Unit
    fun onConversationRemoved(notificationKey: String, packageName: String) = Unit
    fun onListenerConnectionChanged(connected: Boolean) = Unit
}

/**
 * Android 13 [NotificationListenerService] tracking MessagingStyle, BubbleMetadata, shortcutId,
 * LocusId, and contentIntent notifications to power Targeted Conversation Bubbles.
 */
class BubbleNotificationListenerService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        _isConnected.value = true
        syncActiveNotifications()
        listeners.forEach { runCatching { it.onListenerConnectionChanged(true) } }
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        _isConnected.value = false
        listeners.forEach { runCatching { it.onListenerConnectionChanged(false) } }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        sbn ?: return
        ingestNotification(sbn)
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        sbn ?: return
        val removed = activeConversations.remove(sbn.key)
        contentIntents.remove(sbn.key)
        if (removed != null) {
            // Preserve metadata in bounded recent registry (without PendingIntent) so on-demand
            // pinning can still resolve shortcutId/locusId after notification dismissal.
            recordRecentConversation(removed.copy(isActive = false, hasContentIntent = false, unreadCount = 0))
            publishSnapshots()
            listeners.forEach { runCatching { it.onConversationRemoved(sbn.key, removed.packageName) } }
        }
    }

    private fun syncActiveNotifications() {
        val current = runCatching { activeNotifications }.getOrNull() ?: return
        activeConversations.clear()
        contentIntents.clear()
        current.forEach { ingestNotification(it, notifyListeners = false) }
        publishSnapshots()
    }

    private fun ingestNotification(sbn: StatusBarNotification, notifyListeners: Boolean = true) {
        val notification = sbn.notification ?: return
        val extras = notification.extras ?: Bundle.EMPTY

        val isMessagingStyle = isMessagingNotification(notification, extras)
        val hasBubbleMeta = notification.bubbleMetadata != null
        val shortcutId = notification.shortcutId?.takeIf { it.isNotBlank() }
        val locusId = notification.locusId?.id?.takeIf { it.isNotBlank() }

        // Only track conversation-capable notifications (MessagingStyle, BubbleMetadata, shortcutId, or LocusId).
        if (!isMessagingStyle && !hasBubbleMeta && shortcutId == null && locusId == null) {
            return
        }

        val title = extractConversationTitle(extras) ?: return
        val unreadCount = extractUnreadCount(notification, extras)
        val contentIntent = notification.contentIntent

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
            hasContentIntent = contentIntent != null,
            isActive = true,
            previewSnippet = snippet,
        )

        activeConversations[sbn.key] = record
        if (contentIntent != null) {
            contentIntents[sbn.key] = contentIntent
        } else {
            contentIntents.remove(sbn.key)
        }
        recordRecentConversation(record)
        publishSnapshots()

        if (notifyListeners) {
            listeners.forEach { runCatching { it.onConversationUpdated(record) } }
        }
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

    private fun extractUnreadCount(notification: Notification, extras: Bundle): Int {
        if (notification.number > 0) return notification.number
        @Suppress("DEPRECATION")
        val messages = extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        if (messages != null && messages.isNotEmpty()) return messages.size
        return 1
    }

    companion object {
        private const val MAX_RECENT_CONVERSATIONS: Int = 64
        private const val MAX_TITLE_CHARS: Int = 48
        private const val MAX_PREVIEW_CHARS: Int = 96

        /**
         * Explicit opt-in flag for message text preview snippets. Defaults to `false` so raw
         * message bodies are never stored or exposed over the AI Control Plane API.
         */
        val allowMessageTextPreview: AtomicBoolean = AtomicBoolean(false)

        val activeConversations: ConcurrentHashMap<String, ActiveConversationNotification> =
            ConcurrentHashMap()

        private val recentConversations: ConcurrentHashMap<String, ActiveConversationNotification> =
            ConcurrentHashMap()

        private val contentIntents: ConcurrentHashMap<String, PendingIntent> =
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
         * Returns all currently active and recently observed conversation targets (active first,
         * sorted by most recent timestamp).
         */
        fun listKnownConversations(includeInactiveRecent: Boolean = true): List<ActiveConversationNotification> {
            val merged = LinkedHashMap<String, ActiveConversationNotification>()
            activeConversations.values
                .sortedByDescending { it.timestampEpochMs }
                .forEach { merged[stableLookupKey(it)] = it }
            if (includeInactiveRecent) {
                recentConversations.values
                    .sortedByDescending { it.timestampEpochMs }
                    .forEach { merged.putIfAbsent(stableLookupKey(it), it) }
            }
            return merged.values.toList()
        }

        fun getContentIntent(notificationKey: String): PendingIntent? = contentIntents[notificationKey]

        /**
         * Launches a live notification's [PendingIntent], optionally applying Android 13 freeform
         * [boundsPx] via [ActivityOptions].
         */
        fun launchContentIntent(notificationKey: String, boundsPx: Rect? = null): Boolean {
            val pendingIntent = contentIntents[notificationKey] ?: return false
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
            return runCatching {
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
            }.getOrDefault(false)
        }

        /**
         * Allows tests or local provisioning to seed/clear conversation entries cleanly.
         */
        internal fun putForTesting(conversation: ActiveConversationNotification) {
            activeConversations[conversation.notificationKey] = conversation
            recordRecentConversation(conversation)
            publishSnapshots()
        }

        internal fun clearForTesting() {
            activeConversations.clear()
            recentConversations.clear()
            contentIntents.clear()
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
            recentConversations[key] = conv
            if (recentConversations.size > MAX_RECENT_CONVERSATIONS) {
                val oldestKey = recentConversations.entries
                    .minByOrNull { it.value.timestampEpochMs }
                    ?.key
                if (oldestKey != null) {
                    recentConversations.remove(oldestKey)
                }
            }
        }

        private fun publishSnapshots() {
            _activeConversationsFlow.value = activeConversations.values
                .sortedByDescending { it.timestampEpochMs }
        }
    }
}
