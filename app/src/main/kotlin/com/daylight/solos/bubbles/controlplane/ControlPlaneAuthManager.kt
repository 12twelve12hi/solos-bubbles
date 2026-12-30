package com.daylight.solos.bubbles.controlplane

import android.system.Os
import android.util.Log
import com.daylight.solos.bubbles.core.model.ActorKind
import com.daylight.solos.bubbles.core.rpc.BubblesJson
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.ConcurrentHashMap

/**
 * Manages cryptographically random bearer tokens and server-side principal binding for the
 * Sol:OS Bubbles Control Plane.
 *
 * Security invariants:
 * - Standard agent token (`filesDir/controlplane_token`, mode 0600) is strictly bound server-side
 *   to [ActorKind.AI]. Callers authenticating with it can NEVER self-assert `human` or `system`.
 * - Distinct local operator/ADB token (`filesDir/operator_token`, mode 0600) is the ONLY HTTP/ADB
 *   credential authorized to act as [ActorKind.HUMAN] or [ActorKind.SYSTEM].
 * - Optional per-agent tokens (`filesDir/agent_tokens.json`, mode 0600) bind a token to both
 *   [ActorKind.AI] and a specific `agentId`.
 * - All token comparisons use constant-time [MessageDigest.isEqual].
 */
class ControlPlaneAuthManager private constructor(
    private val storageDir: File?,
    initialAgentToken: String,
    initialOperatorToken: String,
    initialPerAgentTokens: Map<String, String> = emptyMap(),
) {
    sealed class AuthOutcome {
        data class Authorized(
            val actor: ActorKind,
            val agentId: String?,
            val isOperator: Boolean,
        ) : AuthOutcome()

        data class Unauthorized(val message: String) : AuthOutcome()
        data class Forbidden(val message: String) : AuthOutcome()
    }

    @Volatile
    private var agentTokenValue: String = initialAgentToken

    @Volatile
    private var operatorTokenValue: String = initialOperatorToken

    private val perAgentTokens = ConcurrentHashMap<String, String>().apply {
        putAll(initialPerAgentTokens)
    }

    fun agentToken(): String = agentTokenValue

    fun operatorToken(): String = operatorTokenValue

    fun registerPerAgentToken(agentId: String, token: String = generateHexToken()): String {
        val cleanId = agentId.trim()
        require(cleanId.isNotEmpty()) { "agentId must not be blank" }
        require(token.isNotBlank()) { "token must not be blank" }
        perAgentTokens[cleanId] = token
        persistPerAgentTokens()
        return token
    }

    fun revokePerAgentToken(agentId: String): Boolean {
        val removed = perAgentTokens.remove(agentId.trim()) != null
        if (removed) persistPerAgentTokens()
        return removed
    }

    fun rotateAgentToken(): String {
        val fresh = generateHexToken()
        agentTokenValue = fresh
        storageDir?.let { writeTokenFileAtomic(File(it, AGENT_TOKEN_FILENAME), fresh) }
        return fresh
    }

    fun rotateOperatorToken(): String {
        val fresh = generateHexToken()
        operatorTokenValue = fresh
        storageDir?.let { writeTokenFileAtomic(File(it, OPERATOR_TOKEN_FILENAME), fresh) }
        return fresh
    }

    /**
     * Authenticates a bearer token and binds the effective [ActorKind] and `agentId` server-side.
     *
     * @param bearerToken Extracted bearer token (from `Authorization: Bearer ...` or ADB extra).
     * @param requestedActor Optional actor requested by client headers/body.
     * @param requestedAgentId Optional agentId supplied by client headers/body.
     * @param requireAgentIdForAi When true, AI-bound tokens must include a non-blank `agentId`.
     */
    fun authenticate(
        bearerToken: String?,
        requestedActor: ActorKind? = null,
        requestedAgentId: String? = null,
        requireAgentIdForAi: Boolean = true,
    ): AuthOutcome {
        val token = bearerToken?.trim()
        if (token.isNullOrEmpty()) {
            return AuthOutcome.Unauthorized("Missing Authorization bearer token.")
        }

        val cleanAgentId = requestedAgentId?.trim()?.takeIf { it.isNotEmpty() }

        // 1. Check explicit local operator token (sole token allowed to assert HUMAN or SYSTEM).
        if (constantTimeEquals(token, operatorTokenValue)) {
            val resolvedActor = requestedActor ?: ActorKind.HUMAN
            if (resolvedActor == ActorKind.AI && requireAgentIdForAi && cleanAgentId == null) {
                return AuthOutcome.Forbidden("AI caller must provide a non-blank X-Agent-Id or caller.agentId.")
            }
            return AuthOutcome.Authorized(
                actor = resolvedActor,
                agentId = cleanAgentId ?: if (resolvedActor == ActorKind.HUMAN) "human-operator" else null,
                isOperator = true,
            )
        }

        // 2. Check per-agent bound tokens (bound to ActorKind.AI + exact agentId).
        var matchedBoundAgentId: String? = null
        for ((boundId, boundToken) in perAgentTokens.entries) {
            if (constantTimeEquals(token, boundToken)) {
                matchedBoundAgentId = boundId
            }
        }
        if (matchedBoundAgentId != null) {
            if (requestedActor == ActorKind.HUMAN || requestedActor == ActorKind.SYSTEM) {
                return AuthOutcome.Forbidden(
                    "Agent bearer token is bound to actor=ai and cannot assert actor=${requestedActor.name.lowercase()}.",
                )
            }
            if (cleanAgentId != null && cleanAgentId != matchedBoundAgentId) {
                return AuthOutcome.Forbidden(
                    "Per-agent bearer token is bound to '$matchedBoundAgentId' and cannot act as '$cleanAgentId'.",
                )
            }
            return AuthOutcome.Authorized(
                actor = ActorKind.AI,
                agentId = matchedBoundAgentId,
                isOperator = false,
            )
        }

        // 3. Check standard AI control-plane bearer token (strictly bound to ActorKind.AI).
        if (constantTimeEquals(token, agentTokenValue)) {
            if (requestedActor == ActorKind.HUMAN || requestedActor == ActorKind.SYSTEM) {
                return AuthOutcome.Forbidden(
                    "Agent bearer token is bound to actor=ai and cannot assert actor=${requestedActor.name.lowercase()}.",
                )
            }
            if (requireAgentIdForAi && cleanAgentId == null) {
                return AuthOutcome.Forbidden(
                    "AI bearer token requires a non-blank X-Agent-Id header or caller.agentId.",
                )
            }
            return AuthOutcome.Authorized(
                actor = ActorKind.AI,
                agentId = cleanAgentId,
                isOperator = false,
            )
        }

        return AuthOutcome.Unauthorized("Invalid bearer token.")
    }

    private fun persistPerAgentTokens() {
        val dir = storageDir ?: return
        val file = File(dir, AGENT_TOKENS_FILENAME)
        runCatching {
            val encoded = BubblesJson.encodeToString(
                MapSerializer(String.serializer(), String.serializer()),
                perAgentTokens.toMap(),
            )
            writeTokenFileAtomic(file, encoded)
        }.onFailure { err ->
            runCatching { Log.w(TAG, "Failed persisting per-agent tokens: ${err.message}") }
        }
    }

    companion object {
        const val AGENT_TOKEN_FILENAME: String = "controlplane_token"
        const val OPERATOR_TOKEN_FILENAME: String = "operator_token"
        const val AGENT_TOKENS_FILENAME: String = "agent_tokens.json"

        private const val TAG: String = "SolOsBubblesAuth"
        private const val TOKEN_BYTES: Int = 32
        private val secureRandom = SecureRandom()

        fun createPersistent(filesDir: File): ControlPlaneAuthManager {
            filesDir.mkdirs()
            val agentFile = File(filesDir, AGENT_TOKEN_FILENAME)
            val operatorFile = File(filesDir, OPERATOR_TOKEN_FILENAME)
            val perAgentFile = File(filesDir, AGENT_TOKENS_FILENAME)

            val agentTok = readOrCreateToken(agentFile)
            val operatorTok = readOrCreateToken(operatorFile)
            val perAgentMap = if (perAgentFile.isFile) {
                runCatching {
                    BubblesJson.decodeFromString(
                        MapSerializer(String.serializer(), String.serializer()),
                        perAgentFile.readText(StandardCharsets.UTF_8),
                    )
                }.getOrDefault(emptyMap())
            } else {
                emptyMap()
            }
            return ControlPlaneAuthManager(
                storageDir = filesDir,
                initialAgentToken = agentTok,
                initialOperatorToken = operatorTok,
                initialPerAgentTokens = perAgentMap,
            )
        }

        fun createInMemory(
            agentToken: String = generateHexToken(),
            operatorToken: String = generateHexToken(),
            perAgentTokens: Map<String, String> = emptyMap(),
        ): ControlPlaneAuthManager = ControlPlaneAuthManager(
            storageDir = null,
            initialAgentToken = agentToken,
            initialOperatorToken = operatorToken,
            initialPerAgentTokens = perAgentTokens,
        )

        fun generateHexToken(numBytes: Int = TOKEN_BYTES): String {
            val bytes = ByteArray(numBytes)
            secureRandom.nextBytes(bytes)
            val sb = StringBuilder(numBytes * 2)
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                sb.append(HEX_CHARS[v ushr 4])
                sb.append(HEX_CHARS[v and 0x0F])
            }
            return sb.toString()
        }

        fun constantTimeEquals(a: String?, b: String?): Boolean {
            if (a == null || b == null) return false
            val ba = a.toByteArray(StandardCharsets.UTF_8)
            val bb = b.toByteArray(StandardCharsets.UTF_8)
            if (ba.isEmpty() || bb.isEmpty()) return false
            return MessageDigest.isEqual(ba, bb)
        }

        private fun readOrCreateToken(file: File): String {
            if (file.isFile) {
                val existing = runCatching { file.readText(StandardCharsets.UTF_8).trim() }.getOrNull()
                if (!existing.isNullOrBlank() && existing.length >= 32) {
                    applyOwnerOnlyPermissions(file)
                    return existing
                }
            }
            val fresh = generateHexToken()
            writeTokenFileAtomic(file, fresh)
            return fresh
        }

        internal fun writeTokenFileAtomic(target: File, content: String) {
            target.parentFile?.mkdirs()
            val tmp = File(target.parentFile, "${target.name}.tmp.${System.nanoTime()}")
            FileOutputStream(tmp).use { fos ->
                fos.write(content.toByteArray(StandardCharsets.UTF_8))
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            applyOwnerOnlyPermissions(tmp)
            if (!tmp.renameTo(target)) {
                target.writeText(content, StandardCharsets.UTF_8)
                tmp.delete()
            }
            applyOwnerOnlyPermissions(target)
        }

        internal fun applyOwnerOnlyPermissions(file: File) {
            val chmodOk = runCatching {
                Os.chmod(file.absolutePath, 384) // 0600 (rw-------)
                true
            }.getOrDefault(false)
            if (!chmodOk) {
                runCatching {
                    file.setReadable(false, false)
                    file.setWritable(false, false)
                    file.setExecutable(false, false)
                    file.setReadable(true, true)
                    file.setWritable(true, true)
                }
            }
        }

        private const val HEX_CHARS: String = "0123456789abcdef"
    }
}
