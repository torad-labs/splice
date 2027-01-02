// `splice launch chatgpt-desktop`, as a person meets it, with the app's start recorded in place of the app:
// - On macOS it starts a new copy of the ChatGPT app with a Codex home and a profile of its own, both under
//   `chatgpt-splice`, and on Linux it starts `chatgpt` the same way.
// - On Linux it also puts ChatGPT (Splice) in the applications menu, once, and never over an entry a person wrote;
//   what `splice uninstall` takes away is the entry splice laid.
// - The home's `config.toml` names the local gateway and the command that prints the app's key, never the key; what
//   the app and the person wrote in that file stays, and a second launch changes nothing.
// - Nothing is written where the person's own app keeps its home and profile.
// - It says what it found: the app and the Codex it carries, a version it was not checked with, an app of the same
//   name that runs no Codex, no app at all, an administrator's settings, a gateway that lists no model for it, and an
//   app that did not open on the profile it was given.
package splice.setup.beside

import com.sun.net.httpserver.HttpServer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.desktop.chatgpt.ChatGptKey
import splice.desktop.chatgpt.ChatGptLaunchers
import splice.setup.DaemonUp
import splice.setup.desktop.DesktopCredential
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path

internal class ChatGptDesktopTest {
    @TempDir
    lateinit var tmp: Path

    private lateinit var home: Path
    private lateinit var state: Path
    private lateinit var apps: Path
    private lateinit var gateway: HttpServer
    private val said = mutableListOf<String>()
    private val errors = mutableListOf<String>()
    private val started = mutableListOf<Pair<List<String>, Map<String, String>>>()

    /** What the gateway answers the list the launch reads, and the key each request presented. */
    private var listed = """{"models":[{"slug":"claude-codex--gpt-6.2-sol","visibility":"list"}]}"""
    private val presented = mutableListOf<String>()

    @BeforeEach
    fun start() {
        home = Files.createDirectories(tmp.resolve("home"))
        state = tmp.resolve("state")
        apps = Files.createDirectories(tmp.resolve("Applications"))
        gateway = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        gateway.createContext("/gateway/v1/models") { exchange ->
            presented += exchange.requestHeaders.getFirst("Authorization").orEmpty()
            val body = listed.toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        gateway.start()
    }

    @AfterEach
    fun stop() = gateway.stop(0)

    @Test
    fun `macOS opens a new copy of the app on its own home and profile, on the gateway`() = UserHome.within(home) {
        app("ChatGPT.app", "com.openai.codex", codex = "0.180.0-alpha.5.1")

        assertEquals(0, desktop("Mac OS X").launch(listOf("--extra")))

        val root = home.resolve("Library/Application Support/chatgpt-splice")
        val (command, env) = started.single()
        assertEquals(
            listOf(
                "/usr/bin/open", "-n",
                "--env", "CODEX_HOME=${root.resolve("codex-home")}",
                "--env", "CODEX_ELECTRON_USER_DATA_PATH=${root.resolve("electron")}",
                // The updater is off in this copy: an app that updates itself opens again on the person's own profile.
                "--env", "CODEX_SPARKLE_ENABLED=false",
                "-a", "${apps.resolve("ChatGPT.app")}",
                "--args", "--user-data-dir=${root.resolve("electron")}", "--extra",
            ),
            command,
        )
        assertTrue(env.isEmpty(), "`open` names the app's variables itself: $env")
        val key = ChatGptKey(state.resolve("chatgpt-key")) {}.get()
        val config = Files.readString(root.resolve("codex-home/config.toml"))
        assertEquals(
            """
            model_provider = "splice"
            web_search = "disabled"

            [model_providers.splice]
            name = "Splice"
            base_url = "http://127.0.0.1:${gateway.address.port}/gateway/v1"
            wire_api = "responses"
            supports_websockets = false

            [model_providers.splice.capabilities]
            remote_compaction = "unsupported"

            [model_providers.splice.auth]
            command = "${state.resolve("chatgpt-credential")}"
            """.trimIndent() + "\n",
            config,
        )
        assertFalse(key in config, "the file names the command that prints the key, never the key")
        assertTrue(Files.isExecutable(state.resolve("chatgpt-credential")))
        assertEquals(listOf("Bearer $key"), presented, "the list was read with the key the app is given")
        assertTrue("splice: found ChatGPT 26.1218.102019 (Codex 0.180.0-alpha.5.1) at" in said.first(), "$said")
        assertTrue(said.any { "opening ChatGPT (Splice) on the gateway at http://127.0.0.1:" in it }, "$said")
        assertTrue(said.any { "first start" in it && "no ChatGPT sign-in" in it }, "$said")
        assertTrue(errors.isEmpty(), "$errors")
        // The person's own app keeps these, and the launch made neither.
        assertFalse(Files.exists(home.resolve(".codex")))
        assertFalse(Files.exists(home.resolve("Library/Application Support/Codex")))
    }

    @Test
    fun `what the app and the person wrote in the file stays, and a second launch changes nothing`() =
        UserHome.within(home) {
            app("ChatGPT.app", "com.openai.codex", codex = "0.180.0")
            val config = home.resolve("Library/Application Support/chatgpt-splice/codex-home/config.toml")
            Files.createDirectories(config.parent)
            val theirs = """
                model_provider = "openai"
                web_search = "live"
                notify = ["/somewhere/notify", "turn-ended"]

                [model_providers.splice]
                name = "An older entry"
                base_url = "http://127.0.0.1:1/gateway/v1"

                [model_providers.splice.auth]
                command = "/an/old/command"

                [model_providers.other]
                name = "Another provider"

                [plugins."browser@openai-bundled"]
                enabled = true

                [mcp_servers.node_repl.env]
                CODEX_HOME = "/a/path with spaces"
            """.trimIndent() + "\n"
            Files.writeString(config, theirs)

            assertEquals(0, desktop("Mac OS X").launch(emptyList()))
            val once = Files.readString(config)
            assertEquals(0, desktop("Mac OS X").launch(emptyList()))

            assertEquals(once, Files.readString(config), "a second launch writes the same file")
            assertTrue(once.startsWith("model_provider = \"splice\"\nweb_search = \"live\"\nnotify = ["), once)
            val kept = theirs.substringAfter("[model_providers.other]")
            assertTrue("[model_providers.other]$kept".trimEnd() in once, once)
            assertFalse("An older entry" in once || "/an/old/command" in once, once)
            assertEquals(1, Regex("""^\[model_providers\.splice]$""", RegexOption.MULTILINE).findAll(once).count())
            assertTrue("base_url = \"http://127.0.0.1:${gateway.address.port}/gateway/v1\"" in once, once)
        }

    @Test
    fun `Linux starts chatgpt with the same home and profile`() = UserHome.within(home) {
        val bin = chatgptOnPath()
        val program = bin.resolve("chatgpt")

        assertEquals(0, desktop("Linux", "PATH" to "$bin").launch(emptyList()))

        val root = tmp.resolve("xdg/chatgpt-splice")
        val (command, env) = started.single()
        assertEquals(listOf("$program", "--user-data-dir=${root.resolve("electron")}"), command)
        assertEquals(
            mapOf(
                "CODEX_HOME" to "${root.resolve("codex-home")}",
                "CODEX_ELECTRON_USER_DATA_PATH" to "${root.resolve("electron")}",
                "CODEX_SPARKLE_ENABLED" to "false",
            ),
            env,
        )
        assertTrue(Files.isRegularFile(root.resolve("codex-home/config.toml")))
        // No file beside this program states the Codex it carries, and the launch says so before it opens it.
        assertTrue(said.any { "checked with the app that carries Codex 0.180" in it && "could not be read" in it })
    }

    @Test
    fun `a Linux launch puts ChatGPT (Splice) in the applications menu, once`() = UserHome.within(home) {
        val bin = chatgptOnPath()
        val entry = home.resolve(".local/share/applications/ai.torad.chatgpt-splice.desktop")

        assertEquals(0, desktop("Linux", "PATH" to "$bin").launch(emptyList()))

        assertEquals(
            """
            [Desktop Entry]
            # Managed by splice
            Name=ChatGPT (Splice)
            Comment=The ChatGPT app on Splice's gateway, in a profile of its own
            Exec=${home.resolve(".local/bin/splice")} launch chatgpt-desktop
            Icon=chatgpt
            Type=Application
            Categories=Utility;Development;
            """.trimIndent() + "\n",
            Files.readString(entry),
        )
        assertEquals(
            listOf("splice: ChatGPT (Splice) is in your applications menu ($entry)"),
            said.filter { "menu" in it },
        )

        // The next launch finds it as it wrote it, writes nothing and says nothing of it.
        val written = Files.getLastModifiedTime(entry)
        said.clear()
        assertEquals(0, desktop("Linux", "PATH" to "$bin").launch(emptyList()))
        assertEquals(written, Files.getLastModifiedTime(entry))
        assertTrue(said.none { "menu" in it }, "$said")

        // What `splice uninstall` takes away: the entry splice laid.
        assertEquals(entry, ChatGptLaunchers(EnvReader { mapOf("HOME" to "$home")[it] }).remove())
        assertFalse(Files.exists(entry))
    }

    @Test
    fun `a person's own entry of that name is left as it is, by a launch and by uninstall`() = UserHome.within(home) {
        val bin = chatgptOnPath()
        val entry = Files.createDirectories(home.resolve(".local/share/applications"))
            .resolve("ai.torad.chatgpt-splice.desktop")
        val own = "[Desktop Entry]\nName=My ChatGPT\nExec=chatgpt\nType=Application\n"
        Files.writeString(entry, own)

        assertEquals(0, desktop("Linux", "PATH" to "$bin").launch(emptyList()))

        assertEquals(own, Files.readString(entry))
        assertTrue(
            said.any { "is not in your applications menu" in it && "left existing user launcher" in it },
            "$said",
        )
        assertEquals(1, started.size, "the app is opened all the same")
        assertEquals(null, ChatGptLaunchers(EnvReader { mapOf("HOME" to "$home")[it] }).remove())
        assertEquals(own, Files.readString(entry))
    }

    @Test
    fun `macOS lays no applications-menu entry`() = UserHome.within(home) {
        app("ChatGPT.app", "com.openai.codex", codex = "0.180.0-alpha.5.1")

        assertEquals(0, desktop("Mac OS X").launch(emptyList()))

        assertFalse(Files.exists(home.resolve(".local/share")))
        assertTrue(said.none { "menu" in it }, "$said")
    }

    @Test
    fun `an app that is not there is said with where it was looked for, and nothing is made`() =
        UserHome.within(home) {
            assertEquals(1, desktop("Mac OS X").launch(emptyList()))

            assertTrue(started.isEmpty())
            assertTrue("${apps.resolve("ChatGPT.app")}" in errors.first(), "$errors")
            assertTrue(errors.any { "install OpenAI's ChatGPT desktop app" in it }, "$errors")
            assertFalse(Files.exists(home.resolve("Library/Application Support/chatgpt-splice")))
        }

    @Test
    fun `the chat-only app of the same name is named for what it is`() = UserHome.within(home) {
        app("ChatGPT.app", "com.openai.chat", codex = null)

        assertEquals(1, desktop("Mac OS X").launch(emptyList()))

        assertTrue(started.isEmpty())
        assertTrue("\"com.openai.chat\", not \"com.openai.codex\"" in errors.single(), "$errors")
    }

    @Test
    fun `a version it was not checked with is said, and the app is opened all the same`() = UserHome.within(home) {
        app("Codex.app", "com.openai.codex", codex = "0.191.2")

        assertEquals(0, desktop("Mac OS X").launch(emptyList()))

        assertTrue(said.any { "checked with the app that carries Codex 0.180" in it && "Codex 0.191.2" in it })
        assertEquals("${apps.resolve("Codex.app")}", started.single().first.let { it[it.indexOf("-a") + 1] })
    }

    @Test
    fun `an administrator's settings and a gateway with no model for the app are each said`() =
        UserHome.within(home) {
            app("ChatGPT.app", "com.openai.codex", codex = "0.180.0")
            val managed = tmp.resolve("root/etc/codex/managed_config.toml")
            Files.createDirectories(managed.parent)
            Files.writeString(managed, "model_provider = \"corp\"\n")
            listed = """{"models":[{"slug":"gpt-6-luna","visibility":"hide"}]}"""

            assertEquals(0, desktop("Mac OS X").launch(emptyList()))

            assertTrue(said.any { "an administrator's Codex settings" in it && "$managed" in it }, "$said")
            assertTrue(said.any { "picker will be empty" in it && "`splice add codex`" in it }, "$said")
        }

    @Test
    fun `an app that does not open on the profile it was given is not called ChatGPT (Splice)`() =
        UserHome.within(home) {
            app("ChatGPT.app", "com.openai.codex", codex = "0.180.0")

            assertEquals(1, desktop("Mac OS X", opens = false).launch(emptyList()))

            assertEquals(1, started.size)
            assertTrue("CODEX_ELECTRON_USER_DATA_PATH" in errors.single(), "$errors")
            assertTrue("did not open on Splice's profile" in errors.single(), "$errors")
        }

    @Test
    fun `the key command prints the key the gateway is asked with, and none to a terminal`() = UserHome.within(home) {
        app("ChatGPT.app", "com.openai.codex", codex = "0.180.0")
        assertEquals(0, desktop("Mac OS X").launch(emptyList()))
        val file = state.resolve("chatgpt-key")
        val out = mutableListOf<String>()
        val err = mutableListOf<String>()

        assertEquals(1, DesktopCredential({ out += it }, { err += it }, { true }).chatgpt(file))
        assertTrue(out.isEmpty() && "splice desktop credential chatgpt" in err.single(), "$out $err")
        assertEquals(0, DesktopCredential({ out += it }, { err += it }, { false }).chatgpt(file))

        assertEquals(presented, listOf("Bearer ${out.single()}"), "the app is given the key the list was read with")
        assertTrue(out.single().startsWith("splice-chatgpt-"))
    }

    /** The launch under a home, state folder and system root of this test's, with the app's start recorded. An app
     *  that [opens] takes the profile's lock as Chromium does, in this process's name. */
    private fun desktop(osName: String, vararg more: Pair<String, String>, opens: Boolean = true): ChatGptDesktop {
        val vars = mapOf(
            "HOME" to "$home",
            "XDG_CONFIG_HOME" to "${tmp.resolve("xdg")}",
            "SPLICE_STATE_DIR" to "$state",
            "SPLICE_CONTROL_PORT" to "${gateway.address.port}",
            "SPLICE_MAC_APPLICATIONS_DIR" to "$apps",
            "SPLICE_LINUX_SYSTEM_ROOT" to "${Files.createDirectories(tmp.resolve("root"))}",
            "PATH" to "",
        ) + more
        return ChatGptDesktop(
            env = EnvReader { vars[it] },
            out = TerminalOutput { said += it },
            err = TerminalOutput { errors += it },
            daemon = DaemonUp { true },
            osName = osName,
            starter = DesktopProcessStarter { command, env ->
                started += command to env
                val profile = Path.of(command.first { it.startsWith(USER_DATA) }.removePrefix(USER_DATA))
                val lock = profile.resolve("SingletonLock")
                if (opens && !Files.isSymbolicLink(lock)) {
                    Files.createSymbolicLink(lock, Path.of("a-host-${ProcessHandle.current().pid()}"))
                }
                0
            },
            opensWithinMs = if (opens) OPENS_WITHIN_MS else NEVER_OPENS_MS,
        )
    }

    /** A folder for the PATH that holds the `chatgpt` program, as a Linux package installs it. */
    private fun chatgptOnPath(): Path {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val program = bin.resolve("chatgpt").also { Files.writeString(it, "#!/bin/sh\n") }
        assertTrue(program.toFile().setExecutable(true))
        return bin
    }

    /** An app bundle in Applications, as macOS lays one out, with the Codex it carries where the app keeps it. */
    private fun app(name: String, bundleId: String, codex: String?) {
        val contents = Files.createDirectories(apps.resolve("$name/Contents"))
        Files.writeString(
            contents.resolve("Info.plist"),
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <plist version="1.0">
            <dict>
            	<key>CFBundleIdentifier</key>
            	<string>$bundleId</string>
            	<key>CFBundleShortVersionString</key>
            	<string>26.1218.102019</string>
            </dict>
            </plist>
            """.trimIndent(),
        )
        if (codex != null) {
            val cli = Files.createDirectories(contents.resolve("Resources/codex-cli"))
            Files.writeString(cli.resolve("codex-package.json"), """{"layoutVersion":1,"version":"$codex"}""")
        }
    }
}

private const val USER_DATA = "--user-data-dir="
private const val OPENS_WITHIN_MS = 5_000L
private const val NEVER_OPENS_MS = 300L
