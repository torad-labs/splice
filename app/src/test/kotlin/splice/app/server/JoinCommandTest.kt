// `splice join` on another machine, against a real gateway: a daemon in server mode that issued the machine a device
// key. Joining writes one table and one key file, and only once the gateway took the key; a wrong key, a gateway that
// is off and an address that is none leave the machine as it was; leaving takes both out. The joining machine's own
// daemon is down here, so a join says it is followed at the next start.
package splice.app.server

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import org.junit.jupiter.api.io.TempDir
import splice.app.DoctorWiring
import splice.app.LifecycleWiring
import splice.app.SetupWiring
import splice.app.desktop.Format
import splice.app.desktop.FormatProvider
import splice.core.terminal.TerminalOutput
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.setup.MachineVerbs
import splice.share.command.JoinCommand
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.readText

private const val OWNER = "ola@example.com"

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class JoinCommandTest {
    private val control = TestPorts.reserve()
    private val listen = TestPorts.reserve()
    private val gateway = "http://127.0.0.1:$listen"
    private val alpha = FormatProvider(Format.MESSAGES, "alpha-1", "alpha-ok")
    private lateinit var daemon: ServerModeDaemon
    private lateinit var key: String

    @BeforeAll
    fun setUp(@TempDir tmp: Path) {
        val secret = Files.writeString(tmp.resolve("alpha.json"), """{"api_key":"alpha-secret-key"}""")
        daemon = ServerModeDaemon(tmp, toml(secret), control, listen)
        runBlocking { daemon.start() }
        key = daemon.command("key", "create", "--person", OWNER, "--device", "laptop")
    }

    @AfterAll
    fun tearDown() {
        try {
            if (::daemon.isInitialized) runBlocking { daemon.stop() }
        } finally {
            alpha.stop()
        }
    }

    @Test
    fun `joining writes one table without the key, and the key alone in an owner-only file`(@TempDir home: Path) {
        val laptop = Laptop(home)
        val joined = laptop.join(key, gateway, "--key-stdin", "--as", "desk")
        assertEquals(0, joined.exit, joined.said)
        assertTrue("desk" in joined.said && gateway in joined.said && OWNER in joined.said, joined.said)
        assertFalse(key in joined.said, "the key is printed")

        assertTrue("[join.desk]\nurl = \"$gateway\"" in laptop.config.readText(), laptop.config.readText())
        val files = laptop.holding(key)
        assertEquals(1, files.size, "$files")
        assertFalse(files.single() == laptop.config)
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(files.single())))
        assertEquals(0, laptop.checkConfig(), "the file it wrote is a sound one")
    }

    @Test
    fun `a gateway nobody names goes by its host, and joining it again keeps one table`(@TempDir home: Path) {
        val laptop = Laptop(home)
        assertEquals(0, laptop.join(key, "127.0.0.1:$listen", "--key-stdin").exit)
        val once = laptop.config.readText()
        assertTrue("[join.127-0-0-1]" in once, once)
        assertEquals(0, laptop.join(key, gateway, "--key-stdin").exit)
        assertEquals(once, laptop.config.readText())
    }

    @Test
    fun `a wrong key is refused in the gateway's words and nothing is written`(@TempDir home: Path) {
        val laptop = Laptop(home)
        val before = laptop.files()
        val wrong = key.dropLast(4) + "AAAA"
        val refused = laptop.join(wrong, gateway, "--key-stdin", "--as", "desk")
        assertEquals(1, refused.exit, refused.said)
        assertTrue("$gateway refused" in refused.said, refused.said)
        assertFalse(wrong in refused.said, "the key is printed")
        assertEquals(before, laptop.files())
    }

    @Test
    fun `a gateway that is off is named with why, and nothing is written`(@TempDir home: Path) {
        val laptop = Laptop(home)
        val before = laptop.files()
        val off = "127.0.0.1:${TestPorts.reserve()}"
        val refused = laptop.join(key, off, "--key-stdin", "--as", "desk")
        assertEquals(1, refused.exit, refused.said)
        assertTrue("http://$off can't be reached: nothing is listening" in refused.said, refused.said)
        assertEquals(before, laptop.files())
    }

    @Test
    fun `an address that is more than a server, and a name already taken, are refused before the key is read`(
        @TempDir home: Path,
    ) {
        val laptop = Laptop(home)
        assertEquals(0, laptop.join(key, gateway, "--key-stdin", "--as", "desk").exit)
        val before = laptop.files()
        listOf(
            listOf("$gateway/door", "--key-stdin"),
            listOf("http://127.0.0.1:1", "--key-stdin", "--as", "desk"),
            listOf(gateway, "--key-stdin", "--as", "other"),
            listOf("http://127.0.0.1:1", "--key-stdin", "--as", "local"),
        ).forEach { args ->
            val refused = laptop.join(null, *args.toTypedArray())
            assertEquals(1, refused.exit, "$args: ${refused.said}")
            assertFalse("stdin" in refused.said, "$args waited for a key: ${refused.said}")
        }
        assertEquals(2, laptop.join(key, gateway).exit, "without --key-stdin it is a usage error")
        assertEquals(before, laptop.files())
    }

    @Test
    fun `leaving takes out the table and the key, and a name never joined is refused`(@TempDir home: Path) {
        val laptop = Laptop(home)
        val before = laptop.config.readText()
        assertEquals(0, laptop.join(key, gateway, "--key-stdin", "--as", "desk").exit)
        val left = laptop.join(null, "--leave", "desk")
        assertEquals(0, left.exit, left.said)
        assertFalse("[join" in laptop.config.readText(), laptop.config.readText())
        assertTrue("[providers.local]" in before && "[providers.local]" in laptop.config.readText())
        assertEquals(emptyList<Path>(), laptop.holding(key))
        assertEquals(1, laptop.join(null, "--leave", "desk").exit)
    }

    @Test
    fun `status, doctor and the list say a joined gateway answers, then why it can't be used`(@TempDir home: Path) {
        val laptop = Laptop(home)
        val own = daemon.command("key", "create", "--person", OWNER, "--device", "tablet")
        assertEquals(0, laptop.join(own, gateway, "--key-stdin", "--as", "desk").exit)
        val reads = mapOf(
            "list" to { laptop.join(null).said },
            "status" to laptop::status,
            "doctor" to laptop::doctor,
        )
        reads.forEach { (verb, said) ->
            val all = said().replace(Regex("\\s+"), " ")
            assertTrue(Regex("gateway desk $gateway accepts this machine's key") in all, "$verb: $all")
        }
        daemon.command("key", "revoke", own.substringBeforeLast('_'))
        reads.forEach { (verb, said) ->
            val all = said().replace(Regex("\\s+"), " ")
            assertTrue(Regex("gateway desk $gateway refused: .*revoked") in all, "$verb: $all")
        }
    }

    /** Another machine: its splice.toml, its state, and the verbs run there. */
    private class Laptop(private val home: Path) {
        val config: Path = Files.writeString(
            home.resolve("splice.toml"),
            """
            [daemon]
            control_port = ${TestPorts.reserve()}

            [providers.local]
            dialect = "openai-chat"
            base_url = "https://local.invalid/v1"
            auth = { kind = "api-key", env = "LOCAL_KEY" }
            [[providers.local.models]]
            id = "local-1"
            context_window = 200000
            """.trimIndent() + "\n",
        )
        private val vars = mapOf(
            "SPLICE_CONFIG" to "$config",
            "SPLICE_STATE_DIR" to "${home.resolve("state")}",
            "SPLICE_BIN_DIR" to "${home.resolve("bin")}",
            "SPLICE_SHARE_DIR" to "${home.resolve("share")}",
            "HOME" to "$home",
            "NO_COLOR" to "1",
        )
        private val env = EnvReader { vars[it] }

        fun join(line: String?, vararg args: String): VerbRun = ran { says ->
            runBlocking { JoinCommand(says, says, env) { LifecycleWiring.restart() }.run(args.toList()) { line } }
        }

        fun status(): String = ran { says ->
            MachineVerbs(SetupWiring(says, says).host(), env).status(LifecycleWiring.jar)
            0
        }.said

        fun doctor(): String {
            val printed = ByteArrayOutputStream()
            val saved = System.out
            System.setOut(PrintStream(printed))
            try {
                DoctorWiring.command().doctor(emptyList(), env)
            } finally {
                System.setOut(saved)
            }
            return printed.toString()
        }

        fun checkConfig(): Int = splice.app.daemon.ConfigPreflight(env).check()

        fun files(): Map<Path, String> = Files.walk(home).use { all ->
            all.filter(Files::isRegularFile).toList().associateWith { it.readText() }
        }

        fun holding(text: String): List<Path> = files().filterValues { text in it }.keys.toList()

        private fun ran(verb: (TerminalOutput) -> Int): VerbRun {
            val printed = StringBuilder()
            val exit = verb(TerminalOutput { printed.appendLine(it) })
            return VerbRun(exit, printed.toString())
        }
    }

    private fun toml(secret: Path): String = """
        [daemon]
        control_port = $control

        [server]
        listen = "127.0.0.1:$listen"
        commands = ["alpha"]
        admins = ["$OWNER"]

        [providers.alpha]
        dialect = "anthropic-passthrough"
        base_url = "${alpha.baseUrl}"
        auth = { kind = "api-key", file = "$secret" }
        [[providers.alpha.models]]
        id = "alpha-1"
        context_window = 200000
    """.trimIndent() + "\n"
}
