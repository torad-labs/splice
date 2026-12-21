// NEW: v0.4.0 FEATURES.md §4 — how a registered Claude Code session joins the splice head it talks to: by
// the LAUNCH splice made. The launcher declares every session it starts (pid, process birth, head, base URL)
// in the owner-only launch roster (LaunchOwners), and a pid joins a head only when its record is there, its birth
// matches the live process, and the head owning the declared port is the head declared. Nothing is inferred
// from a process environment any more. The environment is read for ONE fact, and only when there is no launch
// record: a readable environment without SPLICE=1 is a session splice never launched (DIRECT, V4-293). The
// file is STREAMED entry by entry: bytes are kept only while the entry can still be one of the two keys, so a
// foreign entry (a credential) is skipped to its NUL byte by byte and is never buffered and never decoded.
// Everything else — unreadable, empty, a splice launch with no record — is UNKNOWN ("unknown head"). The MCP plan
// reads one more key the same way, CLAUDE_CONFIG_DIR, to know which config home a session runs under. Key rotation
// (Oct 26, 2026) asks whether a session's ANTHROPIC_AUTH_TOKEN is one of splice's keys: that value is a credential, so
// it is handed to the caller's test and kept nowhere. On macOS, which has no /proc, the same block comes from ps
// (DarwinPs) and is scanned the same way. PR #247's fifth review asks two more facts of a session, to know whether
// its hosted MCP servers hold a replaced MCP key: when it started, as its launch record says, and the arguments it was
// started with, which name the MCP config file its launch wrote. The arguments come from /proc/<pid>/cmdline, or on
// macOS from ProcessHandle, and are scanned by the caller and kept nowhere. door-sessions (Nov 20, 2026): a launch
// record whose base URL is a door, this machine's or another machine's, places the session on that door (LaunchDoors,
// the reader record-launch wrote the record with), before any head is asked. head-catalog (Nov 19, 2026) narrows it: a
// head's command starts its session on this machine's Splice gateway, whose address is the door's, so a record naming a
// head other than `claude` there is that head's session, not a door session. Dec 20, 2026: with no launch record, the
// environment's base URL is read too (never a credential), and this machine's door there is a door session: Claude
// Desktop's Code tab, which splice's process wrapper starts, records no launch.
package splice.sessions.registry

import splice.core.process.LaunchMarker
import splice.core.topology.CLAUDE_COMMAND
import splice.core.topology.LaunchDoors
import splice.core.turn.GATEWAY_PATH
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.storage.process.LaunchOwner
import splice.storage.process.LaunchOwners
import splice.topology.TopologyStatePaths
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.time.Instant

private const val SPLICE_MARKER = "SPLICE"
private const val BASE_URL_VARIABLE = "ANTHROPIC_BASE_URL"
private const val MANTLE_URL_VARIABLE = "ANTHROPIC_BEDROCK_MANTLE_BASE_URL"
private const val CONFIG_HOME_VARIABLE = "CLAUDE_CONFIG_DIR"
private const val CHUNK = 8192
private const val NUL: Byte = 0

public class ProcessEnvironment(
    private val procRoot: Path = Paths.get("/proc"),
    private val owners: LaunchOwners = LaunchOwners(TopologyStatePaths().current().stateDir),
    /** The Mac's ps; a test of a Linux tree passes one that is not here, so its tree decides on a Mac too. */
    private val darwin: DarwinPs = DarwinPs(),
) {
    private val localHead = Regex("^https?://127\\.0\\.0\\.1:(\\d+)")
    private val onGateway = Regex("^https?://127\\.0\\.0\\.1:\\d+(?:/door|${Regex.escape(GATEWAY_PATH)})/?$")
    private val wanted = listOf(SPLICE_MARKER, BASE_URL_VARIABLE, MANTLE_URL_VARIABLE).map { "$it=".toByteArray() }
    private val configHome = listOf("$CONFIG_HOME_VARIABLE=").map { it.toByteArray() }

    /** The config home [pid] runs under: its CLAUDE_CONFIG_DIR, [vanilla] when that is unset, or null when its
     *  environment could not be read (the process is gone, or not this user's). */
    public fun configHome(pid: Long, vanilla: Path): Path? {
        val read = entries(pid, configHome) ?: return null
        return read[CONFIG_HOME_VARIABLE]?.takeIf { it.isNotBlank() }?.let { Paths.get(it) } ?: vanilla
    }

    /** Whether [pid]'s environment holds [variable] with a value [match] accepts, or null when the environment could
     *  not be read. An empty value, which Claude Code reads as unset, is never matched. The value is a credential: it
     *  goes to [match] and is kept nowhere. */
    public fun holds(pid: Long, variable: String, match: CredentialMatch): Boolean? {
        val read = entries(pid, listOf("$variable=".toByteArray())) ?: return null
        return read[variable]?.takeIf { it.isNotEmpty() }?.let(match::matches) ?: false
    }

    /** When [pid] started, as its launch recorded it and the live process still shows (LaunchOwners), or null when
     *  splice holds no such record: a process splice did not launch, or one that is gone. */
    public fun started(pid: Long): Instant? = owners.read(pid)?.let { Instant.parse(it.startedAt) }

    /** The arguments [pid] was started with, after its command, or null when they could not be read: the process is
     *  gone, or not this user's. */
    public fun arguments(pid: Long): List<String>? {
        if (darwin.here) {
            return ProcessHandle.of(pid).flatMap { it.info().arguments() }.map { it.toList() }.orElse(null)
        }
        // gone, or not this user's; a zombie's is empty, which is not its arguments either
        val read = try {
            Files.readAllBytes(procRoot.resolve(pid.toString()).resolve("cmdline")).takeIf { it.isNotEmpty() }
        } catch (failure: IOException) {
            HandledFailures.record("process_environment.read_cmdline", failure, LogSink {})
            null
        } ?: return null
        // each argument ends with a NUL byte, the command first
        return read.toString(Charsets.UTF_8).removeSuffix("\u0000").split("\u0000").drop(1)
    }

    /** Whether a variable's value, a credential, is the one its caller looks for. It sees the value and keeps it
     *  nowhere. */
    public fun interface CredentialMatch {
        public fun matches(value: String): Boolean
    }

    /** How [pid] reaches its provider: the door its launch declared, when [doors] reads its base URL as one (the reader
     *  its record was written with); the head its launch declared, when [headOf] still names that head on the declared
     *  port; DIRECT for a readable environment of a process splice never launched; else UNKNOWN. [doors] is null where
     *  the topology could not be read, and then no launch is placed on a door. */
    public fun route(pid: Long, doors: LaunchDoors?, headOf: HeadOfPort): SessionRoute {
        val launch = owners.read(pid) ?: return unlaunched(pid, doors)
        if (launch.kind != "session") return SessionRoute.Unknown
        return gatewayHead(launch)
            ?: doors?.of(launch.head, launch.baseUrl)?.let(SessionRoute::Door)
            ?: onHead(launch, headOf)
    }

    /** head-catalog: a head's command starts its session on the Splice gateway, which no head's port answers, and its
     *  launch records the head it serves (GatewayLaunch, LaunchOwnerCommand), so this machine's gateway does not make
     *  it a door session. `claude` on the gateway is the door's, and reads as one. */
    private fun gatewayHead(launch: LaunchOwner): SessionRoute.Head? = launch.head
        .takeIf { it != CLAUDE_COMMAND && onGateway.containsMatchIn(launch.baseUrl) }
        ?.let(SessionRoute::Head)

    /** The head [launch] declared, when [headOf] still names that head on the declared port, or when the launch's
     *  base URL is the Splice gateway, which no head's port answers and which names its head by the launch itself;
     *  else UNKNOWN. */
    private fun onHead(launch: LaunchOwner, headOf: HeadOfPort): SessionRoute {
        val port = localHead.find(launch.baseUrl)?.groupValues?.get(1)?.toIntOrNull()
        val gateway = launch.head != CLAUDE_COMMAND && onGateway.containsMatchIn(launch.baseUrl)
        val head = if (gateway) launch.head else port?.let(headOf::invoke)
        return if (head == launch.head) SessionRoute.Head(head) else SessionRoute.Unknown
    }

    /** No launch record: a session whose environment was read and carries no SPLICE=1 is Direct, unless its base URL is
     *  this machine's door, and a splice launch nothing recorded (or one whose environment could not be read) is
     *  Unknown. */
    private fun unlaunched(pid: Long, doors: LaunchDoors?): SessionRoute {
        val read = entries(pid, wanted) ?: return unreadOnDarwin(pid)
        if (read[SPLICE_MARKER] == "1") return SessionRoute.Unknown
        return onLocalDoor(read[BASE_URL_VARIABLE], doors) ?: onLocalDoor(read[MANTLE_URL_VARIABLE], doors)
            ?: SessionRoute.Direct
    }

    /** Dec 20, 2026: Claude Desktop starts its Code tab's Claude Code through the process wrapper splice installs, with
     *  this machine's door as its base URL, and nothing records that launch. Its turns go through the door, so it is a
     *  door session, as `claude` on the door is; it read as Direct ("unknown head") while it wrote through the door.
     *  Only this machine's door counts: another machine's needs the `[remote.<command>]` a launch record names. */
    private fun onLocalDoor(baseUrl: String?, doors: LaunchDoors?): SessionRoute.Door? =
        baseUrl?.let { doors?.of(CLAUDE_COMMAND, it) }?.takeIf { it.machine == null }?.let(SessionRoute::Door)

    /** Whether [pid]'s arguments carry splice's launch mark in a --settings JSON, or null when they could not be read. */
    private fun markedArguments(pid: Long): Boolean? {
        val arguments = ProcessHandle.of(pid).flatMap { it.info().arguments() }.orElse(null) ?: return null
        val marked = "\"${LaunchMarker.SPLICE_LAUNCH_KEY}\":true"
        return arguments.toList().zipWithNext().any { (flag, value) ->
            flag == LaunchMarker.SETTINGS_FLAG && marked in value
        }
    }

    /** An environment not read: on macOS, which hides a hardened binary's, the arguments say it instead (LaunchMarker):
     *  read without splice's mark is Direct, and with it, or unread, Unknown. Elsewhere it is Unknown, as before. */
    private fun unreadOnDarwin(pid: Long): SessionRoute =
        if (darwin.here && markedArguments(pid) == false) SessionRoute.Direct else SessionRoute.Unknown

    /** The wanted entries, or null when the environment was not READ: the file could not be opened or
     *  failed mid-stream (the entries seen so far are not the environment), or it held no byte at all
     *  (the kernel's answer for a zombie), which is no evidence the process lacks SPLICE=1. */
    private fun entries(pid: Long, keys: List<ByteArray>): Map<String, String>? {
        if (darwin.here) return darwinEntries(pid, keys)
        val scan = EnvironScan(keys)
        val read = Cancellables.runCatchingCancellable {
            Files.newInputStream(procRoot.resolve(pid.toString()).resolve("environ")).use(scan::read)
        }.onFailure { HandledFailures.record("process_environment.read_environ", it, LogSink {}) }
        return scan.found.takeIf { read.isSuccess && scan.bytes > 0 }
    }

    /** The wanted entries of the block ps gave, or null when ps could not read the process or macOS hid its
     *  environment (an empty block), as for an unreadable /proc environ. */
    private fun darwinEntries(pid: Long, keys: List<ByteArray>): Map<String, String>? {
        val block = darwin.environ(pid) ?: return null
        val scan = EnvironScan(keys)
        scan.read(ByteArrayInputStream(block))
        return scan.found.takeIf { scan.bytes > 0 }
    }
}

/** One pass over a NUL-separated environment block. An entry is buffered only while every byte so
 *  far is a prefix of a wanted key (after the key fully matched, the value follows); the first
 *  diverging byte drops the buffer and the rest of that entry is discarded unread. */
private class EnvironScan(private val wanted: List<ByteArray>) {
    private val entry = ByteArrayOutputStream()
    private var matching: List<ByteArray> = wanted

    /** The wanted entries seen so far, key to value. */
    val found: MutableMap<String, String> = mutableMapOf()

    /** Every byte the environment held, wanted or not: zero is an environment that was not there. */
    var bytes: Long = 0L
        private set

    fun read(input: InputStream) {
        val chunk = ByteArray(CHUNK)
        var n = input.read(chunk)
        while (n >= 0) {
            bytes += n
            for (i in 0 until n) byte(chunk[i])
            n = input.read(chunk)
        }
        byte(NUL)
    }

    private fun byte(b: Byte) {
        if (b == NUL) {
            if (matching.isNotEmpty() && entry.size() > 0) emit()
            entry.reset()
            matching = wanted
            return
        }
        if (matching.isEmpty()) return
        val at = entry.size()
        matching = matching.filter { key -> at >= key.size || key[at] == b }
        if (matching.isEmpty()) entry.reset() else entry.write(b.toInt())
    }

    private fun emit() {
        val text = entry.toString(Charsets.UTF_8)
        if (matching.any { it.size <= entry.size() }) found[text.substringBefore('=')] = text.substringAfter('=')
    }
}
