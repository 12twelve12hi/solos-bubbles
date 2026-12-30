package com.daylight.solos.bubbles.controlplane

import android.content.Context
import android.util.Log
import com.daylight.solos.bubbles.core.engine.BubbleStateEngine
import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.model.AgentPermissionLevel
import com.daylight.solos.bubbles.core.model.AgentPermissionProfile
import com.daylight.solos.bubbles.core.model.AnchorEdge
import com.daylight.solos.bubbles.core.model.AutonomyTier
import com.daylight.solos.bubbles.core.model.PersistedWorkspaceState
import com.daylight.solos.bubbles.core.rpc.BubblesJson
import com.daylight.solos.bubbles.ui.BubblesConsoleHost
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Single authoritative, application-scoped repository for the Sol:OS Bubbles workspace.
 *
 * Eliminates split-brain state between `BubblesSettingsActivity`, `BubblesControlPlaneService`,
 * `AdbBroadcastReceiver`, and `LinkInterceptActivity` by owning:
 * - The ONE process-wide [BubbleStateEngine] and [WorkspaceEventBus]
 * - Atomic file-backed durable persistence (`filesDir/workspace_state.json`, `.tmp` + `fsync` + rename)
 * - First-boot seeding of the 3 default agent profiles (`research-assistant`, `inbox-triage`, `focus-guardian`)
 * - Strict separation of private local human notes (`filesDir/local_notes.json`, mode 0600) so
 *   Scratchpad / QuickCapture content NEVER leaks into `AgentWorkspaceView`
 * - Process-wide bearer token management via [ControlPlaneAuthManager]
 */
object WorkspaceRepository {

    val engine: BubbleStateEngine = BubbleStateEngine()
    val eventBus: WorkspaceEventBus = WorkspaceEventBus(engine)

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var _authManager: ControlPlaneAuthManager? = null

    val authManager: ControlPlaneAuthManager
        get() = _authManager ?: synchronized(this) {
            _authManager ?: run {
                val ctx = appContext
                if (ctx != null) {
                    ControlPlaneAuthManager.createPersistent(ctx.filesDir)
                } else {
                    ControlPlaneAuthManager.createInMemory()
                }
            }.also { _authManager = it }
        }

    private val initialized = AtomicBoolean(false)
    private val persistLock = Any()
    private val repoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var observerJob: Job? = null

    @Volatile
    private var debouncedPersistJob: Job? = null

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

    private val _strictPrivacy = MutableStateFlow(true)
    val strictPrivacy: StateFlow<Boolean> = _strictPrivacy.asStateFlow()

    private val _highContrast = MutableStateFlow(false)
    val highContrast: StateFlow<Boolean> = _highContrast.asStateFlow()

    /** Strictly app-private human Scratchpad / QuickCapture note bodies (never exposed to AI). */
    private val localNotes = ConcurrentHashMap<String, String>()

    /** Strictly app-private local Wacom ink payloads keyed by bubbleId. */
    private val localInk = ConcurrentHashMap<String, String>()

    /**
     * Initializes persistent storage, bearer tokens, durable workspace rehydration, and first-boot
     * agent profile seeding. Safe to invoke from any component (`Activity`, `Service`,
     * `BroadcastReceiver`, `START_STICKY` restart); executes rehydration exactly once per process.
     */
    fun initialize(context: Context) {
        val appCtx = context.applicationContext ?: context
        appContext = appCtx
        if (!initialized.compareAndSet(false, true)) {
            return
        }
        synchronized(persistLock) {
            _authManager = ControlPlaneAuthManager.createPersistent(appCtx.filesDir)
            rehydrateStateLocked(appCtx.filesDir)
            loadLocalNotesLocked(appCtx.filesDir)
            loadLocalInkLocked(appCtx.filesDir)
            syncPreferenceFlowsFromEngine()
        }
        startWorkspacePersistenceObserver()
    }

    fun isInitialized(): Boolean = initialized.get()

    fun setServiceRunning(running: Boolean) {
        _isServiceRunning.value = running
    }

    fun setOverlayRunning(running: Boolean) {
        _isOverlayRunning.value = running
    }

    fun setRailAnchorEdge(edge: AnchorEdge) {
        engine.setRailAnchorEdge(edge)
        _railAnchorEdge.value = edge
        schedulePersist(immediate = true)
    }

    fun setAutoTuckEnabled(enabled: Boolean) {
        engine.setAutoTuckRail(enabled)
        _autoTuckEnabled.value = enabled
        schedulePersist(immediate = true)
    }

    fun setDefaultAutonomyTier(tier: AutonomyTier) {
        engine.setDefaultAutonomyTier(tier, actor = ActorKind.HUMAN)
        _defaultAutonomyTier.value = tier
        schedulePersist(immediate = true)
    }

    fun setStrictPrivacy(strict: Boolean) {
        // Engine automatically scrubs private captions when transitioning Relaxed -> Strict.
        engine.setStrictPrivacy(strict)
        _strictPrivacy.value = strict
        schedulePersist(immediate = true)
    }

    fun setHighContrast(enabled: Boolean) {
        engine.setHighContrast(enabled)
        _highContrast.value = enabled
        schedulePersist(immediate = true)
    }

    // -------------------------------------------------------------------------
    // App-Private Human Scratchpad / QuickCapture Storage (Excluded from AI)
    // -------------------------------------------------------------------------

    fun getLocalNote(bubbleId: String): String? = localNotes[bubbleId]

    fun listLocalNotes(): Map<String, String> = localNotes.toMap()

    fun saveLocalNote(bubbleId: String, text: String) {
        localNotes[bubbleId] = text
        persistLocalMapAsync(LOCAL_NOTES_FILENAME, localNotes.toMap())
    }

    fun clearLocalNote(bubbleId: String) {
        localNotes.remove(bubbleId)
        persistLocalMapAsync(LOCAL_NOTES_FILENAME, localNotes.toMap())
    }

    fun getLocalInk(bubbleId: String): String? = localInk[bubbleId]

    fun saveLocalInk(bubbleId: String, serializedInk: String) {
        localInk[bubbleId] = serializedInk
        persistLocalMapAsync(LOCAL_INK_FILENAME, localInk.toMap())
    }

    fun clearLocalInk(bubbleId: String) {
        localInk.remove(bubbleId)
        persistLocalMapAsync(LOCAL_INK_FILENAME, localInk.toMap())
    }

    /**
     * Returns a lightweight [BubblesConsoleHost] backed by the exact same authoritative
     * [WorkspaceRepository.engine] so `BubblesSettingsActivity` never splits engines even when
     * `BubblesControlPlaneService` is stopped or restarting.
     */
    fun createStandaloneConsoleHost(context: Context): BubblesConsoleHost {
        val appCtx = context.applicationContext ?: context
        initialize(appCtx)
        val zeroRailWidth = MutableStateFlow(0).asStateFlow()
        return object : BubblesConsoleHost {
            override val engine: BubbleStateEngine get() = WorkspaceRepository.engine
            override val isOverlayRunning: StateFlow<Boolean> get() = WorkspaceRepository.isOverlayRunning
            override val railAnchorEdge: StateFlow<AnchorEdge> get() = WorkspaceRepository.railAnchorEdge
            override val autoTuckEnabled: StateFlow<Boolean> get() = WorkspaceRepository.autoTuckEnabled
            override val defaultAutonomyTier: StateFlow<AutonomyTier> get() = WorkspaceRepository.defaultAutonomyTier
            override val privacyFilterEnabled: StateFlow<Boolean> get() = WorkspaceRepository.strictPrivacy
            override val highContrastEnabled: StateFlow<Boolean> get() = WorkspaceRepository.highContrast
            override val railOccupiedWidthDp: StateFlow<Int> get() = zeroRailWidth

            override fun startOverlay() = BubblesRuntime.startOverlay(appCtx)
            override fun stopOverlay() = BubblesRuntime.stopOverlay(appCtx)
            override fun setRailAnchorEdge(edge: AnchorEdge) = BubblesRuntime.setRailAnchorEdge(edge)
            override fun setAutoTuckEnabled(enabled: Boolean) = BubblesRuntime.setAutoTuckEnabled(enabled)
            override fun setDefaultAutonomyTier(tier: AutonomyTier) = BubblesRuntime.setDefaultAutonomyTier(tier)
            override fun setPrivacyFilterEnabled(enabled: Boolean) = BubblesRuntime.setPrivacyFilterEnabled(enabled)
            override fun setHighContrastEnabled(enabled: Boolean) = BubblesRuntime.setHighContrast(enabled)
            override fun saveLocalScratchpadNote(bubbleId: String, text: String): Boolean {
                saveLocalNote(bubbleId, text)
                return true
            }
            override fun loadLocalScratchpadNote(bubbleId: String): String? = getLocalNote(bubbleId)
            override fun clearLocalScratchpadNote(bubbleId: String): Boolean {
                clearLocalNote(bubbleId)
                return true
            }
        }
    }

    /** Schedules an asynchronous atomic write of durable workspace state. */
    fun schedulePersist(immediate: Boolean = false) {
        if (appContext == null) return
        if (immediate) {
            debouncedPersistJob?.cancel()
            repoScope.launch { persistNow() }
            return
        }
        debouncedPersistJob?.cancel()
        debouncedPersistJob = repoScope.launch {
            delay(PERSIST_DEBOUNCE_MS)
            persistNow()
        }
    }

    /** Synchronously exports and atomically persists `workspace_state.json`. */
    fun persistNow(): Boolean {
        val dir = appContext?.filesDir ?: return false
        return synchronized(persistLock) {
            runCatching {
                val persisted = engine.exportPersistedState()
                val json = BubblesJson.encodeToString(PersistedWorkspaceState.serializer(), persisted)
                writeAtomically(File(dir, WORKSPACE_STATE_FILENAME), json)
                true
            }.onFailure { err ->
                runCatching { Log.e(TAG, "Failed persisting workspace_state.json", err) }
            }.getOrDefault(false)
        }
    }

    private fun startWorkspacePersistenceObserver() {
        observerJob?.cancel()
        observerJob = repoScope.launch {
            var firstEmission = true
            engine.workspace.collect {
                if (firstEmission) {
                    firstEmission = false
                    return@collect
                }
                schedulePersist(immediate = false)
            }
        }
    }

    private fun rehydrateStateLocked(filesDir: File) {
        val stateFile = File(filesDir, WORKSPACE_STATE_FILENAME)
        var restored = false
        if (stateFile.isFile) {
            runCatching {
                val raw = stateFile.readText(StandardCharsets.UTF_8)
                val parsed = BubblesJson.decodeFromString(PersistedWorkspaceState.serializer(), raw)
                engine.restorePersistedState(parsed)
                restored = true
                runCatching {
                    Log.i(
                        TAG,
                        "Rehydrated workspace state: persistentBubbles=${parsed.persistentBubbles.size}, " +
                            "profiles=${parsed.agentProfiles.size}, focus=${parsed.focusMode}, " +
                            "strictPrivacy=${parsed.strictPrivacy}, highContrast=${parsed.highContrast}",
                    )
                }
            }.onFailure { err ->
                runCatching { Log.e(TAG, "Corrupt workspace_state.json; starting clean", err) }
            }
        }

        // Seed the 3 default agent profiles ONCE on first boot if none persisted.
        if (engine.getAgentProfiles().isEmpty()) {
            defaultSeedProfiles().forEach { profile ->
                engine.registerAgentProfile(profile, actor = ActorKind.SYSTEM)
            }
            // Write initial state file so first-boot seeding is durable immediately.
            if (!restored) {
                runCatching {
                    val initial = engine.exportPersistedState()
                    val json = BubblesJson.encodeToString(PersistedWorkspaceState.serializer(), initial)
                    writeAtomically(stateFile, json)
                }
            }
        }
    }

    private fun syncPreferenceFlowsFromEngine() {
        val prefs = engine.getPreferences()
        _railAnchorEdge.value = prefs.railAnchorEdge
        _autoTuckEnabled.value = prefs.autoTuckRail
        _defaultAutonomyTier.value = prefs.defaultAutonomyTier
        _strictPrivacy.value = prefs.strictPrivacy
        _highContrast.value = prefs.highContrast
    }

    private fun loadLocalNotesLocked(filesDir: File) {
        loadStringMap(File(filesDir, LOCAL_NOTES_FILENAME), localNotes)
    }

    private fun loadLocalInkLocked(filesDir: File) {
        loadStringMap(File(filesDir, LOCAL_INK_FILENAME), localInk)
    }

    private fun loadStringMap(file: File, target: ConcurrentHashMap<String, String>) {
        if (!file.isFile) return
        runCatching {
            val raw = file.readText(StandardCharsets.UTF_8)
            val decoded = BubblesJson.decodeFromString(
                MapSerializer(String.serializer(), String.serializer()),
                raw,
            )
            target.clear()
            target.putAll(decoded)
        }.onFailure { err ->
            runCatching { Log.w(TAG, "Failed loading ${file.name}: ${err.message}") }
        }
    }

    private fun persistLocalMapAsync(fileName: String, snapshot: Map<String, String>) {
        val dir = appContext?.filesDir ?: return
        repoScope.launch {
            synchronized(persistLock) {
                runCatching {
                    val json = BubblesJson.encodeToString(
                        MapSerializer(String.serializer(), String.serializer()),
                        snapshot,
                    )
                    writeAtomically(File(dir, fileName), json)
                }.onFailure { err ->
                    runCatching { Log.w(TAG, "Failed persisting $fileName: ${err.message}") }
                }
            }
        }
    }

    private fun writeAtomically(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, "${target.name}.tmp.${System.nanoTime()}")
        FileOutputStream(tmp).use { fos ->
            fos.write(content.toByteArray(StandardCharsets.UTF_8))
            fos.flush()
            runCatching { fos.fd.sync() }
        }
        ControlPlaneAuthManager.applyOwnerOnlyPermissions(tmp)
        if (!tmp.renameTo(target)) {
            target.writeText(content, StandardCharsets.UTF_8)
            tmp.delete()
        }
        ControlPlaneAuthManager.applyOwnerOnlyPermissions(target)
    }

    fun defaultSeedProfiles(): List<AgentPermissionProfile> = listOf(
        AgentPermissionProfile(
            agentId = "research-assistant",
            displayName = "Research Assistant",
            permissionLevel = AgentPermissionLevel.STAGE_ONLY,
            allowedPackages = emptyList(),
            maxStagedBubbles = 4,
            allowActivePresent = false,
        ),
        AgentPermissionProfile(
            agentId = "inbox-triage",
            displayName = "Inbox Triage",
            permissionLevel = AgentPermissionLevel.STAGE_ONLY,
            allowedPackages = emptyList(),
            maxStagedBubbles = 3,
            allowActivePresent = false,
        ),
        AgentPermissionProfile(
            agentId = "focus-guardian",
            displayName = "Focus Guardian",
            permissionLevel = AgentPermissionLevel.READ_ONLY,
            allowedPackages = emptyList(),
            maxStagedBubbles = 0,
            allowActivePresent = false,
        ),
    )

    const val WORKSPACE_STATE_FILENAME: String = "workspace_state.json"
    const val LOCAL_NOTES_FILENAME: String = "local_notes.json"
    const val LOCAL_INK_FILENAME: String = "local_ink.json"

    private const val TAG: String = "SolOsWorkspaceRepo"
    private const val PERSIST_DEBOUNCE_MS: Long = 250L
}
