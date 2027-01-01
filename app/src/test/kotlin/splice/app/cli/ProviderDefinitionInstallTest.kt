// `splice add provider <file|url>` run as the installed command: what it does with a definition that names ports of its
// own, spells its keys in quotes, holds a header that names nothing, never finishes arriving, or names a head or a door
// command another provider holds.
package splice.app.cli

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.AddWiring
import splice.core.GATEWAY_VERSION
import splice.core.testing.TestPorts
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.daemonclient.DaemonRestart
import splice.topology.TopologyLoader
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

class ProviderDefinitionInstallTest {

    @Test
    fun `install restarts a live daemon even when its first health probe is not ready`(@TempDir tmp: Path) {
        val (added, restarts) = installAgainstDaemon(tmp, becomesReady = true)
        assertTrue(added)
        assertEquals(1, restarts, "saving the definition alone leaves the old daemon serving")
    }

    @Test
    fun `a listener that stays unavailable leaves a saved provider without claiming activation`(@TempDir tmp: Path) {
        val (added, restarts) = installAgainstDaemon(tmp, becomesReady = false)
        assertEquals(false, added)
        assertEquals(0, restarts)
        assertTrue("team" in TopologyLoader.parse(Files.readString(tmp.resolve("splice.toml"))).providers)
    }

    private fun installAgainstDaemon(tmp: Path, becomesReady: Boolean): Pair<Boolean, Int> {
        val probes = AtomicInteger()
        val http = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        http.createContext("/health") { exchange ->
            val ready = probes.incrementAndGet() > 1 && becomesReady
            val body = if (ready) """{"version":"$GATEWAY_VERSION"}""" else "starting"
            val bytes = body.toByteArray()
            exchange.sendResponseHeaders(if (ready) 200 else 503, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        http.start()
        try {
            val file = Files.writeString(tmp.resolve("team.toml"), provider("team") + head("team", "team"))
            val env = mapOf(
                "HOME" to tmp.toString(),
                "SPLICE_CONFIG" to tmp.resolve("splice.toml").toString(),
                "SPLICE_CONTROL_PORT" to http.address.port.toString(),
            )
            val restarts = AtomicInteger()
            val restart = DaemonRestart {
                assertTrue(probes.get() >= 2, "restart must follow a confirmed health check")
                restarts.incrementAndGet() == 1
            }
            val command = AddWiring.add(restart = restart)
            val added = runBlocking { command.add(listOf("provider", file.toString()), EnvReader(env::get)) }
            return added to restarts.get()
        } finally {
            http.stop(0)
        }
    }

    @Test
    fun `a head with no port never gets the port another head of the definition names`(@TempDir tmp: Path) {
        val verb = SpliceVerb(tmp)
        // The next free port above the installed head's is the one the definition names itself.
        val free = TestPorts.reserve()
        standing(verb, provider("theirs") + head("held", "theirs", "port = ${free - 1}"))
        val text = provider("team") + head("automatic", "team") + head("named", "team", "port = $free")

        val ran = install(verb, text)

        assertEquals(0, ran.exit, ran.output)
        val heads = saved(verb).heads
        assertEquals(free, heads.getValue("named").port)
        assertTrue(heads.getValue("automatic").port > free, "$heads")
    }

    @Test
    fun `an install takes another provider's head and command only when told to`(@TempDir tmp: Path) {
        val verb = SpliceVerb(tmp)
        val file = standing(
            verb,
            provider("theirs") + head("shared", "theirs", "port = 4101") + command("their-code", "shared") +
                head("other", "theirs", "port = 4102") + command("code", "other"),
        )
        val before = Files.readString(file)
        val text = provider("team") + head("shared", "team", "port = 4103") + command("code", "shared")

        val asked = install(verb, text)

        assertEquals(before, Files.readString(file), asked.output)
        assertEquals(1, asked.exit, asked.output)
        listOf("shared", "theirs", "their-code", "code", "--take-over").forEach {
            assertTrue(it in asked.output, "no '$it' in:\n${asked.output}")
        }

        val told = install(verb, text, "--take-over")

        assertEquals(0, told.exit, told.output)
        val saved = saved(verb)
        assertEquals(mapOf("shared" to "team", "other" to "theirs"), saved.heads.mapValues { it.value.provider })
        assertEquals(mapOf("code" to "shared"), saved.door.commands.mapValues { it.value.head })
    }

    @Test
    fun `an install over the same provider needs no word about its own heads`(@TempDir tmp: Path) {
        val verb = SpliceVerb(tmp)
        val text = provider("team") + head("team", "team", "port = 4104") + command("code", "team")
        val first = install(verb, text)
        assertEquals(0, first.exit, first.output)
        assertTrue("control_port = " in Files.readString(config(verb)), "a first install keeps the starter's settings")

        val again = install(verb, text.replace("port = 4104", "port = 4105"))

        assertEquals(0, again.exit, again.output)
        assertEquals(4105, saved(verb).heads.getValue("team").port)
    }

    @Test
    fun `a header that names nothing is listed as a problem`(@TempDir tmp: Path) {
        val ran = install(SpliceVerb(tmp), provider("team") + "\n[.]\n")

        assertEquals(1, ran.exit, ran.output)
        assertTrue("nothing was written" in ran.output && "[.] (line " in ran.output, ran.output)
    }

    @Test
    fun `a head's port and prefix may be spelled with quoted keys`(@TempDir tmp: Path) {
        val verb = SpliceVerb(tmp)
        val quoted = "\"port\" = 4106\n'discovery_prefix' = \"claude-own--\""

        val ran = install(verb, provider("team") + head("team", "team", quoted))

        assertEquals(0, ran.exit, ran.output)
        val head = saved(verb).heads.getValue("team")
        assertEquals(4106 to "claude-own--", head.port to head.discoveryPrefix)
    }

    @Test
    fun `a definition that starts to arrive and stops is given up on`(@TempDir tmp: Path) {
        val done = CountDownLatch(1)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { exchange ->
                exchange.sendResponseHeaders(200, 0)
                exchange.responseBody.write("[providers.team]\n".toByteArray())
                exchange.responseBody.flush()
                done.await()
                exchange.close()
            }
            start()
        }
        val ran = try {
            SpliceVerb(tmp).run("add", "provider", "http://127.0.0.1:${server.address.port}/team.toml")
        } finally {
            done.countDown()
            server.stop(0)
        }

        assertEquals(1, ran.exit, ran.output)
        assertTrue("within 15 seconds" in ran.output, ran.output)
    }

    private fun install(verb: SpliceVerb, definition: String, vararg flags: String): VerbRan {
        val file = Files.writeString(verb.home.resolve("team.toml"), definition)
        return verb.run("add", "provider", file.toString(), *flags)
    }

    private fun standing(verb: SpliceVerb, toml: String): Path {
        val file = config(verb)
        Files.createDirectories(file.parent)
        return Files.writeString(file, toml)
    }

    private fun saved(verb: SpliceVerb): Topology = TopologyLoader.parse(Files.readString(config(verb)))

    private fun config(verb: SpliceVerb): Path = verb.home.resolve(".config/splice/splice.toml")

    private fun provider(key: String): String = """
        [providers.$key]
        dialect = "openai-chat"
        base_url = "https://$key.example.invalid/v1"
        auth = { kind = "api-key", env = "TEAM_KEY" }

        [[providers.$key.models]]
        id = "m"
        context_window = 128000
    """.trimIndent() + "\n"

    private fun head(key: String, provider: String, more: String = ""): String =
        "\n[heads.$key]\nprovider = \"$provider\"\npinned_model = \"m\"\n$more\n" +
            if ("discovery_prefix" in more || provider == "team") "" else "discovery_prefix = \"claude-$key--\"\n"

    private fun command(name: String, head: String): String = "\n[door.commands.$name]\nhead = \"$head\"\n"
}
