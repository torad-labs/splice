// NEW: argv -> Command, split out of install/InstallCommand.kt when the install verbs moved to
// features/launch (LAYOUT-01). The parse table is dispatch, which is app composition; it only ever
// sat beside Install because that verb owned the argv-shaped cases.
package splice.app.cli

import splice.daemonclient.command.END_OF_FLAGS
import splice.sessions.command.peer.PEER_USAGE
import splice.setup.status.CONSOLE_NO_BROWSER
import splice.setup.status.CONSOLE_PILOT_USAGE

/**
 * Builds one [Command] from the full argv — the value half of the verb table.
 *
 * It is handed the WHOLE `args` array, not the tail, which is the contract the raw shape hid: every
 * arm indexes from 1 (`a.getOrNull(1)`, `a.drop(1)`) because element 0 is the verb that selected it.
 * An arm written against a pre-stripped array would silently drop its first real argument.
 *
 * Named in HD-22 wave 4b, and the LAST seam the wave closed: it sits inside a generic type argument,
 * which the dormant rule's `type_projection` carve-out exempted. That carve-out was dropped at
 * promotion — measured, it was masking exactly this one declaration and nothing else.
 */
internal fun interface CommandFactory {
    /** Null when the verb's own arguments do not parse (the caller prints usage). */
    operator fun invoke(args: Array<String>): Command?

    // V4-309: `splice restart --help` restarted the live daemon, because the arm
    // kept the one word it knew and dropped the rest. Every arm takes only the words its verb names;
    // any other word, a help flag included, is null, so usage prints and nothing runs.

    /** A verb that names no words parses alone; any word after it is refused. */
    class Alone(private val command: Command) : CommandFactory {
        override fun invoke(args: Array<String>): Command? = command.takeIf { args.size == 1 }
    }

    /** Only named replacements may move an existing command. */
    object LinkCommands : CommandFactory {
        override fun invoke(args: Array<String>): Command? {
            val flags = args.drop(1)
            val rest = flags.filterNot { it == "--all" }
            if (flags.size - rest.size > 1) return null
            return if (args.first() == "uninstall") {
                Command.Uninstall(rest.isNotEmpty()).takeIf { rest.isEmpty() || rest == listOf("--keep-claude") }
            } else {
                val pairs = rest.chunked(2)
                Command.Install(pairs.map { it.last() }.toSet()).takeIf { pairs.all(::replacement) }
            }
        }

        private fun replacement(pair: List<String>): Boolean =
            pair.size == 2 && pair.first() == "--replace" && bareName(pair.last())

        private fun bareName(name: String): Boolean =
            name.isNotBlank() && !name.startsWith("-") && '/' !in name
    }
}

// FILE SCOPE ON PURPOSE: the parse table (verb -> factory) is built ONCE for the process rather than
// per parse. A map keeps parse() at trivial complexity (no 10-arm `when`, which would trip
// CyclomaticComplexMethod). The COMMANDS are the sealed type; this is just parsing.
private const val LABEL_FLAG = "--label"
private const val DISCARD_FLAG = "--discard"
private const val KEY_STDIN_FLAG = "--key-stdin"

// record-launch names its verb, PID, head, base URL, kind and origin, in that wire order.
private const val OWNER_ARG_COUNT = 6

// Kind follows the verb, PID, head and base URL.
private const val OWNER_KIND_INDEX = 4

// Origin follows the kind.
private const val OWNER_ORIGIN_INDEX = 5

// A launch inside tmux adds its pane and the tmux server's socket after the origin (console TMUX.md).
private const val OWNER_TERMINAL_ARG_COUNT = 8

private val helpFlags = setOf("--help", "-h")

/** `check-config --fix`: the fix session over every finding, then every warning, on a terminal. */
internal const val CONFIG_FIX_FLAG = "--fix"

/** Each table entry owns its arguments and factory; help never reaches that factory. */
private class CommandRegistration(val usage: String, private val factory: CommandFactory) : CommandFactory {
    override fun invoke(args: Array<String>): Command? =
        if (args.takeWhile { it != END_OF_FLAGS }.any { it in helpFlags }) null else factory(args)
}

private val verbs: Map<String, CommandRegistration> = mapOf(
    "doctor" to CommandRegistration(
        "[--live] [--json [--with-logs] [--out FILE]]",
        CommandFactory { a -> Command.Doctor(a.drop(1)) },
    ),
    "version" to CommandRegistration("", CommandFactory.Alone(Command.Version)),
    "--version" to CommandRegistration("", CommandFactory.Alone(Command.Version)),
    "-V" to CommandRegistration("", CommandFactory.Alone(Command.Version)),
    "target" to CommandRegistration(
        "--json",
        CommandFactory { a ->
            when (a.drop(1)) {
                listOf("--json") -> TargetCommand()
                listOf("--lines") -> TargetCommand(lines = true)
                else -> null
            }
        },
    ),
    "ensure-launch" to CommandRegistration("", CommandFactory.Alone(EnsureLaunchCommand())),
    "record-launch" to CommandRegistration(
        "<pid> <head> <base-url> <session|login> <hook|other> [<tmux-pane> <tmux-socket>]",
        CommandFactory { a ->
            val valid = a.size in setOf(OWNER_ARG_COUNT, OWNER_TERMINAL_ARG_COUNT) &&
                (a[1].toLongOrNull() ?: 0) > 0 &&
                a[2].isNotBlank() && a[OWNER_KIND_INDEX] in setOf("session", "login") &&
                a[OWNER_ORIGIN_INDEX] in setOf("hook", "other")
            if (valid) LaunchOwnerCommand(a.drop(1)) else null
        },
    ),
    "check-config" to CommandRegistration(
        "[$CONFIG_FIX_FLAG]",
        CommandFactory { a ->
            when {
                a.size == 1 -> Command.CheckConfig(fix = false)
                a.size == 2 && a[1] == CONFIG_FIX_FLAG -> Command.CheckConfig(fix = true)
                else -> null
            }
        },
    ),
    "check-code-mode" to CommandRegistration("", CommandFactory.Alone(Command.CheckCodeMode)),
    "check-boot" to CommandRegistration("", CommandFactory.Alone(Command.CheckBoot)),
    "listeners" to CommandRegistration("", CommandFactory.Alone(Command.Listeners)),
    "capabilities" to CommandRegistration("", CommandFactory.Alone(Command.Capabilities)),
    "shim-version" to CommandRegistration("", CommandFactory.Alone(Command.ShimVersion)),
    "init" to CommandRegistration("", CommandFactory.Alone(Command.Init)),
    "install-seatd" to CommandRegistration("", CommandFactory.Alone(Command.InstallSeatd)),
    "offer-desktop" to CommandRegistration(
        "[--show]",
        CommandFactory { a ->
            when (a.drop(1)) {
                emptyList<String>() -> Command.OfferDesktop(showOnly = false)
                listOf("--show") -> Command.OfferDesktop(showOnly = true)
                else -> null
            }
        },
    ),
    "install" to CommandRegistration("[--replace <name>]...", CommandFactory.LinkCommands),
    "uninstall" to CommandRegistration("[--keep-claude]", CommandFactory.LinkCommands),
    // `login [--no-browser | <head> [--label <name> [--discard]] | <server> [--key-stdin]]`: bare `splice login`
    // opens Splice Console's Accounts page (`--no-browser` prints the launch URL instead). `--label` / `--discard`
    // (V4-276) and `--key-stdin` (server mode, F7) apply to explicit head/server logins.
    "login" to CommandRegistration(
        "[--no-browser | <head> [--label <name> [--discard]] | <server> [--key-stdin]]",
        CommandFactory { a ->
            val flag = a.indexOf(LABEL_FLAG)
            // An option where the name should be is a forgotten name, never a label called --discard.
            val label = if (flag > 0) a.getOrNull(flag + 1)?.takeUnless { it.startsWith("--") } else null
            val discard = DISCARD_FLAG in a
            val keyStdin = KEY_STDIN_FLAG in a
            val noBrowser = CONSOLE_NO_BROWSER in a
            val positional = a.filterIndexed { i, word ->
                i > 0 && word != DISCARD_FLAG && word != KEY_STDIN_FLAG && word != CONSOLE_NO_BROWSER &&
                    (flag < 1 || i != flag && i != flag + 1)
            }
            // A bare --label, a second --label or a second positional is a mistake, not an unlabeled
            // login: the parse fails and usage prints, nothing is silently dropped. So is --discard
            // without --label, or twice, or --no-browser combined with head/server options.
            val malformed = flag > 0 && label == null || a.count { it == LABEL_FLAG } > 1 || positional.size > 1 ||
                discard && (label == null || a.count { it == DISCARD_FLAG } > 1) ||
                a.count { it == KEY_STDIN_FLAG } > 1 || a.count { it == CONSOLE_NO_BROWSER } > 1 ||
                noBrowser && (positional.isNotEmpty() || label != null || discard || keyStdin)
            if (malformed) null else Command.Login(positional.firstOrNull(), label, discard, keyStdin, noBrowser)
        },
    ),
    // Nov 16, 2026: server mode (docs/specs/server-mode.md, F2); `login <server>` signs in, this forgets the key.
    "logout" to CommandRegistration(
        "<server>",
        CommandFactory { a -> a.getOrNull(1)?.takeIf { a.size == 2 }?.let(Command::Logout) },
    ),
    "setup" to CommandRegistration(
        "[--update | --next]",
        CommandFactory { a ->
            when {
                a.size == 1 -> Command.Setup()
                a.size == 2 && a[1] == "--next" -> Command.SetupNext
                a.size == 2 && a[1] == SETUP_UPDATE_FLAG -> Command.Setup(update = true)
                else -> null
            }
        },
    ),
    "add" to CommandRegistration(
        "<profile> [--name NAME] [--base-url URL] [--model ID[:WINDOW]]... " +
            "[--live] [--yes]",
        CommandFactory { a -> Command.Add(a.drop(1)) },
    ),
    // 2026-09-22: `splice models [provider]` — the endpoint's own roster beside the declared one.
    "models" to CommandRegistration("[provider] [--all]", CommandFactory { a -> Command.Models(a.drop(1)) }),
    "accounts" to CommandRegistration(
        "[$ACCOUNTS_AVAILABLE_FLAG] [$CLI_JSON_FLAG]",
        CommandFactory { a ->
            val rest = a.drop(1)
            val available = rest.count { it == ACCOUNTS_AVAILABLE_FLAG }
            val json = rest.count { it == CLI_JSON_FLAG }
            val unknown = rest.any { it != ACCOUNTS_AVAILABLE_FLAG && it != CLI_JSON_FLAG }
            val duplicates = available > 1 || json > 1
            if (unknown || duplicates) null else Command.Accounts(available == 1, json == 1)
        },
    ),
    "upgrade" to CommandRegistration(
        "[--to vX.Y.Z] [--wait] [--now] [--rollback] [--set-aside] [--unchecked] [--leave-out-broken]",
        CommandFactory { a -> Command.Upgrade(a.drop(1)) },
    ),
    "status" to CommandRegistration("", CommandFactory.Alone(Command.Status)),
    "console" to CommandRegistration(CONSOLE_PILOT_USAGE, CommandFactory { a -> Command.Console(a.drop(1)) }),
    // Kept for the machines that use it. Not in the usage text and not in the docs (Nov 13, 2026).
    "mcp" to CommandRegistration(
        splice.setup.mcp.MCP_SERVICE_USAGE,
        CommandFactory { a -> Command.Mcp(a.drop(1)) },
    ),
    "restart" to CommandRegistration(
        "[--wait|--now] [--leave-out-broken]",
        CommandFactory { a ->
            val args = a.drop(1)
            val leave = "--leave-out-broken" in args
            when (args - "--leave-out-broken") {
                emptyList<String>() -> Command.Restart(leaveOutBroken = leave)
                listOf("--now") -> Command.Restart(now = true, leaveOutBroken = leave)
                listOf("--wait") -> Command.Restart(wait = true, leaveOutBroken = leave)
                else -> null
            }
        },
    ),
    "key" to CommandRegistration(
        "set <ENV_NAME> [--value V | --stdin] | list | unset <ENV_NAME>",
        CommandFactory { a -> Command.Key(a.drop(1)) },
    ),
    // Oct 26, 2026: replaces the management key while the daemon runs, stranding no session (RotateKeyCommand).
    "rotate-key" to CommandRegistration("", CommandFactory.Alone(Command.RotateKey)),
    "logs" to CommandRegistration(
        "[--provider <key>] [--tail N] [--follow]",
        CommandFactory { a -> Command.Logs(a.drop(1)) },
    ),
    // Nov 13, 2026: a session's fallback model while every login is held on the one it asks for (FallbackCommand).
    "fallback" to CommandRegistration(
        "[<session> <model>|off]",
        CommandFactory { a -> Command.Fallback(a.drop(1)).takeIf { it.args.size in setOf(0, FALLBACK_SET_WORDS) } },
    ),
    // Oct 26, 2026: `sessions relaunch` relaunches each session holding a planted turn key (SessionsRelaunchCommand).
    // Oct 27, 2026: `sessions --json` prints the same sessions as one JSON document (SessionsJson).
    "sessions" to CommandRegistration(
        "[relaunch [--when-idle] | $CLI_JSON_FLAG]",
        CommandFactory { a ->
            when {
                a.size == 1 -> Command.Sessions
                a.size == 2 && a[1] == "relaunch" -> Command.SessionsRelaunch
                a.drop(1) == listOf("relaunch", "--when-idle") -> Command.SessionsRelaunchWhenIdle
                a.size == 2 && a[1] == CLI_JSON_FLAG -> Command.SessionsAsJson
                else -> null
            }
        },
    ),
    // Nov 25, 2026: the visual mode's feed written from a shell, the value on standard input (FeedCommand).
    "feed" to CommandRegistration(
        "<name> [--follow]   (the JSON value is read from standard input; --follow: one value per line)",
        CommandFactory { a ->
            val follow = a.count { it == FEED_FOLLOW_FLAG }
            val names = a.drop(1).filter { it != FEED_FOLLOW_FLAG }
            names.singleOrNull()?.takeIf { follow <= 1 }?.let { Command.Feed(it, follow == 1) }
        },
    ),
    "perf" to CommandRegistration("[--window 1h|24h|7d]", CommandFactory { a -> Command.Perf(a.drop(1)) }),
    // Nov 13, 2026: `usage --json` prints every command's logins and their plan windows as one JSON document
    // (UsageJson). The bare verb is refused: only the document exists yet.
    "usage" to CommandRegistration(
        CLI_JSON_FLAG,
        CommandFactory { a -> Command.UsageAsJson.takeIf { a.drop(1) == listOf(CLI_JSON_FLAG) } },
    ),
    // Nov 13, 2026: a Claude command's limit resets, listed, or one spent on the person's word (LimitResetCommand).
    "limit-reset" to CommandRegistration(
        "<command> [<login> [fable|weekly|full|5-hour]]",
        CommandFactory { a -> Command.LimitReset(a.drop(1)).takeIf { it.args.size in 1..LIMIT_RESET_SPEND_WORDS } },
    ),
    "wire" to CommandRegistration(
        "<head> [--last N] [--json]",
        CommandFactory { a -> Command.Wire(a.drop(1)) },
    ),
    "trace" to CommandRegistration(
        "<head|provider> [--last N] [--session S] [--turn ID] [--json] [--purge]",
        CommandFactory { a -> Command.Trace(a.drop(1)) },
    ),
    // Oct 19, 2026: named peers (docs/specs/peer-messaging.md 5); the verb's own words are PeerCommand's to parse.
    "peer" to CommandRegistration(PEER_USAGE, CommandFactory { a -> Command.Peer(a.drop(1)) }),
    "mod" to CommandRegistration(splice.mods.command.MOD_USAGE, CommandFactory { a -> Command.Mod(a.drop(1)) }),
    "plugin" to CommandRegistration(
        splice.launch.plugin.PLUGIN_USAGE,
        CommandFactory { a -> Command.Plugin(a.drop(1)) },
    ),
    // Nov 15, 2026: server mode (docs/specs/server-mode.md); its nouns and verbs are its command's to parse.
    "server" to CommandRegistration(
        splice.server.command.SERVER_USAGE,
        CommandFactory { a -> Command.Server(a.drop(1)) },
    ),
    // Nov 16, 2026: Claude Desktop's Code tab (docs/specs/desktop-door.md); its verbs are its command's to parse.
    "desktop" to CommandRegistration(
        splice.setup.desktop.DESKTOP_USAGE,
        CommandFactory { a -> Command.Desktop(a.drop(1)) },
    ),
    "launch" to CommandRegistration(
        splice.sessions.command.launch.LAUNCH_USAGE,
        CommandFactory { a -> Command.Launch(a.drop(1)) },
    ),
    "session" to CommandRegistration(
        splice.sessions.command.seat.SESSION_USAGE,
        CommandFactory { a -> Command.Session(a.drop(1)) },
    ),
    // Nov 17, 2026: the lane the terminal's `claude` runs on (docs/specs/door-default.md).
    "claude" to CommandRegistration(
        splice.setup.claude.CLAUDE_USAGE,
        CommandFactory { a -> Command.Claude(a.drop(1)) },
    ),
    "harness" to CommandRegistration(
        splice.setup.harness.HARNESS_USAGE,
        CommandFactory { a -> Command.Harness(a.drop(1)) },
    ),
    "remote" to CommandRegistration(
        splice.share.command.REMOTE_USAGE,
        CommandFactory { a -> Command.Remote(a.drop(1)) },
    ),
    // Jan 2, 2027: the gateway on another of the person's machines, with a device key (JoinCommand).
    "join" to CommandRegistration(splice.share.command.JOIN_USAGE, CommandFactory { a -> Command.Join(a.drop(1)) }),
)

/** argv -> Command. Was `Command.parse` on the type's own static block — the shape the same
 *  2026-08-15 style law bans — so the parse seam becomes its own tiny collaborator and the table it
 *  reads stays a file-scope val. */
internal class CommandParser {

    /** The table's own registrations, including internal verbs; no parallel coverage list. */
    internal val registeredVerbs: Set<String> get() = verbs.keys

    /** Explicit help is usage for the selected registration, never a parsed command. */
    internal fun help(args: Array<String>): String? {
        val registration = verbs[args.firstOrNull()] ?: return null
        if (args.takeWhile { it != END_OF_FLAGS }.none { it in helpFlags }) return null
        val prefix = "usage: splice ${args.first()}"
        return if (registration.usage.isEmpty()) prefix else "$prefix ${registration.usage}"
    }

    /** argv -> Command, or null for an unknown/empty verb (caller prints usage). */
    internal fun parse(args: Array<String>): Command? = verbs[args.firstOrNull()]?.invoke(args)
}

// `splice feed <name> --follow`: one process writes every line it is given, instead of one process per write.
private const val FEED_FOLLOW_FLAG = "--follow"

// `splice setup --update`: offer only what a new release adds.
private const val SETUP_UPDATE_FLAG = "--update"

private const val ACCOUNTS_AVAILABLE_FLAG = "--available"
private const val CLI_JSON_FLAG = "--json"
