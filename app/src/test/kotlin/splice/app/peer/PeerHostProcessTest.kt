// Oct 28, 2026 (the per-peer java process was replaced). Each peer ran a JVM of its own, 80 to 110 MB of
// memory apiece, so sixteen peers cost well over a gigabyte. One peer-host process now serves every peer of a state
// folder. Each peer keeps a pid of its own, a small anchor process the host started, so the session registry,
// ListAgents and SendMessage still see one live session per peer. A signal to that pid stops that peer alone, a host
// that dies takes its anchors with it so no peer looks alive with nothing behind it, and a host left with no peer
// exits.
package splice.app.peer

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.EndedProcesses
import splice.core.util.LogSink
import splice.sessions.note.PeerNoteSocket
import splice.sessions.peer.helper.HelperFile
import splice.sessions.peer.helper.HelperFiles
import splice.sessions.peer.helper.PeerRegistryFiles
import splice.sessions.peer.helper.PeerStateFiles
import splice.sessions.peer.journal.PeerJournal
import splice.sessions.peer.store.PeerRegistration
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerSender
import splice.sessions.peer.store.PeerStore
import splice.sessions.peer.store.SendOutcome
import splice.sessions.peerhost.PEER_HOST_COMMAND
import splice.sessions.registry.RouteOfPid
import splice.sessions.registry.SessionRegistry
import splice.sessions.registry.SessionRoute
import splice.sessions.testing.PeerHostFixture
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardWatchEventKinds
import java.util.concurrent.TimeUnit

private const val WAIT_MS = 20_000L
private const val CHAT_COUNT = 100

/** A state folder, its registry, and the one host process this test starts and always ends. */
private class HostFixture(dir: Path) : AutoCloseable {
    val settings: Path = dir.resolve("settings")
    val state: Path = dir.resolve("state")
    val registry: Path = Files.createDirectories(dir.resolve("registry"))
    private val runtime: Path = dir.resolve("runtime")
    private val output = dir.resolve("host.out")
    private val store = PeerStore(settings)
    private val helpers = HelperFiles()
    private var host: Process? = null

    fun peers(vararg names: String) = runBlocking {
        for (name in names) {
            check(SecureFile.ownerOnlyDirectory(PeerStateFiles(state, name).dir) == null)
            val registered = store.register(PeerRequest(name, settings.parent.toString(), listOf("*")), emptySet())
            check(registered is PeerRegistration.Registered) { "$name: $registered" }
            PeerHostFixture.request(state, name)
        }
    }

    fun start(): Process {
        val process = ProcessBuilder(
            ProcessHandle.current().info().command().orElse("java"),
            "-Dkotlinx.coroutines.io.parallelism=8",
            "-cp", System.getProperty("codeMode.testClasspath", System.getProperty("java.class.path")),
            "splice.app.MainKt", PEER_HOST_COMMAND,
            "--settings", settings.toString(), "--state", state.toString(),
            "--registry", registry.toString(), "--runtime", runtime.toString(), "--build", PeerHostFixture.currentBuild,
        ).redirectErrorStream(true).redirectOutput(output.toFile()).start()
        host = process
        return process
    }

    /** [name]'s helper.json once the process it names runs. */
    fun running(name: String): HelperFile {
        val files = PeerStateFiles(state, name)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
        return files.dir.fileSystem.newWatchService().use { watch ->
            files.dir.register(watch, StandardWatchEventKinds.ENTRY_CREATE)
            var record = helpers.read(files)?.takeIf(helpers::alive)
            while (record == null) {
                val event = watch.poll(deadline - System.nanoTime(), TimeUnit.NANOSECONDS)
                    ?: error("$name never started: ${report()}\n${helperLog(files)}")
                event.pollEvents()
                event.reset()
                record = helpers.read(files)?.takeIf(helpers::alive)
            }
            record
        }
    }

    fun gone(name: String) = !Files.exists(PeerStateFiles(state, name).helperJson)

    fun record(pid: Long): Path = PeerRegistryFiles(listOf(registry)).record(registry, pid)

    fun until(why: String, waitMs: Long = WAIT_MS, done: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(waitMs)
        while (!done()) {
            check(System.nanoTime() < deadline) { "$why: ${report()}" }
            Thread.onSpinWait()
        }
    }

    fun report(): String = if (Files.exists(output)) Files.readString(output) else "the host wrote no output"

    private fun helperLog(files: PeerStateFiles): String =
        if (Files.exists(files.helperLog)) Files.readString(files.helperLog) else "the peer wrote no helper log"

    override fun close() {
        host?.destroyForcibly()
        host?.waitFor(2, TimeUnit.SECONDS)
    }
}

class PeerHostProcessTest {
    @Test
    fun `one hundred sockets confirm saved messages and keep one copy across a host restart`(@TempDir dir: Path) {
        HostFixture(dir).use { fixture ->
            val chats = (1..CHAT_COUNT).map { "chat-$it" }
            val names = chats + "writer"
            fixture.peers(*names.toTypedArray())
            val host = fixture.start()
            deliver(fixture, chats, listOf("first"))
            host.destroy()
            assertTrue(host.waitFor(WAIT_MS, TimeUnit.MILLISECONDS), fixture.report())
            names.forEach { PeerHostFixture.request(fixture.state, it) }
            val next = fixture.start()
            try {
                // Resend the original IDs as well as fresh messages through the replacement sockets.
                deliver(fixture, chats, listOf("first", "second"))
            } finally {
                next.destroy()
                assertTrue(next.waitFor(WAIT_MS, TimeUnit.MILLISECONDS), fixture.report())
            }
        }
    }

    private fun deliver(fixture: HostFixture, chats: List<String>, rounds: List<String>) = runBlocking {
        val sender = PeerSender(fixture.running("writer").socket, "writer")
        chats.forEach { fixture.running(it) }
        val registry = SessionRegistry(fixture.registry, RouteOfPid { SessionRoute.Unknown })
        val targets = registry.read().associateBy { it.name }
        val wire = PeerNoteSocket(Dispatchers.IO, registryDirs = listOf(fixture.registry))
        for (chat in chats) {
            val target = targets.getValue(chat)
            assertTrue("splice-journal-ack-v1" in target.client.peerFeatures)
            for (round in rounds) {
                val id = "$chat-$round"
                val outcome = wire.send(target, "Mail for $chat in $round", sender, id)
                assertEquals(SendOutcome.Submitted(id), outcome, chat)
            }
            // Acknowledgment must come after the actual file write. Don't wait for the journal here.
            val journal = PeerJournal(PeerStateFiles(fixture.state, chat).dir, LogSink {})
            val rows = journal.read(0, CHAT_COUNT, setOf("message")).items
            assertEquals(rounds.map { "$chat-$it" }, rows.map { it.getValue("id").jsonPrimitive.content })
            assertEquals(rounds.map { "Mail for $chat in $it" }, rows.map { it.getValue("text").jsonPrimitive.content })
            assertTrue(rows.all { it.getValue("auth").jsonPrimitive.content == "token" })
            assertTrue(rows.all { it.getValue("from").jsonObject.getValue("name").jsonPrimitive.content == "writer" })
        }
        val first = chats.first()
        val refused = wire.send(targets.getValue(first), "Different words", sender, "$first-first")
        assertTrue(refused is SendOutcome.Failed, "a refused write cannot be accepted")
    }

    @Test
    fun `one host serves every peer, each under a pid of its own`(@TempDir dir: Path) {
        HostFixture(dir).use { fixture ->
            fixture.peers("alpha", "bravo")
            val host = fixture.start()
            val alpha = fixture.running("alpha")
            val bravo = fixture.running("bravo")

            assertNotEquals(alpha.pid, bravo.pid, "each peer has a pid of its own")
            for (peer in listOf(alpha, bravo)) {
                val anchor = ProcessHandle.of(peer.pid).orElseThrow()
                assertEquals(host.pid(), anchor.parent().map { it.pid() }.orElse(-1L), "the host started it")
                assertFalse(anchor.info().command().orElse("").endsWith("java"), "a peer's pid is no JVM")
                assertTrue(Files.exists(fixture.record(peer.pid)), "the registry lists it under that pid")
                assertTrue(Files.exists(Path.of(peer.socket)), "it receives on its own socket")
            }

            ProcessHandle.of(alpha.pid).orElseThrow().destroy()
            fixture.until("alpha's files stay after its pid ended") {
                val files = listOf(fixture.record(alpha.pid), Path.of(alpha.socket))
                fixture.gone("alpha") && files.none { Files.exists(it) }
            }
            assertTrue(ProcessHandle.of(bravo.pid).map { it.isAlive }.orElse(false), "bravo still runs")
            assertTrue(Files.exists(fixture.record(bravo.pid)), "and is still listed")

            // Taken while bravo runs: once its host is gone it may be ended and reaped before anyone looks it up.
            val anchor = ProcessHandle.of(bravo.pid).orElseThrow()
            host.destroyForcibly()
            fixture.until("a dead host leaves no peer that looks alive") { EndedProcesses.ended(anchor) }
        }
    }

    @Test
    fun `a host told to stop leaves, and takes its peers with it`(@TempDir dir: Path) {
        HostFixture(dir).use { fixture ->
            fixture.peers("alpha")
            val host = fixture.start()
            val alpha = fixture.running("alpha")
            // The plain stop a newer build's daemon sends a host that must make way (SIGTERM).
            host.destroy()
            assertTrue(host.waitFor(WAIT_MS, TimeUnit.MILLISECONDS), "the host is still running: ${fixture.report()}")
            assertTrue(fixture.gone("alpha"), "its peer's files went with it")
            assertFalse(ProcessHandle.of(alpha.pid).map { it.isAlive }.orElse(false), "and so did the peer's pid")
        }
    }
}
