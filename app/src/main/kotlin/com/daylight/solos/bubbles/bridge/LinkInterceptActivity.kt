package com.daylight.solos.bubbles.bridge

import android.app.Activity
import android.content.Intent
import android.os.Bundle

/**
 * Payload emitted by [LinkInterceptActivity] when a human taps a link (`ACTION_VIEW`) or shares
 * a URL (`ACTION_SEND`) from a reading, messaging, or notes app.
 */
data class InterceptedLink(
    val url: String,
    val sourceAction: String,
    val sharedTitle: String? = null,
    val referrerPackage: String? = null,
    val interceptedAtEpochMs: Long = System.currentTimeMillis(),
)

/**
 * Transparent Flynx-style link interceptor Activity (`Theme.Translucent.NoTitleBar`).
 *
 * Captures `ACTION_VIEW` (`http`/`https`) and `ACTION_SEND` (`text/plain` URL extraction),
 * immediately emits the URL to the control plane (`ACTION_STAGE_LINK`) so it stages quietly into
 * `collapsed_dock` with `LinkLoadState.QUEUED`, and exits via `finish()` + zero transition
 * (`overridePendingTransition(0, 0)`) so the user never loses focus in their reading app.
 */
class LinkInterceptActivity : Activity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val url = extractUrlFromIntent(intent)
        if (url != null) {
            val sharedTitle = intent?.getStringExtra(Intent.EXTRA_SUBJECT)?.trim()?.take(160)
            val referrerPkg = referrer?.host?.takeIf { it.isNotBlank() }
            val intercepted = InterceptedLink(
                url = url,
                sourceAction = intent?.action ?: Intent.ACTION_VIEW,
                sharedTitle = sharedTitle,
                referrerPackage = referrerPkg,
            )

            // 1. Fast in-process callback if BubblesControlPlaneService registered a handler.
            val handledInProcess = runCatching {
                onLinkIntercepted?.invoke(intercepted) ?: false
            }.getOrDefault(false)

            // 2. Otherwise dispatch explicit Intent(ACTION_STAGE_LINK) to BubblesControlPlaneService
            //    without creating a compile-time dependency on controlplane internals.
            if (!handledInProcess) {
                dispatchToControlPlaneService(intercepted)
            }
        }

        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun dispatchToControlPlaneService(intercepted: InterceptedLink) {
        val serviceIntent = Intent(ACTION_STAGE_LINK).apply {
            setClassName(packageName, CONTROL_PLANE_SERVICE_CLASS)
            putExtra(EXTRA_URL, intercepted.url)
            putExtra(EXTRA_SOURCE_ACTION, intercepted.sourceAction)
            intercepted.sharedTitle?.let { putExtra(EXTRA_TITLE, it) }
            intercepted.referrerPackage?.let { putExtra(EXTRA_REFERRER_PACKAGE, it) }
        }
        val started = runCatching {
            startService(serviceIntent)
            true
        }.getOrDefault(false)

        if (!started) {
            runCatching { startForegroundService(serviceIntent) }
        }

        // Also emit an explicit package-scoped broadcast for any decoupled listeners.
        val broadcast = Intent(ACTION_STAGE_LINK).apply {
            setPackage(packageName)
            putExtra(EXTRA_URL, intercepted.url)
            putExtra(EXTRA_SOURCE_ACTION, intercepted.sourceAction)
            intercepted.sharedTitle?.let { putExtra(EXTRA_TITLE, it) }
            intercepted.referrerPackage?.let { putExtra(EXTRA_REFERRER_PACKAGE, it) }
        }
        runCatching { sendBroadcast(broadcast) }
    }

    companion object {
        const val ACTION_STAGE_LINK: String = "com.daylight.solos.bubbles.ACTION_STAGE_LINK"

        /** Backward-compatible alias for [ACTION_STAGE_LINK]. */
        const val ACTION_ENQUEUE_LINK: String = ACTION_STAGE_LINK

        const val EXTRA_URL: String = "url"
        const val EXTRA_TITLE: String = "title"
        const val EXTRA_SOURCE_ACTION: String = "source_action"
        const val EXTRA_REFERRER_PACKAGE: String = "referrer_package"

        private const val CONTROL_PLANE_SERVICE_CLASS: String =
            "com.daylight.solos.bubbles.controlplane.BubblesControlPlaneService"

        private val URL_REGEX = Regex("""https?://[^\s<>"{}|\\^`\[\]]+""", RegexOption.IGNORE_CASE)
        private val TRAILING_PUNCTUATION = charArrayOf('.', ',', ';', ':', '!', '?', ')', ']', '"', '\'')

        /**
         * Optional in-process listener wired by `BubblesControlPlaneService` for sub-millisecond
         * link staging. Return `true` if handled directly.
         */
        @Volatile
        var onLinkIntercepted: ((InterceptedLink) -> Boolean)? = null

        fun extractUrlFromIntent(intent: Intent?): String? {
            intent ?: return null
            return when (intent.action) {
                Intent.ACTION_VIEW -> {
                    val data = intent.dataString?.trim() ?: return null
                    if (data.startsWith("http://", ignoreCase = true) ||
                        data.startsWith("https://", ignoreCase = true)
                    ) {
                        data
                    } else {
                        null
                    }
                }
                Intent.ACTION_SEND -> {
                    val sharedText = intent.getStringExtra(Intent.EXTRA_TEXT)
                        ?: intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString()
                        ?: return null
                    extractFirstHttpUrl(sharedText)
                }
                else -> null
            }
        }

        fun extractFirstHttpUrl(text: String): String? {
            val raw = URL_REGEX.find(text)?.value ?: return null
            return raw.trimEnd(*TRAILING_PUNCTUATION).takeIf {
                it.startsWith("http://", ignoreCase = true) || it.startsWith("https://", ignoreCase = true)
            }
        }
    }
}
