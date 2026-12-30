package com.daylight.solos.bubbles.bridge

import java.io.InputStream
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * Structured output from a shell command executed via `su 0`.
 */
data class ShellCommandResult(
    val exitCode: Int,
    val stdout: String,
    val stderr: String,
    val timedOut: Boolean = false,
) {
    val isSuccess: Boolean get() = !timedOut && exitCode == 0
}

/**
 * Abstraction for executing privileged Android 13 shell commands (`su 0`) on rooted DC-1 tablets.
 * Injectable so bridge components remain unit-testable without invoking real processes.
 */
interface ShellCommandExecutor {
    fun runSu(command: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS): ShellCommandResult
    fun isRootAvailable(): Boolean

    companion object {
        const val DEFAULT_TIMEOUT_MS: Long = 2_500L
    }
}

/**
 * Default Android `su 0` shell executor with bounded chunked readers, guaranteed stream/process
 * cleanup on timeout, and expiring root capability caching.
 */
class AndroidSuShellExecutor(
    private val rootCacheTtlMs: Long = DEFAULT_ROOT_CACHE_TTL_MS,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) : ShellCommandExecutor {

    private data class CachedRootProbe(
        val available: Boolean,
        val probedAtMs: Long,
    )

    private val rootAvailableCache = AtomicReference<CachedRootProbe?>(null)

    fun invalidateRootCache() {
        rootAvailableCache.set(null)
    }

    override fun isRootAvailable(): Boolean {
        val now = clockMs()
        val cached = rootAvailableCache.get()
        if (cached != null && (now - cached.probedAtMs) in 0L until rootCacheTtlMs) {
            return cached.available
        }
        val result = runSu("id", timeoutMs = 1_200L)
        val available = result.isSuccess && result.stdout.contains("uid=0")
        rootAvailableCache.set(CachedRootProbe(available = available, probedAtMs = clockMs()))
        return available
    }

    override fun runSu(command: String, timeoutMs: Long): ShellCommandResult {
        val effectiveTimeoutMs = timeoutMs.coerceAtLeast(100L)
        var process: Process? = null
        var outThread: Thread? = null
        var errThread: Thread? = null

        return try {
            val started = ProcessBuilder("su", "0", "sh", "-c", command).start()
            process = started

            // Close stdin immediately so child commands waiting on input never hang until timeout.
            runCatching { started.outputStream.close() }

            val stdoutBuilder = StringBuilder()
            val stderrBuilder = StringBuilder()

            outThread = Thread({
                drainBounded(started.inputStream, stdoutBuilder, MAX_OUTPUT_CHARS)
            }, "solos-su-stdout").apply {
                isDaemon = true
                start()
            }

            errThread = Thread({
                drainBounded(started.errorStream, stderrBuilder, MAX_OUTPUT_CHARS)
            }, "solos-su-stderr").apply {
                isDaemon = true
                start()
            }

            val finished = started.waitFor(effectiveTimeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                terminateProcessCleanly(started)
                closeStreamsQuietly(started)
                outThread.join(STREAM_JOIN_TIMEOUT_MS)
                errThread.join(STREAM_JOIN_TIMEOUT_MS)
                return ShellCommandResult(
                    exitCode = -1,
                    stdout = stdoutBuilder.toString().trim(),
                    stderr = "Command timed out after ${effectiveTimeoutMs}ms",
                    timedOut = true,
                )
            }

            outThread.join(STREAM_JOIN_NORMAL_MS)
            errThread.join(STREAM_JOIN_NORMAL_MS)
            ShellCommandResult(
                exitCode = started.exitValue(),
                stdout = stdoutBuilder.toString().trim(),
                stderr = stderrBuilder.toString().trim(),
                timedOut = false,
            )
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            process?.let { terminateProcessCleanly(it) }
            ShellCommandResult(
                exitCode = -1,
                stdout = "",
                stderr = "Command interrupted",
                timedOut = false,
            )
        } catch (t: Throwable) {
            process?.let { terminateProcessCleanly(it) }
            ShellCommandResult(
                exitCode = -1,
                stdout = "",
                stderr = t.message ?: t::class.java.simpleName,
            )
        } finally {
            process?.let { proc ->
                if (proc.isAlive) {
                    terminateProcessCleanly(proc)
                }
                closeStreamsQuietly(proc)
            }
            outThread?.let { if (it.isAlive) runCatching { it.join(100L) } }
            errThread?.let { if (it.isAlive) runCatching { it.join(100L) } }
        }
    }

    private fun drainBounded(stream: InputStream, dest: StringBuilder, maxChars: Int) {
        runCatching {
            InputStreamReader(stream, StandardCharsets.UTF_8).use { reader ->
                val buffer = CharArray(CHUNK_SIZE_CHARS)
                var totalRead = 0
                while (true) {
                    val count = reader.read(buffer)
                    if (count <= 0) break
                    val remaining = maxChars - dest.length
                    if (remaining > 0) {
                        dest.append(buffer, 0, minOf(count, remaining))
                    }
                    totalRead += count
                    // Hard drain cap to prevent an adversarial infinite stream from spinning forever.
                    if (totalRead >= MAX_DRAIN_CHARS) break
                }
            }
        }
    }

    private fun terminateProcessCleanly(process: Process) {
        runCatching {
            process.destroy()
            if (!process.waitFor(GRACEFUL_KILL_WAIT_MS, TimeUnit.MILLISECONDS)) {
                process.destroyForcibly()
                process.waitFor(FORCIBLE_KILL_WAIT_MS, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun closeStreamsQuietly(process: Process) {
        runCatching { process.outputStream.close() }
        runCatching { process.inputStream.close() }
        runCatching { process.errorStream.close() }
    }

    companion object {
        private const val MAX_OUTPUT_CHARS: Int = 262_144
        private const val MAX_DRAIN_CHARS: Int = 1_048_576
        private const val CHUNK_SIZE_CHARS: Int = 4_096
        private const val GRACEFUL_KILL_WAIT_MS: Long = 150L
        private const val FORCIBLE_KILL_WAIT_MS: Long = 500L
        private const val STREAM_JOIN_TIMEOUT_MS: Long = 200L
        private const val STREAM_JOIN_NORMAL_MS: Long = 350L
        const val DEFAULT_ROOT_CACHE_TTL_MS: Long = 30_000L
    }
}

/**
 * Strictly POSIX single-quotes a string argument for `sh -c`, stripping NUL characters so
 * untrusted metadata (package names, intent URIs, extras, grep patterns) cannot break out of quoting.
 */
internal fun shellSingleQuote(value: String): String {
    val sanitized = value.replace("\u0000", "")
    return "'" + sanitized.replace("'", "'\"'\"'") + "'"
}
