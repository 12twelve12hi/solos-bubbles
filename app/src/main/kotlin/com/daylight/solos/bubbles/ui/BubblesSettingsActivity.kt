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
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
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
import com.daylight.solos.bubbles.core.audit.AuditRingBuffer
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
import com.daylight.solos.bubbles.core.model.RailState
import com.daylight.solos.bubbles.core.model.StatusGlyph
import com.daylight.solos.bubbles.core.model.WorkspacePresetCatalog
import com.daylight.solos.bubbles.core.model.WorkspaceSnapshot
import com.daylight.solos.bubbles.core.model.computeRailLayout
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val FallbackHighContrastFlow = MutableStateFlow(false)
private val FallbackRailOccupiedWidthDpFlow = MutableStateFlow(0)

/**
 * Clean decoupling seam between `BubblesSettingsActivity` (UI) and `BubblesControlPlaneService` /
 * `WorkspaceRepository` (controlplane). Every newly added property/callback carries a safe default
 * implementation so downstream hosts compile and wire smoothly.
 */
interface BubblesConsoleHost {
    val engine: BubbleStateEngine
    val isOverlayRunning: StateFlow<Boolean>
    val railAnchorEdge: StateFlow<AnchorEdge>
    val autoTuckEnabled: StateFlow<Boolean>
    val defaultAutonomyTier: StateFlow<AutonomyTier>
    val privacyFilterEnabled: StateFlow<Boolean>
    val highContrastEnabled: StateFlow<Boolean>
        get() = FallbackHighContrastFlow
    val railOccupiedWidthDp: StateFlow<Int>
        get() = FallbackRailOccupiedWidthDpFlow

    fun startOverlay()
    fun stopOverlay()
    fun setRailAnchorEdge(edge: AnchorEdge)
    fun setAutoTuckEnabled(enabled: Boolean)
    fun setDefaultAutonomyTier(tier: AutonomyTier)
    fun setPrivacyFilterEnabled(enabled: Boolean)
    fun setHighContrastEnabled(enabled: Boolean) {
        engine.setHighContrast(enabled)
        FallbackHighContrastFlow.value = enabled
    }
    fun onLinkBubbleStaged(bubbleId: String, url: String, readerMode: Boolean) {}
    fun onAppBubbleExpandRequested(bubbleId: String) {}
    fun onOpenExternalBrowser(bubbleId: String, url: String): Boolean = false
    fun saveLocalScratchpadNote(bubbleId: String, text: String): Boolean = false
    fun loadLocalScratchpadNote(bubbleId: String): String? = null
    fun clearLocalScratchpadNote(bubbleId: String): Boolean = false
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
 * Standalone fallback host backed by a real `BubbleStateEngine` and explicit service intents.
 */
class DefaultBubblesConsoleHost(
    private val appContext: Context,
) : BubblesConsoleHost {
    override val engine: BubbleStateEngine = BubbleStateEngine().apply {
        registerAgentProfile(
            AgentPermissionProfile(
                agentId = "research-assistant",
                displayName = "Research Assistant",
                permissionLevel = AgentPermissionLevel.STAGE_ONLY,
                maxStagedBubbles = 4,
                allowActivePresent = false,
            ),
        )
        registerAgentProfile(
            AgentPermissionProfile(
                agentId = "inbox-triage",
                displayName = "Inbox Triage",
                permissionLevel = AgentPermissionLevel.STAGE_ONLY,
                maxStagedBubbles = 3,
                allowActivePresent = false,
            ),
        )
        registerAgentProfile(
            AgentPermissionProfile(
                agentId = "focus-guardian",
                displayName = "Focus Guardian",
                permissionLevel = AgentPermissionLevel.FULL_CONTROL,
                maxStagedBubbles = 5,
                allowActivePresent = true,
            ),
        )
        setRailState(RailState.EXPANDED_PILL)
    }

    private val _isOverlayRunning = MutableStateFlow(false)
    override val isOverlayRunning: StateFlow<Boolean> = _isOverlayRunning.asStateFlow()

    private val _railAnchorEdge = MutableStateFlow(engine.getPreferences().railAnchorEdge)
    override val railAnchorEdge: StateFlow<AnchorEdge> = _railAnchorEdge.asStateFlow()

    private val _autoTuckEnabled = MutableStateFlow(engine.getPreferences().autoTuckRail)
    override val autoTuckEnabled: StateFlow<Boolean> = _autoTuckEnabled.asStateFlow()

    private val _defaultAutonomyTier = MutableStateFlow(engine.getDefaultAutonomyTier())
    override val defaultAutonomyTier: StateFlow<AutonomyTier> = _defaultAutonomyTier.asStateFlow()

    private val _privacyFilterEnabled = MutableStateFlow(engine.isStrictPrivacy())
    override val privacyFilterEnabled: StateFlow<Boolean> = _privacyFilterEnabled.asStateFlow()

    private val _highContrastEnabled = MutableStateFlow(engine.getPreferences().highContrast)
    override val highContrastEnabled: StateFlow<Boolean> = _highContrastEnabled.asStateFlow()

    private val _railOccupiedWidthDp = MutableStateFlow(0)
    override val railOccupiedWidthDp: StateFlow<Int> = _railOccupiedWidthDp.asStateFlow()

    private val localNotes = mutableMapOf<String, String>()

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
        engine.setRailAnchorEdge(edge)
        _railAnchorEdge.value = edge
    }

    override fun setAutoTuckEnabled(enabled: Boolean) {
        engine.setAutoTuckRail(enabled)
        _autoTuckEnabled.value = enabled
        if (enabled && engine.snapshot().focusMode != FocusMode.OFF) {
            engine.setRailState(RailState.AUTO_TUCKED_TAB)
        }
    }

    override fun setDefaultAutonomyTier(tier: AutonomyTier) {
        engine.setDefaultAutonomyTier(tier, ActorKind.HUMAN)
        _defaultAutonomyTier.value = tier
    }

    override fun setPrivacyFilterEnabled(enabled: Boolean) {
        engine.setStrictPrivacy(enabled)
        _privacyFilterEnabled.value = enabled
    }

    override fun setHighContrastEnabled(enabled: Boolean) {
        engine.setHighContrast(enabled)
        _highContrastEnabled.value = enabled
    }

    override fun saveLocalScratchpadNote(bubbleId: String, text: String): Boolean {
        localNotes[bubbleId] = text
        return true
    }

    override fun loadLocalScratchpadNote(bubbleId: String): String? = localNotes[bubbleId]

    override fun clearLocalScratchpadNote(bubbleId: String): Boolean {
        localNotes.remove(bubbleId)
        return true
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
                // Ignored in sandbox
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
                // Ignored in sandbox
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
    LAUNCH("Add"),
    CO_AGENCY("Co-Agency"),
    AUDIT("Activity"),
    SETUP("Settings"),
}

private enum class SolButtonVariant {
    PRIMARY,
    SELECTED,
    SECONDARY,
    DESTRUCTIVE_OUTLINE,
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
 *
 * Refactored for Calm UX on LivePaper:
 * - Animated 76dp clearance on the active rail edge whenever the overlay rail is expanded.
 * - Live Bubbles First: active & saved bubbles right at the top in human language; Diagnostics collapsed.
 * - Shared `WorkspacePresetCatalog` (Research, Review, Focus) with zero divergent UI presets.
 * - Persisted High Contrast, Default Autonomy Tier, and Strict Privacy wired system-wide.
 * - Distinct button hierarchy (`PRIMARY`, `SELECTED`, `SECONDARY`, `DESTRUCTIVE_OUTLINE`) and underline tabs.
 * - Human-first Activity / Audit Log filtering all retained entries before display, with distinct badges.
 */
class BubblesSettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            val registeredHost by BubblesUiRegistry.hostFlow.collectAsState()
            val fallbackHost = remember { BubblesUiRegistry.resolveHost(this) }
            val activeHost = registeredHost ?: fallbackHost
            val highContrast by activeHost.highContrastEnabled.collectAsState()
            SolMonochromeTheme(highContrast = highContrast) {
                BubblesConsoleScreen(
                    host = activeHost,
                    highContrast = highContrast,
                    onToggleHighContrast = { activeHost.setHighContrastEnabled(!highContrast) },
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
    val railOccupiedDp by host.railOccupiedWidthDp.collectAsState()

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

    val railLayout = remember(snapshot) { computeRailLayout(snapshot, maxVisibleSlots = 5) }
    val allBubbles = remember(railLayout) { railLayout.visible + railLayout.overflow }
    val unpinnedAiCount = remember(allBubbles) {
        allBubbles.count { it.origin.actor == ActorKind.AI && it.pinPolicy == PinPolicy.EPHEMERAL }
    }

    // Reserve 76dp on the active rail edge whenever the overlay rail is active so it NEVER covers Console controls
    val activeEdgeReserveDp = when {
        !overlayRunning || snapshot.railState == RailState.HIDDEN -> 20.dp
        snapshot.railState == RailState.AUTO_TUCKED_TAB -> 28.dp
        else -> maxOf(76, railOccupiedDp + 10).dp
    }
    val startPadding by animateDpAsState(
        targetValue = if (anchorEdge == AnchorEdge.LEFT) activeEdgeReserveDp else 20.dp,
        animationSpec = tween(durationMillis = 160),
        label = "railStartClearance",
    )
    val endPadding by animateDpAsState(
        targetValue = if (anchorEdge == AnchorEdge.RIGHT) activeEdgeReserveDp else 20.dp,
        animationSpec = tween(durationMillis = 160),
        label = "railEndClearance",
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(tokens.ground)
            .padding(start = startPadding, end = endPadding, top = 16.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Compact Calm Top Header
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "Bubbles",
                    color = tokens.maxInk,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                val summaryLine = buildString {
                    append("${snapshot.activeBubbles.size} open · ${allBubbles.size} total")
                    if (snapshot.focusMode != FocusMode.OFF) {
                        append(" · ${humanFocusLabel(snapshot.focusMode)} focus")
                    }
                }
                Text(
                    text = summaryLine,
                    color = tokens.secondaryInk,
                    fontSize = 13.sp,
                    fontFamily = FontFamily.Monospace,
                )
            }
            SolButton(
                label = if (overlayRunning) "Stop Rail" else "Start Rail",
                variant = if (overlayRunning) SolButtonVariant.SECONDARY else SolButtonVariant.PRIMARY,
                onClick = {
                    if (overlayRunning) {
                        host.stopOverlay()
                        statusBanner = "Bubble Rail stopped."
                    } else {
                        host.startOverlay()
                        statusBanner = if (setupStatus.overlayGranted) {
                            "Bubble Rail started."
                        } else {
                            "Grant Overlay permission in Settings to show the rail."
                        }
                    }
                    refreshTick++
                },
            )
        }

        // Transient calm monochrome feedback banner with polite live-region semantics
        statusBanner?.let { msg ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { liveRegion = LiveRegionMode.Polite }
                    .background(tokens.surface, RoundedCornerShape(8.dp))
                    .border(1.dp, tokens.strongBorder, RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = msg,
                    color = tokens.primaryInk,
                    fontSize = 13.sp,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    modifier = Modifier
                        .heightIn(min = 48.dp)
                        .clickable(role = Role.Button) { statusBanner = null }
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "✕",
                        color = tokens.primaryInk,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Bold,
                    )
                }
            }
        }

        // Clean Underline Tab Navigation Strip (>=48dp touch height; visually distinct from buttons)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            ConsoleTab.entries.forEach { tab ->
                val badge = when (tab) {
                    ConsoleTab.WORKSPACE -> if (allBubbles.isNotEmpty()) " (${allBubbles.size})" else ""
                    ConsoleTab.SETUP -> if (!setupStatus.overlayGranted) " !" else ""
                    else -> ""
                }
                SolUnderlineTab(
                    label = "${tab.title}$badge",
                    selected = selectedTab == tab,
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
                    allBubbles = allBubbles,
                    overlayRunning = overlayRunning,
                    anchorEdge = anchorEdge,
                    autoTuck = autoTuck,
                    unpinnedAiCount = unpinnedAiCount,
                    onFocusModeSelected = { mode ->
                        host.engine.setFocusMode(mode)
                        statusBanner = if (mode == FocusMode.OFF) {
                            "Focus mode turned off."
                        } else {
                            "${humanFocusLabel(mode)} focus on — AI suggestions stay quiet."
                        }
                        refreshTick++
                    },
                    onAnchorEdgeSelected = { edge ->
                        host.setRailAnchorEdge(edge)
                        statusBanner = "Rail moved to ${edge.name.lowercase()} edge."
                    },
                    onToggleAutoTuck = {
                        host.setAutoTuckEnabled(!autoTuck)
                    },
                    onClearAi = {
                        val cleared = host.engine.clearAiStaged(includePinned = false)
                        statusBanner = "Cleared $cleared unpinned AI suggestion(s)."
                        refreshTick++
                    },
                    onExpandBubble = { bubble, mode ->
                        // Single expansion path: respects requested presentation (Float or Side Sheet) without override!
                        host.engine.setPresentation(bubble.id, mode, actor = ActorKind.HUMAN)
                        refreshTick++
                    },
                    onCollapseBubble = { bubble ->
                        host.engine.setPresentation(bubble.id, PresentationMode.COLLAPSED_DOCK, actor = ActorKind.HUMAN)
                        refreshTick++
                    },
                    onTogglePinBubble = { bubble ->
                        val next = if (bubble.pinPolicy == PinPolicy.EPHEMERAL) PinPolicy.SESSION_PINNED else PinPolicy.EPHEMERAL
                        host.engine.updatePinPolicy(bubble.id, next, actor = ActorKind.HUMAN)
                        refreshTick++
                    },
                    onDismissBubble = { bubble ->
                        host.engine.dismissBubble(bubble.id, actor = ActorKind.HUMAN, reason = "Dismissed in Console")
                        statusBanner = "Dismissed \"${bubble.label}\"."
                        refreshTick++
                    },
                    onGoToAdd = { selectedTab = ConsoleTab.LAUNCH },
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
                    currentFocusMode = snapshot.focusMode,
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

                ConsoleTab.SETUP -> SettingsAndSetupTab(
                    status = setupStatus,
                    anchorEdge = anchorEdge,
                    autoTuck = autoTuck,
                    highContrast = highContrast,
                    onAnchorEdgeSelected = { edge ->
                        host.setRailAnchorEdge(edge)
                        statusBanner = "Rail moved to ${edge.name.lowercase()} edge."
                    },
                    onToggleAutoTuck = {
                        host.setAutoTuckEnabled(!autoTuck)
                    },
                    onToggleHighContrast = onToggleHighContrast,
                    onRefresh = {
                        setupStatus = readDc1SetupStatus(context)
                        statusBanner = "Refreshed DC-1 readiness checks."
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
    allBubbles: List<BubbleState>,
    overlayRunning: Boolean,
    anchorEdge: AnchorEdge,
    autoTuck: Boolean,
    unpinnedAiCount: Int,
    onFocusModeSelected: (FocusMode) -> Unit,
    onAnchorEdgeSelected: (AnchorEdge) -> Unit,
    onToggleAutoTuck: () -> Unit,
    onClearAi: () -> Unit,
    onExpandBubble: (BubbleState, PresentationMode) -> Unit,
    onCollapseBubble: (BubbleState) -> Unit,
    onTogglePinBubble: (BubbleState) -> Unit,
    onDismissBubble: (BubbleState) -> Unit,
    onGoToAdd: () -> Unit,
) {
    val tokens = LocalSolTokens.current
    var diagnosticsExpanded by remember { mutableStateOf(false) }

    val openBubbles = remember(allBubbles) {
        allBubbles.filter {
            it.presentation == PresentationMode.EXPANDED_FLOATING ||
                it.presentation == PresentationMode.EXPANDED_SIDE_SHEET
        }
    }
    val savedBubbles = remember(allBubbles) {
        allBubbles.filter {
            it.presentation == PresentationMode.COLLAPSED_DOCK ||
                it.presentation == PresentationMode.OVERFLOW
        }
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 1) Compact Focus Mode Pill Row (single quiet bar right above live bubbles)
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Focus:",
                    color = tokens.secondaryInk,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.padding(end = 4.dp),
                )
                FocusMode.entries.forEach { mode ->
                    SolButton(
                        label = humanFocusLabel(mode),
                        variant = if (snapshot.focusMode == mode) SolButtonVariant.SELECTED else SolButtonVariant.SECONDARY,
                        onClick = { onFocusModeSelected(mode) },
                    )
                }
            }
        }

        // 2) LIVE BUBBLES FIRST (immediately visible in the first 180dp!)
        if (allBubbles.isEmpty()) {
            item {
                SolCard(title = "Nothing saved yet") {
                    Text(
                        text = "Put aside articles, quick notes, apps, or conversations here and retrieve them anytime from the edge rail.",
                        color = tokens.secondaryInk,
                        fontSize = 14.sp,
                        lineHeight = 20.sp,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    SolButton(
                        label = "+ Add a bubble or preset",
                        variant = SolButtonVariant.PRIMARY,
                        onClick = onGoToAdd,
                    )
                }
            }
        } else {
            if (openBubbles.isNotEmpty()) {
                item {
                    SectionHeading("Open (${openBubbles.size})")
                }
                items(openBubbles, key = { "open_${it.id}" }) { bubble ->
                    BubbleRowCard(
                        bubble = bubble,
                        onExpandFloat = { onExpandBubble(bubble, PresentationMode.EXPANDED_FLOATING) },
                        onExpandSide = { onExpandBubble(bubble, PresentationMode.EXPANDED_SIDE_SHEET) },
                        onCollapse = { onCollapseBubble(bubble) },
                        onTogglePin = { onTogglePinBubble(bubble) },
                        onDismiss = { onDismissBubble(bubble) },
                    )
                }
            }

            if (savedBubbles.isNotEmpty()) {
                item {
                    SectionHeading("Saved for later (${savedBubbles.size})")
                }
                items(savedBubbles, key = { "saved_${it.id}" }) { bubble ->
                    BubbleRowCard(
                        bubble = bubble,
                        onExpandFloat = { onExpandBubble(bubble, PresentationMode.EXPANDED_FLOATING) },
                        onExpandSide = { onExpandBubble(bubble, PresentationMode.EXPANDED_SIDE_SHEET) },
                        onCollapse = { onCollapseBubble(bubble) },
                        onTogglePin = { onTogglePinBubble(bubble) },
                        onDismiss = { onDismissBubble(bubble) },
                    )
                }
            }

            if (unpinnedAiCount > 0) {
                item {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        SolButton(
                            label = "Clear unpinned AI items ($unpinnedAiCount)",
                            variant = SolButtonVariant.DESTRUCTIVE_OUTLINE,
                            onClick = onClearAi,
                        )
                    }
                }
            }
        }

        // 3) Diagnostics & Rail Controls — collapsed by default so live content stays dominant
        item {
            Spacer(modifier = Modifier.height(4.dp))
            Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(10.dp),
                color = tokens.surface,
                border = BorderStroke(1.dp, tokens.hairline),
                shadowElevation = 0.dp,
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 48.dp)
                            .clickable(role = Role.Button) { diagnosticsExpanded = !diagnosticsExpanded },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "Diagnostics & Rail details",
                            color = tokens.primaryInk,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = if (diagnosticsExpanded) "Hide ▲" else "Show ▼",
                            color = tokens.secondaryInk,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                        )
                    }
                    if (diagnosticsExpanded) {
                        HorizontalDivider(thickness = 1.dp, color = tokens.hairline)
                        Text(
                            text = "Rail: ${if (overlayRunning) "Running" else "Stopped"} · ${humanRailState(snapshot.railState)} · Edge: ${anchorEdge.name.lowercase()}",
                            color = tokens.secondaryInk,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 12.sp,
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            SolButton(
                                label = "Left edge",
                                variant = if (anchorEdge == AnchorEdge.LEFT) SolButtonVariant.SELECTED else SolButtonVariant.SECONDARY,
                                onClick = { onAnchorEdgeSelected(AnchorEdge.LEFT) },
                            )
                            SolButton(
                                label = "Right edge",
                                variant = if (anchorEdge == AnchorEdge.RIGHT) SolButtonVariant.SELECTED else SolButtonVariant.SECONDARY,
                                onClick = { onAnchorEdgeSelected(AnchorEdge.RIGHT) },
                            )
                            SolButton(
                                label = if (autoTuck) "Auto-tuck: On" else "Auto-tuck: Off",
                                variant = if (autoTuck) SolButtonVariant.SELECTED else SolButtonVariant.SECONDARY,
                                onClick = onToggleAutoTuck,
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
private fun BubbleRowCard(
    bubble: BubbleState,
    onExpandFloat: () -> Unit,
    onExpandSide: () -> Unit,
    onCollapse: () -> Unit,
    onTogglePin: () -> Unit,
    onDismiss: () -> Unit,
) {
    val tokens = LocalSolTokens.current
    val isExpanded = bubble.presentation == PresentationMode.EXPANDED_FLOATING ||
        bubble.presentation == PresentationMode.EXPANDED_SIDE_SHEET
    val isAi = bubble.origin.actor == ActorKind.AI
    val isPinned = bubble.pinPolicy != PinPolicy.EPHEMERAL

    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = if (isExpanded) tokens.surface else tokens.ground,
        border = BorderStroke(if (isExpanded) 1.5.dp else 1.dp, if (isExpanded) tokens.strongBorder else tokens.hairline),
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
                    val displayTitle = bubble.target.link?.title?.takeIf { it.isNotBlank() } ?: bubble.label
                    Text(
                        text = displayTitle,
                        color = tokens.maxInk,
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    val metaParts = buildList {
                        add(humanKindLabel(bubble.kind))
                        bubble.target.link?.readingTimeMin?.takeIf { it > 0 }?.let { add("$it min read") }
                        if (isPinned) add("Pinned")
                        if (bubble.presentation == PresentationMode.EXPANDED_SIDE_SHEET) add("Side sheet")
                        else if (bubble.presentation == PresentationMode.EXPANDED_FLOATING) add("Floating")
                        else if (bubble.presentation == PresentationMode.OVERFLOW) add("In overflow")
                        if (bubble.unreadCount > 0) add("${bubble.unreadCount} unread")
                        if (isAi) add("✦ Suggested by ${bubble.origin.creatorAgentId ?: "AI"}")
                    }
                    Text(
                        text = metaParts.joinToString(" · "),
                        color = tokens.secondaryInk,
                        fontSize = 12.5.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }

            if (!bubble.origin.reason.isNullOrBlank()) {
                Text(
                    text = bubble.origin.reason!!,
                    color = tokens.secondaryInk,
                    fontSize = 12.5.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SolButton(
                    label = "Float",
                    variant = if (bubble.presentation == PresentationMode.EXPANDED_FLOATING) SolButtonVariant.SELECTED else SolButtonVariant.SECONDARY,
                    onClick = onExpandFloat,
                )
                SolButton(
                    label = "Side Sheet",
                    variant = if (bubble.presentation == PresentationMode.EXPANDED_SIDE_SHEET) SolButtonVariant.SELECTED else SolButtonVariant.SECONDARY,
                    onClick = onExpandSide,
                )
                if (isExpanded) {
                    SolButton(label = "Dock", variant = SolButtonVariant.SECONDARY, onClick = onCollapse)
                }
                SolButton(
                    label = if (isPinned) "Pinned" else "Pin",
                    variant = if (isPinned) SolButtonVariant.SELECTED else SolButtonVariant.SECONDARY,
                    onClick = onTogglePin,
                )
                SolButton(label = "Dismiss", variant = SolButtonVariant.DESTRUCTIVE_OUTLINE, onClick = onDismiss)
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

    var linkUrl by remember { mutableStateOf("https://daylightcomputer.com/product") }
    var readerMode by remember { mutableStateOf(true) }
    var convLabel by remember { mutableStateOf("Design Sync") }
    var convPackage by remember { mutableStateOf("org.telegram.messenger") }
    var convUri by remember { mutableStateOf("tg://openmessage?user_id=design_sync") }

    val installedApps = remember(context) { queryInstalledLaunchableApps(context, limit = 10) }
    val presets = remember(anchorEdge) { WorkspacePresetCatalog.builtinPresets(anchorEdge) }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1) Save an Article / Link Bubble
        item {
            SolCard(title = "Save an article for later") {
                SolTextField(
                    value = linkUrl,
                    onValueChange = { linkUrl = it },
                    placeholder = "https://example.com/article",
                )
                Spacer(modifier = Modifier.height(8.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SolButton(
                        label = if (readerMode) "Reader mode: On" else "Reader mode: Off",
                        variant = if (readerMode) SolButtonVariant.SELECTED else SolButtonVariant.SECONDARY,
                        onClick = { readerMode = !readerMode },
                    )
                    SolButton(
                        label = "Save link bubble",
                        variant = SolButtonVariant.PRIMARY,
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
                                onMessage("Saved \"${res.value!!.label}\" to your rail.")
                            } else {
                                onMessage("Couldn't save link: ${res.errorMessage ?: res.errorCode}")
                            }
                        },
                    )
                }
            }
        }

        // 2) Built-in Workspace Presets from shared `:core-state` WorkspacePresetCatalog
        item {
            SolCard(title = "Workspace Presets") {
                Text(
                    text = "Shared catalog presets stage cleanly and keep your pinned bubbles intact.",
                    color = tokens.secondaryInk,
                    fontSize = 13.sp,
                )
                Spacer(modifier = Modifier.height(6.dp))
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    presets.forEach { preset ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(tokens.surface, RoundedCornerShape(8.dp))
                                .border(1.dp, tokens.hairline, RoundedCornerShape(8.dp))
                                .padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 10.dp)) {
                                Text(
                                    text = preset.name,
                                    color = tokens.maxInk,
                                    fontSize = 14.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                )
                                Text(
                                    text = preset.description,
                                    color = tokens.secondaryInk,
                                    fontSize = 12.5.sp,
                                    lineHeight = 17.sp,
                                )
                            }
                            SolButton(
                                label = "Apply",
                                variant = SolButtonVariant.SECONDARY,
                                onClick = {
                                    val res = host.engine.applyNamedPreset(
                                        presetName = preset.id,
                                        actor = ActorKind.HUMAN,
                                        anchorEdge = anchorEdge,
                                    )
                                    if (res.ok && res.value != null) {
                                        val staged = res.value!!.staged
                                        staged.filter { it.kind == BubbleKind.LINK }.forEach { linkBubble ->
                                            val link = linkBubble.target.link
                                            if (link != null) {
                                                host.onLinkBubbleStaged(linkBubble.id, link.url, link.readerMode)
                                            }
                                        }
                                        onMessage("Applied ${preset.name} preset (${staged.size} staged).")
                                    } else {
                                        onMessage("Preset blocked: ${res.errorMessage ?: res.errorCode}")
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }

        // 3) Quick Micro-Tools
        item {
            SolCard(title = "Open a Monochrome Tool") {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SolButton(
                        label = "Scratchpad (Wacom Ink)",
                        variant = SolButtonVariant.SECONDARY,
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
                            onMessage("Opened Paper Scratchpad.")
                        },
                    )
                    SolButton(
                        label = "Quick Capture",
                        variant = SolButtonVariant.SECONDARY,
                        onClick = {
                            host.engine.openMicroTool(
                                microToolSpec = MicroToolSpec(
                                    toolType = MicroToolType.QUICK_CAPTURE,
                                    title = "Quick Capture",
                                    body = "",
                                ),
                                actor = ActorKind.HUMAN,
                                requestedPresentation = PresentationMode.EXPANDED_FLOATING,
                                geometry = BubbleGeometry(anchorEdge = anchorEdge),
                            )
                            onMessage("Opened Quick Capture.")
                        },
                    )
                    SolButton(
                        label = "Review Checklist",
                        variant = SolButtonVariant.SECONDARY,
                        onClick = {
                            host.engine.openMicroTool(
                                microToolSpec = MicroToolSpec(
                                    toolType = MicroToolType.CHECKLIST,
                                    title = "Review Checklist",
                                    checklistItems = listOf(
                                        ChecklistItem("c1", "Check LivePaper legibility", true),
                                        ChecklistItem("c2", "Test Wacom hover peek", false),
                                        ChecklistItem("c3", "Verify quiet focus mode", false),
                                    ),
                                ),
                                actor = ActorKind.HUMAN,
                                requestedPresentation = PresentationMode.EXPANDED_SIDE_SHEET,
                                geometry = BubbleGeometry(anchorEdge = anchorEdge),
                            )
                            onMessage("Opened Review Checklist.")
                        },
                    )
                    SolButton(
                        label = "Focus Timer (25m)",
                        variant = SolButtonVariant.SECONDARY,
                        onClick = {
                            host.engine.openMicroTool(
                                microToolSpec = MicroToolSpec(
                                    toolType = MicroToolType.TIMER,
                                    title = "Focus Timer",
                                    body = "25-minute calm focus sprint",
                                ),
                                actor = ActorKind.HUMAN,
                                requestedPresentation = PresentationMode.EXPANDED_FLOATING,
                                geometry = BubbleGeometry(anchorEdge = anchorEdge),
                            )
                            onMessage("Opened 25-minute Focus Timer.")
                        },
                    )
                }
            }
        }

        // 4) Open Installed App as Bubble
        item {
            SolCard(title = "Pin an App") {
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
                            variant = SolButtonVariant.SECONDARY,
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
                                    onMessage("Added ${app.label} to rail.")
                                }
                            },
                        )
                    }
                }
            }
        }

        // 5) Pin Conversation Deep-Link
        item {
            SolCard(title = "Pin a Conversation") {
                SolTextField(value = convLabel, onValueChange = { convLabel = it }, placeholder = "Conversation name")
                Spacer(modifier = Modifier.height(6.dp))
                SolTextField(value = convPackage, onValueChange = { convPackage = it }, placeholder = "App package (e.g. org.telegram.messenger)")
                Spacer(modifier = Modifier.height(6.dp))
                SolTextField(value = convUri, onValueChange = { convUri = it }, placeholder = "Deep-link URI (tg://, mailto:)")
                Spacer(modifier = Modifier.height(8.dp))
                SolButton(
                    label = "Pin conversation",
                    variant = SolButtonVariant.SECONDARY,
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
                            onMessage("Pinned conversation \"$convLabel\".")
                        } else {
                            onMessage("Couldn't pin: ${res.errorMessage}")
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
    currentFocusMode: FocusMode,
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
            SolCard(title = "Default AI Behavior & Privacy") {
                Text(
                    text = "When an AI suggests a bubble without specifying urgency:",
                    color = tokens.secondaryInk,
                    fontSize = 13.sp,
                )
                Spacer(modifier = Modifier.height(6.dp))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    AutonomyTier.entries.forEach { tier ->
                        SolButton(
                            label = humanAutonomyLabel(tier),
                            variant = if (defaultTier == tier) SolButtonVariant.SELECTED else SolButtonVariant.SECONDARY,
                            onClick = {
                                host.setDefaultAutonomyTier(tier)
                                onMessage("Default AI behavior set to \"${humanAutonomyLabel(tier)}\".")
                            },
                        )
                    }
                }
                if (currentFocusMode != FocusMode.OFF) {
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "${humanFocusLabel(currentFocusMode)} focus is active — AI items stay quiet on the rail regardless of tier.",
                        color = tokens.secondaryInk,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 12.sp,
                    )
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
                            text = "Strict Privacy (Metadata Only)",
                            color = tokens.primaryInk,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "Keeps private Scratchpad notes, Quick Captures, and conversation message previews out of AI workspace snapshots. Agents only see bubble titles, types, and metadata.",
                            color = tokens.secondaryInk,
                            fontSize = 12.5.sp,
                            lineHeight = 18.sp,
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    SolSwitchButton(
                        checked = privacyFilter,
                        checkedLabel = "Strict On",
                        uncheckedLabel = "Relaxed",
                        onToggle = {
                            val next = !privacyFilter
                            host.setPrivacyFilterEnabled(next)
                            onMessage(if (next) "Strict Privacy on — private notes & message previews hidden from AI." else "Strict Privacy relaxed.")
                        },
                    )
                }
            }
        }

        // Per-Agent Permissions
        item {
            SolCard(title = "Connected AI Agents (${profiles.size})") {
                if (profiles.isEmpty()) {
                    Text(
                        text = "No named agents registered yet. Unknown agents can only add items quietly.",
                        color = tokens.secondaryInk,
                        fontSize = 13.5.sp,
                    )
                } else {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        profiles.forEach { profile ->
                            AgentProfileRow(
                                profile = profile,
                                focusActive = currentFocusMode != FocusMode.OFF,
                                onUpdate = { updated ->
                                    host.engine.registerAgentProfile(updated)
                                    onRefresh()
                                    onMessage("Updated ${updated.displayName} permissions.")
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
                        variant = SolButtonVariant.PRIMARY,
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
                                onMessage("Registered \"$trimmed\" (can suggest items quietly).")
                            }
                        },
                    )
                }
            }
        }

        // Dismissal Veto Memory Viewer
        item {
            SolCard(title = "Dismissed Suggestions (${vetoes.size})") {
                if (vetoes.isEmpty()) {
                    Text(
                        text = "When you dismiss an AI-suggested bubble, it won't reappear for this session or during its 30-minute cooldown.",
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
                                    onMessage("Allowed \"$targetKey\" again.")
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
    focusActive: Boolean,
    onUpdate: (AgentPermissionProfile) -> Unit,
) {
    val tokens = LocalSolTokens.current
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.surface, RoundedCornerShape(8.dp))
            .border(1.dp, tokens.hairline, RoundedCornerShape(8.dp))
            .padding(12.dp),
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
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "max ${profile.maxStagedBubbles}",
                color = tokens.secondaryInk,
                fontFamily = FontFamily.Monospace,
                fontSize = 12.sp,
            )
        }
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            AgentPermissionLevel.entries.forEach { level ->
                SolButton(
                    label = humanPermissionLabel(level),
                    variant = if (profile.permissionLevel == level) SolButtonVariant.SELECTED else SolButtonVariant.SECONDARY,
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
                SolSwitchButton(
                    checked = profile.allowActivePresent,
                    checkedLabel = "May interrupt me",
                    uncheckedLabel = "Quiet only",
                    onToggle = {
                        onUpdate(profile.copy(allowActivePresent = !profile.allowActivePresent))
                    },
                )
            }
        }
        if (focusActive && profile.allowActivePresent) {
            Text(
                text = "Temporarily quiet while Focus mode is on.",
                color = tokens.secondaryInk,
                fontSize = 12.sp,
            )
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
            .border(1.dp, tokens.hairline, RoundedCornerShape(8.dp))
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
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            val detail = buildString {
                append("Dismissed ${memory.dismissCount}x")
                if (remainingMin != null) append(" · ${remainingMin}m cooldown")
                if (memory.suppressedForSession) append(" · muted this session")
            }
            Text(
                text = detail,
                color = tokens.secondaryInk,
                fontSize = 12.sp,
            )
        }
        Spacer(modifier = Modifier.width(8.dp))
        SolButton(label = "Allow again", variant = SolButtonVariant.SECONDARY, onClick = onClear)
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

    // Filter the FULL retained 256-entry ring buffer BEFORE limiting display!
    val allRetained = remember(engine, snapshotTimestamp, refreshKey) {
        engine.auditLog.latest(AuditRingBuffer.DEFAULT_CAPACITY).reversed()
    }
    val aiCount = remember(allRetained) { allRetained.count { it.actor == ActorKind.AI } }
    val guardedCount = remember(allRetained) {
        allRetained.count { it.outcome == AuditOutcome.DENIED || it.outcome == AuditOutcome.DOWNGRADED }
    }
    val filtered = remember(allRetained, filterMode) {
        when (filterMode) {
            "ai" -> allRetained.filter { it.actor == ActorKind.AI }
            "guarded" -> allRetained.filter {
                it.outcome == AuditOutcome.DENIED || it.outcome == AuditOutcome.DOWNGRADED
            }
            else -> allRetained
        }.take(100)
    }

    Column(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SolButton(
                label = "All (${allRetained.size})",
                variant = if (filterMode == "all") SolButtonVariant.SELECTED else SolButtonVariant.SECONDARY,
                onClick = { filterMode = "all" },
            )
            SolButton(
                label = "AI ($aiCount)",
                variant = if (filterMode == "ai") SolButtonVariant.SELECTED else SolButtonVariant.SECONDARY,
                onClick = { filterMode = "ai" },
            )
            SolButton(
                label = "Guarded ($guardedCount)",
                variant = if (filterMode == "guarded") SolButtonVariant.SELECTED else SolButtonVariant.SECONDARY,
                onClick = { filterMode = "guarded" },
            )
            SolButton(label = "Refresh", variant = SolButtonVariant.SECONDARY, onClick = onRefresh)
        }

        if (filtered.isEmpty()) {
            SolCard(title = "No matching activity") {
                Text(
                    text = "Every AI and human workspace action is recorded in a local ${AuditRingBuffer.DEFAULT_CAPACITY}-entry history here.",
                    color = tokens.secondaryInk,
                    fontSize = 13.5.sp,
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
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
    var showDetails by remember(entry.seq) { mutableStateOf(false) }
    val timeStr = remember(entry.timestampEpochMs) {
        SimpleDateFormat("h:mm:ss a", Locale.US).format(Date(entry.timestampEpochMs))
    }

    val actorName = when (entry.actor) {
        ActorKind.HUMAN -> "You"
        ActorKind.SYSTEM -> "System"
        ActorKind.AI -> entry.agentId?.takeIf { it.isNotBlank() } ?: "AI agent"
    }
    val outcomeTitle = when (entry.outcome) {
        AuditOutcome.ALLOWED -> humanMethodSentence(actorName, entry.method, entry.targetSummary)
        AuditOutcome.DOWNGRADED -> "Kept in the background"
        AuditOutcome.DENIED -> "Blocked by your settings"
        AuditOutcome.FAILED -> "Action couldn't complete"
    }
    val humanSubtitle = when (entry.outcome) {
        AuditOutcome.DOWNGRADED, AuditOutcome.DENIED, AuditOutcome.FAILED -> {
            entry.reason?.takeIf { it.isNotBlank() }
                ?: humanMethodSentence(actorName, entry.method, entry.targetSummary)
        }
        AuditOutcome.ALLOWED -> entry.reason?.takeIf { it.isNotBlank() }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(tokens.ground, RoundedCornerShape(8.dp))
            .border(1.dp, tokens.hairline, RoundedCornerShape(8.dp))
            .padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = outcomeTitle,
                color = tokens.maxInk,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(end = 8.dp),
            )
            AuditOutcomeBadge(outcome = entry.outcome)
        }

        if (!humanSubtitle.isNullOrBlank()) {
            Text(
                text = humanSubtitle,
                color = tokens.secondaryInk,
                fontSize = 13.sp,
                lineHeight = 18.sp,
            )
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "$timeStr · $actorName",
                color = tokens.secondaryInk,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
            )
            Text(
                text = if (showDetails) "Hide details" else "Show details",
                color = tokens.primaryInk,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                fontWeight = FontWeight.Medium,
                modifier = Modifier
                    .clickable(role = Role.Button) { showDetails = !showDetails }
                    .padding(horizontal = 6.dp, vertical = 4.dp),
            )
        }

        if (showDetails) {
            HorizontalDivider(thickness = 1.dp, color = tokens.hairline)
            val rawDetail = buildString {
                append("#${entry.seq} · ${entry.method}")
                entry.targetSummary?.let { append("\nTarget: $it") }
                entry.errorCode?.let { append("\nCode: ${it.name}") }
                if (entry.requestedAutonomyTier != null || entry.effectiveAutonomyTier != null) {
                    append("\nTier: ${entry.requestedAutonomyTier ?: "default"} -> ${entry.effectiveAutonomyTier ?: "n/a"}")
                }
            }
            Text(
                text = rawDetail,
                color = tokens.secondaryInk,
                fontFamily = FontFamily.Monospace,
                fontSize = 11.5.sp,
                lineHeight = 16.sp,
            )
        }
    }
}

/**
 * Distinct monochrome outcome badges so DENIED, DOWNGRADED, ALLOWED, and FAILED are unmistakable
 * at a glance on an 8-bit grayscale reflective display.
 */
@Composable
private fun AuditOutcomeBadge(outcome: AuditOutcome) {
    val tokens = LocalSolTokens.current
    val (label, bg, fg, borderWidth, borderColor) = when (outcome) {
        AuditOutcome.DENIED -> BadgeSpec("✕ DENIED", tokens.maxInk, tokens.ground, 1.5f, tokens.maxInk)
        AuditOutcome.DOWNGRADED -> BadgeSpec("↓ DOWNGRADED", tokens.surface, tokens.maxInk, 1.5f, tokens.strongBorder)
        AuditOutcome.ALLOWED -> BadgeSpec("✓ ALLOWED", tokens.ground, tokens.secondaryInk, 1f, tokens.hairline)
        AuditOutcome.FAILED -> BadgeSpec("! FAILED", tokens.surface, tokens.maxInk, 1.5f, tokens.maxInk)
    }
    Box(
        modifier = Modifier
            .background(bg, RoundedCornerShape(4.dp))
            .border(borderWidth.dp, borderColor, RoundedCornerShape(4.dp))
            .padding(horizontal = 7.dp, vertical = 3.dp),
    ) {
        Text(
            text = label,
            color = fg,
            fontFamily = FontFamily.Monospace,
            fontSize = 10.5.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

private data class BadgeSpec(
    val label: String,
    val bg: androidx.compose.ui.graphics.Color,
    val fg: androidx.compose.ui.graphics.Color,
    val borderWidthDp: Float,
    val borderColor: androidx.compose.ui.graphics.Color,
)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SettingsAndSetupTab(
    status: Dc1SetupStatus,
    anchorEdge: AnchorEdge,
    autoTuck: Boolean,
    highContrast: Boolean,
    onAnchorEdgeSelected: (AnchorEdge) -> Unit,
    onToggleAutoTuck: () -> Unit,
    onToggleHighContrast: () -> Unit,
    onRefresh: () -> Unit,
) {
    val context = LocalContext.current
    val tokens = LocalSolTokens.current

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // Display & Rail Ergonomics (including persisted system-wide High Contrast)
        item {
            SolCard(title = "Display & Rail Ergonomics") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "High contrast",
                            color = tokens.primaryInk,
                            fontSize = 14.5.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "Uses pure black ink (#000000) and 2dp borders across Console, Rail, Hover Peek, Reader, and Micro-Tools.",
                            color = tokens.secondaryInk,
                            fontSize = 12.5.sp,
                            lineHeight = 18.sp,
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    SolSwitchButton(
                        checked = highContrast,
                        checkedLabel = "On",
                        uncheckedLabel = "Off",
                        onToggle = onToggleHighContrast,
                    )
                }

                Spacer(modifier = Modifier.height(10.dp))
                HorizontalDivider(thickness = 1.dp, color = tokens.hairline)
                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Rail edge",
                        color = tokens.primaryInk,
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        SolButton(
                            label = "Left",
                            variant = if (anchorEdge == AnchorEdge.LEFT) SolButtonVariant.SELECTED else SolButtonVariant.SECONDARY,
                            onClick = { onAnchorEdgeSelected(AnchorEdge.LEFT) },
                        )
                        SolButton(
                            label = "Right",
                            variant = if (anchorEdge == AnchorEdge.RIGHT) SolButtonVariant.SELECTED else SolButtonVariant.SECONDARY,
                            onClick = { onAnchorEdgeSelected(AnchorEdge.RIGHT) },
                        )
                    }
                }

                Spacer(modifier = Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Auto-tuck while writing",
                            color = tokens.primaryInk,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = "Tucks the rail into a calm 12dp edge tab during deep reading or inking (never while hovering over the rail).",
                            color = tokens.secondaryInk,
                            fontSize = 12.5.sp,
                        )
                    }
                    Spacer(modifier = Modifier.width(12.dp))
                    SolSwitchButton(
                        checked = autoTuck,
                        checkedLabel = "On",
                        uncheckedLabel = "Off",
                        onToggle = onToggleAutoTuck,
                    )
                }
            }
        }

        // DC-1 System Readiness Checklist
        item {
            Row(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "DC-1 System Permissions",
                    color = tokens.primaryInk,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.SemiBold,
                )
                SolButton(label = "Refresh", variant = SolButtonVariant.SECONDARY, onClick = onRefresh)
            }
        }

        item {
            SetupChecklistItemCard(
                title = "1. Overlay Permission",
                description = "Allows showing the monochrome Bubble Rail, Hover Peek, Reader, and Scratchpad overlays.",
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
                title = "2. Conversation Notifications",
                description = "Tracks active chat threads (unread count & shortcut ID) without exposing message bodies in Strict Privacy.",
                granted = status.notificationListenerEnabled,
                actionLabel = "Notification Access",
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
                title = "3. Workspace Observer",
                description = "Observes foreground app switches only (zero keyboard interception or content scraping).",
                granted = status.accessibilityEnabled,
                actionLabel = "Accessibility Settings",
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
                description = "Enables Floating Cards & Side Sheets for third-party apps (freeform=${if (status.freeformEnabled) 1 else 0}, force_resizable=${if (status.forceResizableEnabled) 1 else 0}).",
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
        border = BorderStroke(if (granted) 1.dp else 1.5.dp, if (granted) tokens.hairline else tokens.strongBorder),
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
                        .background(if (granted) tokens.surface else tokens.ground, RoundedCornerShape(6.dp))
                        .border(1.dp, if (granted) tokens.hairline else tokens.strongBorder, RoundedCornerShape(6.dp))
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text(
                        text = if (granted) "READY ✓" else "ACTION NEEDED",
                        color = if (granted) tokens.secondaryInk else tokens.maxInk,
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
                variant = if (!granted) SolButtonVariant.PRIMARY else SolButtonVariant.SECONDARY,
                onClick = onAction,
            )
        }
    }
}

@Composable
private fun SectionHeading(text: String) {
    val tokens = LocalSolTokens.current
    Text(
        text = text,
        color = tokens.secondaryInk,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 4.dp),
    )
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
        border = BorderStroke(if (tokens.highContrast) 2.dp else 1.dp, if (tokens.highContrast) tokens.strongBorder else tokens.hairline),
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
private fun SolUnderlineTab(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val tokens = LocalSolTokens.current
    Column(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .selectable(
                selected = selected,
                role = Role.Tab,
                onClick = onClick,
            )
            .padding(horizontal = 4.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = label,
            color = if (selected) tokens.maxInk else tokens.secondaryInk,
            fontSize = 14.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
            modifier = Modifier.padding(vertical = 10.dp),
        )
        Box(
            modifier = Modifier
                .width(36.dp)
                .height(if (selected) 2.5.dp else 0.dp)
                .background(tokens.maxInk),
        )
    }
}

@Composable
private fun SolSwitchButton(
    checked: Boolean,
    checkedLabel: String,
    uncheckedLabel: String,
    onToggle: () -> Unit,
) {
    val tokens = LocalSolTokens.current
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .background(
                color = if (checked) tokens.primaryInk else tokens.ground,
                shape = RoundedCornerShape(24.dp),
            )
            .border(
                width = if (tokens.highContrast) 2.dp else 1.5.dp,
                color = tokens.strongBorder,
                shape = RoundedCornerShape(24.dp),
            )
            .toggleable(
                value = checked,
                role = Role.Switch,
                onValueChange = { onToggle() },
            )
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = if (checked) "✓ $checkedLabel" else uncheckedLabel,
            color = if (checked) tokens.ground else tokens.primaryInk,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.sp,
            fontWeight = FontWeight.Bold,
        )
    }
}

@Composable
private fun SolButton(
    label: String,
    variant: SolButtonVariant,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val tokens = LocalSolTokens.current
    val shape = RoundedCornerShape(10.dp)
    val bgColor = when (variant) {
        SolButtonVariant.PRIMARY -> tokens.primaryInk
        SolButtonVariant.SELECTED -> tokens.surface
        SolButtonVariant.SECONDARY -> tokens.ground
        SolButtonVariant.DESTRUCTIVE_OUTLINE -> tokens.ground
    }
    val textColor = when (variant) {
        SolButtonVariant.PRIMARY -> tokens.ground
        SolButtonVariant.SELECTED -> tokens.maxInk
        SolButtonVariant.SECONDARY -> tokens.primaryInk
        SolButtonVariant.DESTRUCTIVE_OUTLINE -> tokens.maxInk
    }
    val borderColor = when (variant) {
        SolButtonVariant.PRIMARY -> tokens.maxInk
        SolButtonVariant.SELECTED -> tokens.maxInk
        SolButtonVariant.SECONDARY -> if (tokens.highContrast) tokens.strongBorder else tokens.secondaryInk
        SolButtonVariant.DESTRUCTIVE_OUTLINE -> tokens.maxInk
    }
    val borderWidth = when (variant) {
        SolButtonVariant.SELECTED -> 2.dp
        SolButtonVariant.PRIMARY -> 1.5.dp
        SolButtonVariant.DESTRUCTIVE_OUTLINE -> 1.5.dp
        SolButtonVariant.SECONDARY -> if (tokens.highContrast) 2.dp else 1.25.dp
    }

    val displayLabel = if (variant == SolButtonVariant.SELECTED) "✓ $label" else label

    val baseMod = modifier
        .heightIn(min = 48.dp)
        .background(color = bgColor, shape = shape)

    val borderedMod = if (variant == SolButtonVariant.DESTRUCTIVE_OUTLINE) {
        baseMod.drawBehind {
            drawRoundRect(
                color = borderColor,
                cornerRadius = CornerRadius(10.dp.toPx()),
                style = Stroke(
                    width = borderWidth.toPx(),
                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 6f), 0f),
                ),
            )
        }
    } else {
        baseMod.border(width = borderWidth, color = borderColor, shape = shape)
    }

    Box(
        modifier = borderedMod
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = displayLabel,
            color = textColor,
            fontFamily = FontFamily.Monospace,
            fontSize = 12.5.sp,
            fontWeight = if (variant == SolButtonVariant.SECONDARY) FontWeight.Medium else FontWeight.Bold,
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
            .border(if (tokens.highContrast) 2.dp else 1.25.dp, tokens.strongBorder, RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 12.dp),
        contentAlignment = Alignment.CenterStart,
    ) {
        if (value.isEmpty()) {
            Text(
                text = placeholder,
                // WCAG AA+ contrast: tokens.secondaryInk (--os-400, >7:1) instead of --os-300
                color = tokens.secondaryInk,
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

private fun humanFocusLabel(mode: FocusMode): String = when (mode) {
    FocusMode.OFF -> "Off"
    FocusMode.READING -> "Reading"
    FocusMode.WRITING -> "Writing"
    FocusMode.DND -> "Do not disturb"
}

private fun humanRailState(state: RailState): String = when (state) {
    RailState.EXPANDED_PILL -> "Expanded"
    RailState.AUTO_TUCKED_TAB -> "Tucked on edge"
    RailState.HIDDEN -> "Hidden"
}

private fun humanKindLabel(kind: BubbleKind): String = when (kind) {
    BubbleKind.APP -> "App"
    BubbleKind.CONVERSATION -> "Message"
    BubbleKind.LINK -> "Article"
    BubbleKind.MICRO_TOOL -> "Tool"
}

private fun humanAutonomyLabel(tier: AutonomyTier): String = when (tier) {
    AutonomyTier.SILENT_STAGE -> "Save for later"
    AutonomyTier.SUBTLE_NUDGE -> "Show indicator"
    AutonomyTier.ACTIVE_PRESENT -> "Open on screen"
}

private fun humanPermissionLabel(level: AgentPermissionLevel): String = when (level) {
    AgentPermissionLevel.READ_ONLY -> "View only"
    AgentPermissionLevel.STAGE_ONLY -> "Can add items"
    AgentPermissionLevel.FULL_CONTROL -> "Full control"
}

private fun humanMethodSentence(actor: String, method: String, target: String?): String {
    val label = target?.takeIf { it.isNotBlank() }?.let { " \"$it\"" }.orEmpty()
    return when {
        method.contains("open_link") -> "$actor saved article$label"
        method.contains("open_app") -> "$actor added app$label"
        method.contains("open_conversation") -> "$actor pinned conversation$label"
        method.contains("open_micro_tool") -> "$actor opened tool$label"
        method.contains("preset") -> "$actor applied preset$label"
        method.contains("dismiss") -> "$actor dismissed$label"
        method.contains("clear_ai") -> "$actor cleared unpinned AI items"
        method.contains("focus_mode") -> "$actor changed Focus mode"
        method.contains("presentation") -> "$actor changed card view$label"
        method.contains("pin") -> "$actor updated pin$label"
        method.contains("permission") -> "$actor updated agent permissions"
        else -> "$actor ran $method$label"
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
        try {
            context.startActivity(Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (_: Exception) {
            // Ignored
        }
    }
}
