// NEW: ChatGPT (Splice). `splice launch chatgpt-desktop`: the ChatGPT desktop app, which runs Codex, opened on a
// home and a profile of its own and talking to the local gateway, beside the person's own ChatGPT app, which stays
// as it is: nothing here reads or writes `~/.codex`, the app's own profile or its sign-in.
//
// The app is started the way its own bundle starts a second copy of itself: with its Codex home (`CODEX_HOME`, which
// OpenAI documents) and its profile (`CODEX_ELECTRON_USER_DATA_PATH`, which it does not) named for this one start.
// Because the second is undocumented, a launch ends by checking that an app is open on the profile it named, and says
// so when none is, so a version that dropped the variable is not mistaken for ChatGPT (Splice).
//
// This copy is started with the app's own updater off (`CODEX_SPARKLE_ENABLED=false`, also undocumented). An app
// that installs an update opens itself again with none of this start's names, which is the person's own ChatGPT
// app on their own profile: version 26.1218 did exactly that a minute after it was first opened here. The person's
// own app goes on updating the program both run.
//
// On Linux a launch also lays ChatGPT (Splice) in the applications menu (ChatGptLaunchers), so the next start needs
// no terminal.
package splice.setup.beside

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import splice.client.desktop.DesktopProfiles
import splice.core.terminal.TerminalOutput
import splice.core.util.Cancellables
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.core.wire.HttpStatus
import splice.daemonclient.ControlPlaneClient
import splice.daemonclient.LocalDaemon
import splice.desktop.chatgpt.CHATGPT_SPLICE_APP_NAME
import splice.desktop.chatgpt.CHATGPT_SPLICE_DIR_NAME
import splice.desktop.chatgpt.CHECKED_CODEX
import splice.desktop.chatgpt.ChatGptApps
import splice.desktop.chatgpt.ChatGptFound
import splice.desktop.chatgpt.ChatGptInstall
import splice.desktop.chatgpt.ChatGptKey
import splice.desktop.chatgpt.ChatGptLaunchers
import splice.desktop.chatgpt.ChatGptProfile
import splice.desktop.setup.AppLauncherRefresh
import splice.desktop.setup.DesktopPrograms
import splice.setup.DaemonUp
import splice.topology.TopologyStatePaths
import java.nio.file.Path
import kotlin.time.Duration.Companion.milliseconds

internal class ChatGptDesktop(
    private val env: EnvReader,
    private val out: TerminalOutput,
    private val err: TerminalOutput,
    private val daemon: DaemonUp,
    private val osName: String = System.getProperty("os.name").orEmpty(),
    private val starter: DesktopProcessStarter = DesktopProcessStarter(DefaultSideBySideUi::startProcess),
    private val ui: SideBySideUi = DefaultSideBySideUi.create(env, out),
    /** How long a started app is given to open on the profile, in milliseconds. */
    private val opensWithinMs: Long = OPENS_WITHIN_MS,
) {
    private val local = LocalDaemon(env, err)
    private val paths = TopologyStatePaths(env).current()
    private val apps = ChatGptApps(
        env,
        osName,
        env(LINUX_SYSTEM_ROOT_ENV)?.takeIf(String::isNotBlank)?.let(Path::of) ?: Path.of("/"),
    )

    /** The folder the app is given: `chatgpt-splice` where this system keeps application data. */
    fun profile(): ChatGptProfile =
        ChatGptProfile(DesktopProfiles(env, osName).base.resolve(CHATGPT_SPLICE_DIR_NAME))

    /** Finds the app, says what it found, points the profile at the gateway and opens the app on it. */
    fun launch(extraArgs: List<String>): Int = when (val found = apps.find()) {
        is ChatGptFound.Absent -> {
            err.line("splice: the ChatGPT desktop app is not on this machine (looked for ${listed(found.looked)})")
            err.line(
                "splice: install OpenAI's ChatGPT desktop app, the one that runs Codex, and run " +
                    "`splice launch chatgpt-desktop`; Splice gives it a profile of its own and leaves yours alone",
            )
            1
        }
        is ChatGptFound.Other -> {
            err.line(
                "splice: ${found.path} is not the ChatGPT desktop app that runs Codex: its bundle id is " +
                    "\"${found.bundleId}\", not \"com.openai.codex\". It has no provider setting, so Splice can't " +
                    "point it at the gateway; OpenAI's Codex-capable ChatGPT app installs beside it",
            )
            1
        }
        is ChatGptFound.Installed -> open(found.app, extraArgs)
    }

    private fun open(app: ChatGptInstall, extraArgs: List<String>): Int {
        out.line("splice: found ${app.named()} at ${app.program}")
        if (!app.checked) out.line("splice: ${unchecked(app)}")
        val managed = apps.managed()
        if (managed.isNotEmpty()) {
            out.line(
                "splice: an administrator's Codex settings are on this machine (${listed(managed)}). They apply to " +
                    "this app too and can name its provider; where they do, the app is not on Splice, and its " +
                    "model picker shows which it is on",
            )
        }
        val port = local.controlPort()
        val profile = profile()
        val first = !profile.opened()
        val key = ChatGptKey(paths.chatgptKeyFile, LogSink { err.line(it.trimEnd()) })
        val gateway = "http://127.0.0.1:$port$GATEWAY_V1"
        profile.onGateway(gateway, DesktopPrograms(paths.stateDir, env).layChatGptCredential())
        val stopped = ui.ensureDaemonReady(port, daemon, out, err)
        if (stopped != null) return stopped
        serving(gateway, key.get())?.let { out.line("splice: $it") }
        out.line("splice: opening $CHATGPT_SPLICE_APP_NAME on the gateway at $gateway (profile ${profile.root})")
        val started = start(app, profile, extraArgs)
        if (started != 0) return started
        if (!opened(profile)) {
            val waited = opensWithinMs.milliseconds.inWholeSeconds
            err.line(
                "splice: the app did not open on Splice's profile within $waited s. This " +
                    "version may no longer read CODEX_ELECTRON_USER_DATA_PATH, which is what gives it a profile " +
                    "of its own; an app that opened anyway is not on Splice. Splice wrote only inside " +
                    "${profile.root}",
            )
            return 1
        }
        if (first) {
            out.line(
                "splice: first start: the app opens on its welcome. The gateway's models need no ChatGPT sign-in, " +
                    "so its Skip button, then Go to ChatGPT, goes straight to a new chat",
            )
        }
        return 0
    }

    private fun start(app: ChatGptInstall, profile: ChatGptProfile, extraArgs: List<String>): Int {
        val named = mapOf(
            CODEX_HOME to profile.home.toString(),
            ELECTRON_PROFILE to profile.electron.toString(),
            UPDATER to "false",
        )
        val flags = listOf("--user-data-dir=${profile.electron}") + extraArgs
        if (!apps.mac) {
            inMenu()
            return starter.start(listOf(app.program.toString()) + flags, named)
        }
        // A new copy (`-n`): without it macOS brings forward the person's own app when that one is open.
        val vars = named.flatMap { (name, value) -> listOf("--env", "$name=$value") }
        val command = listOf(MAC_OPEN, "-n") + vars + listOf("-a", app.program.toString(), "--args") + flags
        return starter.start(command, emptyMap())
    }

    /** On Linux, ChatGPT (Splice) in the applications menu: laid where it is missing, and said when it was laid,
     *  brought up to date, or left out because a file a person wrote has its name. */
    private fun inMenu() {
        val launchers = ChatGptLaunchers(env)
        Cancellables.runCatchingBestEffort { launchers.ensure() }
            .onFailure { HandledFailures.record("chatgpt.launcher.menu_entry", it) }
            .onSuccess { entry ->
                when (entry) {
                    is AppLauncherRefresh.Refreshed ->
                        out.line("splice: $CHATGPT_SPLICE_APP_NAME is in your applications menu (${entry.path})")
                    is AppLauncherRefresh.Skipped ->
                        out.line("splice: $CHATGPT_SPLICE_APP_NAME is not in your applications menu (${entry.reason})")
                    is AppLauncherRefresh.Current, is AppLauncherRefresh.Fallback, AppLauncherRefresh.Absent -> Unit
                }
            }
    }

    /** Whether an app is open on [profile] before the wait runs out: one already open on it counts at once. */
    private fun opened(profile: ChatGptProfile): Boolean {
        val deadline = System.nanoTime() + opensWithinMs * NS_PER_MS
        while (profile.holder() == null) {
            if (System.nanoTime() >= deadline) return false
            Thread.sleep(OPEN_POLL_MS)
        }
        return true
    }

    /** What the person should know about the list the app is about to read at [gateway] with [key]; null when the
     *  gateway lists a model for it, or does not answer in a way that says. */
    private fun serving(gateway: String, key: String): String? {
        val list = "$gateway/models?client_version=$CHECKED_CODEX.0"
        val reply = Cancellables.runCatchingBestEffort { ControlPlaneClient.send(list, "GET", key, LIST_TIMEOUT_MS) }
            .onFailure { HandledFailures.record("chatgpt.launch.list", it) }
            .getOrNull()
        return when {
            reply?.status == HttpStatus.NOT_FOUND ->
                "the daemon on this machine is older than this command and has no gateway route for the app " +
                    "yet; `splice restart` starts the one that does"
            reply?.status == HttpStatus.OK && shown(reply.body) == 0 ->
                "the gateway serves no model over OpenAI Responses yet, so the app's model picker will be empty. " +
                    "`splice add codex` signs in a ChatGPT plan that serves some; the app lists them when it is " +
                    "opened next"
            else -> null
        }
    }

    /** How many models the list in [body] shows, in Codex's shape; null where it is not that list. */
    private fun shown(body: String): Int? {
        val models = Cancellables.runCatchingBestEffort { Json.parseToJsonElement(body) as? JsonObject }
            .onFailure { HandledFailures.record("chatgpt.launch.list_body", it) }
            .getOrNull()?.get("models") as? JsonArray
        return models?.count { JsonScalars.str(it as? JsonObject, "visibility") == "list" }
    }

    private fun unchecked(app: ChatGptInstall): String {
        val carried = app.codex?.let { "this one carries Codex $it" }
            ?: "the version of the Codex this one carries could not be read"
        return "Splice was checked with the app that carries Codex $CHECKED_CODEX, and $carried. Opening it " +
            "anyway; if it does not list the gateway's models, its configuration has changed since"
    }

    private fun listed(paths: List<Path>): String = paths.joinToString(", ")
}

// The gateway's OpenAI-shaped routes, under the control port: the base URL the app's provider entry names.
private const val GATEWAY_V1 = "/gateway/v1"

// The variables the app reads its Codex home and its own profile from.
private const val CODEX_HOME = "CODEX_HOME"
private const val ELECTRON_PROFILE = "CODEX_ELECTRON_USER_DATA_PATH"

/** The app's switch for its own updater, which it reads at start: anything but `false` leaves it on. */
private const val UPDATER = "CODEX_SPARKLE_ENABLED"

private const val MAC_OPEN = "/usr/bin/open"

// why: the app takes its profile's lock in its first second; 30 s covers a cold start on a loaded machine, and the
// wait ends as soon as the lock is there.
private const val OPENS_WITHIN_MS = 30_000L
private const val OPEN_POLL_MS = 200L
private const val NS_PER_MS = 1_000_000L

// why: the list is read from a daemon that has just answered its health check; 5 s is the ceiling for a cold catalog.
private const val LIST_TIMEOUT_MS = 5_000
