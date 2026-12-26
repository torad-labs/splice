package splice.app.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.daemon.CONFIG_REFUSED_EXIT
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import java.nio.file.Files
import java.nio.file.Path

/** What a socket manager reads to hold splice's ports: the boot parse's own listeners, nothing else. */
class ListenerInventoryTest {
    private val demo = """
        [providers.demo]
        dialect = "openai-chat"
        base_url = "https://demo.invalid"
        auth = { kind = "api-key", env = "DEMO_KEY_SECRET_NAME" }
        [door.selector_aliases]
        "claude-one--" = "demo"
        "claude-two--" = "demo"
        [heads.one]
        provider = "demo"
        port = 3101
        discovery_prefix = "claude-one--"
        pinned_model = "m"
        [heads.two]
        provider = "demo"
        port = 3102
        discovery_prefix = "claude-two--"
        pinned_model = "m"
    """

    private fun run(root: Path, text: String): Triple<Int, String, String> {
        val config = root.resolve("splice.toml")
        Files.writeString(config, text.trimIndent() + "\n")
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()
        val env = EnvReader { name ->
            when (name) {
                "SPLICE_CONFIG" -> config.toString()
                "SPLICE_CONTROL_PORT" -> "3096"
                else -> null
            }
        }
        val code = ListenerInventory(env, { line: String -> out += line }, { line: String -> err += line }).print()
        return Triple(code, out.joinToString("\n"), err.joinToString("\n"))
    }

    @Test
    fun `the control port then each head, named for a socket manager, and no config value`(@TempDir root: Path) {
        val (code, out, _) = run(root, demo)

        assertEquals(0, code)
        val rows = Json.parseToJsonElement(out).jsonObject.getValue("listeners").jsonArray.map { it.jsonObject }
        assertEquals(listOf("control", "head-one", "head-two"), rows.map { it.getValue("name").jsonPrimitive.content })
        assertEquals(listOf("3096", "3101", "3102"), rows.map { it.getValue("port").jsonPrimitive.content })
        assertTrue(rows.all { it.getValue("bind").jsonPrimitive.content == "127.0.0.1" })
        assertEquals("one", rows[1].getValue("head").jsonPrimitive.content)
        assertFalse(out.contains("DEMO_KEY_SECRET_NAME") || out.contains("demo.invalid"), "only the four fields leave")
    }

    @Test
    fun `the server listener is listed with its configured non-loopback bind and port`(@TempDir root: Path) {
        val withServer = demo + """
            [server]
            listen = "0.0.0.0:3443"
            commands = ["one"]
        """
        val (code, out, _) = run(root, withServer)

        assertEquals(0, code)
        val rows = Json.parseToJsonElement(out).jsonObject.getValue("listeners").jsonArray.map { it.jsonObject }
        assertEquals(
            listOf("control", "head-one", "head-two", "server"),
            rows.map { it.getValue("name").jsonPrimitive.content },
        )
        val serverRow = rows.last()
        assertEquals("server", serverRow.getValue("role").jsonPrimitive.content)
        assertEquals("0.0.0.0", serverRow.getValue("bind").jsonPrimitive.content)
        assertEquals("3443", serverRow.getValue("port").jsonPrimitive.content)
        assertNull(serverRow["head"])
    }

    @Test
    fun `a broken head leaves the control socket and a healthy sibling`(@TempDir root: Path) {
        val (code, out, err) = run(root, demo.replace("port = 3101", "port = -1"))

        assertEquals(0, code)
        assertTrue(err.contains("splice: off: heads.one"), err)
        assertFalse(out.contains("head-one"), out)
        assertTrue(out.contains("head-two"), out)
        assertTrue(out.contains("control"), out)
    }

    @Test
    fun `an unusable control port gives no inventory`(@TempDir root: Path) {
        val (code, out, err) = run(root, "[daemon]\ncontrol_port = true")
        assertEquals(CONFIG_REFUSED_EXIT, code)
        assertEquals("", out)
        assertTrue(err.contains("daemon.control_port"), err)
    }

    @Test
    fun `capabilities say adoption is built, and whether this machine can actually serve a handed-over socket`() {
        val out = mutableListOf<String>()
        assertEquals(0, CapabilityReport(TerminalOutput { line: String -> out += line }).print())
        val body = Json.parseToJsonElement(out.single()).jsonObject.getValue("socket_activation").jsonObject
        assertEquals("true", body.getValue("adopt_inherited").jsonPrimitive.content)
        assertEquals("LISTEN_FDNAMES", body.getValue("matches_by").jsonPrimitive.content)
        // The machine answer, which a manager reads before it stops the running daemon. The native transport is
        // Linux's epoll: on Linux it loads, so available is true and no cause is printed. A Mac never has it, so it
        // reads false WITH the cause a refused boot would give, and that is the whole point of the field — a static
        // true would have told a manager nothing.
        val native = body.getValue("native_transport").jsonObject
        if (System.getProperty("os.name") == "Linux") {
            assertEquals("true", native.getValue("available").jsonPrimitive.content)
            assertNull(native["cause"])
        } else {
            assertEquals("false", native.getValue("available").jsonPrimitive.content)
            assertTrue(native.getValue("cause").jsonPrimitive.content.startsWith("native_unavailable: "))
        }
        val refuses = body.getValue("refuses").jsonArray.map { it.jsonPrimitive.content }
        assertTrue("native_unavailable" in refuses, "a manager must be able to expect the refusal it will be given")
        // A socket for a listener splice.toml no longer names, or on a port it no longer names, boots the daemon and
        // stays with the manager (Oct 29, 2026), so the report must not promise a refusal for it.
        assertTrue("extra" !in refuses, "an unknown listener's socket is no refusal: $refuses")
        assertEquals("left-with-manager", body.getValue("stale_socket").jsonPrimitive.content)
    }
}
