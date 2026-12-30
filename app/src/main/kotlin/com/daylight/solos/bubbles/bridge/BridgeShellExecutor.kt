package com.daylight.solos.bubbles.bridge

import java.io.BufferedReader
import java.io.InputStreamReader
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
 * Default Android `su 0` shell executor with bounded timeouts and non-throwing error handling.
 */
class AndroidSuShellExecutor : ShellCommandExecutor {
    private val rootAvailableCache = AtomicReference<Boolean?>(null)

    override fun isRootAvailable(): Boolean {
        rootAvailableCache.get()?.let { return it }
        val result = runSu("id", timeoutMs = 1_200L)
        val available = result.isSuccess && result.stdout.contains("uid=0")
        rootAvailableCache.set(available)
        return available
    }

    override fun runSu(command: String, timeoutMs: Long): ShellCommandResult {
        return try {
            val process = ProcessBuilder("su", "0", "sh", "-c", command).start()
            val stdoutBuilder = StringBuilder()
            val stderrBuilder = StringBuilder()

            val outThread = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(process.inputStream)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            if (stdoutBuilder.length < MAX_OUTPUT_CHARS) {
                                stdoutBuilder.append(line).append('\n')
                            }
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            val errThread = Thread {
                runCatching {
                    BufferedReader(InputStreamReader(process.errorStream)).use { reader ->
                        var line: String?
                        while (reader.readLine().also { line = it } != null) {
                            if (stderrBuilder.length < MAX_OUTPUT_CHARS) {
                                stderrBuilder.append(line).append('\n')
                            }
                        }
                    }
                }
            }.apply { isDaemon = true; start() }

            val finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)
            if (!finished) {
                process.destroyForcibly()
                outThread.join(150L)
                errThread.join(150L)
                return ShellCommandResult(
                    exitCode = -1,
                    stdout = stdoutBuilder.toString().trim(),
                    stderr = "Command timed out after ${timeoutMs}ms",
                    timedOut = true,
                )
            }

            outThread.join(250L)
            errThread.join(250L)
            ShellCommandResult(
                exitCode = process.exitValue(),
                stdout = stdoutBuilder.toString().trim(),
                stderr = stderrBuilder.toString().trim(),
                timedOut = false,
            )
        } catch (t: Throwable) {
            ShellCommandResult(
                exitCode = -1,
                stdout = "",
                stderr = t.message ?: t::class.java.simpleName,
            )
        }
    }

    companion object {
        private const val MAX_OUTPUT_CHARS: Int = 262_144
    }
}

internal fun shellSingleQuote(value: String): String =
    "'" + value.replace("'", "'\"'\"'") + "'"
