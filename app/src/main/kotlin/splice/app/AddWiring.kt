// NEW: compose `splice add` and `splice add-model` with the login flow, the daemon lifecycle, the gateway's live turn
// and the terminal (LAYOUT-01). The verbs moved to features/configuration; the console prompter stays here, beside the
// stdin it reads. Nov 30, 2026 (0.7.0): an add links no command, so the wrapper linker left.
package splice.app

import splice.app.provider.ProviderLoginSpecs
import splice.auth.AddSignInSessions
import splice.auth.ConsoleLoginFlow
import splice.auth.LoginAttempt
import splice.auth.LoginSessions
import splice.auth.SignInResult
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.daemonclient.DaemonHealth
import splice.daemonclient.DaemonRestart
import splice.onboarding.AddConsole
import splice.onboarding.AddDoctor
import splice.onboarding.AddLogin
import splice.onboarding.AddModelsVerb
import splice.onboarding.AddPorts
import splice.onboarding.AddPrompter
import splice.onboarding.AddVerb
import splice.onboarding.DaemonUpProbe
import splice.onboarding.LocalRowsAnswer
import splice.onboarding.LocalRuntimeRows
import splice.setup.DaemonUp
import splice.setup.auth.TerminalSignIn
import splice.setup.desktop.DoorLiveTurn
import splice.terminal.KeyReader
import splice.terminal.MultiSelectPrompt
import splice.terminal.SelectPrompt
import splice.terminal.TerminalMode
import splice.upstream.local.LocalRuntimeProbe
import splice.upstream.transport.JdkLocalHttp

internal object AddWiring {
    private val output = TerminalOutput(::println)
    private val errors = TerminalOutput(System.err::println)

    /** [restart] is the plain `splice restart` unless a caller owns the restart itself: setup adds its
     *  ticked providers and restarts once at the end. [doctor] is the checkup the add ends on, which setup runs once
     *  itself, after its last provider. */
    fun add(
        restart: DaemonRestart = DaemonRestart { LifecycleWiring.restart() },
        doctor: AddDoctor = checkup(),
    ): AddVerb = AddVerb(
        output = output,
        errors = errors,
        ports = AddPorts(
            login = AddLogin { key, provider, _ ->
                TerminalSignIn(
                    output,
                    errors,
                    ProviderLoginSpecs(),
                    EnvReader(System::getenv),
                ).run(LoginAttempt(key, provider)) is SignInResult.SignedIn
            },
            restart = restart,
            daemonUp = DaemonUpProbe(DaemonHealth()::daemonUp),
            prompt = ConsolePrompter(),
            liveTurn = liveTurn(),
            doctor = doctor,
        ),
        localRows = RuntimeRows(),
    )

    /** One turn on the Splice gateway, as `claude` sends it, starting the daemon when none runs. */
    fun liveTurn(): DoorLiveTurn = DoorLiveTurn(DaemonUp(LifecycleWiring::ensureDaemon), errors)

    /** `splice doctor`, as an add ends on it. */
    fun checkup(): AddDoctor = AddDoctor { env -> DoctorWiring.command().doctor(emptyList(), env) }

    /** V4-220 item 3: `splice add` as the console runs it — its own sign-in sessions, its lines in the daemon log, and
     *  this process's environment, the one the gateway reads its providers' keys and files through. */
    fun console(log: LogSink): AddConsole {
        val lines = TerminalOutput { line -> log("[control] add: ${LogSafe.str(line)}\n") }
        return AddConsole(
            signIn = AddSignInSessions(LoginSessions(log = log, flow = ConsoleLoginFlow(ProviderLoginSpecs()))),
            env = EnvReader(System::getenv),
            output = lines,
            localRows = RuntimeRows(),
        )
    }

    fun addModel(): AddModelsVerb = AddModelsVerb(
        SelectPrompt(KeyReader(System.`in`), TerminalMode(), System.out),
        MultiSelectPrompt(KeyReader(System.`in`), TerminalMode(), System.out),
    )
}

/** The local runtime's answer about an add's rows, through the probe boot uses (LocalProbeInputs), so `splice add` and boot
 *  refuse the same rows: validate()'s verdicts refuse (tool support, the card ceiling only while the served window is
 *  unknown, a generic server's one listed row trusted), and the served windows are only shown. */
internal class RuntimeRows : LocalRuntimeRows {
    override fun invoke(baseUrl: String, rows: Map<String, Long?>): LocalRowsAnswer {
        val probe = LocalRuntimeProbe(baseUrl, JdkLocalHttp())
        // A runtime that is not found, or lists nothing, says so beside the add's checks.
        val runtime = probe.detect() ?: return LocalRowsAnswer(unchecked = "no local runtime answered at $baseUrl")
        val listed = probe.models(runtime, rows.keys)
            ?: return LocalRowsAnswer(unchecked = "the runtime at $baseUrl listed no models")
        val windows = rows.keys.mapNotNull { id ->
            val model = listed.firstOrNull { it.id == id } ?: listed.firstOrNull { it.id == "$id:latest" }
            model?.contextLength?.takeIf { it > 0 }?.let { id to it }
        }.toMap()
        val refused = probe.validate(rows, listed, runtime.kind).filterNot { it.ok }.associate { it.id to it.reason }
        return LocalRowsAnswer(windows, refused)
    }
}

/** Answers with the operator's line on a terminal, or the default without one. */
internal class ConsolePrompter : AddPrompter {
    override fun invoke(question: String, default: String): String {
        if (System.console() == null) return default
        print("$question ${if (default.isEmpty()) "" else "[$default] "}")
        // A stdin read that fails is indistinguishable from an empty line, and both mean 'take the default' — the next
        // line states exactly that.
        val line = try {
            readlnOrNull()?.trim()
        } catch (failure: java.io.IOException) {
            HandledFailures.record("app.add_wiring.console_prompt", failure)
            null
        }
        return line?.ifEmpty { default } ?: default
    }
}
