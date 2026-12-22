// NEW: the splice CLI verbs modeled as a closed sealed hierarchy (was `object` singletons dispatched
// by a stringly-typed map). argv parses into a typed case (Install/Login carry their arg as data) and
// run() is total — adding a verb is a compile error until every site handles it.
package splice.app.cli

import splice.accounts.command.AccountsCommand
import splice.app.AddWiring
import splice.app.DoctorWiring
import splice.app.InstallWiring
import splice.app.LifecycleWiring
import splice.app.ModelsWiring
import splice.app.PerfWiring
import splice.app.TraceWiring
import splice.app.cli.auth.KeyCommand
import splice.app.cli.auth.LoginCommand
import splice.app.cli.auth.RotateKeyCommand
import splice.app.cli.setup.SetupCommand
import splice.app.cli.status.CONSOLE_NO_BROWSER
import splice.app.cli.status.ConsoleCommand
import splice.app.cli.status.ConsolePilotCommand
import splice.app.cli.status.StatusCommand
import splice.app.daemon.ConfigPreflight
import splice.app.desktop.setup.SideBySideDesktop
import splice.core.GATEWAY_VERSION
import splice.core.SHIM_VERSION
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.diagnostics.logs.LogsCommand
import splice.diagnostics.wire.WireCommand
import splice.launch.install.InstallResult
import splice.launch.plugin.PluginCommand
import splice.mods.command.ModCommand
import splice.onboarding.AddModelsResult
import splice.server.command.ServerCommand
import splice.sessions.command.SessionVerbs
import splice.sessions.list.LocalSessions
import splice.sessions.list.SessionsCommand
import splice.sessions.list.SessionsJson
import splice.share.command.RemoteCommand
import splice.share.command.ServerLogin
import splice.share.command.ShareCommand
import splice.topology.TopologyLoader

/** The splice CLI verbs as a closed, exhaustively-dispatched hierarchy: argv is parsed into a typed
 *  case (so args like the install target are data, not positional lookups), and run() is total —
 *  adding a verb is a compile error until every site handles it. Replaces the old string→object map.
 *
 *  Each case constructs its verb's class and calls the member that used to be a top-level function
 *  of the same name (Kotlin style law, 2026-08-15: main sources carry no top-level functions), so
 *  every arm below is the old line plus a receiver. */
public sealed class Command {
    public abstract suspend fun run(): Int

    // stdout is a verb's answer and stderr its refusals, so `--json | jq` never reads one of those.
    protected val printed: TerminalOutput get() = TerminalOutput(::println)
    protected val warned: TerminalOutput get() = TerminalOutput(System.err::println)
    protected val environment: EnvReader get() = EnvReader(System::getenv)
    protected val sessionVerbs: SessionVerbs get() = SessionVerbs(environment, printed, warned)

    public data class Doctor(val args: List<String> = emptyList()) : Command() {
        override suspend fun run(): Int = outcomeExitCode(
            DoctorWiring.command().doctor(args, environment),
        )
    }
    public data object Version : Command() {
        override suspend fun run(): Int = success { println("splice $GATEWAY_VERSION") }
    }

    /** Install, inspect, switch or remove a TypeScript mod on the local daemon. */
    public data class Mod(val args: List<String>) : Command() {
        override suspend fun run(): Int = ModCommand(environment, printed, warned).run(args)
    }

    /** Offline management of the bundled Splice Claude Code plugin and standalone agent skills. */
    public data class Plugin(val args: List<String>) : Command() {
        override suspend fun run(): Int = PluginCommand(environment, printed, warned).run(args)
    }

    public data class Mcp(val args: List<String>) : Command() {
        override suspend fun run(): Int = splice.app.cli.mcp.McpServiceCommand().run(args)
    }

    /** `splice peer <verb>`: named peers every Claude Code session can message (docs/peers.md). */
    public data class Peer(val args: List<String>) : Command() {
        override suspend fun run(): Int = sessionVerbs.peer(args)
    }

    /** `splice server <key|person> <verb>`: the keys and the people of a team's front door
     *  (docs/specs/server-mode.md). */
    public data class Server(val args: List<String>) : Command() {
        override suspend fun run(): Int = ServerCommand(printed, warned, environment).run(args)
    }

    /** `splice share <verb>`: offer this machine's commands to the person's other machines on its LAN
     *  (docs/specs/lan-share.md). */
    public data class Share(val args: List<String>) : Command() {
        override suspend fun run(): Int =
            ShareCommand(printed, warned, environment, { LifecycleWiring.restart() }).run(args)
    }

    /** `splice desktop [<verb>]`: point Claude Desktop's Code tab at splice, or back (docs/specs/desktop-door.md). */
    public data class Desktop(val args: List<String>) : Command() {
        override suspend fun run(): Int = splice.app.cli.desktop.DesktopCommand().run(args)
    }

    /** Launches Claude Code or Claude Desktop side-by-side on Splice without wrapping default `claude`. */
    public data class Launch(val args: List<String>) : Command() {
        override suspend fun run(): Int =
            sessionVerbs.launch(args, SideBySideDesktop(environment, printed, warned)::launch)
    }

    /** `splice session <list|read|screen|stop|resume>`: inspect and control seatd-backed Splice sessions. */
    public data class Session(val args: List<String>) : Command() {
        override suspend fun run(): Int = sessionVerbs.session(args)
    }

    /** `splice claude [<verb>]`: put the terminal's `claude` on the door, or back on its head
     *  (docs/specs/door-default.md). */
    public data class Claude(val args: List<String>) : Command() {
        override suspend fun run(): Int = splice.app.cli.claude.ClaudeCommand().run(args)
    }

    /** `splice remote [<verb>]`: run commands another of the person's machines shares (docs/specs/lan-share.md). */
    public data class Remote(val args: List<String>) : Command() {
        override suspend fun run(): Int =
            RemoteCommand(printed, warned, environment) { LifecycleWiring.restart() }.run(args)
    }

    /** The boot findings pass of this build against the person's splice.toml (ConfigPreflight); with [fix], the fix
     *  session over its findings and warnings first, on a terminal (ConfigFixOffer.fixAll). */
    public data class CheckConfig(val fix: Boolean) : Command() {
        override suspend fun run(): Int =
            if (fix) ConfigFixOffer().fixAll() else ConfigPreflight(environment).check()
    }

    /** Whether this build can run the code mode the person's splice.toml turns on, on this machine (CodeModePreflight):
     *  install.sh asks the jar it is about to make live. */
    public data object CheckCodeMode : Command() {
        override suspend fun run(): Int = DoctorWiring.codeModePreflight().check(environment)
    }

    /** Boots this candidate jar in a scratch environment against the person's topology before install.sh makes it live (BootCanary). */
    public data object CheckBoot : Command() {
        override suspend fun run(): Int = BootCanary(environment).check()
    }

    /** The ports this build would listen on, for a socket manager to hold (ListenerInventory). */
    public data object Listeners : Command() {
        override suspend fun run(): Int = ListenerInventory(environment).print()
    }

    /** What this build can do about inherited sockets (CapabilityReport). */
    public data object Capabilities : Command() {
        override suspend fun run(): Int = CapabilityReport().print()
    }
    public data object ShimVersion : Command() { override suspend fun run(): Int = success { println(SHIM_VERSION) } }
    public data object Init : Command() {
        override suspend fun run(): Int = success { InstallWiring.init(environment) }
    }
    public data object RequireSeatd : Command() {
        override suspend fun run(): Int = splice.app.cli.setup.SeatdInstallCommand().requireRuntime()
    }
    public data class OfferSeatdPipe(val showOnly: Boolean) : Command() {
        override suspend fun run(): Int = splice.app.cli.setup.SeatdInstallCommand().run(showOnly)
    }
    public data class OfferDesktop(val showOnly: Boolean) : Command() {
        override suspend fun run(): Int = splice.app.cli.setup.DesktopOfferCommand().run(showOnly)
    }
    public data object Install : Command() {
        override suspend fun run(): Int {
            val env = environment
            val command = InstallWiring.command()
            command.missingShim(env)?.let { return refusal(it) }
            if (RequireSeatd.run() != 0) return 1
            val result = command.install(null, env)
            if (result == InstallResult.Linked) {
                InstallWiring.layUnits(env)
                splice.launch.plugin.PluginInstallWiring(printed).lay(env)
            }
            return when (result) {
                InstallResult.Linked -> 0
                InstallResult.Declined -> 1
                is InstallResult.Refused -> refusal(result.sentence)
            }
        }
    }
    public data object Uninstall : Command() {
        override suspend fun run(): Int {
            val env = environment
            val removed = InstallWiring.command().uninstall(null, env)
            if (removed) InstallWiring.retireUnits(env)
            if (removed) InstallWiring.retireLogin(env)
            if (removed) splice.launch.plugin.PluginInstallWiring(printed).retire(env)
            if (removed) InstallWiring.retireDesktop(env)
            return outcomeExitCode(removed)
        }
    }

    /** v0.4.0 (FEATURES.md §11): `--label <name>` signs in a further account of the head's kind; on a
     *  Claude head it saves or switches the head's login, and `--discard` lets a switch drop a login
     *  saved under no label (V4-276). `<server> --key-stdin` keeps a key the server's operator issued, read from stdin,
     *  where a sign-in keeps its own (server mode, F7). */
    public data class Login(
        val head: String?,
        val label: String? = null,
        val discard: Boolean = false,
        val keyStdin: Boolean = false,
        val noBrowser: Boolean = false,
    ) : Command() {
        override suspend fun run(): Int {
            val server = ServerLogin(printed, warned, environment)
            val named = head != null && server.names(head)
            return when {
                keyStdin && !named -> refusal("--key-stdin keeps a key a server issued; name the server it is for")
                !named -> outcomeExitCode(LoginCommand().login(head, label, discard, openBrowser = !noBrowser))
                label != null -> refusal("--label names another login of a head; a server signs in one person")
                keyStdin -> server.keep(head, readlnOrNull().orEmpty())
                else -> server.login(head)
            }
        }
    }

    /** Server mode (docs/specs/server-mode.md, F2): `splice logout <server>` forgets the key this laptop holds
     *  there. */
    public data class Logout(val server: String) : Command() {
        override suspend fun run(): Int = ServerLogin(printed, warned, environment).logout(server)
    }

    /** `splice setup [--update]`: the wizard, or with [update] the checkup of an existing install that offers only
     *  what a new release adds. */
    public data class Setup(val update: Boolean = false) : Command() {
        override suspend fun run(): Int = outcomeExitCode(SetupCommand().setup(update))
    }

    /** Read-only installer handoff. A starter file by itself is not an existing connection. */
    public data object SetupNext : Command() {
        override suspend fun run(): Int = success {
            val config = TopologyLoader.read(TopologyLoader.configPath())
            val readiness = splice.daemonclient.gateway.GatewayReadiness(config, null)
            println(
                when {
                    readiness.remoteOnly -> "splice remote"
                    config.providers.isEmpty() && config.heads.isEmpty() -> "splice setup"
                    else -> "splice setup --update"
                },
            )
        }
    }

    /** v0.4.0 (FEATURES.md §1): `splice add <profile> [...]` — a second provider without editing TOML. */
    public data class Add(val args: List<String>) : Command() {
        override suspend fun run(): Int = outcomeExitCode(AddWiring.add().add(args, environment))
    }

    /** V4-34: `splice add-model` — pick OpenRouter catalog rows through the prompt toolkit. */
    public data object AddModel : Command() {
        override suspend fun run(): Int = when (val result = AddWiring.addModel().add(TopologyLoader.configPath())) {
            AddModelsResult.Written -> 0
            AddModelsResult.NothingWritten -> 1
            is AddModelsResult.Refused -> refusal(result.sentence)
        }
    }

    /** 2026-09-22: `splice models [provider]` — what each provider publishes, against splice.toml.
     *  Nonzero when a declared row is over a published ceiling or is no longer served. */
    public data class Models(val args: List<String> = emptyList()) : Command() {
        override suspend fun run(): Int = outcomeExitCode(ModelsWiring.run(args))
    }

    /** v0.4.0 (FEATURES.md §5): `splice upgrade [--to vX] [--now] [--rollback]`. */
    public data class Upgrade(val args: List<String>) : Command() {
        override suspend fun run(): Int {
            if (args == listOf("--aftercare")) {
                splice.app.cli.setup.DesktopOfferCommand().run(showOnly = false, quietWhenUnattended = true)
            }
            val skipSeatd = args == listOf("--aftercare", "--auto", "--skip-seatd")
            val forwardArgs = if (skipSeatd) listOf("--aftercare", "--auto") else args
            return outcomeExitCode(LifecycleWiring.upgradeVerb(includeSeatdAftercare = !skipSeatd).upgrade(forwardArgs))
        }
    }

    /** `splice accounts [--available] [--json]`: live availability of logged-in providers and ready models. */
    public data class Accounts(
        val availableOnly: Boolean = false,
        val json: Boolean = false,
    ) : Command() {
        override suspend fun run(): Int =
            outcomeExitCode(AccountsCommand(environment, printed, warned).run(availableOnly, json))
    }

    public data object Status : Command() { override suspend fun run(): Int = success { StatusCommand().status() } }

    /** `splice console`: opens the console in the browser, signed in; `--no-browser` prints the sign-in page's address
     *  instead (Oct 26, 2026). `splice console <action>` (Oct 16, 2026) drives the console a person has open: look at
     *  it, tap, type, move between pages and point at things. */
    public data class Console(val args: List<String> = emptyList()) : Command() {
        override suspend fun run(): Int = when (args) {
            emptyList<String>() -> outcomeExitCode(ConsoleCommand().open())
            listOf(CONSOLE_NO_BROWSER) -> outcomeExitCode(ConsoleCommand().open(openBrowser = false))
            else -> ConsolePilotCommand().run(args)
        }
    }

    /** `splice restart [--wait] [--now]`: hands over at once under the unit (waiting only for compactions on
     *  commands that stop whole), or waits for all compactions with [wait] or off the unit; [now] skips the wait. */
    public data class Restart(val now: Boolean = false, val wait: Boolean = false) : Command() {
        override suspend fun run(): Int = outcomeExitCode(
            LifecycleWiring.restart(waitForCompactions = !now, now = now, waitAll = wait),
        )
    }
    public data class Key(val args: List<String>) : Command() {
        override suspend fun run(): Int = outcomeExitCode(KeyCommand().key(args))
    }
    public data class Logs(val args: List<String>) : Command() {
        override suspend fun run(): Int {
            val verb = LogsCommand(printed, warned)
            return outcomeExitCode(verb.logs(args, environment))
        }
    }
    public data object Sessions : Command() {
        override suspend fun run(): Int {
            val verb = SessionsCommand(
                printed,
                warned,
                DaemonSessionAccounts(),
                DaemonSessionAvailability(warned),
            )
            return outcomeExitCode(verb.sessions(environment))
        }
    }

    /** Key rotation (Oct 26, 2026): `splice rotate-key` replaces the management key in the running daemon. */
    internal data object RotateKey : Command() {
        override suspend fun run(): Int = RotateKeyCommand().run()
    }

    /** Key rotation (Oct 26, 2026): `splice sessions relaunch` relaunches each running session that holds a planted
     *  turn key on its own head, resumed (SessionsRelaunchCommand). */
    internal data object SessionsRelaunch : Command() {
        override suspend fun run(): Int = sessionVerbs.relaunch()
    }

    /** Oct 27, 2026: `splice sessions --json`, the same sessions as one JSON document, for a program to read. */
    internal data object SessionsAsJson : Command() {
        override suspend fun run(): Int {
            val env = environment
            val registry = LocalSessions(warned).joined(env)
            val availability = DaemonSessionAvailability(warned).availabilityJson(env)
            return outcomeExitCode(SessionsJson(printed).print(registry, availability))
        }
    }

    /** Nov 13, 2026: `splice fallback`, the model a session runs on while every login is held on the one it asks for:
     *  listed, set or taken away on the person's word (FallbackCommand). */
    internal data class Fallback(val args: List<String>) : Command() {
        override suspend fun run(): Int {
            val verb = FallbackCommand(printed, warned)
            return outcomeExitCode(verb.run(args, environment))
        }
    }

    /** Nov 13, 2026: `splice usage --json`, every command's logins and their plan windows as one JSON document, for
     *  a program to read. */
    internal data object UsageAsJson : Command() {
        override suspend fun run(): Int {
            val verb = UsageJson(printed, warned)
            return outcomeExitCode(verb.print(environment))
        }
    }

    /** Nov 13, 2026: `splice limit-reset`, a Claude command's limit resets listed, or one spent on the person's word. */
    internal data class LimitReset(val args: List<String>) : Command() {
        override suspend fun run(): Int {
            val verb = LimitResetCommand(printed, warned)
            return outcomeExitCode(verb.run(args, environment))
        }
    }

    /** `splice feed <name>`: the JSON value on standard input becomes the visual mode's feed of that name; with
     *  `--follow`, each line of it is one value, written as it arrives. */
    internal data class Feed(val name: String, val follow: Boolean = false) : Command() {
        override suspend fun run(): Int {
            val verb = FeedCommand(printed, warned)
            return outcomeExitCode(verb.run(name, follow, environment))
        }
    }

    public data class Perf(val args: List<String>) : Command() {
        override suspend fun run(): Int = outcomeExitCode(PerfWiring.run(args, environment))
    }

    /** V4-173: the upstream request bodies a head sent, when its operator opted in. */
    public data class Wire(val args: List<String>) : Command() {
        override suspend fun run(): Int {
            val verb = WireCommand(printed, warned)
            return outcomeExitCode(verb.wire(args, environment))
        }
    }

    /** V4-174: a head's full request/response trace, from its day files, when its operator opted in. */
    public data class Trace(val args: List<String>) : Command() {
        override suspend fun run(): Int = outcomeExitCode(TraceWiring.run(args))
    }

    /** Verb outcome -> process exit code. Inherited by every case above, which is why each `run()`
     *  arm still calls it unqualified; it was a top-level function until the no-top-level-functions
     *  law (2026-08-15) gave it the type it always belonged to. Visibility unchanged (internal). */
    internal fun outcomeExitCode(ok: Boolean): Int = if (ok) 0 else 1

    /** A verb that refused: its sentence, composed by splice from paths, command names and head keys, prints verbatim
     *  on one line with no trace, and the exit code is 1. */
    internal fun refusal(sentence: String): Int {
        System.err.println("splice: $sentence")
        return 1
    }

    /** A verb that cannot fail: run [block], exit 0.
     *
     *  `protected` rather than the old file-private, and that IS the narrowest that compiles: a case
     *  is a subclass, and class-`private` is not reachable from the nested arms (measured — the
     *  `Status` arm fails with "Cannot access 'fun success': it is private in Command").
     *
     *  What the widening actually costs: since Kotlin 1.5 a sealed subclass need only share the
     *  PACKAGE and the compilation module, not the file, so the reach is any direct `: Command()` in
     *  package `splice.app.cli` inside `:app` — not "this file only". Today all 13 cases are nested
     *  right here, which is the whole of it, but a new file in this package could reach it. */
    protected inline fun success(block: () -> Unit): Int {
        block()
        return 0
    }
}
