package splice.mods.command

import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.daemonclient.command.ControlAsk
import splice.daemonclient.command.ControlCall
import splice.daemonclient.command.ControlRequest
import splice.daemonclient.command.VerbExit
import splice.mods.ModNames
import splice.mods.install.ModBun
import splice.topology.TopologyStatePaths
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** The control-plane routes of the mods this machine runs. */
public const val MOD_CATALOG_PATH: String = "/api/mods"

public const val MOD_USAGE: String =
    "install <folder|tarball> [--link] | list | remove <name> | enable <name> [--accept] [--grant <capability>] | " +
        "disable <name> | tags <name> <pid> (on <session> <episode> <task> <phase> <role> | off)"

private const val GRANT_FLAG = "--grant"

public class ModCommand(
    private val env: EnvReader,
    out: TerminalOutput,
    private val err: TerminalOutput,
) {
    private val ask = ControlAsk(
        ControlCall(
            env,
            TerminalOutput { message ->
                err.line(message.map { if (it.isISOControl() && it != '\n') ' ' else it }.joinToString(""))
            },
            "mod",
        ),
        out,
    )
    private val bun = ModBun(env)
    private val lines = ModLines()

    public fun run(args: List<String>): Int {
        val tail = args.drop(1)
        val result = when (args.firstOrNull()) {
            "install" -> install(tail)
            "list" -> list(tail)
            "remove" -> remove(tail)
            "enable", "disable" -> switch(tail, enabled = args.first() == "enable")
            "tags" -> tags(tail)
            else -> null
        }
        if (result == null) err.line("usage: splice mod $MOD_USAGE")
        return result ?: VerbExit.BAD_USAGE
    }

    private fun tags(args: List<String>): Int? {
        val name = args.firstOrNull()?.takeIf(ModNames::isModName) ?: return null
        val pid = args.getOrNull(1)?.toLongOrNull()?.takeIf { it > 0 } ?: return null
        val path = "$MOD_CATALOG_PATH/$name/request-tags/$pid"
        val values = args.drop(2)
        val keys = listOf("session_id", "episode_id", "task", "phase", "role")
        return when {
            values == listOf("off") ->
                ask.managed(ControlRequest("DELETE", path)) { "Request tags off for $name on process $pid." }
            values.size == keys.size + 1 && values.first() == "on" -> {
                val body = buildJsonObject { keys.zip(values.drop(1)).forEach { (key, value) -> put(key, value) } }
                ask.managed(ControlRequest("POST", path, body)) {
                    "Armed $name for one launch. To stop: splice mod tags $name $pid off"
                }
            }
            else -> null
        }
    }

    private fun install(args: List<String>): Int? {
        val target = target(args, "--link") ?: return null
        val source = try {
            Path.of(target).toAbsolutePath()
        } catch (failure: InvalidPathException) {
            HandledFailures.record("cli.mod.parse_install_path", failure)
            err.line("splice mod: give a valid path to a mod folder or tarball")
            return VerbExit.BAD_USAGE
        }
        val body = buildJsonObject {
            put("source", source.toString())
            if ("--link" in args) put("link", true)
            bun.atInstall()?.let { put("bunPath", it.toString()) }
        }
        return ask.managed(ControlRequest("POST", MOD_CATALOG_PATH, body), line = lines::install)
    }

    private fun list(args: List<String>): Int? = if (args.isEmpty()) {
        ask.managed(ControlRequest("GET", MOD_CATALOG_PATH), line = lines::list)
    } else {
        null
    }

    private fun remove(args: List<String>): Int? {
        val name = args.singleOrNull()?.takeIf(ModNames::isModName) ?: return null
        return ask.managed(ControlRequest("DELETE", "$MOD_CATALOG_PATH/$name")) { row ->
            lines.remove(row, keptFiles(name))
        }
    }

    /** The store folder and log files a removed mod leaves on disk, as the daemon's own paths name them. */
    private fun keptFiles(name: String): List<Path> {
        val paths = TopologyStatePaths(env).current()
        val store = paths.modsDir.resolve("data").resolve(name)
        val logs = listOf("$name.log", "$name.log.1").map { paths.logsDir.resolve("mods").resolve(it) }
        return (listOf(store) + logs).map(Path::toAbsolutePath).filter(Files::exists)
    }

    private fun switch(args: List<String>, enabled: Boolean): Int? {
        val grants = if (enabled) granted(args) else emptyList()
        val rest = args.filterIndexed { at, word -> word != GRANT_FLAG && args.getOrNull(at - 1) != GRANT_FLAG }
        // A project's mod goes by the daemon's name for it, which may end in the folder's.
        val named = target(rest, "--accept".takeIf { enabled })
            ?.takeIf { if (grants.isNullOrEmpty()) ModNames.isModName(it) else ModNames.isListedName(it) }
        if (grants == null || named == null) return null
        val accept = "--accept" in rest
        val body = buildJsonObject {
            put("enabled", enabled)
            if (accept) put("accept", true)
            if (grants.isNotEmpty()) putJsonArray("grant") { grants.forEach { add(it) } }
        }
        return ask.managed(ControlRequest("PUT", "$MOD_CATALOG_PATH/$named", body)) {
            lines.switch(it, enabled, accept, grants)
        }
    }

    /** The capability after each --grant; null when one names none. */
    private fun granted(args: List<String>): List<String>? {
        val named = args.indices.filter { args[it] == GRANT_FLAG }.map { args.getOrElse(it + 1) { GRANT_FLAG } }
        return named.takeIf { it.none { word -> word.startsWith('-') } }
    }

    private fun target(args: List<String>, flag: String?): String? {
        if (args.size !in 1..2) return null
        if (args.size == 2 && flag !in args) return null
        return args.filterNot { it == flag }.singleOrNull()?.takeUnless { it.startsWith('-') }
    }
}
