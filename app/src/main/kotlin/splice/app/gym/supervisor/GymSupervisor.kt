package splice.app.gym.supervisor

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import splice.app.control.mount.ConsoleKey
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.daemonclient.MgmtKeyFile
import splice.daemonclient.MgmtKeyRead
import splice.daemonclient.http.GymControlClient
import splice.daemonclient.http.GymEnrollPrincipal
import splice.daemonclient.http.GymKeyVerifyReply
import splice.lifecycle.gym.GymChildSpawnSpec
import splice.lifecycle.gym.GymEvidenceFileResult
import splice.lifecycle.gym.GymKeyFileResult
import splice.lifecycle.gym.GymPosixBridge
import splice.lifecycle.gym.GymSpawnResult
import java.nio.charset.CharacterCodingException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

// why: 192 unpredictable bits keep this invocation distinct from every existing launch.
private const val OWNER_BYTES = 24

private val refusalCodes = setOf(
    "admin_key_forbidden",
    "non_ordinary_key",
    "invalid_or_inactive_key",
    "command_unavailable",
    "server_unavailable",
)

internal class GymSupervisor(
    private val controlPort: Int,
    private val bridge: GymPosixBridge,
    private val env: EnvReader,
    private val ioDispatcher: CoroutineDispatcher,
    private val management: MgmtKeyRead = MgmtKeyFile().read(env),
    private val readers: CoroutineDispatcher = ioDispatcher,
) {
    suspend fun run(config: GymSupervisorConfig): GymSupervisorResult = withContext(ioDispatcher) {
        when (management) {
            MgmtKeyRead.Absent -> GymSupervisorResult("management_key_missing")
            is MgmtKeyRead.Unreadable -> GymSupervisorResult("management_key_unreadable")
            is MgmtKeyRead.Present -> preflight(config, management.key)
        }
    }

    private suspend fun preflight(config: GymSupervisorConfig, key: String): GymSupervisorResult {
        val inference = readKey(config) ?: return GymSupervisorResult("invalid_key_file")
        val refusal = localRefusal(config.child, key, inference)
        if (refusal != null) return GymSupervisorResult(refusal)
        return GymControlClient(controlPort, key).use { client ->
            verify(config, client, key, inference)
        }
    }

    private fun localRefusal(child: GymChildCommand, key: String, inference: String): String? = when {
        key.isEmpty() || key.any { it !in '!'..'~' } -> "invalid_management_key"
        privileged(key, inference) -> "privileged_key"
        child.containsKey(key) || child.containsKey(inference) -> "credential_in_arguments"
        else -> null
    }

    private suspend fun verify(
        config: GymSupervisorConfig,
        client: GymControlClient,
        key: String,
        inference: String,
    ): GymSupervisorResult {
        val reply = client.verifyNativeKey(inference, config.command)
        if (reply !is GymKeyVerifyReply.Eligible || reply.command != config.command) {
            val code = (reply as? GymKeyVerifyReply.Refused)?.reason?.takeIf { it in refusalCodes }
            return GymSupervisorResult(code ?: "key_verification_failed")
        }
        val principal = GymEnrollPrincipal(reply.keyId, reply.person, reply.command)
        return launch(config, client, principal, inference, GymSupervisorEnv.clean(env, key, inference))
    }

    private fun readKey(config: GymSupervisorConfig): String? {
        val read = bridge.readPrivateKeyFile(config.inferenceKeyFile) as? GymKeyFileResult.Read ?: return null
        return try {
            val text = read.bytes.decodeToString(throwOnInvalidSequence = true)
            text.removeSuffix("\n").let { if (text.endsWith("\r\n")) it.dropLast(1) else it }
                .takeUnless { it.isBlank() || it.any { c -> c.isISOControl() || c.isWhitespace() } }
        } catch (failure: CharacterCodingException) {
            HandledFailures.record("gym.key.encoding", failure)
            null
        } finally {
            read.bytes.fill(0)
        }
    }

    private fun privileged(key: String, inference: String): Boolean {
        val presented = inference.encodeToByteArray()
        val console = ConsoleKey.Derivation.forMgmt(key)
        val isManagement = MessageDigest.isEqual(key.encodeToByteArray(), presented)
        val isConsole = MessageDigest.isEqual(console.encodeToByteArray(), presented)
        return isManagement || isConsole
    }

    private suspend fun launch(
        config: GymSupervisorConfig,
        client: GymControlClient,
        principal: GymEnrollPrincipal,
        inference: String,
        cleanEnv: List<String>,
    ): GymSupervisorResult {
        val output = bridge.openPrivateEvidenceFile(config.outputPath) as? GymEvidenceFileResult.Opened
            ?: return GymSupervisorResult("evidence_open_failed")
        return output.file.use { file ->
            val bytes = ByteArray(OWNER_BYTES).also(SecureRandom()::nextBytes)
            val owner = "gym-sup-" + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            val enrollment = GymSupervisorEnrollment(config, principal, inference, owner)
            val spec = with(config.child) { GymChildSpawnSpec(execPath, argv, cleanEnv, workDir) }
            val started = bridge.spawnWithFd5(spec) as? GymSpawnResult.Started
                ?: return GymSupervisorResult("spawn_failed")
            started.child.use { child ->
                GymSupervisorRun(client, enrollment, GymRunIo(child, file), readers).run()
            }
        }
    }
}
