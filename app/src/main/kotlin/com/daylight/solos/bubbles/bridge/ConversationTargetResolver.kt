package com.daylight.solos.bubbles.bridge

import android.app.ActivityOptions
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.content.pm.ShortcutInfo
import android.graphics.Rect
import android.net.Uri
import android.os.Process
import com.daylight.solos.bubbles.core.model.AvailableTarget
import com.daylight.solos.bubbles.core.model.BubbleKind
import com.daylight.solos.bubbles.core.model.BubbleTarget
import com.daylight.solos.bubbles.core.rpc.AvailableTargetProvider
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class TargetSource {
    @SerialName("installed_app") INSTALLED_APP,
    @SerialName("active_notification") ACTIVE_NOTIFICATION,
    @SerialName("dynamic_shortcut") DYNAMIC_SHORTCUT,
    @SerialName("locus_history") LOCUS_HISTORY,
    @SerialName("micro_tool_builtin") MICRO_TOOL_BUILTIN,
}

/**
 * Available target descriptor matching `AvailableTarget` in `schema/bubbles-api.json`.
 */
@Serializable
data class AvailableTargetInfo(
    val kind: BubbleKind,
    val target: BubbleTarget,
    val label: String,
    val subtitle: String? = null,
    val resizeable: Boolean = true,
    val source: TargetSource,
    val unreadCount: Int = 0,
) {
    /**
     * Converts directly to `:core-state`'s schema-aligned nested [AvailableTarget].
     */
    fun toCoreAvailableTarget(): AvailableTarget = AvailableTarget(
        kind = kind,
        target = target,
        label = label,
        subtitle = subtitle,
        resizeable = resizeable,
        source = when (source) {
            TargetSource.INSTALLED_APP -> "installed_app"
            TargetSource.ACTIVE_NOTIFICATION -> "active_notification"
            TargetSource.DYNAMIC_SHORTCUT -> "dynamic_shortcut"
            TargetSource.LOCUS_HISTORY -> "locus_history"
            TargetSource.MICRO_TOOL_BUILTIN -> "micro_tool_builtin"
        },
        unreadCount = unreadCount,
    )
}

/**
 * Dynamic or cached Android ShortcutInfo discovered via [LauncherApps] or `su 0 dumpsys shortcut`.
 *
 * [launchabilityVerified] is `true` for shortcuts returned by [LauncherApps] (with shortcut host
 * permission) and `false` for raw `dumpsys shortcut` entries until verified or backed by a valid URI.
 */
data class DiscoveredShortcut(
    val packageName: String,
    val shortcutId: String,
    val label: String,
    val locusId: String? = null,
    val intentUri: String? = null,
    val isDynamic: Boolean = true,
    val launchabilityVerified: Boolean = false,
    val source: String = "dumpsys_unverified",
)

/**
 * Full typed conversation selector preserved across staging, resolution, and expansion.
 */
data class ConversationSelector(
    val packageName: String,
    val shortcutId: String? = null,
    val locusId: String? = null,
    val notificationKey: String? = null,
    val conversationKey: String? = null,
    val intentUri: String? = null,
    val contactName: String? = null,
)

enum class ConversationResolutionTier {
    ACTIVE_NOTIFICATION_PENDING_INTENT,
    LAUNCHER_APPS_SHORTCUT,
    ROOT_DUMPSYS_SHORTCUT,
    DEEP_LINK_TEMPLATE,
    RECENT_NOTIFICATION_METADATA,
    APP_FALLBACK,
    NOT_FOUND,
}

enum class ConversationLaunchOutcome {
    RESOLVED_ONLY,
    LAUNCH_CONFIRMED,
    FALLBACK_LAUNCHED,
    FAILED,
}

/**
 * Result of [ConversationTargetResolver.pinConversationOnDemand] or [ConversationTargetResolver.launchConversation].
 */
data class ConversationPinResult(
    val ok: Boolean,
    val target: BubbleTarget? = null,
    val label: String? = null,
    val tier: ConversationResolutionTier = ConversationResolutionTier.NOT_FOUND,
    val launched: Boolean = false,
    val notificationKey: String? = null,
    val message: String? = null,
    val launchOutcome: ConversationLaunchOutcome = when {
        !ok -> ConversationLaunchOutcome.FAILED
        launched && tier == ConversationResolutionTier.APP_FALLBACK -> ConversationLaunchOutcome.FALLBACK_LAUNCHED
        launched -> ConversationLaunchOutcome.LAUNCH_CONFIRMED
        else -> ConversationLaunchOutcome.RESOLVED_ONLY
    },
    val taskId: Int? = null,
)

/**
 * Resolves Targeted Conversation Bubbles on-demand without waiting for a live notification, and
 * enumerates available targets (installed launchable apps with resizability, active conversation
 * notifications, discovered dynamic shortcuts, and built-in micro-tools).
 *
 * Tier Fallthrough Guarantee:
 * When `launchImmediately = true`, if a resolved tier fails to launch (e.g. cancelled
 * `PendingIntent`, missing `LauncherApps` host permission, unresolved deep link), resolution
 * ALWAYS advances to the next valid tier and returns `ok = false, launched = false` if all
 * tiers fail — never returning `ok = true, launched = false`.
 */
class ConversationTargetResolver(
    private val context: Context,
    private val freeformLauncher: FreeformTaskLauncher = FreeformTaskLauncher(context),
    private val shell: ShellCommandExecutor = AndroidSuShellExecutor(),
) : AvailableTargetProvider {

    override fun listTargets(
        kinds: Set<BubbleKind>?,
        packageFilter: String?,
        query: String?,
        limit: Int,
    ): List<AvailableTarget> = listAvailableTargets(
        query = query,
        kinds = kinds,
        packageFilter = packageFilter,
        limit = limit,
    ).map { it.toCoreAvailableTarget() }

    @Volatile
    private var cachedDumpsysShortcuts: List<DiscoveredShortcut> = emptyList()

    @Volatile
    private var dumpsysShortcutsFetchedAtMs: Long = 0L

    /**
     * Deterministically looks up the highest-priority matching active conversation notification
     * strictly from privacy-filtered metadata (exact notificationKey -> exact shortcutId ->
     * exact locusId -> exact title -> newest substring title match).
     */
    fun resolveFromActiveNotifications(
        packageName: String,
        shortcutId: String? = null,
        locusId: String? = null,
        conversationKey: String? = null,
        contactName: String? = null,
        notificationKey: String? = null,
    ): ActiveConversationNotification? {
        val candidates = BubbleNotificationListenerService.activeConversations.values
            .filter { it.packageName == packageName }
            .sortedByDescending { it.timestampEpochMs }
        return selectBestConversationMatch(
            candidates = candidates,
            notificationKey = notificationKey,
            conversationKey = conversationKey,
            shortcutId = shortcutId,
            locusId = locusId,
            contactName = contactName,
        )
    }

    /**
     * Resolves (and optionally launches) a conversation using a full typed [ConversationSelector].
     */
    fun pinConversationOnDemand(
        selector: ConversationSelector,
        launchImmediately: Boolean = false,
        boundsPx: Rect? = null,
    ): ConversationPinResult = pinConversationOnDemand(
        packageName = selector.packageName,
        shortcutId = selector.shortcutId,
        locusId = selector.locusId,
        conversationKey = selector.conversationKey,
        intentUri = selector.intentUri,
        contactName = selector.contactName,
        launchImmediately = launchImmediately,
        boundsPx = boundsPx,
        notificationKey = selector.notificationKey,
    )

    /**
     * Resolves (and optionally launches) a specific conversation on-demand without requiring an
     * active notification to arrive first.
     */
    fun pinConversationOnDemand(
        packageName: String,
        shortcutId: String? = null,
        locusId: String? = null,
        conversationKey: String? = null,
        intentUri: String? = null,
        contactName: String? = null,
        launchImmediately: Boolean = false,
        boundsPx: Rect? = null,
        notificationKey: String? = null,
    ): ConversationPinResult {
        val failureReasons = mutableListOf<String>()
        var effectiveShortcutId = shortcutId?.takeIf { it.isNotBlank() }
        var effectiveLocusId = locusId?.takeIf { it.isNotBlank() }
        var effectiveContactName = contactName?.takeIf { it.isNotBlank() }
        var effectiveIntentUri = intentUri?.takeIf { it.isNotBlank() }

        // Tier A: Active notification (with live bubble/content PendingIntent or bubbleShortcutId).
        val activeNotif = resolveFromActiveNotifications(
            packageName = packageName,
            shortcutId = effectiveShortcutId,
            locusId = effectiveLocusId,
            conversationKey = conversationKey,
            contactName = effectiveContactName,
            notificationKey = notificationKey,
        )
        if (activeNotif != null) {
            // Enrich selectors for downstream tiers in case the live PendingIntent is cancelled.
            if (effectiveShortcutId == null) effectiveShortcutId = activeNotif.shortcutId
            if (effectiveLocusId == null) effectiveLocusId = activeNotif.locusId
            if (effectiveContactName == null) effectiveContactName = activeNotif.conversationTitle

            val target = BubbleTarget(
                packageName = activeNotif.packageName,
                shortcutId = effectiveShortcutId,
                locusId = effectiveLocusId,
                conversationKey = activeNotif.notificationKey,
                intentUri = effectiveIntentUri,
            )
            if (!launchImmediately) {
                return ConversationPinResult(
                    ok = true,
                    target = target,
                    label = activeNotif.conversationTitle,
                    tier = ConversationResolutionTier.ACTIVE_NOTIFICATION_PENDING_INTENT,
                    launched = false,
                    notificationKey = activeNotif.notificationKey,
                    message = "Resolved via active MessagingStyle notification.",
                    launchOutcome = ConversationLaunchOutcome.RESOLVED_ONLY,
                )
            }

            val launched = if (activeNotif.hasLaunchableIntent &&
                BubbleNotificationListenerService.hasLiveLaunchIntent(activeNotif.notificationKey)
            ) {
                BubbleNotificationListenerService.launchContentIntent(activeNotif.notificationKey, boundsPx)
            } else {
                false
            }
            if (launched) {
                return ConversationPinResult(
                    ok = true,
                    target = target,
                    label = activeNotif.conversationTitle,
                    tier = ConversationResolutionTier.ACTIVE_NOTIFICATION_PENDING_INTENT,
                    launched = true,
                    notificationKey = activeNotif.notificationKey,
                    message = "Launched via active notification PendingIntent.",
                    launchOutcome = ConversationLaunchOutcome.LAUNCH_CONFIRMED,
                )
            }
            failureReasons.add("Active notification PendingIntent unavailable or cancelled")
        }

        // Tier B: LauncherApps dynamic/cached shortcut query & launch (when host is permitted).
        val launcherShortcut = findLauncherAppsShortcut(
            packageName = packageName,
            shortcutId = effectiveShortcutId,
            locusId = effectiveLocusId,
            contactName = effectiveContactName,
        )
        if (launcherShortcut != null) {
            val target = BubbleTarget(
                packageName = packageName,
                shortcutId = launcherShortcut.id,
                locusId = launcherShortcut.locusId?.id ?: effectiveLocusId,
                conversationKey = conversationKey ?: "$packageName:${launcherShortcut.id}",
                intentUri = effectiveIntentUri ?: launcherShortcut.intent?.toUri(Intent.URI_INTENT_SCHEME),
            )
            val label = launcherShortcut.shortLabel?.toString()
                ?: launcherShortcut.longLabel?.toString()
                ?: effectiveContactName
                ?: launcherShortcut.id
            if (!launchImmediately) {
                return ConversationPinResult(
                    ok = true,
                    target = target,
                    label = label,
                    tier = ConversationResolutionTier.LAUNCHER_APPS_SHORTCUT,
                    launched = false,
                    message = "Resolved via Android LauncherApps ShortcutInfo.",
                    launchOutcome = ConversationLaunchOutcome.RESOLVED_ONLY,
                )
            }

            if (startLauncherAppsShortcut(packageName, launcherShortcut.id, boundsPx)) {
                return ConversationPinResult(
                    ok = true,
                    target = target,
                    label = label,
                    tier = ConversationResolutionTier.LAUNCHER_APPS_SHORTCUT,
                    launched = true,
                    message = "Launched via Android LauncherApps ShortcutInfo.",
                    launchOutcome = ConversationLaunchOutcome.LAUNCH_CONFIRMED,
                )
            }
            failureReasons.add("LauncherApps startShortcut failed for ${launcherShortcut.id}")
        }

        // Tier C: Explicit intentUri or known deep-link URI templates (`tg://`, `mailto:`, `https://`, etc.).
        val resolvedDeepLink = resolveDeepLinkTemplate(
            packageName = packageName,
            explicitIntentUri = effectiveIntentUri,
            contactName = effectiveContactName,
            shortcutId = effectiveShortcutId,
        )
        if (resolvedDeepLink != null) {
            val target = BubbleTarget(
                packageName = packageName,
                intentUri = resolvedDeepLink,
                shortcutId = effectiveShortcutId,
                locusId = effectiveLocusId,
                conversationKey = conversationKey ?: "$packageName:${effectiveShortcutId ?: effectiveContactName ?: resolvedDeepLink.hashCode()}",
            )
            if (!launchImmediately) {
                return ConversationPinResult(
                    ok = true,
                    target = target,
                    label = effectiveContactName ?: effectiveShortcutId ?: packageName,
                    tier = ConversationResolutionTier.DEEP_LINK_TEMPLATE,
                    launched = false,
                    message = "Resolved via deep-link URI template.",
                    launchOutcome = ConversationLaunchOutcome.RESOLVED_ONLY,
                )
            }

            if (launchUriTarget(target, boundsPx)) {
                return ConversationPinResult(
                    ok = true,
                    target = target,
                    label = effectiveContactName ?: effectiveShortcutId ?: packageName,
                    tier = ConversationResolutionTier.DEEP_LINK_TEMPLATE,
                    launched = true,
                    message = "Launched via package-scoped deep-link URI.",
                    launchOutcome = ConversationLaunchOutcome.LAUNCH_CONFIRMED,
                )
            }
            failureReasons.add("Deep-link URI launch failed ($resolvedDeepLink)")
        }

        // Tier D: Optional `su 0 dumpsys shortcut` discovery for quiet/non-notified conversations.
        val discovered = discoverShortcutsViaDumpsys(packageFilter = packageName).let { list ->
            selectBestShortcutMatch(
                candidates = list,
                shortcutId = effectiveShortcutId,
                locusId = effectiveLocusId,
                contactName = effectiveContactName,
            )
        }
        if (discovered != null) {
            val target = BubbleTarget(
                packageName = discovered.packageName,
                shortcutId = discovered.shortcutId,
                locusId = discovered.locusId ?: effectiveLocusId,
                conversationKey = conversationKey ?: "${discovered.packageName}:${discovered.shortcutId}",
                intentUri = discovered.intentUri ?: effectiveIntentUri,
            )
            val label = discovered.label.ifBlank { effectiveContactName ?: discovered.shortcutId }
            if (!launchImmediately) {
                val verificationNote = if (discovered.launchabilityVerified) {
                    "Resolved via verified shortcut."
                } else {
                    "Discovered via dumpsys shortcut (unverified launchability until expanded)."
                }
                return ConversationPinResult(
                    ok = true,
                    target = target,
                    label = label,
                    tier = ConversationResolutionTier.ROOT_DUMPSYS_SHORTCUT,
                    launched = false,
                    message = verificationNote,
                    launchOutcome = ConversationLaunchOutcome.RESOLVED_ONLY,
                )
            }

            if (launchDiscoveredShortcutDirectly(target, boundsPx)) {
                return ConversationPinResult(
                    ok = true,
                    target = target,
                    label = label,
                    tier = ConversationResolutionTier.ROOT_DUMPSYS_SHORTCUT,
                    launched = true,
                    message = "Launched via discovered shortcut intent.",
                    launchOutcome = ConversationLaunchOutcome.LAUNCH_CONFIRMED,
                )
            }
            failureReasons.add("Discovered dumpsys shortcut ${discovered.shortcutId} is not directly launchable")
        }

        // Tier E: Previously observed conversation metadata from NotificationListener recent history.
        val recent = BubbleNotificationListenerService.listKnownConversations(includeInactiveRecent = true)
            .filter { it.packageName == packageName }
            .let { candidates ->
                selectBestConversationMatch(
                    candidates = candidates,
                    notificationKey = notificationKey,
                    conversationKey = conversationKey,
                    shortcutId = effectiveShortcutId,
                    locusId = effectiveLocusId,
                    contactName = effectiveContactName,
                )
            }
        if (recent != null) {
            val recentShortcutId = recent.shortcutId ?: effectiveShortcutId
            val recentDeepLink = resolveDeepLinkTemplate(
                packageName = recent.packageName,
                explicitIntentUri = effectiveIntentUri,
                contactName = recent.conversationTitle,
                shortcutId = recentShortcutId,
            )
            val target = BubbleTarget(
                packageName = recent.packageName,
                shortcutId = recentShortcutId,
                locusId = recent.locusId ?: effectiveLocusId,
                conversationKey = recent.notificationKey,
                intentUri = recentDeepLink,
            )
            if (!launchImmediately) {
                return ConversationPinResult(
                    ok = true,
                    target = target,
                    label = recent.conversationTitle,
                    tier = ConversationResolutionTier.RECENT_NOTIFICATION_METADATA,
                    launched = false,
                    notificationKey = recent.notificationKey,
                    message = "Resolved via cached recent conversation metadata.",
                    launchOutcome = ConversationLaunchOutcome.RESOLVED_ONLY,
                )
            }

            if (launchDiscoveredShortcutDirectly(target, boundsPx)) {
                return ConversationPinResult(
                    ok = true,
                    target = target,
                    label = recent.conversationTitle,
                    tier = ConversationResolutionTier.RECENT_NOTIFICATION_METADATA,
                    launched = true,
                    notificationKey = recent.notificationKey,
                    message = "Launched via cached recent conversation shortcut/URI.",
                    launchOutcome = ConversationLaunchOutcome.LAUNCH_CONFIRMED,
                )
            }
            failureReasons.add("Cached recent conversation metadata had no active launch intent")
        }

        // Tier F: Explicit fallback to installed app launcher if package exists.
        val appLaunchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
        if (appLaunchIntent != null) {
            val target = BubbleTarget(
                packageName = packageName,
                shortcutId = effectiveShortcutId,
                locusId = effectiveLocusId,
                conversationKey = conversationKey ?: "$packageName:${effectiveContactName ?: "main"}",
                intentUri = effectiveIntentUri,
            )
            val appLabel = getAppLabel(packageName)
            if (!launchImmediately) {
                return ConversationPinResult(
                    ok = true,
                    target = target,
                    label = effectiveContactName ?: appLabel ?: packageName,
                    tier = ConversationResolutionTier.APP_FALLBACK,
                    launched = false,
                    message = "Conversation shortcut not active; resolved app entry fallback for $packageName.",
                    launchOutcome = ConversationLaunchOutcome.RESOLVED_ONLY,
                )
            }

            val launchResult = freeformLauncher.launchInFreeform(
                BubbleTarget(packageName = packageName),
            )
            if (launchResult.ok) {
                return ConversationPinResult(
                    ok = true,
                    target = target,
                    label = effectiveContactName ?: appLabel ?: packageName,
                    tier = ConversationResolutionTier.APP_FALLBACK,
                    launched = true,
                    taskId = launchResult.taskId,
                    message = "Direct thread unavailable; opened app entry for $packageName.",
                    launchOutcome = ConversationLaunchOutcome.FALLBACK_LAUNCHED,
                )
            }
            failureReasons.add(launchResult.notice ?: "App fallback launch failed for $packageName")
        }

        return ConversationPinResult(
            ok = false,
            tier = ConversationResolutionTier.NOT_FOUND,
            launched = false,
            launchOutcome = ConversationLaunchOutcome.FAILED,
            message = failureReasons.joinToString("; ")
                .ifBlank { "No launchable conversation shortcut, deep-link, or installed package found for $packageName." },
        )
    }

    /**
     * Launches an already-staged conversation [BubbleTarget] into its specific thread when
     * expanding from `collapsed_dock`, preserving optional [contactName] and [notificationKey].
     */
    fun launchConversation(
        target: BubbleTarget,
        boundsPx: Rect? = null,
        contactName: String? = null,
        notificationKey: String? = null,
    ): ConversationPinResult {
        return pinConversationOnDemand(
            packageName = target.packageName,
            shortcutId = target.shortcutId,
            locusId = target.locusId,
            conversationKey = target.conversationKey,
            intentUri = target.intentUri,
            contactName = contactName,
            launchImmediately = true,
            boundsPx = boundsPx,
            notificationKey = notificationKey,
        )
    }

    /**
     * Lists available targets across installed launchable apps (with `resizeable` flag),
     * active conversation notifications, discovered dynamic shortcuts, and built-in micro-tools.
     */
    fun listAvailableTargets(
        query: String? = null,
        kinds: Set<BubbleKind>? = null,
        packageFilter: String? = null,
        limit: Int = 40,
    ): List<AvailableTargetInfo> {
        val effectiveLimit = limit.coerceIn(1, 100)
        val normalizedQuery = query?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val results = mutableListOf<AvailableTargetInfo>()
        val seenKeys = mutableSetOf<String>()

        fun accept(item: AvailableTargetInfo): Boolean {
            if (kinds != null && item.kind !in kinds) return false
            if (!packageFilter.isNullOrBlank() && item.target.packageName != packageFilter) return false
            if (normalizedQuery != null) {
                val haystack = buildString {
                    append(item.label).append(' ')
                    append(item.subtitle.orEmpty()).append(' ')
                    append(item.target.packageName).append(' ')
                    append(item.target.shortcutId.orEmpty()).append(' ')
                    append(item.target.locusId.orEmpty())
                }.lowercase()
                if (!haystack.contains(normalizedQuery)) return false
            }
            val dedupeKey = "${item.kind.name}:${item.target.canonicalKey()}"
            if (!seenKeys.add(dedupeKey)) return false
            results.add(item)
            return results.size >= effectiveLimit
        }

        // 1. Active & recent conversation notifications.
        if (kinds == null || BubbleKind.CONVERSATION in kinds) {
            val conversations = BubbleNotificationListenerService.listKnownConversations(includeInactiveRecent = true)
            for (conv in conversations) {
                val item = AvailableTargetInfo(
                    kind = BubbleKind.CONVERSATION,
                    target = BubbleTarget(
                        packageName = conv.packageName,
                        shortcutId = conv.shortcutId,
                        locusId = conv.locusId,
                        conversationKey = conv.notificationKey,
                    ),
                    label = conv.conversationTitle,
                    subtitle = getAppLabel(conv.packageName) ?: conv.packageName,
                    resizeable = freeformLauncher.checkTargetResizability(conv.packageName).isResizable,
                    source = if (conv.isActive) TargetSource.ACTIVE_NOTIFICATION else TargetSource.LOCUS_HISTORY,
                    unreadCount = conv.unreadCount,
                )
                if (accept(item)) return results
            }

            // 2. Dynamic shortcuts (LauncherApps + optional root dumpsys shortcut).
            val shortcuts = discoverAllDynamicShortcuts(packageFilter)
            for (sc in shortcuts) {
                val appLabel = getAppLabel(sc.packageName) ?: sc.packageName
                val subtitle = if (sc.launchabilityVerified) appLabel else "$appLabel · unverified shortcut"
                val item = AvailableTargetInfo(
                    kind = BubbleKind.CONVERSATION,
                    target = BubbleTarget(
                        packageName = sc.packageName,
                        shortcutId = sc.shortcutId,
                        locusId = sc.locusId,
                        conversationKey = "${sc.packageName}:${sc.shortcutId}",
                        intentUri = sc.intentUri,
                    ),
                    label = sc.label.ifBlank { sc.shortcutId },
                    subtitle = subtitle,
                    resizeable = freeformLauncher.checkTargetResizability(sc.packageName).isResizable,
                    source = TargetSource.DYNAMIC_SHORTCUT,
                    unreadCount = 0,
                )
                if (accept(item)) return results
            }
        }

        // 3. Installed launchable apps (annotated with accurate resizability check).
        if (kinds == null || BubbleKind.APP in kinds) {
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val activities = runCatching {
                context.packageManager.queryIntentActivities(
                    launcherIntent,
                    PackageManager.ResolveInfoFlags.of(0L),
                )
            }.getOrDefault(emptyList())

            val sortedActivities = activities.sortedBy {
                it.loadLabel(context.packageManager)?.toString()?.lowercase() ?: it.activityInfo.packageName
            }
            for (ri in sortedActivities) {
                val ai = ri.activityInfo ?: continue
                if (ai.packageName == context.packageName) continue
                val label = ri.loadLabel(context.packageManager)?.toString()?.take(48) ?: ai.packageName
                val component = "${ai.packageName}/${ai.name}"
                val resizability = freeformLauncher.checkTargetResizability(ai.packageName, component = component)
                val item = AvailableTargetInfo(
                    kind = BubbleKind.APP,
                    target = BubbleTarget(
                        packageName = ai.packageName,
                        component = component,
                    ),
                    label = label,
                    subtitle = ai.packageName,
                    resizeable = resizability.isResizable,
                    source = TargetSource.INSTALLED_APP,
                )
                if (accept(item)) return results
            }
        }

        // 4. Built-in native micro-tools.
        if (kinds == null || BubbleKind.MICRO_TOOL in kinds) {
            for ((id, title, subtitle) in BUILTIN_MICRO_TOOLS) {
                val item = AvailableTargetInfo(
                    kind = BubbleKind.MICRO_TOOL,
                    target = BubbleTarget(
                        packageName = context.packageName,
                        component = "micro_tool/$id",
                    ),
                    label = title,
                    subtitle = subtitle,
                    resizeable = true,
                    source = TargetSource.MICRO_TOOL_BUILTIN,
                )
                if (accept(item)) return results
            }
        }

        return results
    }

    /**
     * Discovers dynamic & cached shortcuts via `su 0 dumpsys shortcut`, cached for [SHORTCUT_CACHE_TTL_MS].
     * Entries from `dumpsys` are explicitly marked `launchabilityVerified = false`.
     */
    fun discoverShortcutsViaDumpsys(
        packageFilter: String? = null,
        forceRefresh: Boolean = false,
    ): List<DiscoveredShortcut> {
        val now = System.currentTimeMillis()
        if (!forceRefresh && (now - dumpsysShortcutsFetchedAtMs) < SHORTCUT_CACHE_TTL_MS && cachedDumpsysShortcuts.isNotEmpty()) {
            return if (packageFilter.isNullOrBlank()) {
                cachedDumpsysShortcuts
            } else {
                cachedDumpsysShortcuts.filter { it.packageName == packageFilter }
            }
        }
        if (!shell.isRootAvailable()) return emptyList()

        val result = shell.runSu("dumpsys shortcut", timeoutMs = 3_500L)
        if (!result.isSuccess || result.stdout.isBlank()) return emptyList()

        val parsed = parseDumpsysShortcutOutput(result.stdout)
        cachedDumpsysShortcuts = parsed
        dumpsysShortcutsFetchedAtMs = now
        return if (packageFilter.isNullOrBlank()) {
            parsed
        } else {
            parsed.filter { it.packageName == packageFilter }
        }
    }

    private fun discoverAllDynamicShortcuts(packageFilter: String?): List<DiscoveredShortcut> {
        val launcherList = queryLauncherAppsShortcuts(packageFilter)
        val dumpsysList = discoverShortcutsViaDumpsys(packageFilter)
        val merged = LinkedHashMap<String, DiscoveredShortcut>()
        (launcherList + dumpsysList).forEach { sc ->
            merged.putIfAbsent("${sc.packageName}:${sc.shortcutId}", sc)
        }
        return merged.values.toList()
    }

    private fun queryLauncherAppsShortcuts(packageFilter: String?): List<DiscoveredShortcut> {
        val launcherApps = context.getSystemService(LauncherApps::class.java) ?: return emptyList()
        if (!launcherApps.hasShortcutHostPermission()) return emptyList()
        val query = LauncherApps.ShortcutQuery().apply {
            setQueryFlags(
                LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or
                    LauncherApps.ShortcutQuery.FLAG_MATCH_CACHED or
                    LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED,
            )
            if (!packageFilter.isNullOrBlank()) {
                setPackage(packageFilter)
            }
        }
        val infos = runCatching {
            launcherApps.getShortcuts(query, Process.myUserHandle())
        }.getOrNull().orEmpty()
        return infos.map { info ->
            DiscoveredShortcut(
                packageName = info.`package`,
                shortcutId = info.id,
                label = info.shortLabel?.toString() ?: info.longLabel?.toString() ?: info.id,
                locusId = info.locusId?.id,
                intentUri = info.intent?.toUri(Intent.URI_INTENT_SCHEME),
                isDynamic = info.isDynamic,
                launchabilityVerified = true,
                source = "launcher_apps",
            )
        }
    }

    private fun findLauncherAppsShortcut(
        packageName: String,
        shortcutId: String?,
        locusId: String?,
        contactName: String?,
    ): ShortcutInfo? {
        val launcherApps = context.getSystemService(LauncherApps::class.java) ?: return null
        if (!launcherApps.hasShortcutHostPermission()) return null
        val query = LauncherApps.ShortcutQuery().apply {
            setPackage(packageName)
            setQueryFlags(
                LauncherApps.ShortcutQuery.FLAG_MATCH_DYNAMIC or
                    LauncherApps.ShortcutQuery.FLAG_MATCH_CACHED or
                    LauncherApps.ShortcutQuery.FLAG_MATCH_PINNED,
            )
            if (!shortcutId.isNullOrBlank()) {
                setShortcutIds(listOf(shortcutId))
            }
        }
        val shortcuts = runCatching {
            launcherApps.getShortcuts(query, Process.myUserHandle())
        }.getOrNull().orEmpty()
        if (shortcuts.isEmpty()) return null

        // Deterministic priority: exact shortcutId -> exact locusId -> exact label -> substring label.
        if (!shortcutId.isNullOrBlank()) {
            shortcuts.firstOrNull { it.id == shortcutId }?.let { return it }
        }
        if (!locusId.isNullOrBlank()) {
            shortcuts.firstOrNull { it.locusId?.id == locusId }?.let { return it }
        }
        if (!contactName.isNullOrBlank()) {
            shortcuts.firstOrNull {
                it.shortLabel?.toString().equals(contactName, ignoreCase = true) ||
                    it.longLabel?.toString().equals(contactName, ignoreCase = true)
            }?.let { return it }
            shortcuts.firstOrNull {
                it.shortLabel?.toString()?.contains(contactName, ignoreCase = true) == true ||
                    it.longLabel?.toString()?.contains(contactName, ignoreCase = true) == true
            }?.let { return it }
        }
        return null
    }

    private fun startLauncherAppsShortcut(
        packageName: String,
        shortcutId: String,
        boundsPx: Rect?,
    ): Boolean {
        val launcherApps = context.getSystemService(LauncherApps::class.java) ?: return false
        if (!launcherApps.hasShortcutHostPermission()) return false
        val options = boundsPx?.let { rect ->
            ActivityOptions.makeBasic().apply {
                launchBounds = rect
                runCatching {
                    val m = ActivityOptions::class.java.getMethod(
                        "setLaunchWindowingMode",
                        Int::class.javaPrimitiveType,
                    )
                    m.invoke(this, FreeformTaskLauncher.WINDOWING_MODE_FREEFORM)
                }
            }.toBundle()
        }
        return runCatching {
            launcherApps.startShortcut(packageName, shortcutId, boundsPx, options, Process.myUserHandle())
            true
        }.getOrDefault(false)
    }

    /**
     * Launches a conversation deep-link URI while preventing recapture by our own
     * [LinkInterceptActivity] when the URI uses `http://` or `https://` (e.g. `https://wa.me/...`).
     */
    private fun launchUriTarget(target: BubbleTarget, boundsPx: Rect?): Boolean {
        val uri = target.intentUri?.trim()?.takeIf { it.isNotEmpty() } ?: return false
        val intent = runCatching {
            if (uri.startsWith("intent:", ignoreCase = true)) {
                Intent.parseUri(uri, Intent.URI_INTENT_SCHEME)
            } else {
                Intent(Intent.ACTION_VIEW, Uri.parse(uri))
            }
        }.getOrNull() ?: return false

        val isWebUri = uri.startsWith("http://", ignoreCase = true) || uri.startsWith("https://", ignoreCase = true)
        if (target.packageName.isNotBlank() && intent.component == null) {
            if (!isWebUri) {
                intent.setPackage(target.packageName)
            } else {
                // First try scoping the HTTPS deep link to the target messaging package itself
                // (e.g. com.whatsapp handling https://wa.me/...), otherwise resolve a non-self handler.
                val scopedIntent = Intent(intent).setPackage(target.packageName)
                val targetHandlesIt = runCatching {
                    context.packageManager.resolveActivity(
                        scopedIntent,
                        PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_DEFAULT_ONLY.toLong()),
                    ) != null
                }.getOrDefault(false)
                if (targetHandlesIt) {
                    intent.setPackage(target.packageName)
                } else {
                    val external = resolveNonSelfActivity(intent) ?: return false
                    intent.component = external
                }
            }
        }

        // Guard: never allow a conversation URI launch to loop back into Sol:OS Bubbles itself.
        if (intent.component?.packageName == context.packageName || intent.`package` == context.packageName) {
            return false
        }

        val options = ActivityOptions.makeBasic().apply {
            if (boundsPx != null) {
                launchBounds = boundsPx
                runCatching {
                    val m = ActivityOptions::class.java.getMethod(
                        "setLaunchWindowingMode",
                        Int::class.javaPrimitiveType,
                    )
                    m.invoke(this, FreeformTaskLauncher.WINDOWING_MODE_FREEFORM)
                }
            }
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching {
            context.startActivity(intent, options.toBundle())
            true
        }.getOrDefault(false)
    }

    private fun resolveNonSelfActivity(intent: Intent): ComponentName? {
        val candidates = runCatching {
            context.packageManager.queryIntentActivities(
                intent,
                PackageManager.ResolveInfoFlags.of(PackageManager.MATCH_ALL.toLong()),
            )
        }.getOrDefault(emptyList())
        val match = candidates.firstOrNull { ri ->
            val pkg = ri.activityInfo?.packageName
            !pkg.isNullOrBlank() && pkg != context.packageName && ri.activityInfo.exported
        } ?: return null
        return ComponentName(match.activityInfo.packageName, match.activityInfo.name)
    }

    /**
     * Attempts direct shortcut or URI launch ONLY — never silently falls back to launching the
     * app's home screen so tier fallthrough to [ConversationResolutionTier.APP_FALLBACK] stays honest.
     */
    private fun launchDiscoveredShortcutDirectly(target: BubbleTarget, boundsPx: Rect?): Boolean {
        if (!target.shortcutId.isNullOrBlank() &&
            startLauncherAppsShortcut(target.packageName, target.shortcutId!!, boundsPx)
        ) {
            return true
        }
        if (!target.intentUri.isNullOrBlank() && launchUriTarget(target, boundsPx)) {
            return true
        }
        return false
    }

    private fun selectBestConversationMatch(
        candidates: List<ActiveConversationNotification>,
        notificationKey: String?,
        conversationKey: String?,
        shortcutId: String?,
        locusId: String?,
        contactName: String?,
    ): ActiveConversationNotification? {
        if (candidates.isEmpty()) return null
        val keyLookup = notificationKey?.takeIf { it.isNotBlank() } ?: conversationKey?.takeIf { it.isNotBlank() }
        if (keyLookup != null) {
            candidates.firstOrNull { it.notificationKey == keyLookup }?.let { return it }
        }
        if (!shortcutId.isNullOrBlank()) {
            candidates.firstOrNull { it.shortcutId == shortcutId }?.let { return it }
        }
        if (!locusId.isNullOrBlank()) {
            candidates.firstOrNull { it.locusId == locusId }?.let { return it }
        }
        if (!contactName.isNullOrBlank()) {
            candidates.firstOrNull { it.conversationTitle.equals(contactName, ignoreCase = true) }?.let { return it }
            candidates.firstOrNull { it.conversationTitle.contains(contactName, ignoreCase = true) }?.let { return it }
        }
        return null
    }

    private fun selectBestShortcutMatch(
        candidates: List<DiscoveredShortcut>,
        shortcutId: String?,
        locusId: String?,
        contactName: String?,
    ): DiscoveredShortcut? {
        if (candidates.isEmpty()) return null
        if (!shortcutId.isNullOrBlank()) {
            candidates.firstOrNull { it.shortcutId == shortcutId }?.let { return it }
        }
        if (!locusId.isNullOrBlank()) {
            candidates.firstOrNull { it.locusId == locusId }?.let { return it }
        }
        if (!contactName.isNullOrBlank()) {
            candidates.firstOrNull { it.label.equals(contactName, ignoreCase = true) }?.let { return it }
            candidates.firstOrNull { it.label.contains(contactName, ignoreCase = true) }?.let { return it }
        }
        return null
    }

    private fun getAppLabel(packageName: String): String? {
        return runCatching {
            val ai = context.packageManager.getApplicationInfo(
                packageName,
                PackageManager.ApplicationInfoFlags.of(0L),
            )
            context.packageManager.getApplicationLabel(ai)?.toString()
        }.getOrNull()
    }

    companion object {
        private const val SHORTCUT_CACHE_TTL_MS: Long = 60_000L

        private val BUILTIN_MICRO_TOOLS = listOf(
            Triple("timer", "Focus Timer", "Quiet monochrome countdown"),
            Triple("scratchpad", "Scratchpad", "Quick LivePaper note card"),
            Triple("checklist", "Checklist", "Lightweight task checkoff"),
            Triple("agent_progress", "Agent Progress", "AI task status card"),
            Triple("quick_capture", "Quick Capture", "Zero-friction inbox note"),
        )

        private val PACKAGE_LINE_REGEX = Regex("""Package:\s+([a-zA-Z0-9._]+)""")
        private val SHORTCUT_ID_REGEX = Regex("""id=([^\s,}]+)""")
        private val SHORT_LABEL_REGEX = Regex("""shortLabel=([^,\n}]+)""")
        private val LONG_LABEL_REGEX = Regex("""longLabel=([^,\n}]+)""")
        private val LOCUS_ID_REGEX = Regex("""locusId=LocusId\[([^\]]+)]|locusId=([^\s,}]+)""")
        private val REDACTED_LOCUS_REGEX = Regex("""^\d+_chars$""")
        private val LEGACY_INTENT_REGEX = Regex("""intent=\{\s*([^}]+)\s*\}""")
        private val ANDROID13_INTENT_BLOCK_REGEX = Regex("""Intent\s*\{\s*([^}]+)\s*\}""")
        private val INTENT_DAT_REGEX = Regex("""\bdat=([^\s}]+)""")
        private val INTENT_ACT_REGEX = Regex("""\bact=([^\s}]+)""")
        private val INTENT_CMP_REGEX = Regex("""\bcmp=([^\s}]+)""")

        /**
         * Resolves known deep-link URI templates (`tg://`, `mailto:`, `https://`, `sms:`,
         * or explicit `intentUri`) for on-demand conversation pinning.
         */
        fun resolveDeepLinkTemplate(
            packageName: String,
            explicitIntentUri: String? = null,
            contactName: String? = null,
            shortcutId: String? = null,
        ): String? {
            if (!explicitIntentUri.isNullOrBlank()) {
                val trimmed = explicitIntentUri.trim()
                if (trimmed.startsWith("tg://", ignoreCase = true) ||
                    trimmed.startsWith("mailto:", ignoreCase = true) ||
                    trimmed.startsWith("https://", ignoreCase = true) ||
                    trimmed.startsWith("http://", ignoreCase = true) ||
                    trimmed.startsWith("sms:", ignoreCase = true) ||
                    trimmed.startsWith("smsto:", ignoreCase = true) ||
                    trimmed.startsWith("intent:", ignoreCase = true) ||
                    trimmed.contains("://")
                ) {
                    return trimmed
                }
            }

            val handle = (shortcutId ?: contactName)?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            return when {
                packageName.contains("telegram", ignoreCase = true) || packageName == "org.telegram.messenger" -> {
                    val clean = handle.removePrefix("@")
                    if (clean.all { it.isDigit() }) {
                        "tg://openmessage?user_id=$clean"
                    } else if (!clean.contains(' ')) {
                        "tg://resolve?domain=$clean"
                    } else {
                        null
                    }
                }
                packageName == "com.google.android.gm" || packageName.contains("mail", ignoreCase = true) -> {
                    if (handle.contains("@")) "mailto:$handle" else null
                }
                packageName == "com.whatsapp" -> {
                    val digits = handle.filter { it.isDigit() }
                    if (digits.length >= 7) "https://wa.me/$digits" else null
                }
                packageName == "com.google.android.apps.messaging" -> {
                    val digits = handle.filter { it.isDigit() || it == '+' }
                    if (digits.length >= 4) "smsto:$digits" else null
                }
                else -> null
            }
        }

        /**
         * Pure parser for Android 13 `dumpsys shortcut` output supporting both AOSP 13
         * `intents=[Intent { ... }]` (single-line or multi-line) and legacy `intent={ ... }`.
         * All dump-derived entries are marked `launchabilityVerified = false`.
         */
        fun parseDumpsysShortcutOutput(
            output: String,
            packageFilter: String? = null,
        ): List<DiscoveredShortcut> {
            val discovered = mutableListOf<DiscoveredShortcut>()
            val seen = mutableSetOf<String>()
            var currentPackage: String? = null
            var activeId: String? = null
            var activeShortLabel: String? = null
            var activeLongLabel: String? = null
            var activeLocus: String? = null
            var activeIntentUri: String? = null
            var activeIsDynamic = false

            fun extractIntentUriFromLine(line: String): String? {
                // 1. Android 13 format: `intents=[Intent { act=... dat=... cmp=... }]` or `Intent { ... }`.
                ANDROID13_INTENT_BLOCK_REGEX.findAll(line).forEach { blockMatch ->
                    extractUriFromIntentBody(blockMatch.groupValues[1])?.let { return it }
                }
                // 2. Legacy/synthetic format: `intent={ dat=... }`.
                LEGACY_INTENT_REGEX.find(line)?.let { match ->
                    extractUriFromIntentBody(match.groupValues[1])?.let { return it }
                }
                return null
            }

            fun extractSanitizedLocus(line: String): String? {
                val match = LOCUS_ID_REGEX.find(line) ?: return null
                val raw = match.groupValues[1].ifBlank { match.groupValues[2] }.trim()
                if (raw.isEmpty() || REDACTED_LOCUS_REGEX.matches(raw)) return null
                return raw
            }

            fun flushCurrent() {
                val pkg = currentPackage
                val id = activeId
                if (pkg != null && id != null && (packageFilter == null || pkg == packageFilter)) {
                    val label = (activeShortLabel ?: activeLongLabel ?: id)
                        .trim()
                        .removeSurrounding("\"")
                        .take(48)
                    if (seen.add("$pkg:$id")) {
                        discovered.add(
                            DiscoveredShortcut(
                                packageName = pkg,
                                shortcutId = id,
                                label = label,
                                locusId = activeLocus,
                                intentUri = activeIntentUri,
                                isDynamic = activeIsDynamic,
                                launchabilityVerified = false,
                                source = "dumpsys_unverified",
                            ),
                        )
                    }
                }
                activeId = null
                activeShortLabel = null
                activeLongLabel = null
                activeLocus = null
                activeIntentUri = null
                activeIsDynamic = false
            }

            for (rawLine in output.lineSequence()) {
                val line = rawLine.trim()
                PACKAGE_LINE_REGEX.find(line)?.let { match ->
                    flushCurrent()
                    currentPackage = match.groupValues[1]
                    return@let
                }

                if (line.startsWith("ShortcutInfo {")) {
                    flushCurrent()
                    activeId = SHORTCUT_ID_REGEX.find(line)?.groupValues?.get(1)
                    activeIsDynamic = line.contains("Dy") || line.contains("Ca") || line.contains("dynamic", ignoreCase = true)
                    SHORT_LABEL_REGEX.find(line)?.let { activeShortLabel = it.groupValues[1].trim() }
                    LONG_LABEL_REGEX.find(line)?.let { activeLongLabel = it.groupValues[1].trim() }
                    extractSanitizedLocus(line)?.let { activeLocus = it }
                    extractIntentUriFromLine(line)?.let { activeIntentUri = it }
                    continue
                }

                if (activeId != null) {
                    if (activeShortLabel == null) {
                        SHORT_LABEL_REGEX.find(line)?.let { activeShortLabel = it.groupValues[1].trim() }
                    }
                    if (activeLongLabel == null) {
                        LONG_LABEL_REGEX.find(line)?.let { activeLongLabel = it.groupValues[1].trim() }
                    }
                    if (activeLocus == null) {
                        extractSanitizedLocus(line)?.let { activeLocus = it }
                    }
                    if (activeIntentUri == null &&
                        (line.contains("intents=") || line.contains("Intent {") || line.contains("intent={"))
                    ) {
                        extractIntentUriFromLine(line)?.let { activeIntentUri = it }
                    }
                }
            }
            flushCurrent()
            return discovered
        }

        private fun extractUriFromIntentBody(body: String): String? {
            val dat = INTENT_DAT_REGEX.find(body)?.groupValues?.get(1)?.trim()
            if (!dat.isNullOrBlank() && !dat.equals("(has", ignoreCase = true)) {
                return dat
            }
            val cmp = INTENT_CMP_REGEX.find(body)?.groupValues?.get(1)?.trim()
            val act = INTENT_ACT_REGEX.find(body)?.groupValues?.get(1)?.trim()
            if (!cmp.isNullOrBlank()) {
                return buildString {
                    append("intent:#Intent;")
                    if (!act.isNullOrBlank()) append("action=").append(act).append(';')
                    append("component=").append(cmp).append(";end")
                }
            }
            return null
        }
    }
}
