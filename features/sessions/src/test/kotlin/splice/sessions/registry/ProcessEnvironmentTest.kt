// A registered session joins a head by the LAUNCH splice made: the launcher's roster record (pid, birth, head,
// base URL), checked against the head that owns the declared port. Nothing is inferred from a process environment;
// it is read only to tell a session splice never launched (DIRECT) from one it cannot place (UNKNOWN). door-sessions
// (Nov 20, 2026): a launch recorded at a door, this machine's control port at /door or /desktop or another machine's
// door a `[remote.<command>]` names, places the session on that door, which is no head's. Before it such a session
// read as UNKNOWN; the tests that pinned that now see the door.
package splice.sessions.registry

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.LaunchDoor
import splice.core.topology.LaunchDoors
import splice.core.topology.RemoteConfig
import splice.storage.process.LaunchOwners
import splice.storage.process.LaunchProcess
import splice.storage.process.LaunchProcessIdentity
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import kotlin.random.Random

class ProcessEnvironmentTest {
    private val heads = HeadOfPort { port -> mapOf(3099 to "codex", 3101 to "claudex")[port] }
    private val doors = LaunchDoors(
        mapOf(
            "boxdoor" to RemoteConfig("http://devbox.lan:3097/door"),
            "claudex-box" to RemoteConfig("http://devbox.lan:3097/claudex"),
        ),
        CONTROL_PORT,
    )
    private val birth = Instant.parse("2026-01-01T00:00:00Z")

    private fun roster(root: Path, born: Instant = birth) =
        LaunchOwners(root.resolve("state"), LaunchProcessIdentity { LaunchProcess(born) })

    private fun environ(root: Path, pid: Long, vararg entries: String): Path {
        val dir = Files.createDirectories(root.resolve("proc").resolve(pid.toString()))
        return Files.write(dir.resolve("environ"), entries.joinToString("\u0000").toByteArray())
    }

    private fun environment(root: Path, owners: LaunchOwners = roster(root)) =
        ProcessEnvironment(root.resolve("proc"), owners, DarwinPs(here = false))

    @Test
    fun `a session joins the head its launch declared, whatever its environment says`(@TempDir root: Path) {
        val owners = roster(root)
        owners.write(41, "claudex", "http://127.0.0.1:3101", "session", "other")
        owners.write(42, "claudex", "http://127.0.0.1:$CONTROL_PORT/door", "session", "other")
        owners.write(43, "claude-splice", "http://127.0.0.1:3102", "session", "other")
        environ(root, 41, "HOME=/home/me")
        val env = environment(root, owners)
        assertEquals(SessionRoute.Head("claudex"), env.route(41, doors, heads))
        assertEquals(SessionRoute.Head("claudex"), env.route(42, doors, heads), "a head using the gateway stays a head")
        assertEquals(
            SessionRoute.Head("claude-splice"),
            env.route(43, doors) { port -> "claude-splice".takeIf { port == 3102 } },
            "an old head on its own port is not the side-by-side door",
        )
    }

    @Test
    fun `a launch whose port a different head now owns, or no head owns, stays unknown`(@TempDir root: Path) {
        val owners = roster(root)
        owners.write(41, "codex", "http://127.0.0.1:3101", "session", "other")
        owners.write(42, "claudex", "http://127.0.0.1:4000", "session", "other")
        owners.write(43, "claudex", "https://api.example.com", "session", "other")
        val env = environment(root, owners)
        assertEquals(SessionRoute.Unknown, env.route(41, doors, heads), "the declared head is not the one on that port")
        assertEquals(SessionRoute.Unknown, env.route(42, doors, heads), "no head owns the port")
        assertEquals(SessionRoute.Unknown, env.route(43, doors, heads), "not a local head")
    }

    @Test
    fun `a session launched on a door is placed on that door, this machine's or another machine's`(
        @TempDir root: Path,
    ) {
        val owners = roster(root)
        val env = environment(root, owners)
        for (command in listOf("claude", "claude-splice")) {
            for (path in listOf("/door", "/desktop")) {
                val address = "http://127.0.0.1:$CONTROL_PORT$path"
                owners.write(71, command, address, "session", "other")
                assertEquals(
                    SessionRoute.Door(LaunchDoor(command, address, null)),
                    env.route(71, doors, heads),
                    "keep the launcher's command for resume on $address",
                )
            }
        }
        owners.write(73, "boxdoor", "http://devbox.lan:3097/door", "session", "other")
        assertEquals(
            SessionRoute.Door(LaunchDoor("boxdoor", "http://devbox.lan:3097/door", "devbox.lan")),
            env.route(73, doors, heads),
        )
    }

    @Test
    fun `a launch that names no door, or a door the topology does not know, is not placed on one`(
        @TempDir root: Path,
    ) {
        val owners = roster(root)
        owners.write(81, "claude", "http://127.0.0.1:${CONTROL_PORT + 1}/door", "session", "other")
        owners.write(82, "claude", "http://devbox.lan:3097/door", "session", "other")
        owners.write(83, "claudex-box", "http://devbox.lan:3097/claudex", "session", "other")
        owners.write(84, "claude", "http://127.0.0.1:$CONTROL_PORT/door", "login", "other")
        owners.write(85, "claude", "http://127.0.0.1:$CONTROL_PORT/door", "session", "other")
        owners.write(86, "claude-splice", "http://127.0.0.1:$CONTROL_PORT/door", "session", "other")
        val env = environment(root, owners)
        assertEquals(SessionRoute.Unknown, env.route(81, doors, heads), "another port is not this machine's door")
        assertEquals(SessionRoute.Unknown, env.route(82, doors, heads), "no [remote.claude] names that door")
        assertEquals(SessionRoute.Unknown, env.route(83, doors, heads), "another machine's command is no door")
        assertEquals(SessionRoute.Unknown, env.route(84, doors, heads), "a login is not a session")
        assertEquals(SessionRoute.Unknown, env.route(85, null, heads), "an unread topology places no door")
        assertEquals(SessionRoute.Unknown, env.route(86, null, heads), "a missing door is not a claude-splice head")
    }

    @Test
    fun `a record of a login, or of another process with the same pid, never names a head`(@TempDir root: Path) {
        roster(root).write(51, "claudex", "http://127.0.0.1:3101", "login", "other")
        roster(root).write(52, "claudex", "http://127.0.0.1:3101", "session", "other")
        val reused = environment(root, roster(root, born = Instant.parse("2026-02-02T00:00:00Z")))
        assertEquals(SessionRoute.Unknown, environment(root).route(51, doors, heads), "a login is not a session")
        assertEquals(SessionRoute.Unknown, reused.route(52, doors, heads), "a reused pid has another birth")
    }

    // Dec 20, 2026: Claude Desktop starts its Code tab through the wrapper splice installs, which records no launch; its
    // base URL is this machine's door, so it is a door session. It read as Direct, "unknown head", while it wrote.
    @Test
    fun `a session with no launch record whose base URL is this machine's door is on the door`(@TempDir root: Path) {
        environ(root, 91, "HOME=/home/me", "ANTHROPIC_BASE_URL=http://127.0.0.1:$CONTROL_PORT/door")
        environ(root, 92, "ANTHROPIC_BEDROCK_MANTLE_BASE_URL=http://127.0.0.1:$CONTROL_PORT/desktop/")
        environ(root, 93, "ANTHROPIC_BASE_URL=http://devbox.lan:3097/door")
        environ(root, 94, "ANTHROPIC_BASE_URL=http://127.0.0.1:${CONTROL_PORT + 1}/door")
        environ(root, 95, "SPLICE=1", "ANTHROPIC_BASE_URL=http://127.0.0.1:$CONTROL_PORT/door")
        val env = environment(root)
        val local = "http://127.0.0.1:$CONTROL_PORT"
        assertEquals(SessionRoute.Door(LaunchDoor("claude", "$local/door", null)), env.route(91, doors, heads))
        assertEquals(SessionRoute.Door(LaunchDoor("claude", "$local/desktop", null)), env.route(92, doors, heads))
        assertEquals(SessionRoute.Direct, env.route(93, doors, heads), "another machine's door needs a launch record")
        assertEquals(SessionRoute.Direct, env.route(94, doors, heads), "another port is not this machine's door")
        assertEquals(SessionRoute.Unknown, env.route(95, doors, heads), "a splice launch nothing recorded")
        assertEquals(SessionRoute.Direct, env.route(91, null, heads), "an unread topology places no door")
    }

    @Test
    fun `a splice marker without a launch record is not placed on a head`(@TempDir root: Path) {
        environ(root, 11, "SPLICE=1", "ANTHROPIC_BASE_URL=http://127.0.0.1:3099", "SECRET_TOKEN=never-read")
        assertEquals(SessionRoute.Unknown, environment(root).route(11, doors, heads), "the environment is no launch")
    }

    @Test
    fun `direct needs an environment that was READ, unknown is everything splice cannot place`(@TempDir root: Path) {
        val junk = byteArrayOf(0xff.toByte(), 0xfe.toByte(), 0xc0.toByte())
        val dir = Files.createDirectories(root.resolve("proc").resolve("21"))
        // A credential entry that is not valid UTF-8: reading Direct proves it was skipped unread, never decoded.
        val block = "API_KEY=".toByteArray() + junk + byteArrayOf(0) + "SPLICEX=1".toByteArray()
        Files.write(dir.resolve("environ"), block)
        environ(root, 31, "HOME=/home/me", "ANTHROPIC_API_KEY=never-read")
        environ(root, 32, "SPLICE=0", "ANTHROPIC_BASE_URL=http://127.0.0.1:3099")
        environ(root, 33)
        val unreadable = environ(root, 34, "HOME=/home/me")
        Files.setPosixFilePermissions(unreadable, emptySet())
        Files.createDirectories(root.resolve("proc").resolve("35").resolve("environ"))
        val env = environment(root)
        assertEquals(SessionRoute.Direct, env.route(21, doors, heads), "a look-alike key is not the marker")
        assertEquals(SessionRoute.Direct, env.route(31, doors, heads), "read, no SPLICE=1: talks to its provider")
        assertEquals(SessionRoute.Direct, env.route(32, doors, heads), "SPLICE=0 is not SPLICE=1")
        assertEquals(SessionRoute.Unknown, env.route(33, doors, heads), "an empty environment is no evidence")
        assertEquals(SessionRoute.Unknown, env.route(34, doors, heads), "another user's process: permission denied")
        assertEquals(SessionRoute.Unknown, env.route(35, doors, heads), "a read that fails is not a read")
        assertEquals(SessionRoute.Unknown, env.route(99, doors, heads), "no such process reads as no environment")
    }

    // Key rotation (Oct 26, 2026): a session launched before the key helper holds one of splice's keys in
    // ANTHROPIC_AUTH_TOKEN, which a rotated key strands, so it is relaunched. A head that forwards the person's own
    // login leaves his own token in that variable, so what tells is whether its value is one of splice's keys: the
    // caller's match is handed the variable's own value, and an empty one, which Claude Code reads as unset, holds
    // no key.
    @Test
    fun `whether an environment's variable holds a value the caller's test accepts is answered from that value alone`(
        @TempDir root: Path,
    ) {
        environ(root, 61, "HOME=/home/me", "$TOKEN=$KEY", "SPLICE=1")
        environ(root, 62, "${TOKEN}_X=$KEY", "X$TOKEN=$KEY", "ANTHROPIC_AUTH=$KEY")
        environ(root, 63, "HOME=/home/me", "$TOKEN=")
        environ(root, 64)
        val env = environment(root)
        val isKey = ProcessEnvironment.CredentialMatch { it == KEY }
        assertEquals(true, env.holds(61, TOKEN, isKey))
        assertEquals(false, env.holds(61, TOKEN) { it == "the-persons-own-login" }, "another value is not the key")
        assertEquals(false, env.holds(62, TOKEN, isKey), "a look-alike name is not the variable")
        assertEquals(false, env.holds(63, TOKEN) { true }, "an empty value holds no key: Claude Code reads it as unset")
        assertEquals(null, env.holds(64, TOKEN, isKey), "an empty environment was not read")
        assertEquals(null, env.holds(99, TOKEN, isKey), "no such process: nothing was read")
    }

    // The scan is a parser of whatever block the kernel hands back, so the answer is checked against a plain model
    // of it over generated blocks: entries split at NUL, a name ends at the first `=`, a value must not be empty, and
    // the value tested is the variable's own. A block that names the variable twice is no environment a shell or
    // Claude Code makes, and the goal says nothing of one, so none is generated.
    @Test
    fun `the answer agrees with the plain reading of any environment block`(@TempDir root: Path) {
        val random = Random(SEED)
        val env = environment(root)
        var pid = 1000L
        while (pid < 1000L + GENERATED_BLOCKS) {
            val entries = List(random.nextInt(MAX_ENTRIES)) { generatedEntry(random) }
            val named = entries.filter { it.substringBefore('=', "") == TOKEN }
            if (named.size > 1) continue
            environ(root, pid, *entries.toTypedArray())
            val block = entries.joinToString("\u0000")
            val expected = if (block.isEmpty()) null else named.singleOrNull()?.substringAfter('=') == KEY
            assertEquals(expected, env.holds(pid, TOKEN) { it == KEY }) { "block ${entries.map { it.take(40) }}" }
            pid++
        }
    }

    /** One entry, as likely to be the variable or a near miss of it as anything else, with the key, a value or none. */
    private fun generatedEntry(random: Random): String {
        val names = listOf(TOKEN, "${TOKEN}_X", "X$TOKEN", TOKEN.dropLast(1), "ANTHROPIC_AUTH", "HOME", "", "=")
        val name = names[random.nextInt(names.size)]
        val value = if (random.nextInt(3) == 0) {
            KEY
        } else {
            buildString { repeat(random.nextInt(4)) { append(VALUE_CHARS.random(random)) } }
        }
        return if (random.nextBoolean()) "$name=$value" else name + value
    }
}

private const val TOKEN = "ANTHROPIC_AUTH_TOKEN"

// why: the value the caller's test accepts, with an `=` inside it and a character UTF-8 spells in two bytes
private const val KEY = "k=éy"

// why: a fixed seed, so a failing block is the same block on the next run
private const val SEED = 20261026L
private const val GENERATED_BLOCKS = 400
private const val MAX_ENTRIES = 6

// why: an `=` inside a value, and a character UTF-8 spells in two bytes
private const val VALUE_CHARS = "ab=c\u00e9 "

// The control port this machine's door is answered on in these tests.
private const val CONTROL_PORT = 3096
