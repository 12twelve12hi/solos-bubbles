package com.daylight.solos.bubbles.bridge

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Rect
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.WindowInsets
import android.view.WindowManager
import com.daylight.solos.bubbles.core.model.AnchorEdge
import com.daylight.solos.bubbles.core.model.BubbleGeometry
import com.daylight.solos.bubbles.core.model.BubbleTarget
import com.daylight.solos.bubbles.core.model.ErrorCode
import com.daylight.solos.bubbles.core.model.Orientation
import com.daylight.solos.bubbles.core.model.PresentationMode
import com.daylight.solos.bubbles.core.model.ViewportMetrics
import kotlin.math.roundToInt

enum class LaunchStatus {
    FREEFORM_LAUNCHED,
    NON_RESIZABLE_FALLBACK_FULLSCREEN,
    FULLSCREEN_LAUNCHED,
    FAILED,
}

/**
 * Structured outcome returned by [FreeformTaskLauncher] so the state engine and UI can
 * surface calm monochrome notices (e.g. non-resizable fallback) without crashing.
 */
data class LaunchResult(
    val status: LaunchStatus,
    val boundsPx: Rect? = null,
    val taskId: Int? = null,
    val usedShellFallback: Boolean = false,
    val isResizableTarget: Boolean = true,
    val notice: String? = null,
    val errorCode: ErrorCode? = null,
) {
    val ok: Boolean get() = status != LaunchStatus.FAILED
}

/**
 * Compatibility inspection metadata for an Android 13 Activity target.
 */
data class TargetResizabilityInfo(
    val packageName: String,
    val componentName: String? = null,
    val isResizable: Boolean = true,
    val resizeMode: Int? = null,
    val screenOrientation: Int = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED,
    val reason: String? = null,
)

/**
 * Snapshot of active display dimensions and system insets computed dynamically from Android 13
 * [WindowManager.getCurrentWindowMetrics] / [DisplayMetrics] so both 200dpi and 270dpi DC-1
 * configurations scale identically without hardcoded pixel constants.
 */
data class DisplayGeometrySpec(
    val widthPx: Int,
    val heightPx: Int,
    val density: Float,
    val statusBarInsetPx: Int,
    val navBarInsetPx: Int,
) {
    val usableTopPx: Int get() = statusBarInsetPx
    val usableBottomPx: Int get() = (heightPx - navBarInsetPx).coerceAtLeast(usableTopPx + 1)
    val usableWidthPx: Int get() = widthPx.coerceAtLeast(1)
    val usableHeightPx: Int get() = (usableBottomPx - usableTopPx).coerceAtLeast(1)
    val orientation: Orientation
        get() = if (widthPx >= heightPx) Orientation.LANDSCAPE else Orientation.PORTRAIT

    fun toViewportMetrics(): ViewportMetrics = ViewportMetrics(
        widthDp = (widthPx / density).roundToInt().coerceAtLeast(1),
        heightDp = (heightPx / density).roundToInt().coerceAtLeast(1),
        activeWidthPx = widthPx,
        activeHeightPx = heightPx,
        density = density,
    )
}

/**
 * Android 13 (API 33) Freeform task launcher for Path B (Privileged / ADB-provisioned Sol:OS Bubbles).
 *
 * Responsibilities:
 * - Dynamically computes DC-1 4:3 geometry [Rect] bounds from [DisplayMetrics] / [WindowManager]
 *   (handling both 200dpi and 270dpi densities and portrait/landscape orientations).
 * - Launches intents into `WINDOWING_MODE_FREEFORM` (5) via `ActivityOptions.setLaunchBounds` +
 *   reflective `setLaunchWindowingMode(5)`, with automatic `su 0` shell fallback
 *   (`am start --windowingMode 5` + `am task resize <taskId> l t r b`).
 * - Inspects `ActivityInfo.resizeMode` + `Settings.Global` (`enable_non_resizable_multi_window` /
 *   `force_resizable_activities`) to apply the hybrid non-resizable compatibility policy.
 * - Provides task collapse/hibernation helpers when bubbles return to `collapsed_dock`.
 */
class FreeformTaskLauncher(
    private val context: Context,
    private val shell: ShellCommandExecutor = AndroidSuShellExecutor(),
) {

    /**
     * Reads current display dimensions and system bar insets dynamically (API 33).
     */
    fun currentDisplayGeometry(): DisplayGeometrySpec {
        val dm: DisplayMetrics = context.resources.displayMetrics
        val density = dm.density.takeIf { it > 0f } ?: 1.6875f
        val wm = context.getSystemService(WindowManager::class.java)
        if (wm != null) {
            val metrics = wm.currentWindowMetrics
            val bounds = metrics.bounds
            val insets = metrics.windowInsets.getInsetsIgnoringVisibility(
                WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars() or WindowInsets.Type.displayCutout(),
            )
            if (bounds.width() > 0 && bounds.height() > 0) {
                return DisplayGeometrySpec(
                    widthPx = bounds.width(),
                    heightPx = bounds.height(),
                    density = density,
                    statusBarInsetPx = insets.top,
                    navBarInsetPx = insets.bottom,
                )
            }
        }
        val statusBarFallback = (DEFAULT_STATUS_BAR_DP * density).roundToInt()
        val navBarFallback = (DEFAULT_NAV_BAR_DP * density).roundToInt()
        return DisplayGeometrySpec(
            widthPx = dm.widthPixels.coerceAtLeast((360 * density).roundToInt()),
            heightPx = dm.heightPixels.coerceAtLeast((480 * density).roundToInt()),
            density = density,
            statusBarInsetPx = statusBarFallback,
            navBarInsetPx = navBarFallback,
        )
    }

    fun currentViewportMetrics(): ViewportMetrics = currentDisplayGeometry().toViewportMetrics()

    /**
     * Computes clean DC-1 4:3 window bounds scaled via [DisplayGeometrySpec] (never hardcoded px).
     *
     * - [PresentationMode.EXPANDED_FLOATING]: centered/edge-offset floating card (~62% width,
     *   ~68% usable height, IME-safe top anchor).
     * - [PresentationMode.EXPANDED_SIDE_SHEET]: docked left/right half-sheet (~46% width, full
     *   usable height minus status/nav insets & subtle margin) ideal for 4:3 reading + reference.
     * - Other modes: full usable bounds (used for fullscreen handoff).
     */
    fun computeBounds(
        presentation: PresentationMode,
        geometry: BubbleGeometry = BubbleGeometry(),
        display: DisplayGeometrySpec = currentDisplayGeometry(),
        imeBottomInsetPx: Int = 0,
    ): Rect = Companion.computeBounds(presentation, geometry, display, imeBottomInsetPx)

    /**
     * Launches a [BubbleTarget] into the requested [PresentationMode] (`EXPANDED_FLOATING`,
     * `EXPANDED_SIDE_SHEET`, or fullscreen fallback).
     */
    fun launch(
        target: BubbleTarget,
        presentation: PresentationMode,
        geometry: BubbleGeometry = BubbleGeometry(),
        imeBottomInsetPx: Int = 0,
    ): LaunchResult {
        return when (presentation) {
            PresentationMode.EXPANDED_FLOATING,
            PresentationMode.EXPANDED_SIDE_SHEET -> launchInFreeform(
                target = target,
                geometry = geometry,
                presentation = presentation,
                imeBottomInsetPx = imeBottomInsetPx,
            )
            else -> launchFullscreen(target)
        }
    }

    /**
     * Launches [target] into Android 13 freeform with computed DC-1 4:3 bounds, hybrid
     * non-resizable compatibility handling, and automatic `su 0` shell fallback.
     */
    fun launchInFreeform(
        target: BubbleTarget,
        geometry: BubbleGeometry = BubbleGeometry(),
        presentation: PresentationMode = PresentationMode.EXPANDED_FLOATING,
        imeBottomInsetPx: Int = 0,
    ): LaunchResult {
        val intent = resolveIntent(target)
            ?: return LaunchResult(
                status = LaunchStatus.FAILED,
                notice = "Unable to resolve launch Intent for ${target.packageName}",
                errorCode = ErrorCode.TARGET_NOT_FOUND,
            )

        val display = currentDisplayGeometry()
        val boundsPx = computeBounds(
            presentation = presentation,
            geometry = geometry,
            display = display,
            imeBottomInsetPx = imeBottomInsetPx,
        )

        val resizability = inspectResizability(intent, target.packageName)
        val forceResizableEnabled = isForceResizableEnabled()

        // If the target explicitly declares non-resizable and system force-resizable is disabled,
        // try enabling compatibility flags via root first; if unavailable, fall back cleanly to fullscreen.
        if (!resizability.isResizable && !forceResizableEnabled) {
            val enabledViaRoot = if (shell.isRootAvailable()) ensureFreeformSettingsViaRoot() else false
            if (!enabledViaRoot) {
                val fullscreenResult = launchFullscreenInternal(intent, display, target.packageName)
                return if (fullscreenResult.ok) {
                    LaunchResult(
                        status = LaunchStatus.NON_RESIZABLE_FALLBACK_FULLSCREEN,
                        boundsPx = fullscreenResult.boundsPx,
                        taskId = fullscreenResult.taskId,
                        usedShellFallback = fullscreenResult.usedShellFallback,
                        isResizableTarget = false,
                        notice = "${resizability.reason ?: "App declares non-resizable"}; opened fullscreen with quick-return rail chip.",
                        errorCode = ErrorCode.TARGET_NOT_RESIZABLE_FALLBACK,
                    )
                } else {
                    fullscreenResult
                }
            }
        }

        // Primary Path: ActivityOptions.setLaunchBounds + reflective setLaunchWindowingMode(5).
        val options = ActivityOptions.makeBasic().apply {
            launchBounds = boundsPx
        }
        val windowingModeApplied = trySetLaunchWindowingMode(options, WINDOWING_MODE_FREEFORM)

        if (windowingModeApplied) {
            val started = runCatching {
                intent.addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT or
                        Intent.FLAG_ACTIVITY_MULTIPLE_TASK.takeIf { shouldUseMultipleTask(intent) }.orZero(),
                )
                context.startActivity(intent, options.toBundle())
            }
            if (started.isSuccess) {
                val detectedTaskId = queryTopTaskIdForPackage(target.packageName)
                // If root is available and app is non-resizable, reinforce exact bounds on task.
                if (detectedTaskId != null && !resizability.isResizable && shell.isRootAvailable()) {
                    resizeTask(detectedTaskId, boundsPx)
                }
                return LaunchResult(
                    status = LaunchStatus.FREEFORM_LAUNCHED,
                    boundsPx = boundsPx,
                    taskId = detectedTaskId,
                    usedShellFallback = false,
                    isResizableTarget = resizability.isResizable,
                    notice = if (!resizability.isResizable) {
                        "Launched non-resizable app in compatibility freeform mode."
                    } else {
                        null
                    },
                )
            }
        }

        // Secondary Path: Root `su 0` shell fallback (`am start --windowingMode 5` + `am task resize`).
        if (shell.isRootAvailable()) {
            val shellOutcome = launchFreeformViaShell(target, intent, boundsPx, resizability.isResizable)
            if (shellOutcome.ok) {
                return shellOutcome
            }
        }

        // Final fallback: attempt standard ActivityOptions(bounds) launch without reflection,
        // or graceful fullscreen handoff for non-resizable apps.
        val fallbackAttempt = runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent, options.toBundle())
        }
        return if (fallbackAttempt.isSuccess) {
            if (resizability.isResizable) {
                LaunchResult(
                    status = LaunchStatus.FREEFORM_LAUNCHED,
                    boundsPx = boundsPx,
                    usedShellFallback = false,
                    isResizableTarget = true,
                    notice = "Launched with ActivityOptions bounds (reflective windowingMode unavailable).",
                )
            } else {
                LaunchResult(
                    status = LaunchStatus.NON_RESIZABLE_FALLBACK_FULLSCREEN,
                    boundsPx = Rect(0, display.usableTopPx, display.widthPx, display.usableBottomPx),
                    usedShellFallback = false,
                    isResizableTarget = false,
                    notice = "Non-resizable app opened in fullscreen fallback.",
                    errorCode = ErrorCode.TARGET_NOT_RESIZABLE_FALLBACK,
                )
            }
        } else {
            LaunchResult(
                status = LaunchStatus.FAILED,
                isResizableTarget = resizability.isResizable,
                notice = fallbackAttempt.exceptionOrNull()?.message ?: "Unable to launch ${target.packageName}",
                errorCode = ErrorCode.INTERNAL_ERROR,
            )
        }
    }

    /**
     * Explicit fullscreen handoff (`WINDOWING_MODE_FULLSCREEN = 1`) for "Expand Full" actions.
     */
    fun launchFullscreen(target: BubbleTarget): LaunchResult {
        val intent = resolveIntent(target)
            ?: return LaunchResult(
                status = LaunchStatus.FAILED,
                notice = "Unable to resolve launch Intent for ${target.packageName}",
                errorCode = ErrorCode.TARGET_NOT_FOUND,
            )
        return launchFullscreenInternal(intent, currentDisplayGeometry(), target.packageName)
    }

    /**
     * Resizes an existing Android 13 task to [boundsPx] using `su 0 am task resize`.
     */
    fun resizeTask(taskId: Int, boundsPx: Rect): Boolean {
        if (taskId <= 0 || !shell.isRootAvailable()) return false
        val cmd = "am task resize $taskId ${boundsPx.left} ${boundsPx.top} ${boundsPx.right} ${boundsPx.bottom}"
        return shell.runSu(cmd).isSuccess
    }

    /**
     * Collapses/hibernates a freeform bubble task when returning to `collapsed_dock` by focusing
     * the previous foreground app (or Home) cleanly without killing user state.
     */
    fun collapseOrHibernateTask(
        taskId: Int? = null,
        previousPackageName: String? = null,
    ): Boolean {
        // 1. Prefer bringing the user's previous foreground app back to the front seamlessly.
        if (!previousPackageName.isNullOrBlank() && previousPackageName != context.packageName) {
            val prevIntent = context.packageManager.getLaunchIntentForPackage(previousPackageName)
            if (prevIntent != null) {
                prevIntent.addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
                val restored = runCatching { context.startActivity(prevIntent) }.isSuccess
                if (restored) return true
            }
        }

        // 2. If root shell is available and a taskId is known, move task out of foreground or invoke HOME.
        if (shell.isRootAvailable()) {
            if (taskId != null && taskId > 0) {
                // On Android 13, locking/resizing or sending keyevent HOME/BACK returns focus calmly.
                val result = shell.runSu("am start -a android.intent.action.MAIN -c android.intent.category.HOME")
                if (result.isSuccess) return true
            }
        }

        // 3. Try AccessibilityService collapse helper if connected.
        if (WorkspaceAccessibilityService.collapseToPreviousApp(fallbackToBack = true)) {
            return true
        }

        // 4. Final clean fallback: launch Home intent.
        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(homeIntent) }.isSuccess
    }

    /**
     * Inspects whether a package/component supports Android 13 multi-window freeform resizing.
     */
    fun checkTargetResizability(
        packageName: String,
        component: String? = null,
        intentUri: String? = null,
    ): TargetResizabilityInfo {
        val target = BubbleTarget(
            packageName = packageName,
            component = component,
            intentUri = intentUri,
        )
        val intent = resolveIntent(target) ?: return TargetResizabilityInfo(
            packageName = packageName,
            isResizable = false,
            reason = "No launchable Activity found for $packageName",
        )
        return inspectResizability(intent, packageName)
    }

    /**
     * Checks Android 13 `Settings.Global` flags that permit freeform / non-resizable multi-window.
     */
    fun isForceResizableEnabled(): Boolean {
        val cr = context.contentResolver
        val forceResizable = runCatching {
            Settings.Global.getInt(cr, "force_resizable_activities", 0)
        }.getOrDefault(0)
        val nonResizableMultiWindow = runCatching {
            Settings.Global.getInt(cr, "enable_non_resizable_multi_window", 0)
        }.getOrDefault(0)
        return forceResizable == 1 || nonResizableMultiWindow == 1
    }

    /**
     * Enables Android 13 freeform & hybrid non-resizable flags via `su 0` when root is available.
     */
    fun ensureFreeformSettingsViaRoot(): Boolean {
        if (!shell.isRootAvailable()) return false
        val cmd = listOf(
            "settings put global enable_freeform_support 1",
            "settings put global force_resizable_activities 1",
            "settings put global enable_non_resizable_multi_window 1",
        ).joinToString(" && ")
        return shell.runSu(cmd).isSuccess
    }

    /**
     * Resolves an Android [Intent] from a [BubbleTarget] (explicit intentUri, component, or launcher).
     */
    fun resolveIntent(target: BubbleTarget): Intent? {
        if (!target.intentUri.isNullOrBlank()) {
            val parsed = runCatching {
                Intent.parseUri(target.intentUri, Intent.URI_INTENT_SCHEME)
            }.getOrNull()
            if (parsed != null) {
                if (parsed.`package`.isNullOrBlank() && parsed.component == null && target.packageName.isNotBlank()) {
                    parsed.setPackage(target.packageName)
                }
                return parsed
            }
        }
        val comp = target.component
        if (!comp.isNullOrBlank()) {
            val cn = ComponentName.unflattenFromString(comp)
                ?: ComponentName(target.packageName, comp)
            return Intent(Intent.ACTION_MAIN).apply {
                component = cn
            }
        }
        return context.packageManager.getLaunchIntentForPackage(target.packageName)
    }

    private fun launchFullscreenInternal(
        intent: Intent,
        display: DisplayGeometrySpec,
        packageName: String,
    ): LaunchResult {
        val fullBounds = Rect(0, display.usableTopPx, display.widthPx, display.usableBottomPx)
        val options = ActivityOptions.makeBasic()
        trySetLaunchWindowingMode(options, WINDOWING_MODE_FULLSCREEN)
        val attempt = runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent, options.toBundle())
        }
        if (attempt.isSuccess) {
            return LaunchResult(
                status = LaunchStatus.FULLSCREEN_LAUNCHED,
                boundsPx = fullBounds,
                taskId = queryTopTaskIdForPackage(packageName),
                usedShellFallback = false,
            )
        }
        if (shell.isRootAvailable()) {
            val componentStr = resolveComponentString(intent, packageName)
            if (componentStr != null) {
                val res = shell.runSu("am start --windowingMode $WINDOWING_MODE_FULLSCREEN -n ${shellSingleQuote(componentStr)}")
                if (res.isSuccess) {
                    return LaunchResult(
                        status = LaunchStatus.FULLSCREEN_LAUNCHED,
                        boundsPx = fullBounds,
                        taskId = queryTopTaskIdForPackage(packageName),
                        usedShellFallback = true,
                    )
                }
            }
        }
        return LaunchResult(
            status = LaunchStatus.FAILED,
            notice = attempt.exceptionOrNull()?.message ?: "Fullscreen launch failed for $packageName",
            errorCode = ErrorCode.INTERNAL_ERROR,
        )
    }

    private fun launchFreeformViaShell(
        target: BubbleTarget,
        intent: Intent,
        boundsPx: Rect,
        isResizable: Boolean,
    ): LaunchResult {
        val startCmd = buildAmStartFreeformCommand(target, intent)
            ?: return LaunchResult(
                status = LaunchStatus.FAILED,
                notice = "Cannot construct `am start` command for ${target.packageName}",
                errorCode = ErrorCode.TARGET_NOT_FOUND,
            )

        val startResult = shell.runSu(startCmd)
        if (!startResult.isSuccess) {
            return LaunchResult(
                status = LaunchStatus.FAILED,
                usedShellFallback = true,
                isResizableTarget = isResizable,
                notice = startResult.stderr.ifBlank { startResult.stdout }.ifBlank { "am start failed" },
                errorCode = ErrorCode.INTERNAL_ERROR,
            )
        }

        val taskId = queryTopTaskIdForPackage(target.packageName)
        if (taskId != null) {
            resizeTask(taskId, boundsPx)
        }

        return LaunchResult(
            status = LaunchStatus.FREEFORM_LAUNCHED,
            boundsPx = boundsPx,
            taskId = taskId,
            usedShellFallback = true,
            isResizableTarget = isResizable,
            notice = if (!isResizable) "Launched via root compatibility freeform bridge." else null,
        )
    }

    private fun buildAmStartFreeformCommand(target: BubbleTarget, intent: Intent): String? {
        val componentStr = resolveComponentString(intent, target.packageName)
        val dataUri = intent.dataString
        return buildString {
            append("am start --windowingMode ").append(WINDOWING_MODE_FREEFORM)
            if (!intent.action.isNullOrBlank()) {
                append(" -a ").append(shellSingleQuote(intent.action!!))
            }
            if (!dataUri.isNullOrBlank()) {
                append(" -d ").append(shellSingleQuote(dataUri))
            }
            if (componentStr != null) {
                append(" -n ").append(shellSingleQuote(componentStr))
            } else if (dataUri.isNullOrBlank()) {
                return null
            }
        }
    }

    private fun resolveComponentString(intent: Intent, fallbackPkg: String): String? {
        intent.component?.let { return it.flattenToShortString() }
        val resolved = context.packageManager.resolveActivity(
            intent,
            PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
        ) ?: return null
        val ai = resolved.activityInfo ?: return null
        return ComponentName(ai.packageName.ifBlank { fallbackPkg }, ai.name).flattenToShortString()
    }

    private fun queryTopTaskIdForPackage(packageName: String): Int? {
        if (!shell.isRootAvailable()) return null
        val res = shell.runSu("dumpsys activity activities | grep -E 'Task\\{' | grep -F ${shellSingleQuote(packageName)} | head -n 1")
        if (!res.isSuccess || res.stdout.isBlank()) return null
        return parseTaskIdFromDumpsysLine(res.stdout)
    }

    private fun inspectResizability(intent: Intent, packageName: String): TargetResizabilityInfo {
        val resolved = context.packageManager.resolveActivity(
            intent,
            PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
        ) ?: return TargetResizabilityInfo(
            packageName = packageName,
            isResizable = true,
            reason = null,
        )
        val info = resolved.activityInfo ?: return TargetResizabilityInfo(packageName = packageName)
        val componentName = ComponentName(info.packageName, info.name).flattenToShortString()

        // Inspect hidden API 33 ActivityInfo.resizeMode via safe reflection.
        val resizeMode = readResizeModeReflective(info)
        if (resizeMode != null) {
            val isUnresizable = resizeMode == RESIZE_MODE_UNRESIZEABLE ||
                resizeMode == RESIZE_MODE_FORCE_RESIZEABLE_PORTRAIT_ONLY ||
                resizeMode == RESIZE_MODE_FORCE_RESIZEABLE_LANDSCAPE_ONLY
            return TargetResizabilityInfo(
                packageName = info.packageName,
                componentName = componentName,
                isResizable = !isUnresizable,
                resizeMode = resizeMode,
                screenOrientation = info.screenOrientation,
                reason = if (isUnresizable) "ActivityInfo.resizeMode=$resizeMode (non-resizable)" else null,
            )
        }

        // Heuristic fallback when hidden field reflection is blocked: locked screen orientations
        // often indicate non-resizable layouts on Android 13.
        val fixedOrientation = info.screenOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED &&
            info.screenOrientation != ActivityInfo.SCREEN_ORIENTATION_FULL_USER &&
            info.screenOrientation != ActivityInfo.SCREEN_ORIENTATION_USER &&
            info.screenOrientation != ActivityInfo.SCREEN_ORIENTATION_SENSOR &&
            info.screenOrientation != ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
        return TargetResizabilityInfo(
            packageName = info.packageName,
            componentName = componentName,
            isResizable = !fixedOrientation,
            resizeMode = null,
            screenOrientation = info.screenOrientation,
            reason = if (fixedOrientation) "Activity locks screenOrientation=${info.screenOrientation}" else null,
        )
    }

    private fun shouldUseMultipleTask(intent: Intent): Boolean {
        val resolved = context.packageManager.resolveActivity(
            intent,
            PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
        ) ?: return false
        val info = resolved.activityInfo ?: return false
        return info.launchMode == ActivityInfo.LAUNCH_MULTIPLE &&
            info.documentLaunchMode == ActivityInfo.DOCUMENT_LAUNCH_ALWAYS
    }

    private fun readResizeModeReflective(info: ActivityInfo): Int? {
        return runCatching {
            val field = ActivityInfo::class.java.getField("resizeMode")
            field.getInt(info)
        }.getOrNull()
    }

    private fun trySetLaunchWindowingMode(options: ActivityOptions, mode: Int): Boolean {
        return runCatching {
            val method = ActivityOptions::class.java.getMethod(
                "setLaunchWindowingMode",
                Int::class.javaPrimitiveType,
            )
            method.invoke(options, mode)
            true
        }.getOrDefault(false)
    }

    private fun Int?.orZero(): Int = this ?: 0

    companion object {
        const val WINDOWING_MODE_FULLSCREEN: Int = 1
        const val WINDOWING_MODE_FREEFORM: Int = 5

        // Hidden ActivityInfo.resizeMode constants from AOSP Android 13 (API 33).
        const val RESIZE_MODE_UNRESIZEABLE: Int = 0
        const val RESIZE_MODE_RESIZEABLE_VIA_SDK_VERSION: Int = 1
        const val RESIZE_MODE_RESIZEABLE: Int = 2
        const val RESIZE_MODE_FORCE_RESIZEABLE_PORTRAIT_ONLY: Int = 5
        const val RESIZE_MODE_FORCE_RESIZEABLE_LANDSCAPE_ONLY: Int = 6

        private const val DEFAULT_STATUS_BAR_DP: Int = 24
        private const val DEFAULT_NAV_BAR_DP: Int = 24
        private const val EDGE_MARGIN_DP: Int = 12
        private const val RAIL_CLEARANCE_DP: Int = 52
        private const val MIN_FLOATING_WIDTH_DP: Int = 300
        private const val MIN_FLOATING_HEIGHT_DP: Int = 260

        private const val FLOATING_WIDTH_RATIO: Float = 0.62f
        private const val FLOATING_HEIGHT_RATIO: Float = 0.68f
        private const val SIDE_SHEET_WIDTH_RATIO: Float = 0.46f

        private val TASK_ID_REGEX = Regex("""#(\d+)\b|taskId=(\d+)""")

        /**
         * Pure geometry calculation usable in both runtime and JVM tests across 200dpi & 270dpi.
         */
        fun computeBounds(
            presentation: PresentationMode,
            geometry: BubbleGeometry = BubbleGeometry(),
            display: DisplayGeometrySpec,
            imeBottomInsetPx: Int = 0,
        ): Rect {
            val density = display.density.coerceAtLeast(0.75f)
            val edgeMarginPx = (EDGE_MARGIN_DP * density).roundToInt()
            val railClearancePx = (RAIL_CLEARANCE_DP * density).roundToInt()
            val usableTop = display.usableTopPx + edgeMarginPx
            val effectiveBottom = (display.usableBottomPx - imeBottomInsetPx.coerceAtLeast(0) - edgeMarginPx)
                .coerceAtLeast(usableTop + (MIN_FLOATING_HEIGHT_DP * density).roundToInt())
            val availableHeight = (effectiveBottom - usableTop).coerceAtLeast(1)

            return when (presentation) {
                PresentationMode.EXPANDED_FLOATING -> {
                    val defaultWidthPx = (display.usableWidthPx * FLOATING_WIDTH_RATIO).roundToInt()
                    val defaultHeightPx = (display.usableHeightPx * FLOATING_HEIGHT_RATIO).roundToInt()
                    val minW = (MIN_FLOATING_WIDTH_DP * density).roundToInt()
                    val minH = (MIN_FLOATING_HEIGHT_DP * density).roundToInt()
                    val maxW = (display.usableWidthPx - edgeMarginPx * 2).coerceAtLeast(minW)
                    val maxH = availableHeight.coerceAtLeast(minH)

                    // Respect custom BubbleGeometry overrides when non-default, otherwise use 4:3 ratio.
                    val requestedW = if (geometry.widthDp != 420) {
                        (geometry.widthDp * density).roundToInt()
                    } else {
                        defaultWidthPx
                    }
                    val requestedH = if (geometry.heightDp != 540) {
                        (geometry.heightDp * density).roundToInt()
                    } else {
                        defaultHeightPx
                    }
                    val width = requestedW.coerceIn(minW.coerceAtMost(maxW), maxW)
                    val height = requestedH.coerceIn(minH.coerceAtMost(maxH), maxH)

                    // Horizontal placement: centered with slight gentle bias toward anchorEdge.
                    val centeredLeft = (display.usableWidthPx - width) / 2
                    val left = when (geometry.anchorEdge) {
                        AnchorEdge.RIGHT -> (display.usableWidthPx - railClearancePx - width)
                            .coerceIn(edgeMarginPx, (display.usableWidthPx - width - edgeMarginPx).coerceAtLeast(edgeMarginPx))
                            .let { (centeredLeft + it) / 2 }
                        AnchorEdge.LEFT -> railClearancePx
                            .coerceIn(edgeMarginPx, (display.usableWidthPx - width - edgeMarginPx).coerceAtLeast(edgeMarginPx))
                            .let { (centeredLeft + it) / 2 }
                    }

                    // IME-safe top anchor: prefer upper third / geometry.offsetY and clamp above IME.
                    val requestedTop = display.usableTopPx + (geometry.offsetY * density).roundToInt()
                    val maxTop = (effectiveBottom - height).coerceAtLeast(usableTop)
                    val top = requestedTop.coerceIn(usableTop, maxTop)

                    Rect(left, top, left + width, top + height)
                }

                PresentationMode.EXPANDED_SIDE_SHEET -> {
                    val sheetWidth = (display.usableWidthPx * SIDE_SHEET_WIDTH_RATIO)
                        .roundToInt()
                        .coerceIn(
                            (MIN_FLOATING_WIDTH_DP * density).roundToInt().coerceAtMost(display.usableWidthPx),
                            (display.usableWidthPx - edgeMarginPx * 2).coerceAtLeast(1),
                        )
                    val left = when (geometry.anchorEdge) {
                        AnchorEdge.LEFT -> edgeMarginPx
                        AnchorEdge.RIGHT -> (display.usableWidthPx - sheetWidth - edgeMarginPx).coerceAtLeast(edgeMarginPx)
                    }
                    Rect(left, usableTop, left + sheetWidth, effectiveBottom)
                }

                else -> Rect(0, display.usableTopPx, display.widthPx, display.usableBottomPx)
            }
        }

        internal fun parseTaskIdFromDumpsysLine(line: String): Int? {
            val match = TASK_ID_REGEX.find(line) ?: return null
            val raw = match.groupValues[1].ifBlank { match.groupValues[2] }
            return raw.toIntOrNull()
        }
    }
}
