// NEW: the Context Getter (docs/specs/harness.md, decision 9) on a turn sent to a head's port: the gatherer is a real
// process, started by the head's own launch with a script in Claude Code's place, and what it found reaches the model.
package splice.harness

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.ClaudeConfigMaterializer
import splice.client.ClaudePolicy
import splice.client.wrap.ClaudeToRun
import splice.client.wrap.WrapStateRead
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.auth.Credentials
import splice.core.capability.CapabilityBuiltins
import splice.core.capability.CapabilityWork
import splice.core.capability.CapabilityWorker
import splice.core.head.Head
import splice.harness.workers.GathererHead
import splice.harness.workers.GathererHeads
import splice.launch.GatewayBearer
import splice.launch.HeadTrees
import splice.launch.LaunchGateway
import splice.launch.LaunchHead
import splice.launch.LaunchModels
import splice.launch.LaunchSignIn
import splice.launch.LaunchSpec
import splice.launch.recipe.HeadlessLaunch
import splice.launch.recipe.LaunchService
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class ContextGetterTest(@param:TempDir private val tmp: Path) {
    private val rig = CapabilityRig(tmp)
    private lateinit var head: Head

    @AfterEach
    fun close() = rig.close()

    @Test
    fun `a gatherer that writes more than a pipe holds before it reads its input still has its result placed`() =
        runBlocking {
            val asked = "#".repeat(PAST_A_PIPE)
            val brief = rig.capability("brief")
            val getter = brief.copy(
                limits = brief.limits.copy(timeoutS = LIMIT_S),
                work = CapabilityWork(CapabilityWorker.Builtin(CapabilityBuiltins.CONTEXT_GETTER), emptyList()),
            )
            val served = rig.head(
                listOf(getter),
                folder = Files.createDirectories(tmp.resolve("work")),
                workers = RigWorkers(gatherers = startedWith(WRITES_THEN_READS)),
            )
            head = served

            rig.send(served, Turn("s1", opening(asked)))

            assertEquals(listOf(asked, "read $PAST_A_PIPE"), firstUserTexts(rig.provider.single()))
        }

    /** The rig's head, launched with [script] in Claude Code's place. */
    private fun startedWith(script: String): GathererHeads {
        val claude = Files.writeString(tmp.resolve("claude"), script)
        Files.setPosixFilePermissions(claude, PosixFilePermissions.fromString("rwx------"))
        val service = LaunchService(
            ClaudeConfigMaterializer(tmp),
            claudeBinary = claude.toString(),
            wrapState = WrapStateRead { ClaudeToRun.ThroughPath },
        )
        return GathererHeads { GathererHead(LaunchHead(head, SignedIn(), spec()), HeadlessLaunch(service)) }
    }

    private fun spec() = LaunchSpec(
        trees = HeadTrees(tmp.resolve(".claude-$HEAD")),
        models = LaunchModels(
            pinnedModel = "astra-large",
            availableModelIds = listOf("astra-large", "astra-small"),
            modelLabels = emptyMap(),
            contextWindow = 200_000,
            modelOptionsCache = JsonArray(emptyList()),
        ),
        signIn = LaunchSignIn("splice login $HEAD", "Astra", headKey = HEAD),
        gateway = LaunchGateway(
            port = 0,
            bearer = GatewayBearer.Planted("test-inference-token"),
            apiTimeoutMs = 120_000,
            statuslineCommand = "true",
        ),
        policy = ClaudePolicy(share = emptySet(), isolate = emptySet()),
    )

    private class SignedIn : AuthProvider {
        override suspend fun credentials(): Credentials = Credentials.ApiKey("provider-key")
        override suspend fun describe(): AuthDescription = AuthDescription(true, "fake")
    }
}

/** More bytes than a pipe holds (64 KiB on Linux) while nothing reads it. */
private const val PAST_A_PIPE = 200_000

/** Fills its output before it reads a byte, then says how much of the person's message it was given. */
private const val WRITES_THEN_READS =
    "#!/usr/bin/env bash\n" +
        "head -c $PAST_A_PIPE /dev/zero | tr '\\0' ' '; echo\n" +
        "printf '{\"type\":\"result\",\"result\":\"read %d\"}\\n' \"$(tr -dc '#' | wc -c)\"\n"

private const val LIMIT_S = 5
