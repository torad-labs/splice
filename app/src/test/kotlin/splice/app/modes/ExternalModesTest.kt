package splice.app.modes

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.app.DaemonProcess
import splice.app.DaemonStartup
import splice.app.StartState
import splice.app.daemon.CONFIG_REFUSED_EXIT
import splice.app.daemon.ConfigPreflight
import splice.core.server.ModAnswer
import splice.core.server.ModCaller
import splice.core.server.ModRequest
import splice.core.server.ModResponse
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.core.util.TopologyRefusal
import splice.daemonclient.DaemonProbe
import splice.harness.agent.AgentSession
import splice.modes.api.Mode
import splice.modes.api.ModeAnswer
import splice.modes.api.ModeCall
import splice.modes.api.ModeRawRequest
import splice.modes.api.ModeRawResponse
import splice.modes.api.ModeRawRoute
import splice.modes.api.ModeRawRouteHandler
import splice.modes.api.ModeRawRoutes
import splice.modes.api.ModeResponse
import splice.modes.api.ModeRoute
import splice.modeshost.DaemonModes
import splice.modeshost.ModeServerRoutes
import splice.modeshost.ModeTools
import splice.mods.sessions.InstalledModNames
import splice.storage.config.MgmtKey
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.time.Duration
import java.util.HexFormat
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

private const val NOT_PINNED = "its file is not the one you pinned"

class ExternalModesTest {
    /** A row that pins [bytes] as they are, at [file]. */
    private fun healthy(name: String, bytes: ByteArray, file: String = "${name.lowercase()}.jar"): String =
        modRow(name, "path", file, pin(bytes))

    @Test
    fun `a configured pin in the drop folder cannot be hot replaced or reloaded under a different name`(
        @TempDir root: Path,
    ) {
        val fixture = ModFixture(root)
        val folder = Files.createDirectories(root.resolve(".splice/mods"))
        val privateMode = PosixFilePermissions.fromString("rwx------")
        listOf(folder, folder.parent).forEach { Files.setPosixFilePermissions(it, privateMode) }
        val pinned = modJar(message = "pinned")
        val jar = Files.write(folder.resolve("demo.jar"), pinned)
        Files.setPosixFilePermissions(jar, PosixFilePermissions.fromString("rw-------"))
        fixture.config(modRow("archive", "path", jar.toString(), pin(pinned)))
        val boot = DaemonProcess().prepare(fixture.env).boot.modes
        Files.write(jar, modJar(name = "renamed"))
        checkNotNull(boot.folder).refresh()
        assertFalse("renamed" in boot.catalog.listed)
        assertEquals("pinned", boot.catalog.mode("demo")?.handler?.resource("ui://demo"))
        val replaced = fixture.assertOff("mod archive is off", NOT_PINNED)
        assertFalse("renamed" in replaced.boot.modes.catalog.listed, "a pin that does not hold is no loose archive")
    }

    @Test
    fun `an upgrade switches team routes after validation and retains an offered tool`(@TempDir root: Path) = runTest {
        val fixture = ModFixture(root)
        val folder = Files.createDirectories(root.resolve(".splice/mods"))
        val privateMode = PosixFilePermissions.fromString("rwx------")
        listOf(folder, folder.parent).forEach { Files.setPosixFilePermissions(it, privateMode) }
        val archive = folder.resolve("demo.jar")
        fun publish(bytes: ByteArray) {
            val staging = Files.write(root.resolve("staged"), bytes)
            Files.setPosixFilePermissions(staging, PosixFilePermissions.fromString("rw-------"))
            Files.move(staging, archive, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
        publish(modJar(message = "one"))
        fixture.config("[modes.demo]\non = true\nserver_routes = true")
        val start = DaemonProcess().prepare(fixture.env)
        val boot = start.boot.modes
        val watched = checkNotNull(boot.folder)
        val modes = DaemonModes(
            boot.fixed,
            start.loaded.topology.modes,
            listOf("acme"),
            fixture.state,
            folder = watched,
        )
        val caller = ModCaller("ada@team.example", "core", false)
        val request = ModRequest("GET", listOf("demo"), caller, emptyMap(), emptyMap(), ByteArray(0))
        val team = ModeServerRoutes(modes)
        fun read() = assertInstanceOf(ModAnswer.Answered::class.java, team.answer("demo", request)).response?.text()
        val tools = ModeTools(modes, "acme")
        val session = AgentSession("s", null, "acme", "model", "door")
        val offer = tools.offer(session).tools.single { it.name == "mcp__ext_demo__echo" }
        assertEquals("one", read())
        publish(modJar(message = "bad", extras = mapOf("pinned-claim.txt" to "GET /api/modes".toByteArray())))
        watched.refresh()
        assertEquals("one", read())
        publish(modJar(message = "two"))
        watched.refresh()
        assertEquals("two", read())
        assertEquals("one", offer.source?.answer(offer.name, JsonObject(emptyMap()), session)?.text)
        Files.delete(archive)
        watched.refresh()
        assertEquals(ModAnswer.NoSuchMod, team.answer("demo", request))
    }

    @Test
    fun `an archive refused for a name another holds loads once that name is free`(@TempDir root: Path) {
        val fixture = ModFixture(root)
        val folder = Files.createDirectories(root.resolve(".splice/mods"))
        val privateMode = PosixFilePermissions.fromString("rwx------")
        listOf(folder, folder.parent).forEach { Files.setPosixFilePermissions(it, privateMode) }
        fun drop(file: String, message: String): Path {
            val jar = Files.write(folder.resolve(file), modJar(message = message))
            return Files.setPosixFilePermissions(jar, PosixFilePermissions.fromString("rw-------"))
        }
        val installed = object : InstalledModNames {
            var held = emptySet<String>()
            override fun names(): Set<String> = held
        }
        fixture.config("")
        val old = drop("demo-1.0.jar", "one")
        val watched = checkNotNull(DaemonProcess().prepare(fixture.env).boot.modes.folder)
        fun serving() = watched.catalog.mode("demo")?.handler?.resource("ui://demo")

        val newer = drop("demo-1.1.jar", "two")
        watched.refresh(installed)
        assertEquals("one", serving())
        Files.delete(old)
        watched.refresh(installed)
        assertEquals("two", serving(), "the newer archive takes the name the deleted one held")

        Files.delete(newer)
        installed.held = setOf("ext_demo")
        drop("demo-1.2.jar", "three")
        watched.refresh(installed)
        assertEquals(null, serving(), "an installed mod holds the server's name")
        installed.held = emptySet()
        watched.refresh(installed)
        assertEquals("three", serving())
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a pinned jar can serve alongside the shipped catalog with custom Desktop windows`(@TempDir root: Path) {
        val fixture = ModFixture(root)
        val bytes = modJar()
        fixture.store("demo.jar", bytes)
        fixture.config(
            modRow("Demo release", "path", "demo.jar", pin(bytes).uppercase()) +
                """
                [modes.demo]
                on = true
                server_routes = true
                [desktop]
                code_window = 320000
                """.trimIndent(),
        )

        assertEquals(0, fixture.preflight().first)
        val start = DaemonProcess().prepare(fixture.env)
        val topology = start.loaded.topology
        assertEquals(320_000L, topology.desktop.codeWindow)
        assertNotNull(start.boot.modes.catalog.mode("template"))
        val providers = topology.providers.keys.toList()
        val modes = DaemonModes(start.boot.modes.catalog, topology.modes, providers, fixture.state)
        val caller = ModCaller("ada@team.example", "core", false)
        val request = ModRequest("GET", listOf("demo"), caller, emptyMap(), emptyMap(), ByteArray(0))
        val answer = assertInstanceOf(ModAnswer.Answered::class.java, ModeServerRoutes(modes).answer("demo", request))
        assertEquals("from the pinned archive", answer.response?.text())
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a mod bundling JsonObject can answer a real tool call with daemon JSON`(@TempDir root: Path) = runTest {
        val fixture = ModFixture(root)
        val jsonClass = "kotlinx/serialization/json/JsonObject.class"
        val bytes = modJar(extras = mapOf(jsonClass to classBytes(jsonClass)))
        fixture.store("demo.jar", bytes)
        fixture.config(modRow("demo", "path", "demo.jar", pin(bytes)))

        val start = DaemonProcess().prepare(fixture.env)
        val modes = DaemonModes(start.boot.modes.catalog, start.loaded.topology.modes, listOf("head"), fixture.state)
        val input = JsonObject(mapOf("value" to JsonPrimitive("through the mode API")))
        val answer = ModeTools(modes, "head").answer(
            "mcp__ext_demo__echo",
            input,
            AgentSession("session", null, "head", "model", "head"),
        )
        assertFalse(answer.error, answer.text)
        assertEquals("through the mode API", answer.text)
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `an invalid URL port a missing jar and a wrong pin are all reported`(@TempDir root: Path) {
        val fixture = ModFixture(root)
        val bytes = modJar()
        fixture.store("wrong.jar", modJar(message = "different content"))
        fixture.config(
            modRow("url", "url", "http://127.0.0.1:70000/a.jar", pin(bytes)) +
                modRow("missing", "path", "missing.jar", pin(bytes)) +
                modRow("wrong", "path", "wrong.jar", pin(bytes)),
        )
        fixture.assertOff(
            "mod url is off",
            "URL port must be in 1..65535",
            "mod missing is off",
            "its JAR file does not exist",
            "mod wrong is off",
            NOT_PINNED,
        )
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `archives cannot write into the core or modes API namespace even in versioned entries`(@TempDir root: Path) {
        val fixture = ModFixture(root)
        val core = modJar(extras = mapOf("splice/core/Injected.class" to byteArrayOf(0)))
        val api = modJar(extras = mapOf("META-INF/versions/21/splice/modes/api/Injected.class" to byteArrayOf(0)))
        fixture.store("core.jar", core)
        fixture.store("api.jar", api)
        fixture.config(modRow("core", "path", "core.jar", pin(core)) + modRow("api", "path", "api.jar", pin(api)))
        fixture.assertOff(
            "mod core is off",
            "mod api is off",
            "reserved splice.core or splice.modes.api packages",
        )
    }

    @Test
    fun `a pinned archive cannot register a provider inherited from the daemon`(@TempDir root: Path) {
        val fixture = ModFixture(root)
        val bytes = modJar(extraProvider = PinnedDemoMode::class.java.name)
        fixture.store("parent.jar", bytes)
        fixture.config(modRow("parent", "path", "parent.jar", pin(bytes)))
        fixture.assertOff("mod parent is off", "service provider is not defined in its mod archive")
    }

    @Test
    fun `a missing mod is off and named, and the pinned mod beside it runs`(@TempDir root: Path) {
        val fixture = ModFixture(root)
        val bytes = modJar()
        fixture.store("other.jar", bytes)
        fixture.config(modRow("missing", "path", "missing.jar", pin(bytes)) + healthy("other", bytes))

        val start = fixture.assertOff("mod missing is off (line 6)", "its JAR file does not exist")

        assertEquals("from the pinned archive", start.demo())
        assertEquals(1, start.loaded.topology.off.size, "nothing else goes off with it")
    }

    @Test
    fun `a pinned mod that claims a route of splice's own is off, and the routes answer as before`(
        @TempDir root: Path,
    ) = runTest {
        val fixture = ModFixture(root)
        val port = TestPorts.reserve()
        val claims = listOf("GET /api/modes", "GET /api/mcp", "POST /hooks/speed/claude")
        val bytes = modJar(extras = mapOf("pinned-claim.txt" to claims.joinToString("\n").toByteArray()))
        fixture.store("demo.jar", bytes)
        fixture.config(healthy("Demo", bytes), "control_port = $port")

        val taken = claims.map { "$it is splice's own" }
        val start = fixture.assertOff("mode demo is off", *taken.toTypedArray())
        assertNull(start.boot.modes.catalog.mode("demo"))

        val startup = DaemonStartup(modeBoot = start.boot.modes)
        val daemon = Daemon(start.loaded.topology, start.statePaths, log = {}, startup = startup)
        daemon.start()
        try {
            assertEquals(true, DaemonProbe.healthView(port)?.ok)
            val key = MgmtKey(start.statePaths).get()
            assertTrue("modes" in ownRoute(port, key, "GET", "/api/modes"), "the console's list of modes")
            assertTrue("plans" in ownRoute(port, key, "GET", "/api/mcp"), "the MCP host's own status")
            val prompt = """{"session_id":"sess-claimed","prompt":"fix the failing build"}"""
            assertEquals(JsonObject(emptyMap()), ownRoute(port, key, "POST", "/hooks/speed/claude", prompt))
        } finally {
            daemon.stop()
        }
    }

    /** The JSON object the daemon on [port] answers at [path]. */
    private fun ownRoute(port: Int, key: String, method: String, path: String, body: String = ""): JsonObject {
        val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .timeout(Duration.ofSeconds(10))
            .header("Authorization", "Bearer $key")
            .header("Content-Type", "application/json")
            .method(method, HttpRequest.BodyPublishers.ofString(body))
            .build()
        val reply = HttpClient.newHttpClient().use { it.send(request, HttpResponse.BodyHandlers.ofString()) }
        assertEquals(200, reply.statusCode(), "$path: ${reply.body()}")
        return Json.parseToJsonElement(reply.body()).jsonObject
    }

    @Test
    fun `a tampered file never runs, and says both hashes and how to trust it`(@TempDir root: Path) {
        val fixture = ModFixture(root)
        val changed = modJar(message = "changed")
        fixture.store("demo.jar", changed)
        fixture.config(healthy("demo", modJar(), file = "demo.jar"))

        val hashes = "Pinned ${pin(modJar())}, found ${pin(changed)}"
        val start = fixture.assertOff("mod demo is off", NOT_PINNED, hashes, "set sha256 to the found value")
        assertNull(start.demo())

        fixture.config(healthy("demo", changed, file = "demo.jar"))
        val trusted = DaemonProcess().prepare(fixture.env)
        assertEquals("changed", trusted.demo())
        assertTrue(trusted.loaded.topology.off.isEmpty())
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `matching a pin is not enough for a truncated jar or a missing file`(@TempDir root: Path) {
        val fixture = ModFixture(root)
        val bytes = modJar().dropLast(22).toByteArray()
        fixture.store("broken.jar", bytes)
        fixture.config(
            modRow("broken", "path", "broken.jar", pin(bytes)) + modRow("absent", "path", "absent.jar", pin(bytes)),
        )
        fixture.assertOff("mod broken is off", "not a valid JAR", "mod absent is off", "does not exist")
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a world writable mods directory refuses a matching file`(@TempDir root: Path) {
        val fixture = ModFixture(root)
        val bytes = modJar()
        val path = fixture.store("demo.jar", bytes)
        Files.setPosixFilePermissions(path.parent, PosixFilePermissions.fromString("rwxrwxrwx"))
        fixture.config(modRow("demo", "path", "demo.jar", pin(bytes)))

        try {
            fixture.assertOff("mod demo is off", "world-writable")
        } finally {
            Files.setPosixFilePermissions(path.parent, PosixFilePermissions.fromString("rwx------"))
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a symlink cannot point the mod directory or jar outside its directory`(@TempDir root: Path) {
        val fixture = ModFixture(root)
        val bytes = modJar()
        val outside = Files.write(root.resolve("outside.jar"), bytes)
        val path = fixture.store("demo.jar", bytes)
        Files.createSymbolicLink(path.resolveSibling("escape.jar"), outside)
        Files.createSymbolicLink(root.resolve("alias"), path.parent)
        val row = modRow("demo", "path", "escape.jar", pin(bytes))
        fixture.config(row)
        fixture.assertOff("mod demo is off", "symlink escapes")
        fixture.config("[mods]\ndir = 'alias'\n" + row)
        fixture.assertOff("mods.dir is left out", "mod demo is off", "symbolic link")
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `malformed and missing pins duplicate names and ambiguous sources are listed together`(@TempDir root: Path) {
        val fixture = ModFixture(root)
        fixture.config(
            """
            [[mods.jar]]
            name = "demo"
            path = "demo.jar"
            url = "https://example.invalid/secret"
            sha256 = "not-a-pin"
            [[mods.jar]]
            name = "demo"
            """.trimIndent(),
            daemon = "control_port = 'not-a-port'",
        )

        fixture.assertRefuses(
            "daemon.control_port",
            "mods.jar[1].sha256",
            "mods.jar[2].sha256",
            "mods.jar[2].name",
            "duplicate mod name",
            "exactly one of path or url",
        )
        assertFalse(fixture.preflight().second.contains("https://example.invalid/secret"))
    }

    @Test
    fun `duplicate mode names, a reserved route and a bad Desktop window each take only themselves off`(
        @TempDir root: Path,
    ) {
        val fixture = ModFixture(root)
        val shipped = modJar(name = "template")
        val first = modJar()
        val second = modJar(message = "another archive")
        val reserved = modJar(name = "door")
        val path = fixture.store("shipped.jar", shipped)
        fixture.store("one.jar", first)
        fixture.store("two.jar", second)
        fixture.store("door.jar", reserved)
        fixture.config(
            modRow("release A", "path", path.toString(), pin(shipped)) +
                modRow("release B", "path", "one.jar", pin(first)) +
                modRow("release C", "path", "two.jar", pin(second)) +
                modRow("release D", "path", "door.jar", pin(reserved)) +
                "[modes.door]\nserver_routes = true\n[desktop]\ncode_window = 0",
        )
        val start = fixture.assertOff(
            "mod release A is off",
            "mode name 'template' is already provided",
            "mod release C is off",
            "mode name 'demo' is already provided",
            "mode door is off",
            "the server's listener already answers that name",
            "desktop.code_window is left out",
        )
        assertEquals("from the pinned archive", start.demo(), "the first pinned mod keeps the name")
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a cold URL is checked without writes then boot caches only the pinned archive`(@TempDir root: Path) {
        val fixture = ModFixture(root)
        val bytes = modJar()
        val wrongPin = pin(modJar(message = "different release"))
        val cache = fixture.state.resolve("mod-${pin(bytes)}.jar")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/demo.jar") { exchange ->
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        val url = "http://127.0.0.1:${server.address.port}/demo.jar"
        try {
            fixture.config(modRow("demo", "url", url, wrongPin))
            assertTrue(NOT_PINNED in fixture.preflight().second)
            assertFalse(Files.exists(fixture.state))
            fixture.config(modRow("demo", "url", url, pin(bytes)))
            assertEquals(0, fixture.preflight().first)
            assertFalse(Files.exists(fixture.state))
            val start = DaemonProcess().prepare(fixture.env)
            assertNotNull(start.boot.modes.catalog.mode("demo"))
            assertArrayEquals(bytes, Files.readAllBytes(cache))
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(cache)))
        } finally {
            server.stop(0)
        }

        assertEquals(0, fixture.preflight().first, "a matching cache works without the download server")
        assertNotNull(DaemonProcess().prepare(fixture.env).boot.modes.catalog.mode("demo"))
        Files.write(cache, modJar(message = "tampered cache"))
        assertNull(fixture.assertOff("mod demo is off", NOT_PINNED).demo())
    }

    @Test
    fun `a verified download that cannot be saved still serves and the log says so`(@TempDir root: Path) {
        val fixture = ModFixture(root)
        val bytes = modJar()
        val cache = fixture.state.resolve("mod-${pin(bytes)}.jar")
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/demo.jar") { exchange ->
            // Boot found no saved copy, so it is downloading. A folder now in that place makes the save fail.
            Files.createDirectories(cache.resolve("in-the-way"))
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            fixture.config(modRow("demo", "url", "http://127.0.0.1:${server.address.port}/demo.jar", pin(bytes)))
            val start = DaemonProcess().prepare(fixture.env)
            assertNotNull(start.boot.modes.catalog.mode("demo")?.handler?.resource("ui://demo"))
            assertTrue(start.ownerOnlyLines.any { "mod JAR 'demo' is running, but could not be saved" in it })
        } finally {
            server.stop(0)
        }
    }
}

internal class ModFixture(private val root: Path) {
    val state: Path = root.resolve("state")
    private val config = root.resolve("splice.toml")
    val env = EnvReader {
        when (it) {
            "SPLICE_CONFIG" -> config.toString()
            "HOME" -> root.toString()
            else -> null
        }
    }

    fun config(text: String, daemon: String = "") {
        Files.writeString(config, "[daemon]\nstate_dir = '$state'\n$daemon\n$text\n")
    }

    fun store(file: String, bytes: ByteArray): Path =
        Files.write(Files.createDirectories(root.resolve("mods")).resolve(file), bytes)

    fun preflight(): Pair<Int, String> {
        val lines = mutableListOf<String>()
        return ConfigPreflight(env) { lines += it }.check() to lines.joinToString("\n")
    }

    /** The start goes on without what [expected] names, and `check-config` still says it. */
    fun assertOff(vararg expected: String): StartState {
        val start = DaemonProcess().prepare(env)
        val said = start.loaded.topology.off.joinToString("\n") { it.text() }
        expected.forEach { assertTrue(it in said, said) }
        assertEquals(CONFIG_REFUSED_EXIT, preflight().first)
        return start
    }

    /** The start stops, with every finding of the file in both. */
    fun assertRefuses(vararg expected: String) {
        val boot = assertThrows<TopologyRefusal> { DaemonProcess().prepare(env) }
        val (code, output) = preflight()
        assertEquals(CONFIG_REFUSED_EXIT, code, output)
        expected.forEach {
            assertTrue(it in boot.message.orEmpty(), boot.message)
            assertTrue(it in output, output)
        }
    }
}

/** What the demo mod answers when it runs. */
private fun StartState.demo(): String? = boot.modes.catalog.mode("demo")?.handler?.resource("ui://demo")

internal fun modRow(name: String, source: String, location: String, pin: String) = """
    [[mods.jar]]
    name = "$name"
    $source = "$location"
    sha256 = "$pin"
""".trimIndent() + "\n"

internal fun pin(bytes: ByteArray): String =
    HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

internal fun modJar(
    name: String = "demo",
    message: String = "from the pinned archive",
    extras: Map<String, ByteArray> = emptyMap(),
    extraProvider: String = "",
    kind: String = "door",
    offer: String = "",
): ByteArray {
    val original = "splice/app/modes/PinnedDemoMode"
    val packed = "splice/app/modes/PackedDemoMode"
    val bytecode = relocateDemo(classBytes("$original.class"), original, packed)
    val bytes = ByteArrayOutputStream()
    JarOutputStream(bytes).use { jar ->
        jar.put("splice-modes/index", "$name\n".toByteArray())
        val providers = "${packed.replace('/', '.')}\n$extraProvider\n"
        jar.put("META-INF/services/splice.modes.api.Mode", providers.toByteArray())
        jar.put(
            "splice-modes/$name/mode.toml",
            """
            name = "$name"
            summary = "Pinned mod fixture"
            server = "ext_$name"
            handler = "${packed.replace('/', '.')}"
            tools = ["echo"]
            kind = "$kind"
            """.trimIndent().plus("\n$offer\n").toByteArray(),
        )
        jar.put("$packed.class", bytecode)
        jar.put("splice-modes/$name/tools/echo.json", """{"type":"object"}""".toByteArray())
        jar.put("splice-modes/$name/tools/echo.md", "Echoes the value.".toByteArray())
        jar.put("pinned-demo.txt", message.toByteArray())
        extras.forEach { (path, data) -> jar.put(path, data) }
    }
    return bytes.toByteArray()
}

private fun classBytes(path: String): ByteArray =
    requireNotNull(PinnedDemoMode::class.java.classLoader.getResourceAsStream(path)).use { it.readBytes() }

/** A compiled fixture under a binary name that only the archive provides; both names have the same UTF-8 length. */
private fun relocateDemo(bytes: ByteArray, original: String, packed: String): ByteArray {
    val before = original.toByteArray()
    val after = packed.toByteArray()
    check(before.size == after.size)
    for (at in 0..bytes.size - before.size) {
        if (before.indices.all { bytes[at + it] == before[it] }) after.copyInto(bytes, destinationOffset = at)
    }
    return bytes
}

internal fun JarOutputStream.put(name: String, bytes: ByteArray) {
    putNextEntry(JarEntry(name).apply { time = 0 })
    write(bytes)
    closeEntry()
}

class PinnedDemoMode : Mode, ModeRawRoutes, ModeRawRouteHandler {
    private fun claims(file: String) = javaClass.getResourceAsStream(file)?.bufferedReader()?.use { claims ->
        claims.readLines().map { it.split(' ', limit = 2) }
    }.orEmpty()

    override val routes: List<ModeRoute>
        get() = claims("/pinned-claim.txt").map { (method, path) ->
            ModeRoute(method, path) { ModeResponse(200, JsonPrimitive(resource("ui://demo"))) }
        }

    override val rawRoutes: List<ModeRawRoute>
        get() = claims("/raw-claim.txt").map { (method, path) -> ModeRawRoute(method, path, handler = this) }

    override suspend fun handle(request: ModeRawRequest): ModeRawResponse =
        ModeRawResponse.Json(200, JsonPrimitive(resource("ui://demo")))

    override fun answer(call: ModeCall): ModeAnswer =
        ModeAnswer.Text((call.input["value"] as? JsonPrimitive)?.content ?: resource("ui://demo").orEmpty())

    override fun resource(uri: String): String? =
        javaClass.getResourceAsStream("/pinned-demo.txt")?.use { it.readBytes().decodeToString() }

    override fun serve(request: ModRequest): ModResponse? = resource("ui://demo")
        ?.takeIf { request.method == "GET" && request.path == listOf("demo") }
        ?.let { ModResponse(200, "text/plain", it.toByteArray()) }
}
