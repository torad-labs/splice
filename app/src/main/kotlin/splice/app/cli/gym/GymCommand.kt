package splice.app.cli.gym

import kotlinx.coroutines.asCoroutineDispatcher
import splice.app.cli.AdminSupport
import splice.app.gym.supervisor.GymSupervisor
import splice.app.gym.supervisor.GymSupervisorResult
import splice.core.util.EnvReader
import splice.core.util.SafeFailureText
import splice.lifecycle.gym.GymPosixLoadResult
import splice.lifecycle.gym.GymPosixSupport
import splice.upstream.codemode.ProcessDispatchers
import java.io.IOException
import java.util.concurrent.Executors

internal const val GYM_USAGE =
    "supervise --gym <path> --server-origin <http://loopback:port> --command <segment>\n" +
        "  --inference-key-file <path> --output <path> --run-id <uuid>\n" +
        "  (--episode-id <uuid>[:ordinal]... | --manifest <path> | --max-episodes N [--max-ordinal N])\n" +
        "  [--queue-capacity N] [--work-dir <path>]\n" +
        "  [--tool-policy-file <path> | --allow-tool <pattern>... --deny-tool <pattern>...\n" +
        "   --max-tool-result-bytes N --compact-tool-results --strip-disallowed-from-request true|false\n" +
        "   --disallowed-call-mode refuse|return_tool_error]\n" +
        "  -- run-model|eval-model --splice-correlation --decision-events ..."

internal class GymCommand(private val env: EnvReader = EnvReader(System::getenv)) {
    suspend fun run(args: List<String>): Int {
        return if (args.firstOrNull() == "supervise") supervise(args.drop(1)) else usage()
    }

    private suspend fun supervise(args: List<String>): Int {
        val config = try {
            GymSuperviseArgs.parse(args)
        } catch (failure: IllegalArgumentException) {
            return usage(failure)
        } catch (failure: IOException) {
            return usage(failure)
        }
        return when (val load = GymPosixSupport.load()) {
            is GymPosixLoadResult.Unavailable -> {
                System.err.println("splice gym: ${load.reason}")
                1
            }
            is GymPosixLoadResult.Available -> {
                val port = AdminSupport.controlPort(env)
                // Silent reads must not consume the last IO worker needed to close or revoke their streams.
                Executors.newVirtualThreadPerTaskExecutor().asCoroutineDispatcher().use { readers ->
                    val supervisor = GymSupervisor(port, load.bridge, env, ProcessDispatchers().io(), readers = readers)
                    report(supervisor.run(config))
                }
            }
        }
    }

    private fun report(result: GymSupervisorResult): Int {
        val outcome = result.abortReason ?: "child: ${result.childExit}"
        System.err.println(
            "splice gym: $outcome; complete: ${result.completedEpisodes.size}, " +
                "unsupported: ${result.unsupportedEpisodes.size}, incomplete: ${result.incompleteEpisodes.size}, " +
                "revoked: ${result.revokedEpisodes.size}",
        )
        return result.exitCode
    }

    private fun usage(failure: Throwable? = null): Int {
        if (failure != null) {
            System.err.println("splice gym: invalid arguments or manifest: ${SafeFailureText.render(failure)}")
        }
        System.err.println("usage: splice gym $GYM_USAGE")
        return 2
    }
}
