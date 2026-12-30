package com.daylight.solos.bubbles.controlplane

import android.content.Context
import android.content.Intent
import com.daylight.solos.bubbles.core.engine.BubbleStateEngine
import com.daylight.solos.bubbles.core.model.AnchorEdge
import com.daylight.solos.bubbles.core.model.AutonomyTier
import com.daylight.solos.bubbles.core.model.ErrorCode
import com.daylight.solos.bubbles.core.rpc.BubblesJson
import com.daylight.solos.bubbles.core.rpc.RpcDispatcher
import com.daylight.solos.bubbles.core.rpc.RpcError
import com.daylight.solos.bubbles.core.rpc.RpcRequest
import com.daylight.solos.bubbles.core.rpc.RpcResponse
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Process-wide singleton service locator for the Sol:OS Bubbles Control Plane.
 *
 * Ensures [BubblesControlPlaneService], `BubblesSettingsActivity`, `LinkInterceptActivity`,
 * `BubbleNotificationListenerService`, `WorkspaceAccessibilityService`, and
 * `BubblesQuickSettingsTileService` all share the exact same live [BubbleStateEngine] and
 * [WorkspaceEventBus] instance without circular dependencies.
 */
object BubblesRuntime {

    val engine: BubbleStateEngine by lazy { BubbleStateEngine() }
    val eventBus: WorkspaceEventBus by lazy { WorkspaceEventBus(engine) }
    private val fallbackDispatcher: RpcDispatcher by lazy { RpcDispatcher(engine) }

    private val _isServiceRunning = MutableStateFlow(false)
    val isServiceRunning: StateFlow<Boolean> = _isServiceRunning.asStateFlow()

    private val _isOverlayRunning = MutableStateFlow(false)
    val isOverlayRunning: StateFlow<Boolean> = _isOverlayRunning.asStateFlow()

    private val _railAnchorEdge = MutableStateFlow(AnchorEdge.RIGHT)
    val railAnchorEdge: StateFlow<AnchorEdge> = _railAnchorEdge.asStateFlow()

    private val _autoTuckEnabled = MutableStateFlow(true)
    val autoTuckEnabled: StateFlow<Boolean> = _autoTuckEnabled.asStateFlow()

    private val _defaultAutonomyTier = MutableStateFlow(AutonomyTier.SILENT_STAGE)
    val defaultAutonomyTier: StateFlow<AutonomyTier> = _defaultAutonomyTier.asStateFlow()

    private val _privacyFilterEnabled = MutableStateFlow(true)
    val privacyFilterEnabled: StateFlow<Boolean> = _privacyFilterEnabled.asStateFlow()

    @Volatile
    var rpcExecutor: ((RpcRequest) -> RpcResponse)? = null

    @Volatile
    var onToggleRail: (() -> Unit)? = null

    @Volatile
    var onStageLinkUrl: ((url: String, title: String?, reason: String?) -> Unit)? = null

    @Volatile
    var onBubbleExpandRequested: ((bubbleId: String) -> Unit)? = null

    @Volatile
    var onBubbleHibernateRequested: ((bubbleId: String) -> Unit)? = null

    @Volatile
    var onRailAnchorEdgeChanged: ((AnchorEdge) -> Unit)? = null

    @Volatile
    var onAutoTuckChanged: ((Boolean) -> Unit)? = null

    @Volatile
    var onPrivacyFilterChanged: ((Boolean) -> Unit)? = null

    @Volatile
    var lastRpcResponseJson: String? = null

    fun setServiceRunning(running: Boolean) {
        _isServiceRunning.value = running
    }

    fun setOverlayRunning(running: Boolean) {
        _isOverlayRunning.value = running
    }

    fun setRailAnchorEdge(edge: AnchorEdge) {
        _railAnchorEdge.value = edge
        onRailAnchorEdgeChanged?.invoke(edge)
    }

    fun setAutoTuckEnabled(enabled: Boolean) {
        _autoTuckEnabled.value = enabled
        onAutoTuckChanged?.invoke(enabled)
    }

    fun setDefaultAutonomyTier(tier: AutonomyTier) {
        _defaultAutonomyTier.value = tier
    }

    fun setPrivacyFilterEnabled(enabled: Boolean) {
        _privacyFilterEnabled.value = enabled
        onPrivacyFilterChanged?.invoke(enabled)
    }

    fun executeRpc(request: RpcRequest): RpcResponse {
        val executor = rpcExecutor
        if (executor != null) {
            return executor(request)
        }
        return fallbackDispatcher.dispatch(request)
    }

    fun dispatchRpcRaw(rawPayload: String): String {
        val request = runCatching {
            BubblesJson.decodeFromString(RpcRequest.serializer(), rawPayload)
        }.getOrElse { err ->
            val resp = RpcResponse(
                id = "invalid",
                ok = false,
                error = RpcError(
                    ErrorCode.INVALID_ARGUMENT,
                    "Malformed JSON-RPC request: ${err.message ?: "parse error"}",
                ),
            )
            return BubblesJson.encodeToString(RpcResponse.serializer(), resp)
        }
        val response = executeRpc(request)
        val encoded = BubblesJson.encodeToString(RpcResponse.serializer(), response)
        lastRpcResponseJson = encoded
        return encoded
    }

    fun startOverlay(context: Context) {
        val intent = Intent(context, BubblesControlPlaneService::class.java).apply {
            action = BubblesControlPlaneService.ACTION_START_OVERLAY
        }
        context.startForegroundService(intent)
    }

    fun stopOverlay(context: Context) {
        val intent = Intent(context, BubblesControlPlaneService::class.java).apply {
            action = BubblesControlPlaneService.ACTION_STOP_OVERLAY
        }
        context.startService(intent)
    }

    fun toggleRail(context: Context) {
        val direct = onToggleRail
        if (direct != null && _isServiceRunning.value) {
            direct()
            return
        }
        val intent = Intent(context, BubblesControlPlaneService::class.java).apply {
            action = BubblesControlPlaneService.ACTION_TOGGLE_RAIL
        }
        context.startForegroundService(intent)
    }

    fun stageLink(
        context: Context,
        url: String,
        title: String? = null,
        reason: String? = "Intercepted link",
    ) {
        val direct = onStageLinkUrl
        if (direct != null && _isServiceRunning.value) {
            direct(url, title, reason)
            return
        }
        val intent = Intent(context, BubblesControlPlaneService::class.java).apply {
            action = BubblesControlPlaneService.ACTION_STAGE_LINK
            putExtra(BubblesControlPlaneService.EXTRA_LINK_URL, url)
            if (title != null) putExtra(BubblesControlPlaneService.EXTRA_LINK_TITLE, title)
            if (reason != null) putExtra(BubblesControlPlaneService.EXTRA_LINK_REASON, reason)
        }
        context.startForegroundService(intent)
    }
}
