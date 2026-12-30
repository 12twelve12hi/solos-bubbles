package com.daylight.solos.bubbles.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.daylight.solos.bubbles.core.audit.AuditLogEntry
import com.daylight.solos.bubbles.core.audit.AuditOutcome
import com.daylight.solos.bubbles.core.engine.BubbleStateEngine
import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.model.AgentPermissionLevel
import com.daylight.solos.bubbles.core.model.AgentPermissionProfile
import com.daylight.solos.bubbles.core.model.AnchorEdge
import com.daylight.solos.bubbles.core.model.AutonomyTier
import com.daylight.solos.bubbles.core.model.BubbleGeometry
import com.daylight.solos.bubbles.core.model.BubbleKind
import com.daylight.solos.bubbles.core.model.BubbleState
import com.daylight.solos.bubbles.core.model.BubbleTarget
import com.daylight.solos.bubbles.core.model.ChecklistItem
import com.daylight.solos.bubbles.core.model.DismissalMemory
import com.daylight.solos.bubbles.core.model.FocusMode
import com.daylight.solos.bubbles.core.model.MicroToolAction
import com.daylight.solos.bubbles.core.model.MicroToolActionStyle
import com.daylight.solos.bubbles.core.model.MicroToolSpec
import com.daylight.solos.bubbles.core.model.MicroToolType
import com.daylight.solos.bubbles.core.model.MonochromeIcon
import com.daylight.solos.bubbles.core.model.MonochromeIconKind
import com.daylight.solos.bubbles.core.model.PinPolicy
import com.daylight.solos.bubbles.core.model.PresentationMode
import com.daylight.solos.bubbles.core.model.PresetBubbleSpec
import com.daylight.solos.bubbles.core.model.RailState
import com.daylight.solos.bubbles.core.model.StatusGlyph
import com.daylight.solos.bubbles.core.model.WorkspaceSnapshot
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Clean decoupling seam between `BubblesSettingsActivity` (UI) and `BubblesControlPlaneService` /
 * `BubblesRuntime` (controlplane). `@controlplane-dev` sets `BubblesUiRegistry.host` on startup;
 * if unset, `BubblesSettingsActivity` falls back cleanly to `DefaultBubblesConsoleHost`.
 */
interface BubblesConsoleHost {
    val engine: BubbleStateEngine
    val isOverlayRunning: StateFlow<Boolean>
    val railAnchorEdge: StateFlow<AnchorEdge>
    val autoTuckEnabled: StateFlow<Boolean>
    val defaultAutonomyTier: StateFlow<AutonomyTier>
    val privacyFilterEnabled: StateFlow<Boolean>

    fun startOverlay()
    fun stopOverlay()
    fun setRailAnchorEdge(edge: AnchorEdge)
    fun setAutoTuckEnabled(enabled: Boolean)
    fun setDefaultAutonomyTier(tier: AutonomyTier)
    fun setPrivacyFilterEnabled(enabled: Boolean)
    fun onLinkBubbleStaged(bubbleId: String, url: String, readerMode: Boolean) {}
    fun onAppBubbleExpandRequested(bubbleId: String) {}
}

object BubblesUiRegistry {
    private val _hostFlow = MutableStateFlow<BubblesConsoleHost?>(null)
    val hostFlow: StateFlow<BubblesConsoleHost?> = _hostFlow.asStateFlow()

    var host: BubblesConsoleHost?
        get() = _hostFlow.value
        set(value) {
            _hostFlow.value = value
        }

    @Volatile
    private var fallbackHost: DefaultBubblesConsoleHost? = null

    fun resolveHost(context: Context): BubblesConsoleHost {
        _hostFlow.value?.let { return it }
        return synchronized(this) {
            _hostFlow.value ?: fallbackHost ?: DefaultBubblesConsoleHost(context.applicationContext).also {
                fallbackHost = it
            }
        }
    }
}

/**
 * Standalone fallback host backed by a real `BubbleStateEngine` and explicit service intents
 * (`ACTION_START_OVERLAY` / `ACTION_STOP_OVERLAY` / `ACTION_STAGE_LINK`) so the companion console
 * works immediately out of the box even before `BubblesRuntime` registers a shared host.
 */
class DefaultBubblesConsoleHost(
    private val appContext: Context,
) : BubblesConsoleHost {
    override val engine: BubbleStateEngine = BubbleStateEngine().apply {
        registerAgentProfile(
            AgentPermissionProfile(
                agentId = "daylight-assistant",
                displayName = "Daylight Assistant",
                permissionLevel = AgentPermissionLevel.STAGE_ONLY,
                maxStagedBubbles = 3,
                allowActivePresent = false,
            ),
        )
        registerAgentProfile(
            AgentPermissionProfile(
                agentId = "research-ai",
                displayName = "Research AI",
                permissionLevel = AgentPermissionLevel.STAGE_ONLY,
                maxStagedBubbles = 4,
                allowActivePresent = false,
            ),
        )
        registerAgentProfile(
            AgentPermissionProfile(
                agentId = "claude-agent",
                displayName = "Claude MCP Agent",
                permissionLevel = AgentPermissionLevel.FULL_CONTROL,
                maxStagedBubbles = 5,
                allowActivePresent = true,
            ),
        )
        setRailState(RailState.EXPANDED_PILL)
    }

    private val _isOverlayRunning = MutableStateFlow(false)
    override val isOverlayRunning: StateFlow<Boolean> = _isOverlayRunning.asStateFlow()

    private val _railAnchorEdge = MutableStateFlow(AnchorEdge.RIGHT)
    override val railAnchorEdge: StateFlow<AnchorEdge> = _railAnchorEdge.asStateFlow()

    private val _autoTuckEnabled = MutableStateFlow(true)
    override val autoTuckEnabled: StateFlow<Boolean> = _autoTuckEnabled.asStateFlow()

    private val _defaultAutonomyTier = MutableStateFlow(AutonomyTier.SILENT_STAGE)
    override val defaultAutonomyTier: StateFlow<AutonomyTier> = _defaultAutonomyTier.asStateFlow()

    private val _privacyFilterEnabled = MutableStateFlow(true)
    override val privacyFilterEnabled: StateFlow<Boolean> = _privacyFilterEnabled.asStateFlow()

    override fun startOverlay() {
        _isOverlayRunning.value = true
        engine.setRailState(RailState.EXPANDED_PILL)
        sendControlPlaneAction(ACTION_START_OVERLAY)
    }

    override fun stopOverlay() {
        _isOverlayRunning.value = false
        engine.setRailState(RailState.HIDDEN)
        sendControlPlaneAction(ACTION_STOP_OVERLAY)
    }

    override fun setRailAnchorEdge(edge: AnchorEdge) {
        _railAnchorEdge.value = edge
    }

    override fun setAutoTuckEnabled(enabled: Boolean) {
        _autoTuckEnabled.value = enabled
        if (enabled && engine.snapshot().focusMode != FocusMode.OFF) {
            engine.setRailState(RailState.AUTO_TUCKED_TAB)
        }
    }

    override fun setDefaultAutonomyTier(tier: AutonomyTier) {
        _defaultAutonomyTier.value = tier
    }

    override fun setPrivacyFilterEnabled(enabled: Boolean) {
        _privacyFilterEnabled.value = enabled
    }

    override fun onLinkBubbleStaged(bubbleId: String, url: String, readerMode: Boolean) {
        val intent = Intent(ACTION_STAGE_LINK).apply {
            component = ComponentName(appContext.packageName, SERVICE_CLASS_NAME)
            putExtra("url", url)
            putExtra("bubble_id", bubbleId)
            putExtra("reader_mode", readerMode)
        }
        try {
            appContext.startForegroundService(intent)
        } catch (_: Exception) {
            try {
                appContext.startService(intent)
            } catch (_: Exception) {
                // Service not yet running or unavailable in unit test environment
            }
        }
    }

    private fun sendControlPlaneAction(action: String) {
        val intent = Intent(action).apply {
            component = ComponentName(appContext.packageName, SERVICE_CLASS_NAME)
        }
        try {
            if (action == ACTION_START_OVERLAY) {
                appContext.startForegroundService(intent)
            } else {
                appContext.startService(intent)
            }
        } catch (_: Exception) {
            try {
                appContext.startService(intent)
            } catch (_: Exception) {
                // Ignored when service cannot start in test sandbox
            }
        }
    }

    companion object {
        const val ACTION_START_OVERLAY = "com.daylight.solos.bubbles.ACTION_START_OVERLAY"
        const val ACTION_STOP_OVERLAY = "com.daylight.solos.bubbles.ACTION_STOP_OVERLAY"
        const val ACTION_STAGE_LINK = "com.daylight.solos.bubbles.ACTION_STAGE_LINK"
        private const val SERVICE_CLASS_NAME = "com.daylight.solos.bubbles.controlplane.BubblesControlPlaneService"
    }
}

private enum class ConsoleTab(val title: String) {
    WORKSPACE("Workspace"),
    LAUNCH("Launch"),
    CO_AGENCY("Co-Agency"),
    AUDIT("Audit Log"),
    SETUP("DC-1 Setup"),
}

private data class Dc1SetupStatus(
    val overlayGranted: Boolean,
    val notificationListenerEnabled: Boolean,
    val accessibilityEnabled: Boolean,
    val freeformEnabled: Boolean,
    val forceResizableEnabled: Boolean,
)

private data class LaunchableAppEntry(
    val packageName: String,
    val label: String,
)

/**
 * Sol:OS Companion Console & Control Center Activity for Daylight DC-1.
 * Pure monochrome Jetpack Compose UI (zero color, zero shadow, >=48dp touch targets).
 */
class BubblesSettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val registeredHost by BubblesUiRegistry.hostFlow.collectAsState()
            val fallbackHost = remember { BubblesUiRegistry.resolveHost(this) }
            val activeHost = registeredHost ?: fallbackHost
            var highContrast by remember { mutableStateOf(false) }
            SolMonochromeTheme(highContrast = highContrast) {
                BubblesConsoleScreen(
                    host = activeHost,
                    highContrast = highContrast,
                    onToggleHighContrast = { highContrast = !highContrast },
                )
            }
        }
    }
}

@Composable
private fun BubblesConsoleScreen(
    host: BubblesConsoleHost,
    highContrast: Boolean,
    onToggleHighContrast: () -> Unit,
) {
    val tokens = LocalSolTokens.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val snapshot by host.engine.workspace.collectAsState()
    val overlayRunning by host.isOverlayRunning.collectAsState()
    val anchorEdge by host.railAnchorEdge.collectAsState()
    val autoTuck by host.autoTuckEnabled.collectAsState()
    val defaultTier by host.defaultAutonomyTier.collectAsState()
    val privacyFilter by host.privacyFilterEnabled.collectAsState()

    var selectedTab by remember { mutableStateOf(ConsoleTab.WORKSPACE) }
    var refreshTick by remember { mutableIntStateOf(0) }
    var statusBanner by remember { mutableStateOf<String?>(null) }

    var setupStatus by remember { mutableStateOf(readDc1SetupStatus(context)) }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                setupStatus = readDc1SetupStatus(context)
                refreshTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val allBubbles = snapshot.activeBubbles + snapshot.dockedBubbles + snapshot.overflowBubbles
    val aiCount = allBubbles.count { it.origin.actor == ActorKind.AI }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.ground)
            .padding(horizontal = 20.dp, vertical = 16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Top Header Bar
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Sol:OS Bubbles",
                    color = tokens.maxInk,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "DC-1 LivePaper · Human + AI Co-Agency Console",
                    color = tokens.secondaryInk,
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SolButton(
                    label = if (highContrast) "HC: ON" else "HC: OFF",
                    inverted = highContrast,
                    onClick = onToggleHighContrast,
                )
                SolButton(
                    label = if (overlayRunning) "Stop Rail" else "Start Rail",
                    inverted = !overlayRunning,
                    onClick = {
                        if (overlayRunning) {
                            host.stopOverlay()
                            statusBanner = "Bubble Rail overlay stopped."
                        } else {
                            host.startOverlay()
                            statusBanner = if (setupStatus.overlayGranted) {
                                "Bubble Rail overlay started."
                            } else {
                                "Rail start requested — grant Overlay permission in DC-1 Setup."
                            }
                        }
                        refreshTick++
                    },
                )
            }
        }

        // Transient calm monochrome feedback banner
        statusBanner?.let { msg ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(tokens.surface, RoundedCornerShape(8.dp))
                    .border(1.dp, tokens.strongBorder, RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = msg,
                    color = tokens.primaryInk,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 12.sp,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "✕",
                    color = tokens.primaryInk,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier
                        .clickable { statusBanner = null }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
        }

        // Tab Navigation Strip (>=48dp touch height)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ConsoleTab.entries.forEach { tab ->
                val badge = when (tab) {
                    ConsoleTab.WORKSPACE -> " (${allBubbles.size})"
                    ConsoleTab.SETUP -> if (setupStatus.overlayGranted && setupStatus.freeformEnabled) " ✓" else " !"
                    else -> ""
                }
                SolButton(
                    label = "${tab.title}$badge",
                    inverted = selectedTab == tab,
                    onClick = {
                        selectedTab = tab
                        refreshTick++
                    },
                )
            }
        }

        HorizontalDivider(thickness = 1.dp, color = tokens.hairline)

        // Active Tab Body
        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            when (selectedTab) {
                ConsoleTab.WORKSPACE -> WorkspaceDashboardTab(
                    snapshot = snapshot,
                    overlayRunning = overlayRunning,
                    anchorEdge = anchorEdge,
                    autoTuck = autoTuck,
                    aiCount = aiCount,
                    onFocusModeSelected = { mode ->
                        host.engine.setFocusMode(mode)
                        statusBanner = "Focus Mode set to ${mode.name}."
                        refreshTick++
                    },
                    onAnchorEdgeSelected = { edge ->
                        host.setRailAnchorEdge(edge)
                        statusBanner = "Rail docked to ${edge.name.lowercase()} bezel."
                    },
                    onToggleAutoTuck = {
                        host.setAutoTuckEnabled(!autoTuck)
                    },
                    onClearAi = {
                        val cleared = host.engine.clearAiStaged(includePinned = false)
                        statusBanner = "Cleared $cleared ephemeral AI bubble(s)."
                        refreshTick++
                    },
                    onExpandBubble = { bubble, mode ->
                        host.engine.setPresentation(bubble.id, mode, actor = ActorKind.HUMAN)
                        if (bubble.kind == BubbleKind.APP) {
                            host.onAppBubbleExpandRequested(bubble.id)
                        }
                        refreshTick++
                    },
                    onCollapseBubble = { bubble ->
                        host.engine.setPresentation(bubble.id, PresentationMode.COLLAPSED_DOCK, actor = ActorKind.HUMAN)
                        refreshTick++
                    },
                    onDismissBubble = { bubble ->
                        host.engine.dismissBubble(bubble.id, actor = ActorKind.HUMAN, reason = "Dismissed in Console")
                        statusBanner = "Dismissed '${bubble.label}' (veto recorded for AI)."
                        refreshTick++
                    },
                )

                ConsoleTab.LAUNCH -> QuickLaunchTab(
                    host = host,
                    anchorEdge = anchorEdge,
                    onMessage = { msg ->
                        statusBanner = msg
                        refreshTick++
                    },
                )

                ConsoleTab.CO_AGENCY -> CoAgencyTab(
                    host = host,
                    defaultTier = defaultTier,
                    privacyFilter = privacyFilter,
                    refreshKey = refreshTick,
                    snapshotTimestamp = snapshot.timestampEpochMs,
                    onRefresh = { refreshTick++ },
                    onMessage = { msg ->
                        statusBanner = msg
                        refreshTick++
                    },
                )

                ConsoleTab.AUDIT -> AuditLogTab(
                    engine = host.engine,
                    refreshKey = refreshTick,
                    snapshotTimestamp = snapshot.timestampEpochMs,
                    onRefresh = { refreshTick++ },
                )

                ConsoleTab.SETUP -> Dc1SetupChecklistTab(
                    status = setupStatus,
                    onRefresh = {
                        setupStatus = readDc1SetupStatus(context)
                        statusBanner = "Refreshed DC-1 permissions & freeform status."
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WorkspaceDashboardTab(
    snapshot: WorkspaceSnapshot,
    overlayRunning: Boolean,
    anchorEdge: AnchorEdge,
    autoTuck: Boolean,
    aiCount: Int,
    onFocusModeSelected: (FocusMode) -> Unit,
    onAnchorEdgeSelected: (AnchorEdge) -> Unit,
    onToggleAutoTuck: () -> Unit,
    onClearAi: () -> Unit,
    onExpandBubble: (BubbleState, PresentationMode) -> Unit,
    onCollapseBubble: (BubbleState) -> Unit,
    onDismissBubble: (BubbleState) -> Unit,
) {
    val tokens = LocalSolTokens.current
    val allBubbles = snapshot.activeBubbles + snapshot.dockedBubbles + snapshot.overflowBubbles

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Summary KPI strip
        item {
            SolCard(title = "Live Workspace Summary") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    MetricBox(
                        label = "ACTIVE",
                        value = "${snapshot.activeBubbles.size}/2",
                        modifier = Modifier.weight(1f),
                    )
                    MetricBox(
                        label = "DOCKED",
                        value = "${snapshot.dockedBubbles.size}/5",
                        modifier = Modifier.weight(1f),
                    )
                    MetricBox(
                        label = "OVERFLOW",
                        value = "${snapshot.overflowBubbles.size}",
                        modifier = Modifier.weight(1f),
                    )
                    MetricBox(
                        label = "AI STAGED",
                        value = "$aiCount",
                        modifier = Modifier.weight(1f),
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Rail: ${if (overlayRunning) "ACTIVE" else "STOPPED"} · ${snapshot.railState.name.lowercase()} · Focus: ${snapshot.focusMode.name.lowercase()}",
                        color = tokens.secondaryInk,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                        modifier = Modifier.weight(1f),
                    )
                    SolButton(
                        label = "Undo / Clear AI ($aiCount)",
                        inverted = aiCount > 0,
                        onClick = onClearAi,
                    )
                }
            }
        }

        // Focus Mode + Rail Ergonomics
        item {
            SolCard(title = "Calm Focus & Rail Ergonomics") {
                Text(
                    text = "Focus Mode (Reading / Writing / DND downgrades AI active_present to silent_stage)",
                    color = tokens.secondaryInk,
                    fontSize = 12.5.sp,
                )
                Spacer(modifier = Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FocusMode.entries.forEach { mode ->
                        SolButton(
                            label = mode.name.lowercase().replaceFirstChar { it.uppercase() },
                            inverted = snapshot.focusMode == mode,
                            onClick = { onFocusModeSelected(mode) },
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))
                HorizontalDivider(thickness = 1.dp, color = tokens.hairline)
                Spacer(modifier = Modifier.height(12.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = "Rail Edge:",
                            color = tokens.primaryInk,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        SolButton(
                            label = "Left",
                            inverted = anchorEdge == AnchorEdge.LEFT,
                            onClick = { onAnchorEdgeSelected(AnchorEdge.LEFT) },
                        )
                        SolButton(
                            label = "Right",
                            inverted = anchorEdge == AnchorEdge.RIGHT,
                            onClick = { onAnchorEdgeSelected(AnchorEdge.RIGHT) },
                        )
                    }
                    SolButton(
                        label = if (autoTuck) "Auto-Tuck: ON" else "Auto-Tuck: OFF",
                        inverted = autoTuck,
                        onClick = onToggleAutoTuck,
                    )
                }
            }
        }

        // Live Bubbles List
        item {
            Text(
                text = "Live Bubbles (${allBubbles.size})",
                color = tokens.primaryInk,
                fontSize = 16.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }

        if (allBubbles.isEmpty()) {
            item {
                SolCard(title = "No Bubbles Staged") {
                    Text(
                        text = "Use the Launch tab to stage an App, Conversation, Flynx Link Bubble, Micro-Tool, or Workspace Preset — or connect an AI agent via 127.0.0.1:8765 / MCP.",
                        color = tokens.secondaryInk,
                        fontSize = 13.5.sp,
                    )
                }
            }
        } else {
            items(allBubbles, key = { it.id }) { bubble ->
                BubbleRowCard(
                    bubble = bubble,
                    onExpandFloat = { onExpandBubble(bubble, PresentationMode.EXPANDED_FLOATING) },
                    onExpandSide = { onExpandBubble(bubble, PresentationMode.EXPANDED_SIDE_SHEET) },
                    onCollapse = { onCollapseBubble(bubble) },
                    onDismiss = { onDismissBubble(bubble) },
                )
            }
        }
    }
}

@Composable
private fun BubbleRowCard(
    bubble: BubbleState,
    onExpandFloat: () -> Unit,
    onExpandSide: () -> Unit,
    onCollapse: () -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = LocalSolTokens.current
    val isExpanded = bubble.presentation == PresentationMode.EXPANDED_FLOATING ||
        bubble.presentation == PresentationMode.EXPANDED_SIDE_SHEET
    val isAi = bubble.origin.actor == ActorKind.AI

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = if (isExpanded) tokens.surface else tokens.ground,
        border = BorderStroke(if (isExpanded) 1.5.dp else 1.dp, tokens.strongBorder),
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = bubble.label,
                        color = tokens.maxInk,
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val meta = buildString {
                        append(bubble.kind.name)
                        append(" · ")
                        append(bubble.presentation.name.lowercase())
                        append(" · ")
                        append(bubble.statusGlyph.name.lowercase())
                        if (isAi) {
                            append(" · ✦ ")
                            append(bubble.origin.creatorAgentId ?: "AI")
                        }
                    }
                    Text(
                        text = meta,
                        color = tokens.secondaryInk,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.5.sp,
                    )
                }
            }

            if (!bubble.origin.reason.isNullOrBlank()) {
                Text(
                    text = "Reason: ${bubble.origin.reason}",
                    color = tokens.secondaryInk,
                    fontSize = 12.5.sp,
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SolButton(label = "Float", inverted = bubble.presentation == PresentationMode.EXPANDED_FLOATING, onClick = onExpandFloat)
                SolButton(label = "Side Sheet", inverted = bubble.presentation == PresentationMode.EXPANDED_SIDE_SHEET, onClick = onExpandSide)
                if (isExpanded) {
                    SolButton(label = "Dock", inverted = false, onClick = onCollapse)
                }
                Spacer(modifier = Modifier.weight(1f))
                SolButton(label = "Dismiss", inverted = false, onClick = onDismiss)
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun QuickLaunchTab(
    host: BubblesConsoleHost,
    anchorEdge: AnchorEdge,
    onMessage: (String) -> Unit,
) {
    val tokens = LocalSolTokens.current
    val context = LocalContext.current

    var linkUrl by remember { mutableStateOf("https://daylightcomputer.com") }
    var readerMode by remember { mutableStateOf(true) }
    var convLabel by remember { mutableStateOf("Design Sync") }
    var convPackage by remember { mutableStateOf("org.telegram.messenger") }
    var convUri by remember { mutableStateOf("tg://openmessage?user_id=design_sync") }

    val installedApps = remember(context) { queryInstalledLaunchableApps(context, limit = 10) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1) Flynx-style Link Bubble
        item {
            SolCard(title = "Queue Flynx-Style Link Bubble") {
                SolTextField(
                    value = linkUrl,
                    onValueChange = { linkUrl = it },
                    placeholder = "https://example.com/article",
                )
                Spacer(modifier = Modifier.height(8.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SolButton(
                        label = if (readerMode) "Reader Mode: ON" else "Reader Mode: OFF",
                        inverted = readerMode,
                        onClick = { readerMode = !readerMode },
                    )
                    SolButton(
                        label = "Stage Link Bubble",
                        inverted = true,
                        onClick = {
                            val res = host.engine.openLink(
                                url = linkUrl,
                                readerMode = readerMode,
                                actor = ActorKind.HUMAN,
                                requestedPresentation = PresentationMode.COLLAPSED_DOCK,
                                anchorEdge = anchorEdge,
                            )
                            if (res.ok && res.value != null) {
                                host.onLinkBubbleStaged(res.value!!.id, linkUrl, readerMode)
                                onMessage("Staged Link Bubble: ${res.value!!.label}")
                            } else {
                                onMessage("Link error: ${res.errorMessage ?: res.errorCode}")
                            }
                        },
                    )
                }
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = "Calm Sample Articles:",
                    color = tokens.secondaryInk,
                    fontSize = 12.sp,
                    fontFamily = FontFamily.Monospace,
                )
                Spacer(modifier = Modifier.height(6.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val samples = listOf(
                        "LivePaper Display Notes" to "https://daylightcomputer.com/product",
                        "Calm Technology" to "https://calmtech.com/index.html",
                        "Android 13 Freeform" to "https://developer.android.com/guide/topics/large-screens/multi-window-support",
                    )
                    samples.forEach { (title, url) ->
                        SolButton(
                            label = title,
                            inverted = false,
                            onClick = {
                                val res = host.engine.openLink(
                                    url = url,
                                    readerMode = true,
                                    title = title,
                                    actor = ActorKind.HUMAN,
                                    requestedPresentation = PresentationMode.COLLAPSED_DOCK,
                                    anchorEdge = anchorEdge,
                                )
                                if (res.ok && res.value != null) {
                                    host.onLinkBubbleStaged(res.value!!.id, url, true)
                                    onMessage("Queued '$title' in Monochrome Reader Mode.")
                                }
                            },
                        )
                    }
                }
            }
        }

        // 2) Ephemeral Micro-Tools
        item {
            SolCard(title = "Open Monochrome Micro-Tool") {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SolButton(
                        label = "Scratchpad (Wacom Ink)",
                        inverted = false,
                        onClick = {
                            host.engine.openMicroTool(
                                microToolSpec = MicroToolSpec(
                                    toolType = MicroToolType.SCRATCHPAD,
                                    title = "Paper Scratchpad",
                                    body = "",
                                ),
                                actor = ActorKind.HUMAN,
                                requestedPresentation = PresentationMode.EXPANDED_FLOATING,
                                geometry = BubbleGeometry(anchorEdge = anchorEdge),
                            )
                            onMessage("Opened Wacom Ink Scratchpad.")
                        },
                    )
                    SolButton(
                        label = "Agent Monitor",
                        inverted = false,
                        onClick = {
                            host.engine.openMicroTool(
                                microToolSpec = MicroToolSpec(
                                    toolType = MicroToolType.AGENT_PROGRESS,
                                    title = "Research Synthesis",
                                    body = "Summarizing 3 staged articles into monochrome bullet notes.",
                                    progressFraction = 0.64,
                                    actions = listOf(
                                        MicroToolAction("approve", "Approve", MicroToolActionStyle.PRIMARY_INK),
                                        MicroToolAction("pause", "Pause", MicroToolActionStyle.SECONDARY_OUTLINE),
                                        MicroToolAction("dismiss", "Dismiss", MicroToolActionStyle.DESTRUCTIVE_OUTLINE),
                                    ),
                                ),
                                actor = ActorKind.AI,
                                agentId = "research-ai",
                                reason = "Live research synthesis progress",
                                statusGlyph = StatusGlyph.RUNNING,
                                shortCaption = "Reading 2/3 sources",
                                requestedPresentation = PresentationMode.COLLAPSED_DOCK,
                                geometry = BubbleGeometry(anchorEdge = anchorEdge),
                            )
                            onMessage("Staged AI Agent Monitor bubble quietly on rail.")
                        },
                    )
                    SolButton(
                        label = "Review Checklist",
                        inverted = false,
                        onClick = {
                            host.engine.openMicroTool(
                                microToolSpec = MicroToolSpec(
                                    toolType = MicroToolType.CHECKLIST,
                                    title = "DC-1 Review Checklist",
                                    checklistItems = listOf(
                                        ChecklistItem("c1", "Verify 60Hz LivePaper motion", true),
                                        ChecklistItem("c2", "Test Wacom stylus hover peek", false),
                                        ChecklistItem("c3", "Confirm human dismissal veto", false),
                                    ),
                                ),
                                actor = ActorKind.HUMAN,
                                requestedPresentation = PresentationMode.EXPANDED_SIDE_SHEET,
                                geometry = BubbleGeometry(anchorEdge = anchorEdge),
                            )
                            onMessage("Opened Review Checklist in 4:3 Side Sheet.")
                        },
                    )
                    SolButton(
                        label = "Focus Timer (25m)",
                        inverted = false,
                        onClick = {
                            host.engine.openMicroTool(
                                microToolSpec = MicroToolSpec(
                                    toolType = MicroToolType.TIMER,
                                    title = "Deep Reading Timer",
                                    body = "25-minute calm focus sprint",
                                ),
                                actor = ActorKind.HUMAN,
                                requestedPresentation = PresentationMode.EXPANDED_FLOATING,
                                geometry = BubbleGeometry(anchorEdge = anchorEdge),
                            )
                            onMessage("Opened 25m Focus Timer.")
                        },
                    )
                }
            }
        }

        // 3) Workspace Presets
        item {
            SolCard(title = "Workspace Presets (Atomic Stage)") {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SolButton(
                        label = "Research Preset",
                        inverted = true,
                        onClick = {
                            val res = host.engine.applyWorkspacePreset(
                                presetName = "Research",
                                specs = listOf(
                                    PresetBubbleSpec(
                                        kind = BubbleKind.LINK,
                                        url = "https://daylightcomputer.com/product",
                                        label = "LivePaper Spec",
                                        readerMode = true,
                                        anchorEdge = anchorEdge,
                                    ),
                                    PresetBubbleSpec(
                                        kind = BubbleKind.MICRO_TOOL,
                                        label = "Research Scratchpad",
                                        anchorEdge = anchorEdge,
                                        microToolSpec = MicroToolSpec(
                                            toolType = MicroToolType.SCRATCHPAD,
                                            title = "Research Scratchpad",
                                        ),
                                    ),
                                    PresetBubbleSpec(
                                        kind = BubbleKind.APP,
                                        packageName = "md.obsidian",
                                        label = "Obsidian",
                                        anchorEdge = anchorEdge,
                                    ),
                                ),
                                actor = ActorKind.HUMAN,
                            )
                            onMessage("Applied Research preset (${res.value?.staged?.size ?: 0} staged).")
                        },
                    )
                    SolButton(
                        label = "Review Preset",
                        inverted = false,
                        onClick = {
                            val res = host.engine.applyWorkspacePreset(
                                presetName = "Review",
                                specs = listOf(
                                    PresetBubbleSpec(
                                        kind = BubbleKind.MICRO_TOOL,
                                        label = "Agent Monitor",
                                        anchorEdge = anchorEdge,
                                        microToolSpec = MicroToolSpec(
                                            toolType = MicroToolType.AGENT_PROGRESS,
                                            title = "PR Review Agent",
                                            body = "Awaiting human sign-off on 2 files.",
                                            progressFraction = 0.85,
                                        ),
                                    ),
                                    PresetBubbleSpec(
                                        kind = BubbleKind.MICRO_TOOL,
                                        label = "Sign-Off Checklist",
                                        anchorEdge = anchorEdge,
                                        microToolSpec = MicroToolSpec(
                                            toolType = MicroToolType.CHECKLIST,
                                            title = "Sign-Off Checklist",
                                            checklistItems = listOf(
                                                ChecklistItem("r1", "Check unit tests", true),
                                                ChecklistItem("r2", "Inspect monochrome contrast", false),
                                            ),
                                        ),
                                    ),
                                ),
                                actor = ActorKind.HUMAN,
                            )
                            onMessage("Applied Review preset (${res.value?.staged?.size ?: 0} staged).")
                        },
                    )
                    SolButton(
                        label = "Focus Preset",
                        inverted = false,
                        onClick = {
                            val cleared = host.engine.clearAiStaged(includePinned = false)
                            host.engine.setFocusMode(FocusMode.READING)
                            host.engine.setRailState(RailState.AUTO_TUCKED_TAB)
                            onMessage("Focus preset active: Reading mode, auto-tucked rail, cleared $cleared AI bubbles.")
                        },
                    )
                }
            }
        }

        // 4) Open Installed App as Bubble
        item {
            SolCard(title = "Open App as Bubble") {
                val quickApps = if (installedApps.isNotEmpty()) {
                    installedApps
                } else {
                    listOf(
                        LaunchableAppEntry("md.obsidian", "Obsidian"),
                        LaunchableAppEntry("com.daylightcomputer.reader", "Daylight Reader"),
                        LaunchableAppEntry("com.google.android.calendar", "Calendar"),
                        LaunchableAppEntry("com.android.calculator2", "Calculator"),
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    quickApps.forEach { app ->
                        SolButton(
                            label = app.label,
                            inverted = false,
                            onClick = {
                                val res = host.engine.openOrStageBubble(
                                    id = "app-${app.packageName.substringAfterLast('.')}",
                                    kind = BubbleKind.APP,
                                    target = BubbleTarget(packageName = app.packageName),
                                    label = app.label,
                                    monochromeIcon = MonochromeIcon(
                                        kind = MonochromeIconKind.APP_MONOCHROME,
                                        value = app.packageName,
                                    ),
                                    actor = ActorKind.HUMAN,
                                    requestedPresentation = PresentationMode.COLLAPSED_DOCK,
                                    geometry = BubbleGeometry(anchorEdge = anchorEdge),
                                )
                                if (res.ok) {
                                    onMessage("Staged app bubble: ${app.label}")
                                }
                            },
                        )
                    }
                }
            }
        }

        // 5) Pin Conversation Deep-Link
        item {
            SolCard(title = "Pin Conversation Deep-Link") {
                SolTextField(value = convLabel, onValueChange = { convLabel = it }, placeholder = "Conversation title")
                Spacer(modifier = Modifier.height(6.dp))
                SolTextField(value = convPackage, onValueChange = { convPackage = it }, placeholder = "Package (e.g. org.telegram.messenger)")
                Spacer(modifier = Modifier.height(6.dp))
                SolTextField(value = convUri, onValueChange = { convUri = it }, placeholder = "Deep-link URI (tg://, mailto:)")
                Spacer(modifier = Modifier.height(8.dp))
                SolButton(
                    label = "Pin Conversation Bubble",
                    inverted = true,
                    onClick = {
                        val res = host.engine.openConversation(
                            packageName = convPackage,
                            conversationKey = convLabel.lowercase().replace(' ', '_'),
                            intentUri = convUri.ifBlank { null },
                            contactName = convLabel,
                            label = convLabel,
                            actor = ActorKind.HUMAN,
                            pinPolicy = PinPolicy.SESSION_PINNED,
                            geometry = BubbleGeometry(anchorEdge = anchorEdge),
                        )
                        if (res.ok) {
                            onMessage("Pinned conversation: $convLabel")
                        } else {
                            onMessage("Failed: ${res.errorMessage}")
                        }
                    },
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CoAgencyTab(
    host: BubblesConsoleHost,
    defaultTier: AutonomyTier,
    privacyFilter: Boolean,
    refreshKey: Int,
    snapshotTimestamp: Long,
    onRefresh: () -> Unit,
    onMessage: (String) -> Unit,
) {
    val tokens = LocalSolTokens.current
    val profiles = remember(host, snapshotTimestamp, refreshKey) { host.engine.getAgentProfiles() }
    val vetoes = remember(host, snapshotTimestamp, refreshKey) { host.engine.getVetoMemories() }
    var newAgentId by remember { mutableStateOf("") }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // Global autonomy & privacy controls
        item {
            SolCard(title = "Global Co-Agency Guardrails") {
                Text(
                    text = "Default AI Autonomy Tier",
                    color = tokens.primaryInk,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Medium,
                )
                Spacer(modifier = Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AutonomyTier.entries.forEach { tier ->
                        SolButton(
                            label = tier.name.lowercase().replace('_', ' '),
                            inverted = defaultTier == tier,
                            onClick = {
                                host.setDefaultAutonomyTier(tier)
                                onMessage("Default autonomy tier: ${tier.name.lowercase()}.")
                            },
                        )
                    }
                }
                Spacer(modifier = Modifier.height(12.dp))
                HorizontalDivider(thickness = 1.dp, color = tokens.hairline)
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Privacy Filter (Metadata Only)",
                            color = tokens.primaryInk,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "Never expose raw screen text, keystrokes, or message bodies to AI workspace snapshots.",
                            color = tokens.secondaryInk,
                            fontSize = 12.sp,
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    SolButton(
                        label = if (privacyFilter) "STRICT ON" else "RELAXED",
                        inverted = privacyFilter,
                        onClick = { host.setPrivacyFilterEnabled(!privacyFilter) },
                    )
                }
            }
        }

        // Per-Agent Permissions
        item {
            SolCard(title = "Per-Agent Permission Profiles (${profiles.size})") {
                if (profiles.isEmpty()) {
                    Text(
                        text = "No named agents registered yet. Unknown agents default to stage_only.",
                        color = tokens.secondaryInk,
                        fontSize = 13.sp,
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        profiles.forEach { profile ->
                            AgentProfileRow(
                                profile = profile,
                                onUpdate = { updated ->
                                    host.engine.registerAgentProfile(updated)
                                    onRefresh()
                                    onMessage("Updated ${updated.agentId} -> ${updated.permissionLevel.name.lowercase()}.")
                                },
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(modifier = Modifier.weight(1f)) {
                        SolTextField(
                            value = newAgentId,
                            onValueChange = { newAgentId = it },
                            placeholder = "Add agent ID (e.g. codex-cli)",
                        )
                    }
                    SolButton(
                        label = "Register",
                        inverted = true,
                        onClick = {
                            val trimmed = newAgentId.trim()
                            if (trimmed.isNotEmpty()) {
                                host.engine.registerAgentProfile(
                                    AgentPermissionProfile(
                                        agentId = trimmed,
                                        displayName = trimmed,
                                        permissionLevel = AgentPermissionLevel.STAGE_ONLY,
                                    ),
                                )
                                newAgentId = ""
                                onRefresh()
                                onMessage("Registered agent '$trimmed' as stage_only.")
                            }
                        },
                    )
                }
            }
        }

        // Dismissal Veto Memory Viewer
        item {
            SolCard(title = "Human Dismissal Veto Memory (${vetoes.size})") {
                if (vetoes.isEmpty()) {
                    Text(
                        text = "No active AI vetoes. When you dismiss an AI-staged bubble, its target is suppressed here for the session + 30 min cooldown.",
                        color = tokens.secondaryInk,
                        fontSize = 13.sp,
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        vetoes.entries.forEach { (targetKey, memory) ->
                            VetoMemoryRow(
                                targetKey = targetKey,
                                memory = memory,
                                onClear = {
                                    host.engine.clearVeto(targetKey)
                                    onRefresh()
                                    onMessage("Cleared veto for '$targetKey'.")
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun AgentProfileRow(
    profile: AgentPermissionProfile,
    onUpdate: (AgentPermissionProfile) -> Unit,
) {
    val tokens = LocalSolTokens.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.surface, RoundedCornerShape(8.dp))
            .border(1.dp, tokens.hairline, RoundedCornerShape(8.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "${profile.displayName} (${profile.agentId})",
                color = tokens.maxInk,
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                text = "max ${profile.maxStagedBubbles}",
                color = tokens.secondaryInk,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            AgentPermissionLevel.entries.forEach { level ->
                SolButton(
                    label = level.name.lowercase().replace('_', ' '),
                    inverted = profile.permissionLevel == level,
                    onClick = {
                        onUpdate(
                            profile.copy(
                                permissionLevel = level,
                                allowActivePresent = level == AgentPermissionLevel.FULL_CONTROL && profile.allowActivePresent,
                            ),
                        )
                    },
                )
            }
            if (profile.permissionLevel == AgentPermissionLevel.FULL_CONTROL) {
                SolButton(
                    label = if (profile.allowActivePresent) "Active Present: ON" else "Active Present: OFF",
                    inverted = profile.allowActivePresent,
                    onClick = {
                        onUpdate(profile.copy(allowActivePresent = !profile.allowActivePresent))
                    },
                )
            }
        }
    }
}

@Composable
private fun VetoMemoryRow(
    targetKey: String,
    memory: DismissalMemory,
    onClear: () -> Unit,
) {
    val tokens = LocalSolTokens.current
    val remainingMin = memory.cooldownUntilEpochMs?.let { until ->
        ((until - System.currentTimeMillis()).coerceAtLeast(0L) / 60_000L)
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.surface, RoundedCornerShape(8.dp))
            .border(1.dp, tokens.strongBorder, RoundedCornerShape(8.dp))
            .padding(10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = targetKey,
                color = tokens.maxInk,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.5.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val detail = buildString {
                append("dismissed ${memory.dismissCount}x")
                if (remainingMin != null) append(" · ${remainingMin}m cooldown")
                if (memory.suppressedForSession) append(" · session veto")
            }
            Text(
                text = detail,
                color = tokens.secondaryInk,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        SolButton(label = "Clear Veto", inverted = false, onClick = onClear)
    }
}

@Composable
private fun AuditLogTab(
    engine: BubbleStateEngine,
    refreshKey: Int,
    snapshotTimestamp: Long,
    onRefresh: () -> Unit,
) {
    val tokens = LocalSolTokens.current
    var filterMode by remember { mutableStateOf("all") }
    val allEntries = remember(engine, snapshotTimestamp, refreshKey) { engine.auditLog.query(sinceSeq = 0L, limit = 100).reversed() }
    val filtered = remember(allEntries, filterMode) {
        when (filterMode) {
            "ai" -> allEntries.filter { it.actor == ActorKind.AI }
            "guarded" -> allEntries.filter {
                it.outcome == AuditOutcome.DENIED || it.outcome == AuditOutcome.DOWNGRADED
            }
            else -> allEntries
        }
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SolButton(label = "All (${allEntries.size})", inverted = filterMode == "all", onClick = { filterMode = "all" })
                SolButton(label = "AI Only", inverted = filterMode == "ai", onClick = { filterMode = "ai" })
                SolButton(label = "Guarded", inverted = filterMode == "guarded", onClick = { filterMode = "guarded" })
            }
            SolButton(label = "Refresh", inverted = false, onClick = onRefresh)
        }

        if (filtered.isEmpty()) {
            SolCard(title = "Audit Log Empty") {
                Text(
                    text = "Every AI and human bubble mutation is logged into the bounded 256-entry ring buffer here.",
                    color = tokens.secondaryInk,
                    fontSize = 13.5.sp,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(filtered, key = { it.seq }) { entry ->
                    AuditLogRow(entry = entry)
                }
            }
        }
    }
}

@Composable
private fun AuditLogRow(entry: AuditLogEntry) {
    val tokens = LocalSolTokens.current
    val timeStr = remember(entry.timestampEpochMs) {
        SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(entry.timestampEpochMs))
    }
    val invertedBadge = entry.outcome == AuditOutcome.DENIED || entry.outcome == AuditOutcome.DOWNGRADED

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.ground, RoundedCornerShape(8.dp))
            .border(1.dp, tokens.hairline, RoundedCornerShape(8.dp))
            .padding(10.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "#${entry.seq}  $timeStr  ${entry.agentId ?: entry.actor.name.lowercase()}  ${entry.method}",
                color = tokens.maxInk,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Spacer(modifier = Modifier.width(8.dp))
            Box(
                modifier = Modifier
                    .background(
                        if (invertedBadge) tokens.maxInk else tokens.surface,
                        RoundedCornerShape(4.dp),
                    )
                    .border(1.dp, tokens.strongBorder, RoundedCornerShape(4.dp))
                    .padding(horizontal = 6.dp, vertical = 2.dp),
            ) {
                Text(
                    text = entry.outcome.name,
                    color = if (invertedBadge) tokens.ground else tokens.primaryInk,
                    fontFamily = FontFamily.Monospace,
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                )
            }
        }

        val detailLine = buildString {
            entry.targetSummary?.let { append(it) }
            entry.errorCode?.let {
                if (isNotEmpty()) append(" · ")
                append(it.name)
            }
            entry.reason?.takeIf { it.isNotBlank() }?.let {
                if (isNotEmpty()) append(" · ")
                append(it)
            }
        }
        if (detailLine.isNotBlank()) {
            Text(
                text = detailLine,
                color = tokens.secondaryInk,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun Dc1SetupChecklistTab(
    status: Dc1SetupStatus,
    onRefresh: () -> Unit,
) {
    val context = LocalContext.current
    val tokens = LocalSolTokens.current

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Android 13 / Daylight DC-1 Readiness",
                    color = tokens.primaryInk,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                SolButton(label = "Refresh Checks", inverted = false, onClick = onRefresh)
            }
        }

        item {
            SetupChecklistItemCard(
                title = "1. Overlay Permission (SYSTEM_ALERT_WINDOW)",
                description = "Required to render the monochrome Bubble Rail, Wacom Hover Peek, Link Reader, and Micro-Tool overlays.",
                granted = status.overlayGranted,
                actionLabel = "Grant Overlay",
                onAction = {
                    val intent = Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${context.packageName}"),
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    safeStartActivity(context, intent)
                },
            )
        }

        item {
            SetupChecklistItemCard(
                title = "2. Conversation Notification Listener",
                description = "Tracks privacy-filtered active conversation threads (shortcutId, LocusId, unread count) without reading bodies.",
                granted = status.notificationListenerEnabled,
                actionLabel = "Open Notification Access",
                onAction = {
                    safeStartActivity(
                        context,
                        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                },
            )
        }

        item {
            SetupChecklistItemCard(
                title = "3. Workspace Accessibility Observer",
                description = "Observes foreground app switches only (canRetrieveWindowContent=false; zero <16ms keyboard interception).",
                granted = status.accessibilityEnabled,
                actionLabel = "Open Accessibility",
                onAction = {
                    safeStartActivity(
                        context,
                        Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                },
            )
        }

        item {
            SetupChecklistItemCard(
                title = "4. Android 13 Freeform Multi-Window",
                description = "Enables bounded Floating Cards & 4:3 Side Sheets for arbitrary Android apps (enable_freeform_support=${if (status.freeformEnabled) 1 else 0}, force_resizable=${if (status.forceResizableEnabled) 1 else 0}).\nADB: adb shell settings put global enable_freeform_support 1",
                granted = status.freeformEnabled,
                actionLabel = "Developer Options",
                onAction = {
                    safeStartActivity(
                        context,
                        Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    )
                },
            )
        }
    }
}

@Composable
private fun SetupChecklistItemCard(
    title: String,
    description: String,
    granted: Boolean,
    actionLabel: String,
    onAction: () -> Unit,
) {
    val tokens = LocalSolTokens.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = tokens.ground,
        border = BorderStroke(if (granted) 1.dp else 1.5.dp, tokens.strongBorder),
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = title,
                    color = tokens.maxInk,
                    fontSize = 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .background(
                            if (granted) tokens.primaryInk else tokens.surface,
                            RoundedCornerShape(6.dp),
                        )
                        .border(1.dp, tokens.strongBorder, RoundedCornerShape(6.dp))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = if (granted) "READY ✓" else "REQUIRED",
                        color = if (granted) tokens.ground else tokens.primaryInk,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
            Text(
                text = description,
                color = tokens.secondaryInk,
                fontSize = 13.sp,
                lineHeight = 19.sp,
            )
            SolButton(
                label = actionLabel,
                inverted = !granted,
                onClick = onAction,
            )
        }
    }
}

@Composable
private fun SolCard(
    title: String,
    content: @Composable () -> Unit,
) {
    val tokens = LocalSolTokens.current
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        color = tokens.ground,
        border = BorderStroke(1.25.dp, tokens.strongBorder),
        shadowElevation = 0.dp,
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = title,
                color = tokens.maxInk,
                fontSize = 15.5.sp,
                fontWeight = FontWeight.SemiBold,
            )
            Spacer(modifier = Modifier.height(2.dp))
            content()
        }
    }
}

@Composable
private fun MetricBox(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalSolTokens.current
    Column(
        modifier = modifier
            .background(tokens.surface, RoundedCornerShape(8.dp))
            .border(1.dp, tokens.hairline, RoundedCornerShape(8.dp))
            .padding(horizontal = 10.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = value,
            color = tokens.maxInk,
            fontFamily = FontFamily.Monospace,
            fontSize = 20.sp,
            fontWeight = FontWeight.Bold,
        )
        Text(
            text = label,
            color = tokens.secondaryInk,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
        )
    }
}

@Composable
private fun SolButton(
    label: String,
    inverted: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalSolTokens.current
    Box(
        modifier = modifier
            .heightIn(min = 48.dp)
            .background(
                color = if (inverted) tokens.primaryInk else tokens.ground,
                shape = RoundedCornerShape(10.dp),
            )
            .border(
                width = 1.5.dp,
                color = tokens.strongBorder,
                shape = RoundedCornerShape(10.dp),
            )
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            color = if (inverted) tokens.ground else tokens.primaryInk,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.5.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun SolTextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
) {
    val tokens = LocalSolTokens.current
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .background(tokens.surface, RoundedCornerShape(8.dp))
            .border(1.25.dp, tokens.strongBorder, RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 12.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (value.isEmpty()) {
            Text(
                text = placeholder,
                color = tokens.tertiaryInk,
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp,
            )
        }
        BasicTextField(
            value = value,
            onValueChange = onValueChange,
            singleLine = true,
            textStyle = TextStyle(
                color = tokens.maxInk,
                fontFamily = FontFamily.Monospace,
                fontSize = 13.5.sp,
            ),
            cursorBrush = SolidColor(tokens.maxInk),
            modifier = Modifier.fillMaxWidth(),
        )
    }
}

private fun readDc1SetupStatus(context: Context): Dc1SetupStatus {
    val overlayGranted = try {
        Settings.canDrawOverlays(context)
    } catch (_: Exception) {
        false
    }
    val notifListeners = try {
        Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
    } catch (_: Exception) {
        ""
    }
    val a11yServices = try {
        Settings.Secure.getString(context.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES).orEmpty()
    } catch (_: Exception) {
        ""
    }
    val freeform = try {
        Settings.Global.getInt(context.contentResolver, "enable_freeform_support", 0) == 1
    } catch (_: Exception) {
        false
    }
    val forceResizable = try {
        Settings.Global.getInt(context.contentResolver, "force_resizable_activities", 0) == 1
    } catch (_: Exception) {
        false
    }

    return Dc1SetupStatus(
        overlayGranted = overlayGranted,
        notificationListenerEnabled = notifListeners.contains(context.packageName),
        accessibilityEnabled = a11yServices.contains(context.packageName),
        freeformEnabled = freeform,
        forceResizableEnabled = forceResizable,
    )
}

private fun queryInstalledLaunchableApps(context: Context, limit: Int): List<LaunchableAppEntry> {
    return try {
        val pm = context.packageManager
        val mainIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolved = pm.queryIntentActivities(mainIntent, PackageManager.MATCH_DEFAULT_ONLY)
        resolved
            .asSequence()
            .mapNotNull { info ->
                val pkg = info.activityInfo?.packageName ?: return@mapNotNull null
                if (pkg == context.packageName) return@mapNotNull null
                val label = info.loadLabel(pm).toString().takeIf { it.isNotBlank() } ?: pkg
                LaunchableAppEntry(packageName = pkg, label = label)
            }
            .distinctBy { it.packageName }
            .sortedBy { it.label.lowercase() }
            .take(limit)
            .toList()
    } catch (_: Exception) {
        emptyList()
    }
}

private fun safeStartActivity(context: Context, intent: Intent) {
    try {
        context.startActivity(intent)
    } catch (_: Exception) {
        // Fallback if specific settings page isn't available on minimal AOSP image
        try {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            // Ignored
        }
    }
}
