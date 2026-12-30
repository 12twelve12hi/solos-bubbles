package com.daylight.solos.bubbles.controlplane

import android.content.Context
import android.content.Intent
import android.util.Log
import com.daylight.solos.bubbles.core.engine.BubbleStateEngine
import com.daylight.solos.bubbles.core.model.ReactiveEvent
import com.daylight.solos.bubbles.core.model.ReactiveEventType
import com.daylight.solos.bubbles.core.rpc.BubblesJson
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.launch
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reactive event fan-out subscribing to [BubbleStateEngine.events] and broadcasting to:
 *  (a) connected HTTP SSE subscribers (`GET /v1/events`),
 *  (b) in-process local listeners, and
 *  (c) structured ADB logcat (`SolOsBubblesEvent`) + broadcast intent `com.daylight.solos.bubbles.EVENT`.
 */
class WorkspaceEventBus(
    private val engine: BubbleStateEngine,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    fun interface EventListener {
        fun onEvent(event: ReactiveEvent)
    }

    class SseSubscriber(
        val id: String,
        private val sendFrame: (String) -> Boolean,
    ) {
        fun send(frame: String): Boolean = runCatching { sendFrame(frame) }.getOrDefault(false)
    }

    val events: SharedFlow<ReactiveEvent> = engine.events

    private val started = AtomicBoolean(false)
    private var collectorJob: Job? = null
    @Volatile
    private var appContext: Context? = null

    private val listeners = CopyOnWriteArraySet<EventListener>()
    private val sseSubscribers = CopyOnWriteArraySet<SseSubscriber>()
    private val recentBuffer = CopyOnWriteArrayList<ReactiveEvent>()

    fun start(context: Context? = null) {
        if (context != null) {
            appContext = context.applicationContext
        }
        if (!started.compareAndSet(false, true)) return
        collectorJob = scope.launch {
            engine.events.collect { event ->
                dispatchEvent(event)
            }
        }
    }

    fun stop() {
        started.set(false)
        collectorJob?.cancel()
        collectorJob = null
        sseSubscribers.clear()
    }

    fun addListener(listener: EventListener) {
        listeners.add(listener)
    }

    fun removeListener(listener: EventListener) {
        listeners.remove(listener)
    }

    fun addSseSubscriber(subscriber: SseSubscriber) {
        sseSubscribers.add(subscriber)
    }

    fun removeSseSubscriber(subscriber: SseSubscriber) {
        sseSubscribers.remove(subscriber)
    }

    fun sseSubscriberCount(): Int = sseSubscribers.size

    fun recentEventsSince(lastEventId: String?): List<ReactiveEvent> {
        val snapshot = recentBuffer.toList()
        if (lastEventId.isNullOrBlank()) return emptyList()
        val idx = snapshot.indexOfFirst { it.eventId == lastEventId }
        return if (idx >= 0 && idx + 1 < snapshot.size) snapshot.subList(idx + 1, snapshot.size) else emptyList()
    }

    fun formatSseFrame(event: ReactiveEvent): String {
        val json = BubblesJson.encodeToString(ReactiveEvent.serializer(), event)
        val eventName = eventTypeWireName(event.type)
        return "id: ${event.eventId}\nevent: $eventName\ndata: $json\n\n"
    }

    internal fun dispatchEvent(event: ReactiveEvent) {
        recentBuffer.add(event)
        while (recentBuffer.size > MAX_RECENT_EVENTS) {
            recentBuffer.removeAt(0)
        }

        val json = BubblesJson.encodeToString(ReactiveEvent.serializer(), event)
        val eventName = eventTypeWireName(event.type)
        val sseFrame = "id: ${event.eventId}\nevent: $eventName\ndata: $json\n\n"

        // (a) Fan out to connected HTTP SSE subscribers, evicting disconnected sockets.
        val deadSubscribers = mutableListOf<SseSubscriber>()
        for (sub in sseSubscribers) {
            if (!sub.send(sseFrame)) {
                deadSubscribers.add(sub)
            }
        }
        if (deadSubscribers.isNotEmpty()) {
            sseSubscribers.removeAll(deadSubscribers.toSet())
        }

        // (b) Fan out to local listeners.
        for (listener in listeners) {
            runCatching { listener.onEvent(event) }
        }

        // (c) Emit structured ADB logcat line + Android broadcast intent.
        runCatching { Log.i(LOGCAT_TAG, json) }
        val ctx = appContext
        if (ctx != null) {
            runCatching {
                val broadcast = Intent(ACTION_EVENT).apply {
                    putExtra(EXTRA_EVENT_ID, event.eventId)
                    putExtra(EXTRA_EVENT_TYPE, eventName)
                    putExtra(EXTRA_EVENT_JSON, json)
                }
                ctx.sendBroadcast(broadcast)
            }
        }
    }

    private fun eventTypeWireName(type: ReactiveEventType): String = when (type) {
        ReactiveEventType.BUBBLE_EXPANDED -> "bubble_expanded"
        ReactiveEventType.BUBBLE_COLLAPSED -> "bubble_collapsed"
        ReactiveEventType.BUBBLE_PINNED -> "bubble_pinned"
        ReactiveEventType.BUBBLE_DISMISSED_BY_HUMAN -> "bubble_dismissed_by_human"
        ReactiveEventType.FOCUS_MODE_CHANGED -> "focus_mode_changed"
    }

    companion object {
        const val LOGCAT_TAG: String = "SolOsBubblesEvent"
        const val ACTION_EVENT: String = "com.daylight.solos.bubbles.EVENT"
        const val EXTRA_EVENT_ID: String = "event_id"
        const val EXTRA_EVENT_TYPE: String = "event_type"
        const val EXTRA_EVENT_JSON: String = "event_json"
        private const val MAX_RECENT_EVENTS: Int = 32
    }
}
