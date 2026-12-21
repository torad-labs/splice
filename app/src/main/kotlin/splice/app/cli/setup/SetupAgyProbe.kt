// NEW: auth readiness probe and interactive login runner seams for `SetupAgyCheck`.
package splice.app.cli.setup

import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.provider.antigravity.AgyModels
import splice.provider.antigravity.AgyRead
import splice.storage.process.ProcessRunner
import splice.upstream.codemode.ProcessDispatchers
import java.io.IOException
import java.nio.file.Path

/** Best-effort sign-in status of the local `agy` binary. */
internal enum class AgyAuthStatus {
    SIGNED_IN,
    SIGNED_OUT,
    UNKNOWN,
}

/** Non-hanging readiness probe for `agy` authentication. */
internal fun interface AgyAuthProbe {
    suspend operator fun invoke(agy: Path): AgyAuthStatus
}

/** Runs `agy acp --login` interactively; true when sign-in exited 0. */
internal fun interface AgyLoginRunner {
    operator fun invoke(agy: Path): Boolean
}

/** Auth probe and interactive login runner seams for [SetupAgyCheck]. */
internal data class AgyProbes(
    val auth: AgyAuthProbe = AgyAuthProbe(AgyProbeDefaults::probeAuth),
    val login: AgyLoginRunner = AgyLoginRunner(AgyProbeDefaults::runLogin),
)

internal object AgyProbeDefaults {
    suspend fun probeAuth(agy: Path): AgyAuthStatus {
        val read = withTimeoutOrNull(AGY_CHECK_TIMEOUT_MS) {
            coroutineScope {
                AgyModels(
                    log = LogSink {},
                    scope = this,
                    io = ProcessDispatchers().io(),
                    command = listOf(agy.toString(), "acp"),
                ).read()
            }
        }
        return when (read) {
            is AgyRead.Offered -> AgyAuthStatus.SIGNED_IN
            AgyRead.SignedOut -> AgyAuthStatus.SIGNED_OUT
            null, is AgyRead.Absent, is AgyRead.Failed -> AgyAuthStatus.UNKNOWN
        }
    }

    fun runLogin(agy: Path): Boolean = try {
        ProcessRunner().interactive(listOf(agy.toString(), "acp", "--login")).start().waitFor() == 0
    } catch (failure: IOException) {
        HandledFailures.record("cli.setup_agy_probe.run_login", failure)
        false
    } catch (failure: InterruptedException) {
        HandledFailures.record("cli.setup_agy_probe.run_login", failure)
        false
    }
}

// why: best-effort readiness check during setup must not hang interactive setup if `agy acp` stalls
private const val AGY_CHECK_TIMEOUT_MS = 5_000L
