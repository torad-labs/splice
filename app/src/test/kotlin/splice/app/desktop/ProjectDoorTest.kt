package splice.app.desktop

import io.ktor.server.application.ApplicationCall
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import splice.app.provider.ServedProvider
import splice.app.provider.ServingProviders
import splice.core.client.SESSION_HEADER
import splice.core.config.UserHome
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.topology.Topology
import splice.core.util.LogSink
import splice.desktop.DesktopCaller
import splice.desktop.DesktopDoor
import splice.desktop.ProviderLogin
import splice.desktop.catalog.CatalogFile
import splice.desktop.catalog.DesktopProviders
import splice.desktop.catalog.PublishedCatalog
import splice.desktop.catalog.SelectorAliases
import splice.desktop.lane.TerminalDoor
import splice.desktop.record.DesktopKey
import splice.desktop.record.DesktopRecords
import splice.head.GatewayTurn
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.storage.config.StatePaths
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.COPY_ATTRIBUTES
import java.nio.file.StandardOpenOption.APPEND
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat

private const val SESSION = "registered-session"
private const val LOCAL = "/door/v1/messages"
private const val SHARE = "/share/v1/messages"
private const val HIDDEN = "hidden"
private const val OFFERED = "offered"
private const val REVOKED = "revoked"
private enum class Registration { VALID, WRONG_BIRTH, WRONG_DIRECTORY, MISSING, UNINSTALLED, DESKTOP }
private data class Claim(val extra: String? = null, val metadata: String = SESSION)
private const val STOP_MS = 500L
private const val REQUEST_LIMIT = 65_536
private const val READ_MS = 10_000L
private const val WINDOW = 32_000L

/** A real TCP client owns the registration. A second process in that very same directory knows the same
 *  session id and key but must never see the project tools. */
@EnabledOnOs(OS.LINUX)
class ProjectDoorTest {
    @Test
    fun `only the registered local client gets project access and revocation takes effect within a turn`(
        @TempDir tmp: Path,
    ) {
        val home = Files.createDirectory(tmp.resolve("home"))
        UserHome.within(home) {
            val fixture = ProjectFixture(home, tmp)
            runBlocking { fixture.exercise() }
        }
    }
}

private class ProjectFixture(private val home: Path, tmp: Path) {
    private val log = LogSink {}
    private val paths = StatePaths(baseOverride = tmp.resolve("state"))
    private val root = Files.createDirectory(tmp.resolve("workspace")).toRealPath()
    private val trust = home.resolve(".claude.json")
    private val sessions = Files.createDirectories(UserHome.claudeDir().resolve("sessions"))
    private val executable = Files.copy(
        Path.of("/bin/bash"),
        Files.createDirectories(home.resolve(".local/share/claude/versions")).resolve("2.1.0"),
        COPY_ATTRIBUTES,
    )
    private val desktopBinary = Files.copy(
        executable,
        Files.createDirectories(home.resolve(".config/claude-splice/Claude-3p/claude-code/2.1.0/test"))
            .resolve("claude"),
        COPY_ATTRIBUTES,
    )
    private val desktopKey = DesktopKey(paths.desktopKeyFile, log)
    private val provider = ProjectProvider(root, trust)
    private var port = 0

    suspend fun exercise() {
        val privateMode = PosixFilePermissions.fromString("rwx------")
        listOf(home, sessions).forEach { Files.setPosixFilePermissions(it, privateMode) }
        Files.setPosixFilePermissions(sessions.parent, PosixFilePermissions.fromString("rwxrwxr-x"))
        val published = PublishedCatalog(CatalogFile(paths.modelCatalogFile, log), Dispatchers.IO)
        val providers = DesktopProviders(
            serving = ServingProviders { listOf(provider) },
            desktopOnly = ServingProviders { emptyList() },
            aliases = SelectorAliases(listOf(provider.key)),
            published = published,
        )
        providers.publish()
        val terminal = TerminalDoor(Topology(), paths, log)
        val (_, cli) = terminal.open(providers, "http://127.0.0.1:3096/door")
        val records = DesktopRecords(paths.desktopFile, log)
        records.update { it.copy(on = true) }
        val door = DesktopDoor(listOf(cli, DesktopCaller(desktopKey, records, log)), providers)
        val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            routing {
                post(LOCAL) { door.messages(call) }
                post(SHARE) { door.answerAs(call, cli, counting = false) }
            }
        }
        server.start(wait = false)
        try {
            port = server.engine.resolvedConnectors().first().port
            requests(requireNotNull(terminal.launch()?.env?.get("ANTHROPIC_AUTH_TOKEN")))
        } finally {
            server.stop(0, STOP_MS)
        }
    }

    private fun requests(key: String) {
        grant()
        val bin = Files.createDirectories(home.resolve(".local/bin"))
        Files.setPosixFilePermissions(bin, PosixFilePermissions.fromString("rwx------"))
        val link = Files.createSymbolicLink(bin.resolve("claude"), executable)
        assertEquals(HIDDEN, ask(key))
        Files.createDirectories(root.resolve(paths.modSource))
        val inactive = Files.move(link, bin.resolve("previous"))
        assertEquals(HIDDEN, ask(key))
        Files.move(inactive, link)
        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwxrwxr-x"))
        assertEquals(HIDDEN, ask(key))
        Files.setPosixFilePermissions(executable, PosixFilePermissions.fromString("rwxr-xr-x"))
        assertEquals(OFFERED, ask(key))
        assertEquals(OFFERED, ask(desktopKey.get()))
        resumedRequests(key)
        desktopRequests(desktopKey.get())
        assertEquals(HIDDEN, ask(key, path = SHARE))
        assertEquals(HIDDEN, ask(key, claim = Claim(extra = "X-Forwarded-For: 127.0.0.1")))
        assertEquals(HIDDEN, ask(key, claim = Claim(extra = "$SESSION_HEADER: $SESSION")))
        assertEquals(HIDDEN, ask(key, claim = Claim(metadata = "different")))
        assertEquals(HIDDEN, ask(key, registration = Registration.UNINSTALLED))
        assertEquals(HIDDEN, ask(key, registration = Registration.WRONG_BIRTH))
        assertEquals(HIDDEN, ask(key, registration = Registration.WRONG_DIRECTORY))
        assertEquals(HIDDEN, ask(key, registration = Registration.MISSING))
        val other = ProcessBuilder(executable.toString(), "-c", "read -r line").directory(root.toFile()).start()
        try {
            assertEquals(HIDDEN, ask(key, owner = other.pid()))
        } finally {
            other.destroyForcibly().waitFor()
        }
        provider.withdraw = true
        assertEquals(REVOKED, ask(key))
        provider.withdraw = false
        provider.revoke = true
        assertEquals(REVOKED, ask(key))
        assertEquals(HIDDEN, ask(key))
    }

    /** A session resumed after a crash or a reboot keeps the dead process's registration beside its own, and one resumed
     *  while its last process is still ending has two live ones. */
    private fun resumedRequests(key: String) {
        val ended = ProcessBuilder(executable.toString(), "-c", "read -r line").directory(root.toFile()).start()
        val leftover = try {
            register(ended.pid(), stale = false).also {
                assertEquals(OFFERED, ask(key), "another live process of the same session")
            }
        } finally {
            ended.destroyForcibly().waitFor()
        }
        assertEquals(OFFERED, ask(key), "a dead process's leftover registration")
        Files.delete(leftover)
    }

    private fun desktopRequests(key: String) {
        val receipt = desktopBinary.resolveSibling(".payload")
        // An inert ELF trailer lets the test change the bytes without breaking the installed process.
        Files.write(desktopBinary, byteArrayOf(1), APPEND)
        val digest = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(desktopBinary))
        val hash = HexFormat.of().formatHex(digest)
        val size = Files.size(desktopBinary)
        assertEquals(HIDDEN, ask(key, registration = Registration.DESKTOP))
        save(receipt, """{"sha256":"$hash","size":${size + 1}}""")
        assertEquals(HIDDEN, ask(key, registration = Registration.DESKTOP))
        val valid = """{"sha256":"$hash","size":$size}"""
        save(receipt, valid)
        assertEquals(OFFERED, ask(key, registration = Registration.DESKTOP))
        save(receipt, """{"sha256":"different","size":$size}""")
        assertEquals(HIDDEN, ask(key, registration = Registration.DESKTOP))
        save(receipt, valid)
        val mtime = Files.getLastModifiedTime(desktopBinary)
        val changed = Files.readAllBytes(desktopBinary)
        changed[changed.lastIndex] = 2
        Files.write(desktopBinary, changed)
        Files.setLastModifiedTime(desktopBinary, mtime)
        assertEquals(HIDDEN, ask(key, registration = Registration.DESKTOP))
    }

    private fun grant() {
        val settings = buildJsonObject {
            putJsonObject("projects") {
                putJsonObject(root.toString()) { put("hasTrustDialogAccepted", true) }
            }
        }
        save(trust, settings.toString())
    }

    private fun register(pid: Long, stale: Boolean): Path {
        val owner = requireNotNull(PeerOwnerProcesses().capture(pid))
        val row = buildJsonObject {
            put("pid", pid)
            put("sessionId", SESSION)
            put("cwd", root.toString())
            put("procStart", if (stale) "0" else owner.procStart)
            put("pidDomain", owner.pidDomain)
        }
        val file = Files.writeString(sessions.resolve("$pid.json"), row.toString())
        return Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-rw-r--"))
    }

    private fun save(file: Path, text: String): Path =
        Files.setPosixFilePermissions(Files.writeString(file, text), PosixFilePermissions.fromString("rw-------"))

    private fun ask(
        key: String,
        path: String = LOCAL,
        claim: Claim = Claim(),
        registration: Registration = Registration.VALID,
        owner: Long? = null,
    ): String {
        val body = buildJsonObject {
            put("model", "claude-sample--small")
            put("max_tokens", 2)
            putJsonObject("metadata") {
                put("user_id", buildJsonObject { put("session_id", claim.metadata) }.toString())
            }
        }.toString()
        val headers = listOfNotNull(
            "POST $path HTTP/1.1",
            "Host: 127.0.0.1:$port",
            "Authorization: Bearer $key",
            "$SESSION_HEADER: $SESSION",
            claim.extra,
            "Content-Type: application/json",
            "Content-Length: ${body.length}",
            "Connection: close",
        )
        val script = "exec 3<>/dev/tcp/127.0.0.1/$port; cat >&3; cat <&3; exec 3>&-"
        val cwd = if (registration == Registration.WRONG_DIRECTORY) home else root
        val binary = when (registration) {
            Registration.UNINSTALLED -> "/bin/bash"
            Registration.DESKTOP -> desktopBinary.toString()
            Registration.VALID, Registration.WRONG_BIRTH,
            Registration.WRONG_DIRECTORY, Registration.MISSING,
            -> executable.toString()
        }
        val client = ProcessBuilder(binary, "-ec", script).directory(cwd.toFile()).start()
        try {
            val file = register(owner ?: client.pid(), registration == Registration.WRONG_BIRTH)
            if (registration == Registration.MISSING) Files.delete(file)
            provider.registration = file
            client.outputStream.bufferedWriter().use { it.write(headers.joinToString("\r\n") + "\r\n\r\n" + body) }
            val answer = client.inputStream.bufferedReader().use { it.readText() }
            assertEquals(0, client.waitFor())
            Files.deleteIfExists(file)
            assertTrue(answer.startsWith("HTTP/1.1 200"), answer.substringBefore('\n'))
            return answer.substringAfter("\r\n\r\n").trim()
        } finally {
            client.destroyForcibly().waitFor()
        }
    }
}

private class ProjectProvider(private val root: Path, private val trust: Path) : ServedProvider {
    override val key = "sample"
    override val catalog = ModelCatalog(
        "claude-sample--",
        listOf(ModelEntry("small", contextWindow = WINDOW)),
        defaultContextWindow = WINDOW,
    )
    override val tiers = emptyMap<String, String>()
    override val pinnedModel = "small"
    override val dialect: String? = null
    override val usage = HeadUsageSource { UsageView(0, 0, null) }
    override val usesLogin = true
    override val forwardsClientAuth = false
    override val maxRequestBytes = REQUEST_LIMIT
    override val requestReadTimeoutMs = READ_MS
    override fun quotaFull() = null
    override suspend fun login() = ProviderLogin.Ready
    override suspend fun countTokens(call: ApplicationCall, turn: GatewayTurn) = error("not a token count")

    @Volatile var revoke = false

    @Volatile var withdraw = false

    @Volatile lateinit var registration: Path

    override suspend fun serve(call: ApplicationCall, turn: GatewayTurn) {
        val project = turn.read.project ?: return call.respondText(HIDDEN)
        val answer = when {
            project.root(SESSION, root)?.path != root -> HIDDEN
            !revoke && !withdraw -> OFFERED
            else -> {
                if (withdraw) Files.delete(registration) else Files.writeString(trust, "{}")
                if (project.root(SESSION, root) == null) REVOKED else OFFERED
            }
        }
        call.respondText(answer)
    }
}
