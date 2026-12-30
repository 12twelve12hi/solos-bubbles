package com.daylight.solos.bubbles.bridge

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import java.net.URI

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
 * immediately emits the normalized URL to the control plane (`ACTION_STAGE_LINK`) so it stages
 * quietly into `collapsed_dock` with `LinkLoadState.QUEUED`, and exits via `finish()` + zero
 * transition (`overridePendingTransition(0, 0)`) so the user never loses focus in their reading app.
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

            // 2. Otherwise dispatch explicit Intent(ACTION_STAGE_LINK) directly to
            //    BubblesControlPlaneService without creating a compile-time dependency.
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
        private val SIMPLE_TRAILING_PUNCTUATION = setOf('.', ',', ';', ':', '!', '?', '"', '\'')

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
                    normalizeHttpUrl(data)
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

        /**
         * Extracts the first valid HTTP/HTTPS URL from shared text while preserving balanced
         * parentheses (e.g. `https://en.wikipedia.org/wiki/Kotlin_(programming_language)`).
         */
        fun extractFirstHttpUrl(text: String): String? {
            val raw = URL_REGEX.find(text)?.value ?: return null
            val trimmed = trimTrailingSentencePunctuation(raw)
            return normalizeHttpUrl(trimmed)
        }

        /**
         * Validates and normalizes an HTTP/HTTPS URL: lowercases scheme & host while preserving
         * case-sensitive path/query semantics and requiring a non-blank host.
         */
        fun normalizeHttpUrl(rawUrl: String): String? {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return null
            val schemeIdx = trimmed.indexOf("://")
            if (schemeIdx <= 0) return null
            val scheme = trimmed.substring(0, schemeIdx).lowercase()
            if (scheme != "http" && scheme != "https") return null

            val rest = trimmed.substring(schemeIdx + 3)
            if (rest.isBlank()) return null

            val slashIdx = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
            val authority = if (slashIdx >= 0) rest.substring(0, slashIdx) else rest
            val suffix = if (slashIdx >= 0) rest.substring(slashIdx) else ""
            if (authority.isBlank()) return null

            val normalized = "$scheme://${authority.lowercase()}$suffix"
            val parsedHost = runCatching { URI(normalized).host }.getOrNull()
                ?: authority.substringAfter('@').substringBefore(':').lowercase()
            if (parsedHost.isBlank() || parsedHost.contains(' ')) return null
            return normalized
        }

        private fun trimTrailingSentencePunctuation(candidate: String): String {
            var end = candidate.length
            while (end > 0) {
                val ch = candidate[end - 1]
                when {
                    ch in SIMPLE_TRAILING_PUNCTUATION -> end--
                    ch == ')' -> {
                        val sub = candidate.substring(0, end)
                        val opens = sub.count { it == '(' }
                        val closes = sub.count { it == ')' }
                        if (closes > opens) end-- else break
                    }
                    ch == ']' -> {
                        val sub = candidate.substring(0, end)
                        val opens = sub.count { it == '[' }
                        val closes = sub.count { it == ']' }
                        if (closes > opens) end-- else break
                    }
                    else -> break
                }
            }
            return candidate.substring(0, end)
        }
    }
}
