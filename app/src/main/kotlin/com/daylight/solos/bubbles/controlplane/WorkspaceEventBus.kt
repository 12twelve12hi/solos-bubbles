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
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CopyOnWriteArraySet
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Reactive event fan-out subscribing to [BubbleStateEngine.events] and broadcasting to:
 *  (a) connected HTTP SSE subscribers (`GET /v1/events`) with atomic replay+subscribe & bounded queues,
 *  (b) in-process local listeners, and
 *  (c) compact metadata-only logcat marker + package-scoped internal broadcast (`com.daylight.solos.bubbles.EVENT`).
 */
class WorkspaceEventBus(
    private val engine: BubbleStateEngine,
    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
) {
    fun interface EventListener {
        fun onEvent(event: ReactiveEvent)
    }

    /**
     * Bounded per-client SSE subscription returned by [subscribeSse].
     * [initialFrames] holds all missed events captured atomically at registration time;
     * [liveQueue] holds strictly subsequent events dispatched after registration with zero gap.
     */
    class SseSubscription internal constructor(
        val id: String,
        val initialFrames: List<String>,
        val liveQueue: LinkedBlockingQueue<String>,
        val resyncRequired: Boolean,
        private val closed: AtomicBoolean = AtomicBoolean(false),
    ) {
        fun isClosed(): Boolean = closed.get()

        internal fun offerLiveFrame(frame: String): Boolean {
            if (closed.get()) return false
            val accepted = liveQueue.offer(frame)
            if (!accepted) {
                // Slow consumer overflowed its bounded queue — evict rather than stall the bus.
                closed.set(true)
            }
            return accepted
        }

        internal fun markClosed() {
            closed.set(true)
        }
    }

    val events: SharedFlow<ReactiveEvent> = engine.events

    private val started = AtomicBoolean(false)
    private var collectorJob: Job? = null

    @Volatile
    private var appContext: Context? = null

    private val busLock = Any()
    private val listeners = CopyOnWriteArraySet<EventListener>()
    private val sseSubscriptions = LinkedHashSet<SseSubscription>()
    private val recentBuffer = ArrayDeque<ReactiveEvent>(MAX_RECENT_EVENTS)

    fun start(context: Context? = null) {
        if (context != null) {
            appContext = context.applicationContext ?: context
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
        synchronized(busLock) {
            for (sub in sseSubscriptions) {
                sub.markClosed()
            }
            sseSubscriptions.clear()
        }
    }

    fun addListener(listener: EventListener) {
        listeners.add(listener)
    }

    fun removeListener(listener: EventListener) {
        listeners.remove(listener)
    }

    /**
     * Atomically captures replay frames for [lastEventId] AND registers the live subscriber under
     * the same lock so no event can ever be dropped or duplicated between replay and live stream.
     *
     * Returns `null` if [MAX_SSE_SUBSCRIBERS] is already reached.
     */
    fun subscribeSse(
        subId: String,
        lastEventId: String?,
        queueCapacity: Int = DEFAULT_SSE_QUEUE_CAPACITY,
    ): SseSubscription? {
        synchronized(busLock) {
            if (sseSubscriptions.size >= MAX_SSE_SUBSCRIBERS) {
                return null
            }

            val initialFrames = mutableListOf<String>()
            var resyncRequired = false

            if (!lastEventId.isNullOrBlank()) {
                val idx = recentBuffer.indexOfFirst { it.eventId == lastEventId }
                if (idx >= 0) {
                    for (i in (idx + 1) until recentBuffer.size) {
                        initialFrames.add(formatSseFrame(recentBuffer[i]))
                    }
                } else {
                    // Cursor is unknown or evicted from retained history: emit explicit resync signal.
                    resyncRequired = true
                    val oldestId = recentBuffer.firstOrNull()?.eventId
                    val newestId = recentBuffer.lastOrNull()?.eventId
                    initialFrames.add(formatResyncFrame(lastEventId, oldestId, newestId))
                    for (evt in recentBuffer) {
                        initialFrames.add(formatSseFrame(evt))
                    }
                }
            }

            val subscription = SseSubscription(
                id = subId,
                initialFrames = initialFrames,
                liveQueue = LinkedBlockingQueue(queueCapacity.coerceAtLeast(8)),
                resyncRequired = resyncRequired,
            )
            sseSubscriptions.add(subscription)
            return subscription
        }
    }

    fun unsubscribeSse(subscription: SseSubscription) {
        subscription.markClosed()
        synchronized(busLock) {
            sseSubscriptions.remove(subscription)
        }
    }

    fun sseSubscriberCount(): Int = synchronized(busLock) { sseSubscriptions.size }

    fun recentEventsSince(lastEventId: String?): List<ReactiveEvent> = synchronized(busLock) {
        if (lastEventId.isNullOrBlank()) return emptyList()
        val idx = recentBuffer.indexOfFirst { it.eventId == lastEventId }
        if (idx >= 0 && idx + 1 < recentBuffer.size) {
            recentBuffer.subList(idx + 1, recentBuffer.size).toList()
        } else {
            emptyList()
        }
    }

    fun formatSseFrame(event: ReactiveEvent): String {
        val json = BubblesJson.encodeToString(ReactiveEvent.serializer(), event)
        val eventName = eventTypeWireName(event.type)
        return "id: ${event.eventId}\nevent: $eventName\ndata: $json\n\n"
    }

    private fun formatResyncFrame(
        requestedEventId: String,
        oldestRetainedEventId: String?,
        newestRetainedEventId: String?,
    ): String {
        val data = buildJsonObject {
            put("reason", "CURSOR_EXPIRED_OR_UNKNOWN")
            put("requestedLastEventId", requestedEventId)
            if (oldestRetainedEventId != null) put("oldestAvailableEventId", oldestRetainedEventId)
            if (newestRetainedEventId != null) put("newestAvailableEventId", newestRetainedEventId)
        }.toString()
        return "event: resync_required\ndata: $data\n\n"
    }

    internal fun dispatchEvent(event: ReactiveEvent) {
        val json = BubblesJson.encodeToString(ReactiveEvent.serializer(), event)
        val eventName = eventTypeWireName(event.type)
        val sseFrame = "id: ${event.eventId}\nevent: $eventName\ndata: $json\n\n"

        // (a) Atomically append to replay ring buffer and enqueue into each subscriber's bounded queue.
        synchronized(busLock) {
            recentBuffer.addLast(event)
            while (recentBuffer.size > MAX_RECENT_EVENTS) {
                recentBuffer.removeFirst()
            }
            val iter = sseSubscriptions.iterator()
            while (iter.hasNext()) {
                val sub = iter.next()
                if (!sub.offerLiveFrame(sseFrame)) {
                    iter.remove()
                }
            }
        }

        // (b) Fan out to in-process listeners outside the lock.
        for (listener in listeners) {
            runCatching { listener.onEvent(event) }
        }

        // (c) Compact metadata-only logcat line (never leak private payloads) + package-scoped broadcast.
        runCatching {
            Log.i(
                LOGCAT_TAG,
                "eventId=${event.eventId} type=$eventName bubbleId=${event.payload.bubbleId ?: "-"}",
            )
        }
        val ctx = appContext
        if (ctx != null) {
            runCatching {
                val broadcast = Intent(ACTION_EVENT).apply {
                    setPackage(ctx.packageName)
                    putExtra(EXTRA_EVENT_ID, event.eventId)
                    putExtra(EXTRA_EVENT_TYPE, eventName)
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

        private const val MAX_RECENT_EVENTS: Int = 128
        private const val MAX_SSE_SUBSCRIBERS: Int = 16
        private const val DEFAULT_SSE_QUEUE_CAPACITY: Int = 64
    }
}
