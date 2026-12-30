package com.daylight.solos.bubbles.bridge

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Rect
import android.os.Bundle
import android.os.Looper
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

/**
 * Truthful Android 13 launch outcome status.
 *
 * - [FREEFORM_CONFIRMED]: Verified freeform windowing mode via pre/post `dumpsys activity containers`
 *   snapshot diff (and resize succeeded when requested).
 * - [FREEFORM_REQUESTED_UNVERIFIED]: Freeform windowing mode was actually applied (via reflection
 *   or privileged `am start --windowingMode 5`), but container windowing mode could not be verified.
 * - [NON_RESIZABLE_FALLBACK_FULLSCREEN]: Target explicitly declares non-resizable and opened fullscreen.
 * - [FULLSCREEN_LAUNCHED]: Opened fullscreen (either requested or because Android 13 blocked
 *   reflective `setLaunchWindowingMode` without privileged root/OEM support).
 * - [FAILED]: Launch failed.
 */
enum class LaunchStatus {
    FREEFORM_CONFIRMED,
    FREEFORM_REQUESTED_UNVERIFIED,
    NON_RESIZABLE_FALLBACK_FULLSCREEN,
    FULLSCREEN_LAUNCHED,
    FAILED,
}

/**
 * Structured runtime capability report for Android 13 freeform launching.
 */
data class FreeformCapabilities(
    val reflectiveWindowingModeSupported: Boolean,
    val rootShellAvailable: Boolean,
    val freeformSupportEnabled: Boolean,
    val forceResizableEnabled: Boolean,
    val nonResizableMultiWindowEnabled: Boolean,
    val canVerifyTaskWindowingMode: Boolean,
)

/**
 * Parsed task container entry from `dumpsys activity containers`.
 */
data class TaskContainerEntry(
    val taskId: Int,
    val packageName: String? = null,
    val component: String? = null,
    val windowingMode: String? = null,
    val bounds: Rect? = null,
    val visible: Boolean = true,
) {
    val isFreeform: Boolean
        get() = windowingMode.equals("freeform", ignoreCase = true) ||
            windowingMode == WINDOWING_MODE_FREEFORM_STR

    val isFullscreen: Boolean
        get() = windowingMode.equals("fullscreen", ignoreCase = true) ||
            windowingMode == WINDOWING_MODE_FULLSCREEN_STR

    companion object {
        private const val WINDOWING_MODE_FULLSCREEN_STR = "1"
        private const val WINDOWING_MODE_FREEFORM_STR = "5"
    }
}

/**
 * Structured outcome returned by [FreeformTaskLauncher] so the state engine and UI can
 * surface truthful freeform/fullscreen status without fabricating freeform success.
 */
data class LaunchResult(
    val status: LaunchStatus,
    val boundsPx: Rect? = null,
    val taskId: Int? = null,
    val usedShellFallback: Boolean = false,
    val isResizableTarget: Boolean = true,
    val resizeApplied: Boolean = false,
    val observedWindowingMode: String? = null,
    val notice: String? = null,
    val errorCode: ErrorCode? = null,
) {
    val ok: Boolean get() = status != LaunchStatus.FAILED
    val isVerifiedFreeform: Boolean get() = status == LaunchStatus.FREEFORM_CONFIRMED
}

/**
 * Compatibility inspection metadata for an Android 13 Activity target.
 */
data class TargetResizabilityInfo(
    val packageName: String,
    val componentName: String? = null,
    val isResizable: Boolean = true,
    val resizabilityKnown: Boolean = true,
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
    val leftInsetPx: Int = 0,
    val rightInsetPx: Int = 0,
) {
    val usableLeftPx: Int get() = leftInsetPx.coerceAtLeast(0)
    val usableRightPx: Int get() = (widthPx - rightInsetPx.coerceAtLeast(0)).coerceAtLeast(usableLeftPx + 1)
    val usableTopPx: Int get() = statusBarInsetPx.coerceAtLeast(0)
    val usableBottomPx: Int get() = (heightPx - navBarInsetPx.coerceAtLeast(0)).coerceAtLeast(usableTopPx + 1)
    val usableWidthPx: Int get() = (usableRightPx - usableLeftPx).coerceAtLeast(1)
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
 * Android 13 (API 33) Freeform task launcher for Sol:OS Bubbles.
 *
 * Truthfulness & Safety Invariants:
 * - Never fabricates [LaunchStatus.FREEFORM_CONFIRMED] when `ActivityOptions.setLaunchWindowingMode`
 *   hidden-API reflection is blocked on API 33 and no privileged verification confirmed freeform.
 * - Captures newly launched `taskId` via pre/post `dumpsys activity containers` snapshot diffing.
 * - Honors `resizeTask()` return status and checks `am start` stdout/stderr for errors even on exit 0.
 * - Preserves intent action, data, MIME type, categories, component, and typed extras in shell launches.
 * - Never mutates device-wide `Settings.Global` flags as a side effect of individual launch calls.
 * - Mirrors AOSP Android 13 `ActivityInfo.isResizeableMode()` accurately.
 */
class FreeformTaskLauncher(
    private val context: Context,
    private val shell: ShellCommandExecutor = AndroidSuShellExecutor(),
) {

    /**
     * Reads current display dimensions and system bar/cutout insets dynamically (API 33).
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
                    leftInsetPx = insets.left,
                    rightInsetPx = insets.right,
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
     * Inspects actual Android 13 freeform & root-bridge capabilities for `/health` and diagnostics.
     */
    fun inspectCapabilities(): FreeformCapabilities {
        val probeOptions = ActivityOptions.makeBasic()
        val reflectiveSupported = trySetLaunchWindowingMode(probeOptions, WINDOWING_MODE_FREEFORM)
        val rootAvailable = shell.isRootAvailable()
        return FreeformCapabilities(
            reflectiveWindowingModeSupported = reflectiveSupported,
            rootShellAvailable = rootAvailable,
            freeformSupportEnabled = isFreeformSupportEnabled(),
            forceResizableEnabled = isForceResizableEnabled(),
            nonResizableMultiWindowEnabled = isNonResizableMultiWindowEnabled(),
            canVerifyTaskWindowingMode = rootAvailable,
        )
    }

    /**
     * Computes clean DC-1 4:3 window bounds scaled via [DisplayGeometrySpec] (never hardcoded px).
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
     * Launches [target] into Android 13 freeform with computed DC-1 4:3 bounds and truthful
     * pre/post task container verification.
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
        val multiWindowCompatPermitted = isForceResizableEnabled() || isNonResizableMultiWindowEnabled()

        // If the target explicitly declares non-resizable and neither system multi-window override
        // is enabled, fall back cleanly to fullscreen without mutating global device settings.
        if (resizability.resizabilityKnown && !resizability.isResizable && !multiWindowCompatPermitted) {
            val fullscreenResult = launchFullscreenInternal(intent, display, target.packageName)
            return if (fullscreenResult.ok) {
                LaunchResult(
                    status = LaunchStatus.NON_RESIZABLE_FALLBACK_FULLSCREEN,
                    boundsPx = fullscreenResult.boundsPx,
                    taskId = fullscreenResult.taskId,
                    usedShellFallback = fullscreenResult.usedShellFallback,
                    isResizableTarget = false,
                    observedWindowingMode = fullscreenResult.observedWindowingMode ?: "fullscreen",
                    notice = "${resizability.reason ?: "App declares non-resizable"}; opened fullscreen with quick-return rail chip.",
                    errorCode = ErrorCode.TARGET_NOT_RESIZABLE_FALLBACK,
                )
            } else {
                fullscreenResult
            }
        }

        val componentStr = resolveComponentString(intent, target.packageName)
        val rootAvailable = shell.isRootAvailable()
        val preSnapshot = if (rootAvailable) captureTaskSnapshot() else emptyList()

        // Path 1: In-process ActivityOptions.setLaunchBounds + reflective setLaunchWindowingMode(5).
        // On stock API 33 without OEM exemption, reflection throws NoSuchMethodException and returns false.
        val options = ActivityOptions.makeBasic().apply {
            launchBounds = boundsPx
        }
        val windowingModeApplied = trySetLaunchWindowingMode(options, WINDOWING_MODE_FREEFORM)

        if (windowingModeApplied) {
            val started = runCatching {
                intent.addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_MULTIPLE_TASK.takeIf { shouldUseMultipleTask(intent) }.orZero(),
                )
                context.startActivity(intent, options.toBundle())
            }
            if (started.isSuccess) {
                if (rootAvailable) {
                    val observed = awaitLaunchedTask(preSnapshot, target.packageName, componentStr)
                    var resizeApplied = false
                    var finalObserved = observed
                    if (observed != null) {
                        if (!observed.isFreeform || observed.bounds != boundsPx) {
                            resizeApplied = resizeTask(observed.taskId, boundsPx)
                            if (resizeApplied) {
                                finalObserved = captureTaskSnapshot()
                                    .firstOrNull { it.taskId == observed.taskId } ?: observed
                            }
                        } else {
                            resizeApplied = true
                        }
                    }
                    return classifyVerifiedLaunch(
                        observed = finalObserved,
                        requestedBounds = boundsPx,
                        display = display,
                        isResizable = resizability.isResizable,
                        usedShellFallback = false,
                        resizeApplied = resizeApplied,
                    )
                }
                return LaunchResult(
                    status = LaunchStatus.FREEFORM_REQUESTED_UNVERIFIED,
                    boundsPx = boundsPx,
                    taskId = null,
                    usedShellFallback = false,
                    isResizableTarget = resizability.isResizable,
                    notice = "Freeform launch requested via ActivityOptions (task windowing mode unverified without shell/OEM inspection).",
                )
            }
        }

        // Path 2: Privileged root `su 0` shell bridge (`am start --windowingMode 5` + `am task resize`).
        if (rootAvailable && !hasUnserializableExtras(intent)) {
            val shellOutcome = launchFreeformViaShell(
                target = target,
                intent = intent,
                componentStr = componentStr,
                boundsPx = boundsPx,
                display = display,
                isResizable = resizability.isResizable,
                preSnapshot = preSnapshot,
            )
            if (shellOutcome.ok) {
                return shellOutcome
            }
        }

        // Path 3: Honest standard SDK fallback (setLaunchWindowingMode blocked & root bridge unavailable/failed).
        // Never reports FREEFORM_CONFIRMED here — Android 13 ignores launchBounds in fullscreen mode.
        val fallbackOptions = ActivityOptions.makeBasic().apply {
            launchBounds = boundsPx
        }
        val fallbackAttempt = runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent, fallbackOptions.toBundle())
        }
        if (fallbackAttempt.isSuccess) {
            val observed = if (rootAvailable) awaitLaunchedTask(preSnapshot, target.packageName, componentStr) else null
            if (observed != null && observed.isFreeform) {
                return LaunchResult(
                    status = LaunchStatus.FREEFORM_CONFIRMED,
                    boundsPx = observed.bounds ?: boundsPx,
                    taskId = observed.taskId,
                    usedShellFallback = false,
                    isResizableTarget = resizability.isResizable,
                    resizeApplied = observed.bounds == boundsPx,
                    observedWindowingMode = observed.windowingMode,
                )
            }
            val fullBounds = Rect(
                display.usableLeftPx,
                display.usableTopPx,
                display.usableRightPx,
                display.usableBottomPx,
            )
            return if (resizability.isResizable) {
                LaunchResult(
                    status = LaunchStatus.FULLSCREEN_LAUNCHED,
                    boundsPx = observed?.bounds ?: fullBounds,
                    taskId = observed?.taskId,
                    usedShellFallback = false,
                    isResizableTarget = true,
                    observedWindowingMode = observed?.windowingMode ?: "fullscreen",
                    notice = "Opened full-screen (Android 13 restricts third-party freeform windowing without privileged bridge).",
                )
            } else {
                LaunchResult(
                    status = LaunchStatus.NON_RESIZABLE_FALLBACK_FULLSCREEN,
                    boundsPx = observed?.bounds ?: fullBounds,
                    taskId = observed?.taskId,
                    usedShellFallback = false,
                    isResizableTarget = false,
                    observedWindowingMode = observed?.windowingMode ?: "fullscreen",
                    notice = "Non-resizable app opened in fullscreen fallback.",
                    errorCode = ErrorCode.TARGET_NOT_RESIZABLE_FALLBACK,
                )
            }
        }

        return LaunchResult(
            status = LaunchStatus.FAILED,
            isResizableTarget = resizability.isResizable,
            notice = fallbackAttempt.exceptionOrNull()?.message ?: "Unable to launch ${target.packageName}",
            errorCode = ErrorCode.INTERNAL_ERROR,
        )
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
     * Returns `true` ONLY when exit code is 0 and output contains no `Error:`/`Exception`.
     */
    fun resizeTask(taskId: Int, boundsPx: Rect): Boolean {
        if (taskId <= 0 || !shell.isRootAvailable()) return false
        val cmd = "am task resize $taskId ${boundsPx.left} ${boundsPx.top} ${boundsPx.right} ${boundsPx.bottom}"
        val result = shell.runSu(cmd)
        return result.isSuccess && !hasShellActivityError(result.stdout, result.stderr)
    }

    /**
     * Collapses/hibernates a bubble task when returning to `collapsed_dock`.
     *
     * Strategy:
     * 1. If a verified [taskId] is known and root is available, check whether it is still visible;
     *    if already backgrounded, return `true` immediately without stealing focus.
     * 2. Prefer restoring [previousPackageName]'s existing task/component cleanly (via
     *    `--activity-reorder-to-front --activity-single-top`) without killing user state.
     * 3. Otherwise return cleanly to Home (never firing blind `GLOBAL_ACTION_BACK` into an
     *    unrelated focused window).
     */
    fun collapseOrHibernateTask(
        taskId: Int? = null,
        previousPackageName: String? = null,
    ): Boolean {
        val rootAvailable = shell.isRootAvailable()
        val snapshot = if (rootAvailable) captureTaskSnapshot() else emptyList()

        // If the task is already gone or not visible, there is nothing to collapse.
        if (taskId != null && taskId > 0 && rootAvailable && snapshot.isNotEmpty()) {
            val tracked = snapshot.firstOrNull { it.taskId == taskId }
            if (tracked == null || !tracked.visible) {
                return true
            }
        }

        // 1. Prefer bringing the user's previous foreground task back to the front seamlessly.
        if (!previousPackageName.isNullOrBlank() && previousPackageName != context.packageName) {
            if (rootAvailable) {
                val prevTask = snapshot.firstOrNull {
                    it.packageName == previousPackageName && (taskId == null || it.taskId != taskId)
                }
                val prevComponent = prevTask?.component
                if (!prevComponent.isNullOrBlank()) {
                    val cmd = "am start --activity-reorder-to-front --activity-single-top -n ${shellSingleQuote(prevComponent)}"
                    val res = shell.runSu(cmd)
                    if (res.isSuccess && !hasShellActivityError(res.stdout, res.stderr)) {
                        return true
                    }
                }
            }
            val prevIntent = context.packageManager.getLaunchIntentForPackage(previousPackageName)
            if (prevIntent != null) {
                prevIntent.addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK or
                        Intent.FLAG_ACTIVITY_REORDER_TO_FRONT or
                        Intent.FLAG_ACTIVITY_SINGLE_TOP,
                )
                if (runCatching { context.startActivity(prevIntent) }.isSuccess) {
                    return true
                }
            }
        }

        // 2. Try AccessibilityService restore to previous app (strictly WITHOUT blind Back).
        if (WorkspaceAccessibilityService.collapseToPreviousApp(fallbackToBack = false)) {
            return true
        }

        // 3. Cleanly launch Home via shell or SDK intent.
        if (rootAvailable) {
            val res = shell.runSu("am start -a android.intent.action.MAIN -c android.intent.category.HOME")
            if (res.isSuccess && !hasShellActivityError(res.stdout, res.stderr)) {
                return true
            }
        }

        val homeIntent = Intent(Intent.ACTION_MAIN).apply {
            addCategory(Intent.CATEGORY_HOME)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching { context.startActivity(homeIntent) }.isSuccess
    }

    /**
     * Cleans up an external task associated with a dismissed APP or CONVERSATION bubble.
     *
     * Verifies task ownership against [taskId] (and optional [packageName]) via `dumpsys activity
     * containers` so an unrelated or reused task ID is never disrupted. Moves focus back to
     * [previousPackageName] or Home, and optionally stops the package when [forceStopIfSoleTask]
     * is requested and no other task of [packageName] exists.
     */
    fun cleanupDismissedTask(
        taskId: Int? = null,
        packageName: String? = null,
        previousPackageName: String? = null,
        forceStopIfSoleTask: Boolean = false,
    ): Boolean {
        val rootAvailable = shell.isRootAvailable()
        if (taskId != null && taskId > 0 && rootAvailable) {
            val snapshot = captureTaskSnapshot()
            val tracked = snapshot.firstOrNull { it.taskId == taskId }
                ?: return true // Task is already finished/gone.

            // Guard against taskId reuse by another package.
            if (!packageName.isNullOrBlank() &&
                !tracked.packageName.isNullOrBlank() &&
                tracked.packageName != packageName
            ) {
                return false
            }

            val movedAway = collapseOrHibernateTask(taskId = taskId, previousPackageName = previousPackageName)
            val resolvedPkg = packageName ?: tracked.packageName
            if (forceStopIfSoleTask && !resolvedPkg.isNullOrBlank() && resolvedPkg != context.packageName) {
                val samePkgTasks = snapshot.filter { it.packageName == resolvedPkg }
                if (samePkgTasks.size <= 1) {
                    val stopRes = shell.runSu("am force-stop ${shellSingleQuote(resolvedPkg)}")
                    if (stopRes.isSuccess) return true
                }
            }
            return movedAway
        }

        return collapseOrHibernateTask(taskId = taskId, previousPackageName = previousPackageName)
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
            resizabilityKnown = true,
            reason = "No launchable Activity found for $packageName",
        )
        return inspectResizability(intent, packageName)
    }

    /**
     * Checks `Settings.Global.enable_freeform_support`.
     */
    fun isFreeformSupportEnabled(): Boolean {
        return runCatching {
            Settings.Global.getInt(context.contentResolver, "enable_freeform_support", 0) == 1
        }.getOrDefault(false)
    }

    /**
     * Checks `Settings.Global.force_resizable_activities`.
     */
    fun isForceResizableEnabled(): Boolean {
        return runCatching {
            Settings.Global.getInt(context.contentResolver, "force_resizable_activities", 0) == 1
        }.getOrDefault(false)
    }

    /**
     * Checks `Settings.Global.enable_non_resizable_multi_window`.
     */
    fun isNonResizableMultiWindowEnabled(): Boolean {
        return runCatching {
            Settings.Global.getInt(context.contentResolver, "enable_non_resizable_multi_window", 0) == 1
        }.getOrDefault(false)
    }

    /**
     * Explicit provisioning helper (never called automatically during launches) to enable
     * Android 13 freeform & hybrid non-resizable flags via `su 0` when root is available.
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

    /**
     * Captures active task container entries from `dumpsys activity containers` (preferred on API 33)
     * with safe `--` delimited fallback to `dumpsys activity activities`.
     */
    fun captureTaskSnapshot(packageFilter: String? = null): List<TaskContainerEntry> {
        if (!shell.isRootAvailable()) return emptyList()
        val containersRes = shell.runSu("dumpsys activity containers", timeoutMs = 2_000L)
        if (containersRes.isSuccess && containersRes.stdout.isNotBlank()) {
            val parsed = parseDumpsysContainers(containersRes.stdout)
            if (parsed.isNotEmpty()) {
                return if (packageFilter.isNullOrBlank()) {
                    parsed
                } else {
                    parsed.filter { it.packageName == packageFilter }
                }
            }
        }

        // Safe fallback using `--` before pattern and strict shellSingleQuote.
        val fallbackCmd = if (!packageFilter.isNullOrBlank()) {
            "dumpsys activity activities | grep -E 'Task\\{' | grep -F -- ${shellSingleQuote(packageFilter)} | head -n 8"
        } else {
            "dumpsys activity activities | grep -E 'Task\\{' | head -n 20"
        }
        val fallbackRes = shell.runSu(fallbackCmd, timeoutMs = 2_000L)
        if (!fallbackRes.isSuccess || fallbackRes.stdout.isBlank()) return emptyList()
        return parseDumpsysContainers(fallbackRes.stdout)
    }

    private fun awaitLaunchedTask(
        preSnapshot: List<TaskContainerEntry>,
        packageName: String,
        component: String?,
    ): TaskContainerEntry? {
        val canSleep = Looper.myLooper() != Looper.getMainLooper()
        val delaysMs = if (canSleep) longArrayOf(60L, 120L, 160L) else longArrayOf(0L)
        var latestMatch: TaskContainerEntry? = null
        for (delay in delaysMs) {
            if (delay > 0L) {
                runCatching { Thread.sleep(delay) }
            }
            val postSnapshot = captureTaskSnapshot()
            val match = diffLaunchedTask(preSnapshot, postSnapshot, packageName, component)
            if (match != null) {
                latestMatch = match
                if (match.taskId > 0) return match
            }
        }
        return latestMatch
    }

    private fun classifyVerifiedLaunch(
        observed: TaskContainerEntry?,
        requestedBounds: Rect,
        display: DisplayGeometrySpec,
        isResizable: Boolean,
        usedShellFallback: Boolean,
        resizeApplied: Boolean,
    ): LaunchResult {
        val fullBounds = Rect(
            display.usableLeftPx,
            display.usableTopPx,
            display.usableRightPx,
            display.usableBottomPx,
        )
        return when {
            observed == null -> LaunchResult(
                status = LaunchStatus.FREEFORM_REQUESTED_UNVERIFIED,
                boundsPx = requestedBounds,
                taskId = null,
                usedShellFallback = usedShellFallback,
                isResizableTarget = isResizable,
                resizeApplied = resizeApplied,
                notice = "Freeform launch requested, but task could not be matched in dumpsys activity containers.",
            )
            observed.isFreeform -> LaunchResult(
                status = LaunchStatus.FREEFORM_CONFIRMED,
                boundsPx = observed.bounds ?: requestedBounds,
                taskId = observed.taskId,
                usedShellFallback = usedShellFallback,
                isResizableTarget = isResizable,
                resizeApplied = resizeApplied,
                observedWindowingMode = observed.windowingMode,
                notice = when {
                    !resizeApplied && observed.bounds != requestedBounds ->
                        "Freeform confirmed, but task resize to exact bounds was rejected."
                    !isResizable ->
                        "Launched non-resizable app in verified compatibility freeform mode."
                    else -> null
                },
            )
            observed.isFullscreen -> LaunchResult(
                status = if (isResizable) {
                    LaunchStatus.FULLSCREEN_LAUNCHED
                } else {
                    LaunchStatus.NON_RESIZABLE_FALLBACK_FULLSCREEN
                },
                boundsPx = observed.bounds ?: fullBounds,
                taskId = observed.taskId,
                usedShellFallback = usedShellFallback,
                isResizableTarget = isResizable,
                resizeApplied = false,
                observedWindowingMode = observed.windowingMode,
                notice = if (isResizable) {
                    "Requested freeform, but Android 13 placed task #${observed.taskId} in fullscreen."
                } else {
                    "Non-resizable app placed in fullscreen by Android 13."
                },
                errorCode = if (isResizable) null else ErrorCode.TARGET_NOT_RESIZABLE_FALLBACK,
            )
            else -> LaunchResult(
                status = LaunchStatus.FREEFORM_REQUESTED_UNVERIFIED,
                boundsPx = observed.bounds ?: requestedBounds,
                taskId = observed.taskId,
                usedShellFallback = usedShellFallback,
                isResizableTarget = isResizable,
                resizeApplied = resizeApplied,
                observedWindowingMode = observed.windowingMode,
                notice = "Launched task #${observed.taskId} (windowingMode=${observed.windowingMode ?: "unknown"}).",
            )
        }
    }

    private fun launchFullscreenInternal(
        intent: Intent,
        display: DisplayGeometrySpec,
        packageName: String,
    ): LaunchResult {
        val fullBounds = Rect(
            display.usableLeftPx,
            display.usableTopPx,
            display.usableRightPx,
            display.usableBottomPx,
        )
        val componentStr = resolveComponentString(intent, packageName)
        val rootAvailable = shell.isRootAvailable()
        val preSnapshot = if (rootAvailable) captureTaskSnapshot() else emptyList()

        val options = ActivityOptions.makeBasic()
        trySetLaunchWindowingMode(options, WINDOWING_MODE_FULLSCREEN)
        val attempt = runCatching {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent, options.toBundle())
        }
        if (attempt.isSuccess) {
            val observed = if (rootAvailable) awaitLaunchedTask(preSnapshot, packageName, componentStr) else null
            return LaunchResult(
                status = LaunchStatus.FULLSCREEN_LAUNCHED,
                boundsPx = observed?.bounds ?: fullBounds,
                taskId = observed?.taskId,
                usedShellFallback = false,
                observedWindowingMode = observed?.windowingMode ?: "fullscreen",
            )
        }
        if (rootAvailable) {
            val cmd = buildAmStartCommand(WINDOWING_MODE_FULLSCREEN, BubbleTarget(packageName = packageName), intent, componentStr)
            if (cmd != null) {
                val res = shell.runSu(cmd)
                if (res.isSuccess && !hasShellActivityError(res.stdout, res.stderr)) {
                    val observed = awaitLaunchedTask(preSnapshot, packageName, componentStr)
                    return LaunchResult(
                        status = LaunchStatus.FULLSCREEN_LAUNCHED,
                        boundsPx = observed?.bounds ?: fullBounds,
                        taskId = observed?.taskId,
                        usedShellFallback = true,
                        observedWindowingMode = observed?.windowingMode ?: "fullscreen",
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
        componentStr: String?,
        boundsPx: Rect,
        display: DisplayGeometrySpec,
        isResizable: Boolean,
        preSnapshot: List<TaskContainerEntry>,
    ): LaunchResult {
        val startCmd = buildAmStartCommand(WINDOWING_MODE_FREEFORM, target, intent, componentStr)
            ?: return LaunchResult(
                status = LaunchStatus.FAILED,
                notice = "Cannot construct `am start` command for ${target.packageName}",
                errorCode = ErrorCode.TARGET_NOT_FOUND,
            )

        val startResult = shell.runSu(startCmd)
        if (!startResult.isSuccess || hasShellActivityError(startResult.stdout, startResult.stderr)) {
            return LaunchResult(
                status = LaunchStatus.FAILED,
                usedShellFallback = true,
                isResizableTarget = isResizable,
                notice = startResult.stderr.ifBlank { startResult.stdout }.ifBlank { "am start failed" },
                errorCode = ErrorCode.INTERNAL_ERROR,
            )
        }

        val observed = awaitLaunchedTask(preSnapshot, target.packageName, componentStr)
        var resizeApplied = false
        var finalObserved = observed
        if (observed != null) {
            resizeApplied = resizeTask(observed.taskId, boundsPx)
            if (resizeApplied) {
                finalObserved = captureTaskSnapshot().firstOrNull { it.taskId == observed.taskId } ?: observed
            }
        }

        return classifyVerifiedLaunch(
            observed = finalObserved,
            requestedBounds = boundsPx,
            display = display,
            isResizable = isResizable,
            usedShellFallback = true,
            resizeApplied = resizeApplied,
        )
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

    private fun inspectResizability(intent: Intent, packageName: String): TargetResizabilityInfo {
        val resolved = context.packageManager.resolveActivity(
            intent,
            PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
        ) ?: return TargetResizabilityInfo(
            packageName = packageName,
            isResizable = true,
            resizabilityKnown = false,
            reason = null,
        )
        val info = resolved.activityInfo ?: return TargetResizabilityInfo(
            packageName = packageName,
            isResizable = true,
            resizabilityKnown = false,
        )
        val componentName = ComponentName(info.packageName, info.name).flattenToShortString()

        // Inspect Android 13 ActivityInfo.resizeMode and classify strictly per AOSP isResizeableMode().
        val resizeMode = readResizeModeReflective(info)
        if (resizeMode != null) {
            val resizable = isAospResizeableMode(resizeMode)
            return TargetResizabilityInfo(
                packageName = info.packageName,
                componentName = componentName,
                isResizable = resizable,
                resizabilityKnown = true,
                resizeMode = resizeMode,
                screenOrientation = info.screenOrientation,
                reason = if (!resizable) "ActivityInfo.resizeMode=$resizeMode (non-resizable)" else null,
            )
        }

        // Do NOT fabricate non-resizability from screenOrientation when resizeMode metadata is unavailable.
        return TargetResizabilityInfo(
            packageName = info.packageName,
            componentName = componentName,
            isResizable = true,
            resizabilityKnown = false,
            resizeMode = null,
            screenOrientation = info.screenOrientation,
            reason = null,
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

        // Accurate AOSP Android 13 (API 33) ActivityInfo.resizeMode constants.
        const val RESIZE_MODE_UNRESIZEABLE: Int = 0
        const val RESIZE_MODE_RESIZEABLE_VIA_SDK_VERSION: Int = 1
        const val RESIZE_MODE_RESIZEABLE: Int = 2
        const val RESIZE_MODE_RESIZEABLE_AND_PIPABLE_DEPRECATED: Int = 3
        const val RESIZE_MODE_FORCE_RESIZEABLE: Int = 4
        const val RESIZE_MODE_FORCE_RESIZEABLE_LANDSCAPE_ONLY: Int = 5
        const val RESIZE_MODE_FORCE_RESIZEABLE_PORTRAIT_ONLY: Int = 6
        const val RESIZE_MODE_FORCE_RESIZEABLE_PRESERVE_ORIENTATION: Int = 7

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
        private val COMPONENT_REGEX = Regex("(?:A=\\d+:|\\s)([a-zA-Z0-9._]+/[a-zA-Z0-9.\$_]+)")
        private val AFFINITY_PKG_REGEX = Regex("""A=\d+:([a-zA-Z0-9._]+)""")
        private val MODE_REGEX = Regex("""mode=([a-zA-Z0-9_-]+)""")
        private val BOUNDS_REGEX = Regex("""bounds=Rect\((-?\d+),\s*(-?\d+)\s*-\s*(-?\d+),\s*(-?\d+)\)""")

        /**
         * Mirrors AOSP Android 13 `ActivityInfo.isResizeableMode(int)`.
         */
        fun isAospResizeableMode(mode: Int): Boolean {
            return mode == RESIZE_MODE_RESIZEABLE ||
                mode == RESIZE_MODE_RESIZEABLE_VIA_SDK_VERSION ||
                mode == RESIZE_MODE_FORCE_RESIZEABLE ||
                mode == RESIZE_MODE_FORCE_RESIZEABLE_LANDSCAPE_ONLY ||
                mode == RESIZE_MODE_FORCE_RESIZEABLE_PORTRAIT_ONLY ||
                mode == RESIZE_MODE_FORCE_RESIZEABLE_PRESERVE_ORIENTATION
        }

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
            val usableLeft = display.usableLeftPx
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

                    val centeredLeft = usableLeft + (display.usableWidthPx - width) / 2
                    val maxLeft = (display.usableRightPx - width - edgeMarginPx).coerceAtLeast(usableLeft + edgeMarginPx)
                    val left = when (geometry.anchorEdge) {
                        AnchorEdge.RIGHT -> (display.usableRightPx - railClearancePx - width)
                            .coerceIn(usableLeft + edgeMarginPx, maxLeft)
                            .let { (centeredLeft + it) / 2 }
                        AnchorEdge.LEFT -> (usableLeft + railClearancePx)
                            .coerceIn(usableLeft + edgeMarginPx, maxLeft)
                            .let { (centeredLeft + it) / 2 }
                    }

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
                        AnchorEdge.LEFT -> usableLeft + edgeMarginPx
                        AnchorEdge.RIGHT -> (display.usableRightPx - sheetWidth - edgeMarginPx)
                            .coerceAtLeast(usableLeft + edgeMarginPx)
                    }
                    Rect(left, usableTop, left + sheetWidth, effectiveBottom)
                }

                else -> Rect(
                    display.usableLeftPx,
                    display.usableTopPx,
                    display.usableRightPx,
                    display.usableBottomPx,
                )
            }
        }

        /**
         * Builds a strictly quoted Android 13 `am start` command preserving action, data URI,
         * MIME type, categories, component, and primitive extras (`--es`, `--ez`, `--ei`, `--el`, `--ef`).
         */
        internal fun buildAmStartCommand(
            windowingMode: Int,
            target: BubbleTarget,
            intent: Intent,
            resolvedComponent: String?,
        ): String? {
            val dataUri = intent.dataString
            val mimeType = intent.type
            return buildString {
                append("am start --windowingMode ").append(windowingMode)
                if (!intent.action.isNullOrBlank()) {
                    append(" -a ").append(shellSingleQuote(intent.action!!))
                }
                if (!dataUri.isNullOrBlank()) {
                    append(" -d ").append(shellSingleQuote(dataUri))
                }
                if (!mimeType.isNullOrBlank()) {
                    append(" -t ").append(shellSingleQuote(mimeType))
                }
                intent.categories?.forEach { cat ->
                    if (cat.isNotBlank()) {
                        append(" -c ").append(shellSingleQuote(cat))
                    }
                }
                if (resolvedComponent != null) {
                    append(" -n ").append(shellSingleQuote(resolvedComponent))
                } else if (dataUri.isNullOrBlank()) {
                    return null
                }
                appendBundleExtras(intent.extras)
            }
        }

        @Suppress("DEPRECATION")
        private fun StringBuilder.appendBundleExtras(extras: Bundle?) {
            extras ?: return
            for (key in extras.keySet()) {
                val value = extras.get(key) ?: continue
                when (value) {
                    is String -> append(" --es ").append(shellSingleQuote(key)).append(' ').append(shellSingleQuote(value))
                    is Boolean -> append(" --ez ").append(shellSingleQuote(key)).append(' ').append(value)
                    is Int -> append(" --ei ").append(shellSingleQuote(key)).append(' ').append(value)
                    is Long -> append(" --el ").append(shellSingleQuote(key)).append(' ').append(value)
                    is Float -> append(" --ef ").append(shellSingleQuote(key)).append(' ').append(value)
                }
            }
        }

        @Suppress("DEPRECATION")
        internal fun hasUnserializableExtras(intent: Intent): Boolean {
            val extras = intent.extras ?: return false
            return extras.keySet().any { key ->
                val value = extras.get(key)
                value != null &&
                    value !is String &&
                    value !is Boolean &&
                    value !is Int &&
                    value !is Long &&
                    value !is Float
            }
        }

        /**
         * Detects `am start` / `am task` errors that AOSP prints while still exiting with status 0.
         */
        internal fun hasShellActivityError(stdout: String, stderr: String): Boolean {
            val combined = "$stdout\n$stderr"
            return combined.contains("Error:", ignoreCase = true) ||
                combined.contains("Error type", ignoreCase = true) ||
                combined.contains("Exception", ignoreCase = true) ||
                combined.contains("Permission Denial", ignoreCase = true) ||
                combined.contains("Activity class", ignoreCase = true) && combined.contains("does not exist", ignoreCase = true)
        }

        /**
         * Pure parser for Android 13 `dumpsys activity containers` (and `dumpsys activity activities`
         * fallback lines) extracting taskId, package, component, windowing mode, bounds, and visibility.
         */
        fun parseDumpsysContainers(output: String): List<TaskContainerEntry> {
            val entries = LinkedHashMap<Int, TaskContainerEntry>()
            for (rawLine in output.lineSequence()) {
                val line = rawLine.trim()
                if (!line.contains("Task{") && !line.contains("taskId=")) continue
                val taskId = parseTaskIdFromDumpsysLine(line) ?: continue
                val component = COMPONENT_REGEX.find(line)?.groupValues?.get(1)
                val packageName = component?.substringBefore('/')
                    ?: AFFINITY_PKG_REGEX.find(line)?.groupValues?.get(1)
                val mode = MODE_REGEX.find(line)?.groupValues?.get(1)
                val bounds = BOUNDS_REGEX.find(line)?.let { m ->
                    val l = m.groupValues[1].toIntOrNull()
                    val t = m.groupValues[2].toIntOrNull()
                    val r = m.groupValues[3].toIntOrNull()
                    val b = m.groupValues[4].toIntOrNull()
                    if (l != null && t != null && r != null && b != null) Rect(l, t, r, b) else null
                }
                val visible = !line.contains("visible=false", ignoreCase = true) &&
                    !line.contains("mVisibleRequested=false", ignoreCase = true)

                val existing = entries[taskId]
                entries[taskId] = TaskContainerEntry(
                    taskId = taskId,
                    packageName = packageName ?: existing?.packageName,
                    component = component ?: existing?.component,
                    windowingMode = mode ?: existing?.windowingMode,
                    bounds = bounds ?: existing?.bounds,
                    visible = visible,
                )
            }
            return entries.values.toList()
        }

        /**
         * Diffs pre-launch vs post-launch container snapshots to identify the newly created or
         * newly surfaced task for [packageName] / [component] without matching unrelated tasks.
         */
        fun diffLaunchedTask(
            preSnapshot: List<TaskContainerEntry>,
            postSnapshot: List<TaskContainerEntry>,
            packageName: String,
            component: String? = null,
        ): TaskContainerEntry? {
            val preById = preSnapshot.associateBy { it.taskId }
            val postMatching = postSnapshot.filter { entry ->
                (component != null && entry.component.equals(component, ignoreCase = true)) ||
                    entry.packageName == packageName
            }
            if (postMatching.isEmpty()) return null

            // 1. Prefer a brand-new taskId not present in preSnapshot.
            val newTasks = postMatching.filter { it.taskId !in preById }
            if (newTasks.isNotEmpty()) {
                return newTasks.firstOrNull { component != null && it.component.equals(component, ignoreCase = true) }
                    ?: newTasks.firstOrNull { it.visible }
                    ?: newTasks.first()
            }

            // 2. Otherwise prefer a task whose visibility, bounds, or windowing mode changed.
            val changedTasks = postMatching.filter { post ->
                val prev = preById[post.taskId]
                prev != null && (
                    (!prev.visible && post.visible) ||
                        prev.windowingMode != post.windowingMode ||
                        prev.bounds != post.bounds
                    )
            }
            if (changedTasks.size == 1) return changedTasks.first()
            if (changedTasks.isNotEmpty()) {
                return changedTasks.firstOrNull { component != null && it.component.equals(component, ignoreCase = true) }
                    ?: changedTasks.first()
            }

            // 3. Unambiguous single visible task for the exact component/package.
            val visibleMatches = postMatching.filter { it.visible }
            if (visibleMatches.size == 1) return visibleMatches.first()
            val exactComponentVisible = if (component != null) {
                visibleMatches.filter { it.component.equals(component, ignoreCase = true) }
            } else {
                emptyList()
            }
            if (exactComponentVisible.size == 1) return exactComponentVisible.first()

            return null
        }

        internal fun parseTaskIdFromDumpsysLine(line: String): Int? {
            val match = TASK_ID_REGEX.find(line) ?: return null
            val raw = match.groupValues[1].ifBlank { match.groupValues[2] }
            return raw.toIntOrNull()
        }
    }
}
