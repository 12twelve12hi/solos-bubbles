package com.daylight.solos.bubbles.bridge

import android.app.ActivityOptions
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
    fun toCoreAvailableTarget(): AvailableTarget = AvailableTarget(
        kind = kind,
        packageName = target.packageName,
        label = label,
        component = target.component,
        intentUri = target.intentUri,
        shortcutId = target.shortcutId,
        locusId = target.locusId,
        conversationKey = target.conversationKey,
        url = target.link?.url,
        isResizable = resizeable,
        source = when (source) {
            TargetSource.INSTALLED_APP -> "installed_app"
            TargetSource.ACTIVE_NOTIFICATION -> "active_notification"
            TargetSource.DYNAMIC_SHORTCUT -> "dynamic_shortcut"
            TargetSource.LOCUS_HISTORY -> "locus_history"
            TargetSource.MICRO_TOOL_BUILTIN -> "micro_tool_builtin"
        },
        subtitle = subtitle,
        unreadCount = unreadCount,
    )
}

/**
 * Dynamic or cached Android ShortcutInfo discovered via [LauncherApps] or `su 0 dumpsys shortcut`.
 */
data class DiscoveredShortcut(
    val packageName: String,
    val shortcutId: String,
    val label: String,
    val locusId: String? = null,
    val intentUri: String? = null,
    val isDynamic: Boolean = true,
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
)

/**
 * Resolves Targeted Conversation Bubbles on-demand without waiting for a live notification, and
 * enumerates available targets (installed launchable apps with resizability, active conversation
 * notifications, discovered dynamic shortcuts, and built-in micro-tools).
 *
 * Resolution tiers for [pinConversationOnDemand]:
 *  1. Live notification [android.app.PendingIntent] via [BubbleNotificationListenerService]
 *  2. Android 13 [LauncherApps] shortcut query/launch (when permitted)
 *  3. Known deep-link URI templates (`tg://`, `mailto:`, `https://`, `sms:`, custom `intentUri`)
 *  4. Optional rooted `su 0 dumpsys shortcut` parser discovering dynamic/cached [ShortcutInfo]
 */
class ConversationTargetResolver(
    private val context: Context,
    private val freeformLauncher: FreeformTaskLauncher = FreeformTaskLauncher(context),
    private val shell: ShellCommandExecutor = AndroidSuShellExecutor(),
) : AvailableTargetProvider {

    /**
     * Direct implementation of [AvailableTargetProvider] so `RpcDispatcher(engine, targetResolver)`
     * can be wired with zero glue code.
     */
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
     * Looks up a matching active conversation notification strictly from privacy-filtered metadata.
     */
    fun resolveFromActiveNotifications(
        packageName: String,
        shortcutId: String? = null,
        locusId: String? = null,
        conversationKey: String? = null,
        contactName: String? = null,
    ): ActiveConversationNotification? {
        return BubbleNotificationListenerService.activeConversations.values.firstOrNull { conv ->
            matchesConversation(conv, packageName, shortcutId, locusId, conversationKey, contactName)
        }
    }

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
    ): ConversationPinResult {
        // Tier A: Active notification (with live PendingIntent if present).
        val activeNotif = resolveFromActiveNotifications(
            packageName = packageName,
            shortcutId = shortcutId,
            locusId = locusId,
            conversationKey = conversationKey,
            contactName = contactName,
        )
        if (activeNotif != null) {
            val target = BubbleTarget(
                packageName = activeNotif.packageName,
                shortcutId = activeNotif.shortcutId ?: shortcutId,
                locusId = activeNotif.locusId ?: locusId,
                conversationKey = activeNotif.notificationKey,
                intentUri = intentUri,
            )
            val launched = if (launchImmediately && activeNotif.hasContentIntent) {
                BubbleNotificationListenerService.launchContentIntent(activeNotif.notificationKey, boundsPx)
            } else {
                false
            }
            return ConversationPinResult(
                ok = true,
                target = target,
                label = activeNotif.conversationTitle,
                tier = ConversationResolutionTier.ACTIVE_NOTIFICATION_PENDING_INTENT,
                launched = launched,
                notificationKey = activeNotif.notificationKey,
                message = "Resolved via active MessagingStyle notification.",
            )
        }

        // Tier B: LauncherApps dynamic/cached shortcut query & launch (when host is permitted).
        val launcherShortcut = findLauncherAppsShortcut(
            packageName = packageName,
            shortcutId = shortcutId,
            locusId = locusId,
            contactName = contactName,
        )
        if (launcherShortcut != null) {
            val target = BubbleTarget(
                packageName = packageName,
                shortcutId = launcherShortcut.id,
                locusId = launcherShortcut.locusId?.id ?: locusId,
                conversationKey = "$packageName:${launcherShortcut.id}",
                intentUri = intentUri,
            )
            val launched = if (launchImmediately) {
                startLauncherAppsShortcut(packageName, launcherShortcut.id, boundsPx)
            } else {
                false
            }
            val label = launcherShortcut.shortLabel?.toString()
                ?: launcherShortcut.longLabel?.toString()
                ?: contactName
                ?: launcherShortcut.id
            return ConversationPinResult(
                ok = true,
                target = target,
                label = label,
                tier = ConversationResolutionTier.LAUNCHER_APPS_SHORTCUT,
                launched = launched,
                message = "Resolved via Android LauncherApps ShortcutInfo.",
            )
        }

        // Tier C: Explicit intentUri or known deep-link URI templates (`tg://`, `mailto:`, `https://`, etc.).
        val resolvedDeepLink = resolveDeepLinkTemplate(
            packageName = packageName,
            explicitIntentUri = intentUri,
            contactName = contactName,
            shortcutId = shortcutId,
        )
        if (resolvedDeepLink != null) {
            val target = BubbleTarget(
                packageName = packageName,
                intentUri = resolvedDeepLink,
                shortcutId = shortcutId,
                locusId = locusId,
                conversationKey = conversationKey ?: "$packageName:${shortcutId ?: contactName ?: resolvedDeepLink.hashCode()}",
            )
            val launched = if (launchImmediately) {
                launchUriTarget(target, boundsPx)
            } else {
                false
            }
            return ConversationPinResult(
                ok = true,
                target = target,
                label = contactName ?: shortcutId ?: packageName,
                tier = ConversationResolutionTier.DEEP_LINK_TEMPLATE,
                launched = launched,
                message = "Resolved via deep-link URI template.",
            )
        }

        // Tier D: Optional `su 0 dumpsys shortcut` discovery for quiet/non-notified conversations.
        val discovered = discoverShortcutsViaDumpsys(packageFilter = packageName).firstOrNull { sc ->
            (shortcutId != null && sc.shortcutId == shortcutId) ||
                (locusId != null && sc.locusId == locusId) ||
                (!contactName.isNullOrBlank() && sc.label.contains(contactName, ignoreCase = true))
        }
        if (discovered != null) {
            val target = BubbleTarget(
                packageName = discovered.packageName,
                shortcutId = discovered.shortcutId,
                locusId = discovered.locusId ?: locusId,
                conversationKey = "${discovered.packageName}:${discovered.shortcutId}",
                intentUri = discovered.intentUri,
            )
            val launched = if (launchImmediately) {
                launchShortcutViaTargetOrRoot(target, boundsPx)
            } else {
                false
            }
            return ConversationPinResult(
                ok = true,
                target = target,
                label = discovered.label.ifBlank { contactName ?: discovered.shortcutId },
                tier = ConversationResolutionTier.ROOT_DUMPSYS_SHORTCUT,
                launched = launched,
                message = "Resolved via rooted dumpsys shortcut discovery.",
            )
        }

        // Tier E: Previously observed conversation metadata from NotificationListener recent history.
        val recent = BubbleNotificationListenerService.listKnownConversations(includeInactiveRecent = true)
            .firstOrNull { conv ->
                matchesConversation(conv, packageName, shortcutId, locusId, conversationKey, contactName)
            }
        if (recent != null) {
            val target = BubbleTarget(
                packageName = recent.packageName,
                shortcutId = recent.shortcutId ?: shortcutId,
                locusId = recent.locusId ?: locusId,
                conversationKey = recent.notificationKey,
            )
            val launched = if (launchImmediately) {
                launchShortcutViaTargetOrRoot(target, boundsPx)
            } else {
                false
            }
            return ConversationPinResult(
                ok = true,
                target = target,
                label = recent.conversationTitle,
                tier = ConversationResolutionTier.RECENT_NOTIFICATION_METADATA,
                launched = launched,
                notificationKey = recent.notificationKey,
                message = "Resolved via cached recent conversation metadata.",
            )
        }

        // Tier F: Graceful fallback to installed app launcher if package exists.
        val appLaunchIntent = context.packageManager.getLaunchIntentForPackage(packageName)
        if (appLaunchIntent != null) {
            val target = BubbleTarget(
                packageName = packageName,
                shortcutId = shortcutId,
                locusId = locusId,
                conversationKey = conversationKey ?: "$packageName:${contactName ?: "main"}",
            )
            val launched = if (launchImmediately) {
                freeformLauncher.launchInFreeform(target).ok
            } else {
                false
            }
            val appLabel = getAppLabel(packageName)
            return ConversationPinResult(
                ok = true,
                target = target,
                label = contactName ?: appLabel ?: packageName,
                tier = ConversationResolutionTier.APP_FALLBACK,
                launched = launched,
                message = "Conversation shortcut not active; fell back to app entry for $packageName.",
            )
        }

        return ConversationPinResult(
            ok = false,
            tier = ConversationResolutionTier.NOT_FOUND,
            message = "No conversation shortcut, deep-link, or installed package found for $packageName.",
        )
    }

    /**
     * Launches an already-staged conversation [BubbleTarget] into its specific thread when
     * expanding from `collapsed_dock`.
     */
    fun launchConversation(target: BubbleTarget, boundsPx: Rect? = null): ConversationPinResult {
        return pinConversationOnDemand(
            packageName = target.packageName,
            shortcutId = target.shortcutId,
            locusId = target.locusId,
            conversationKey = target.conversationKey,
            intentUri = target.intentUri,
            launchImmediately = true,
            boundsPx = boundsPx,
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
                    subtitle = getAppLabel(sc.packageName) ?: sc.packageName,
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
        return shortcuts.firstOrNull { info ->
            (shortcutId != null && info.id == shortcutId) ||
                (locusId != null && info.locusId?.id == locusId) ||
                (!contactName.isNullOrBlank() && (
                    info.shortLabel?.toString()?.contains(contactName, ignoreCase = true) == true ||
                        info.longLabel?.toString()?.contains(contactName, ignoreCase = true) == true
                    ))
        }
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

    private fun launchUriTarget(target: BubbleTarget, boundsPx: Rect?): Boolean {
        val uri = target.intentUri ?: return false
        val intent = runCatching {
            if (uri.startsWith("intent:")) {
                Intent.parseUri(uri, Intent.URI_INTENT_SCHEME)
            } else {
                Intent(Intent.ACTION_VIEW, Uri.parse(uri)).apply {
                    if (target.packageName.isNotBlank() && !uri.startsWith("http://") && !uri.startsWith("https://")) {
                        setPackage(target.packageName)
                    }
                }
            }
        }.getOrNull() ?: return false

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
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCH_ADJACENT)
        return runCatching {
            context.startActivity(intent, options.toBundle())
            true
        }.getOrDefault(false)
    }

    private fun launchShortcutViaTargetOrRoot(target: BubbleTarget, boundsPx: Rect?): Boolean {
        if (!target.shortcutId.isNullOrBlank() &&
            startLauncherAppsShortcut(target.packageName, target.shortcutId!!, boundsPx)
        ) {
            return true
        }
        if (!target.intentUri.isNullOrBlank() && launchUriTarget(target, boundsPx)) {
            return true
        }
        return freeformLauncher.launchInFreeform(target).ok
    }

    private fun matchesConversation(
        conv: ActiveConversationNotification,
        packageName: String,
        shortcutId: String?,
        locusId: String?,
        conversationKey: String?,
        contactName: String?,
    ): Boolean {
        if (conv.packageName != packageName) return false
        if (!conversationKey.isNullOrBlank() && conv.notificationKey == conversationKey) return true
        if (!shortcutId.isNullOrBlank() && conv.shortcutId == shortcutId) return true
        if (!locusId.isNullOrBlank() && conv.locusId == locusId) return true
        if (!contactName.isNullOrBlank() && conv.conversationTitle.contains(contactName, ignoreCase = true)) {
            return true
        }
        return false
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
        private val INTENT_URI_REGEX = Regex("""intent=\{\s*([^}]+)\s*\}""")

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
                if (trimmed.startsWith("tg://") ||
                    trimmed.startsWith("mailto:") ||
                    trimmed.startsWith("https://") ||
                    trimmed.startsWith("http://") ||
                    trimmed.startsWith("sms:") ||
                    trimmed.startsWith("smsto:") ||
                    trimmed.startsWith("intent:") ||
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
                    } else {
                        "tg://resolve?domain=$clean"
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
         * Pure parser for Android 13 `dumpsys shortcut` output to discover dynamic and cached
         * conversation [ShortcutInfo] entries without needing `LauncherApps` host privileges.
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
                    LOCUS_ID_REGEX.find(line)?.let { m ->
                        activeLocus = m.groupValues[1].ifBlank { m.groupValues[2] }.takeIf { it.isNotBlank() }
                    }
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
                        LOCUS_ID_REGEX.find(line)?.let { m ->
                            activeLocus = m.groupValues[1].ifBlank { m.groupValues[2] }.takeIf { it.isNotBlank() }
                        }
                    }
                    if (activeIntentUri == null && line.contains("intent={")) {
                        INTENT_URI_REGEX.find(line)?.let { m ->
                            val raw = m.groupValues[1]
                            val dat = Regex("""dat=([^\s]+)""").find(raw)?.groupValues?.get(1)
                            if (!dat.isNullOrBlank()) {
                                activeIntentUri = dat
                            }
                        }
                    }
                }
            }
            flushCurrent()
            return discovered
        }
    }
}
