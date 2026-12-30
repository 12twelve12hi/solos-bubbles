package com.daylight.solos.bubbles.bridge

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import com.daylight.solos.bubbles.core.model.FocusMode

/**
 * Snapshot rendered by [BubblesQuickSettingsTileService] inside Sol:OS Quick Settings.
 */
data class QuickSettingsTileSnapshot(
    val railVisible: Boolean = true,
    val focusMode: FocusMode = FocusMode.OFF,
    val dockedCount: Int = 0,
    val activeCount: Int = 0,
)

/**
 * Decoupled delegate implemented by `BubblesControlPlaneService` / `BubblesRuntime` so the
 * Quick Settings tile stays independent of `controlplane` internals.
 */
interface QuickSettingsTileDelegate {
    fun getTileSnapshot(): QuickSettingsTileSnapshot
    fun onToggleRailRequested()
    fun onCycleFocusModeRequested() = Unit
}

/**
 * Android 13 (API 33) active [TileService] (`ACTIVE_TILE=true`) allowing the user to toggle
 * the calm monochrome Sol:OS Bubble Rail (or observe Reading/Focus Mode status) directly from
 * Quick Settings. Because `ACTIVE_TILE=true` is declared in the manifest, [requestTileRefresh]
 * triggers [onStartListening] cleanly whenever control-plane state changes.
 */
class BubblesQuickSettingsTileService : TileService() {

    override fun onTileAdded() {
        super.onTileAdded()
        refreshTileUi()
    }

    override fun onStartListening() {
        super.onStartListening()
        refreshTileUi()
    }

    override fun onClick() {
        super.onClick()
        val currentDelegate = delegate
        if (currentDelegate != null) {
            runCatching { currentDelegate.onToggleRailRequested() }
            refreshTileUi()
            return
        }

        // Control plane service is not currently running in-process; wake it cleanly.
        val toggleIntent = Intent(ACTION_TOGGLE_RAIL).apply {
            setClassName(packageName, CONTROL_PLANE_SERVICE_CLASS)
        }
        val started = runCatching {
            startForegroundService(toggleIntent)
            true
        }.getOrElse {
            runCatching {
                startService(toggleIntent)
                true
            }.getOrDefault(false)
        }

        if (started) {
            // Once BubblesControlPlaneService starts, it registers `delegate` and invokes
            // `requestTileRefresh()`, which updates this active tile with real attachment state.
            qsTile?.let { tile ->
                tile.state = Tile.STATE_INACTIVE
                tile.label = TILE_LABEL
                tile.subtitle = "Starting rail…"
                tile.contentDescription = "$TILE_LABEL, Starting rail"
                tile.updateTile()
            }
        } else {
            refreshTileUi()
        }
    }

    private fun refreshTileUi() {
        val tile = qsTile ?: return
        val currentDelegate = delegate
        val snapshot = runCatching { currentDelegate?.getTileSnapshot() }.getOrNull()
            ?: QuickSettingsTileSnapshot(railVisible = false, focusMode = FocusMode.OFF)

        val isActive = currentDelegate != null && snapshot.railVisible && snapshot.focusMode == FocusMode.OFF
        tile.state = if (isActive) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        tile.label = TILE_LABEL
        tile.subtitle = formatSubtitle(snapshot)
        tile.contentDescription = "$TILE_LABEL, ${tile.subtitle}"
        tile.updateTile()
    }

    companion object {
        const val ACTION_TOGGLE_RAIL: String = "com.daylight.solos.bubbles.ACTION_TOGGLE_RAIL"
        const val ACTION_CYCLE_FOCUS_MODE: String = "com.daylight.solos.bubbles.ACTION_CYCLE_FOCUS_MODE"

        private const val TILE_LABEL: String = "Sol:OS Bubbles"
        private const val CONTROL_PLANE_SERVICE_CLASS: String =
            "com.daylight.solos.bubbles.controlplane.BubblesControlPlaneService"

        @Volatile
        var delegate: QuickSettingsTileDelegate? = null

        /**
         * Requests Android 13 SystemUI to refresh the active Sol:OS Bubbles Quick Settings tile
         * subtitle and active/inactive state after rail or focus mode changes.
         */
        fun requestTileRefresh(context: Context) {
            runCatching {
                requestListeningState(
                    context.applicationContext,
                    ComponentName(context.applicationContext, BubblesQuickSettingsTileService::class.java),
                )
            }
        }

        internal fun formatSubtitle(snapshot: QuickSettingsTileSnapshot): String {
            return when {
                snapshot.focusMode != FocusMode.OFF -> when (snapshot.focusMode) {
                    FocusMode.READING -> "Reading Mode"
                    FocusMode.WRITING -> "Writing Mode"
                    FocusMode.DND -> "Do Not Disturb"
                    FocusMode.OFF -> "Rail active"
                }
                !snapshot.railVisible -> "Rail hidden"
                snapshot.activeCount > 0 -> "${snapshot.activeCount} open · ${snapshot.dockedCount} docked"
                snapshot.dockedCount > 0 -> "${snapshot.dockedCount} docked"
                else -> "Rail ready"
            }
        }
    }
}
