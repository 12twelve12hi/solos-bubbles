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
import com.daylight.solos.bubbles.core.rpc.RpcId
import com.daylight.solos.bubbles.core.rpc.RpcRequest
import com.daylight.solos.bubbles.core.rpc.RpcResponse
import kotlinx.coroutines.flow.StateFlow

/**
 * Process-wide service facade backed strictly by the single authoritative [WorkspaceRepository].
 *
 * Ensures [BubblesControlPlaneService], `BubblesSettingsActivity`, `LinkInterceptActivity`,
 * `BubbleNotificationListenerService`, `WorkspaceAccessibilityService`, `AdbBroadcastReceiver`,
 * and `BubblesQuickSettingsTileService` all share the exact same live [BubbleStateEngine],
 * durable persistence, and [WorkspaceEventBus] instance without split-brain state or orphaned hooks.
 */
object BubblesRuntime {

    val engine: BubbleStateEngine get() = WorkspaceRepository.engine
    val eventBus: WorkspaceEventBus get() = WorkspaceRepository.eventBus
    val authManager: ControlPlaneAuthManager get() = WorkspaceRepository.authManager

    private val fallbackDispatcher: RpcDispatcher by lazy { RpcDispatcher(WorkspaceRepository.engine) }

    val isServiceRunning: StateFlow<Boolean> get() = WorkspaceRepository.isServiceRunning
    val isOverlayRunning: StateFlow<Boolean> get() = WorkspaceRepository.isOverlayRunning
    val railAnchorEdge: StateFlow<AnchorEdge> get() = WorkspaceRepository.railAnchorEdge
    val autoTuckEnabled: StateFlow<Boolean> get() = WorkspaceRepository.autoTuckEnabled
    val defaultAutonomyTier: StateFlow<AutonomyTier> get() = WorkspaceRepository.defaultAutonomyTier
    val privacyFilterEnabled: StateFlow<Boolean> get() = WorkspaceRepository.strictPrivacy
    val highContrast: StateFlow<Boolean> get() = WorkspaceRepository.highContrast

    @Volatile
    var rpcExecutor: ((RpcRequest) -> RpcResponse)? = null

    @Volatile
    var onToggleRail: (() -> Unit)? = null

    @Volatile
    var onStageLinkUrl: ((url: String, title: String?, reason: String?) -> Unit)? = null

    @Volatile
    var onRailAnchorEdgeChanged: ((AnchorEdge) -> Unit)? = null

    @Volatile
    var onAutoTuckChanged: ((Boolean) -> Unit)? = null

    @Volatile
    var onPrivacyFilterChanged: ((Boolean) -> Unit)? = null

    @Volatile
    var onHighContrastChanged: ((Boolean) -> Unit)? = null

    fun ensureInitialized(context: Context) {
        WorkspaceRepository.initialize(context)
    }

    fun setServiceRunning(running: Boolean) {
        WorkspaceRepository.setServiceRunning(running)
    }

    fun setOverlayRunning(running: Boolean) {
        WorkspaceRepository.setOverlayRunning(running)
    }

    fun setRailAnchorEdge(edge: AnchorEdge) {
        WorkspaceRepository.setRailAnchorEdge(edge)
        onRailAnchorEdgeChanged?.invoke(edge)
    }

    fun setAutoTuckEnabled(enabled: Boolean) {
        WorkspaceRepository.setAutoTuckEnabled(enabled)
        onAutoTuckChanged?.invoke(enabled)
    }

    fun setDefaultAutonomyTier(tier: AutonomyTier) {
        WorkspaceRepository.setDefaultAutonomyTier(tier)
    }

    fun setPrivacyFilterEnabled(enabled: Boolean) {
        WorkspaceRepository.setStrictPrivacy(enabled)
        onPrivacyFilterChanged?.invoke(enabled)
    }

    fun setHighContrast(enabled: Boolean) {
        WorkspaceRepository.setHighContrast(enabled)
        onHighContrastChanged?.invoke(enabled)
    }

    fun executeRpc(request: RpcRequest): RpcResponse {
        val executor = rpcExecutor
        val response = if (executor != null) {
            executor(request)
        } else {
            fallbackDispatcher.dispatch(request)
        }
        if (response.ok) {
            WorkspaceRepository.schedulePersist(immediate = false)
        }
        return response
    }

    fun dispatchRpcRaw(rawPayload: String): String {
        val request = runCatching {
            BubblesJson.decodeFromString(RpcRequest.serializer(), rawPayload)
        }.getOrElse { err ->
            val resp = RpcResponse(
                id = RpcId.INVALID,
                ok = false,
                error = RpcError(
                    ErrorCode.INVALID_ARGUMENT,
                    "Malformed JSON-RPC request: ${err.message ?: "parse error"}",
                ),
            )
            return BubblesJson.encodeToString(RpcResponse.serializer(), resp)
        }
        val response = executeRpc(request)
        return BubblesJson.encodeToString(RpcResponse.serializer(), response)
    }

    fun startOverlay(context: Context) {
        ensureInitialized(context)
        val intent = Intent(context, BubblesControlPlaneService::class.java).apply {
            action = BubblesControlPlaneService.ACTION_START_OVERLAY
        }
        context.startForegroundService(intent)
    }

    fun stopOverlay(context: Context) {
        ensureInitialized(context)
        val intent = Intent(context, BubblesControlPlaneService::class.java).apply {
            action = BubblesControlPlaneService.ACTION_STOP_OVERLAY
        }
        context.startService(intent)
    }

    fun toggleRail(context: Context) {
        ensureInitialized(context)
        val direct = onToggleRail
        if (direct != null && isServiceRunning.value) {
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
        ensureInitialized(context)
        val direct = onStageLinkUrl
        if (direct != null && isServiceRunning.value) {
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
