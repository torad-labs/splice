// Tests for `splice peer attach` (harness-agnostic owner-bound auto-registration + env/hook helper) and defaulting
// `--as` from `SPLICE_PEER_NAME` or an ancestor-owned peer in `splice peer send|inbox|status`.
package splice.sessions.command.peer

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.daemonclient.ControlReply
import splice.daemonclient.PostReading
import splice.daemonclient.command.VerbExit
import splice.sessions.command.hook.HarnessHook
import splice.sessions.command.hook.StreamTerminal
import splice.sessions.peer.codex.NativeProcess
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peer.store.PeerRegistration
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerStore
import splice.sessions.peerhost.LivePeerStdioProcesses
import splice.sessions.peerhost.PeerRegistrationBody
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path

class PeerAttachAndDefaultAsTest {
    @Test
    fun `attach --owner --env registers an owner-bound peer and prints shell exports`(@TempDir dir: Path) {
        val pid = ProcessHandle.current().pid()
        val keyPath = dir.resolve("peer.key").toAbsolutePath()
        val sockPath = dir.resolve("1.sock").toAbsolutePath()
        val capture = RequestCapture()
        val reply = """{"name":"opencode-$pid","sessionId":"s-1","keyFile":"$keyPath","socket":"$sockPath","pid":12}"""
        val ran = withServer(dir, StubReply(201, reply), capture) { env ->
            runPeer(listOf("attach", "--harness", "opencode", "--owner", pid.toString(), "--env"), env, terminal = true)
        }
        assertEquals(VerbExit.DONE, ran.code, ran.err)
        val lines = ran.out.trim().lines()
        assertEquals("export SPLICE_PEER_NAME='opencode-$pid'", lines[0])
        assertEquals("export SPLICE_PEER_KEY_FILE='$keyPath'", lines[1])
        val body = Json.parseToJsonElement(capture.body).jsonObject
        assertEquals("opencode-$pid", JsonScalars.str(body, "name"))
        assertEquals(pid.toString(), JsonScalars.str(body["owner"]?.jsonObject, "pid"))
    }

    @Test
    fun `attach in hook mode uses session_id suffix, writes no stdout, and never exits 2`(@TempDir dir: Path) {
        val pid = ProcessHandle.current().pid()
        val keyPath = dir.resolve("peer.key").toAbsolutePath()
        val capture = RequestCapture()
        val reply = """{"name":"agy-9d7c1d2e","sessionId":"s-1","keyFile":"$keyPath","socket":null,"pid":null}"""
        val session = "9d7c1d2e-1111-2222-3333-444444444444"
        val hookPayload = """{"hook_event_name":"SessionStart","session_id":"$session",""" +
            """"cwd":"${dir.toAbsolutePath()}"}"""
        val exports = Files.writeString(dir.resolve("session.env"), "export EXISTING='yes'")
        val ran = withServer(dir, StubReply(201, reply), capture) { env ->
            runPeer(
                listOf("attach", "--harness", "agy", "--owner", pid.toString(), "--hook"),
                env + ("CLAUDE_ENV_FILE" to exports.toString()),
                stdin = hookPayload,
                terminal = false,
            )
        }
        assertEquals(VerbExit.DONE, ran.code, ran.err)
        assertEquals("", ran.out)
        val body = Json.parseToJsonElement(capture.body).jsonObject
        assertEquals("agy-9d7c1d2e", JsonScalars.str(body, "name"))
        assertEquals(dir.toAbsolutePath().normalize().toString(), JsonScalars.str(body, "cwd"))

        val expected = listOf(
            "export EXISTING='yes'",
            "export SPLICE_PEER_NAME='agy-9d7c1d2e'",
            "export SPLICE_PEER_KEY_FILE='$keyPath'",
        )
        assertEquals(expected, Files.readAllLines(exports))

        val badOwnerHook = runAttach(
            noHarnessProcesses(dir),
            envOf(dir, 1),
            listOf("--owner", "4194303999", "--hook"),
            payload = "{}",
        )
        assertEquals(VerbExit.REFUSED, badOwnerHook.code, badOwnerHook.err)
        assertEquals("", badOwnerHook.out)
    }

    @Test
    fun `attach refuses unowned anonymous runs and plain shells, and accepts explicit --name`(@TempDir dir: Path) {
        val processes = noHarnessProcesses(dir)
        val noOwner = runAttach(processes, envOf(dir, 1), emptyList())
        assertEquals(VerbExit.BAD_USAGE, noOwner.code, noOwner.err)
        assertTrue("--owner" in noOwner.err && "--name" in noOwner.err, noOwner.err)

        val hookPayload = """{"hook_event_name":"SessionStart","session_id":"ab12cd34-1111-2222-3333-444444444444",""" +
            """"cwd":"${dir.toAbsolutePath()}"}"""
        val noOwnerHook = runAttach(processes, envOf(dir, 1), listOf("--hook"), hookPayload)
        assertEquals(VerbExit.REFUSED, noOwnerHook.code, noOwnerHook.err)
        assertEquals("", noOwnerHook.out)

        for (shell in listOf("bash", "zsh", "sh", "fish", "dash")) {
            val badShell = runAttach(processes, envOf(dir, 1), listOf("--harness", shell, "--name", "bot"))
            assertEquals(VerbExit.BAD_USAGE, badShell.code, "shell $shell should be refused")
            assertTrue("plain shell" in badShell.err, badShell.err)
        }

        val extras = PeerRegistrationBody().extraPrograms(
            EnvReader { if (it == "SPLICE_PEER_HARNESS_PROGRAMS") "bash, opencode, zsh" else null },
        )
        assertEquals(setOf("opencode"), extras)

        val keyPath = dir.resolve("peer.key").toAbsolutePath()
        val capture = RequestCapture()
        val reply = """{"name":"mybot","sessionId":"s-2","keyFile":"$keyPath","socket":null,"pid":null}"""
        val named = withServer(dir, StubReply(201, reply), capture) { env ->
            runAttach(processes, env, listOf("--name", "mybot"))
        }
        assertEquals(VerbExit.DONE, named.code, named.err)
        assertEquals("mybot", JsonScalars.str(Json.parseToJsonElement(capture.body).jsonObject, "name"))
    }

    @Test
    fun `attach without a name registers beneath a recognized harness ancestor`(@TempDir dir: Path) {
        val parentPid = ProcessHandle.current().parent().orElseThrow().pid()
        val proc = Files.createDirectories(dir.resolve("proc-claude"))
        val parentDir = Files.createDirectories(proc.resolve(parentPid.toString()))
        Files.createSymbolicLink(parentDir.resolve("exe"), Path.of("/home/someone/.local/bin/claude"))
        val capture = RequestCapture()
        val reply = """{"name":"claude-$parentPid","sessionId":"s-3",""" +
            """"keyFile":"${dir.resolve("k")}","socket":null,"pid":null}"""
        val ran = withServer(dir, StubReply(201, reply), capture) { env ->
            runAttach(PeerOwnerProcesses(proc = proc), env, emptyList())
        }
        assertEquals(VerbExit.DONE, ran.code, ran.err)
        val body = Json.parseToJsonElement(capture.body).jsonObject
        assertEquals("claude-$parentPid", JsonScalars.str(body, "name"))
        assertEquals(parentPid.toString(), JsonScalars.str(body["owner"]?.jsonObject, "pid"))
    }

    @Test
    fun `send defaults to bound peer and refuses cross-peer --as spoofing`(@TempDir dir: Path) {
        val peers = Files.createDirectories(dir.resolve("peers"))
        val alphaKey = Files.createDirectories(peers.resolve("alpha")).resolve("peer.key")
        val betaKey = Files.createDirectories(peers.resolve("beta")).resolve("peer.key")
        Files.writeString(alphaKey, "splp_alpha_key\n")
        Files.writeString(betaKey, "splp_beta_key\n")

        val capture = RequestCapture()
        val reply = StubReply(202, """{"msgId":"m-1","to":{"name":"target","sessionId":"s-t"}}""")
        val fromEnv = withServer(dir, reply, capture) { base ->
            runPeer(listOf("send", "target", "hello"), base + ("SPLICE_PEER_NAME" to "alpha"), terminal = true)
        }
        assertEquals(VerbExit.DONE, fromEnv.code, fromEnv.err)
        assertEquals("Bearer splp_alpha_key", capture.auth)

        val sameAsBound = withServer(dir, reply, capture) { base ->
            runPeer(
                listOf("send", "--as", "alpha", "target", "hello"),
                base + mapOf("SPLICE_PEER_NAME" to "alpha", "SPLICE_PEER_KEY_FILE" to alphaKey.toString()),
                terminal = true,
            )
        }
        assertEquals(VerbExit.DONE, sameAsBound.code, sameAsBound.err)
        assertEquals("Bearer splp_alpha_key", capture.auth)

        val spoofRefused = withServer(dir, reply, capture) { base ->
            runPeer(
                listOf("send", "--as", "beta", "target", "hello"),
                base + mapOf("SPLICE_PEER_NAME" to "alpha", "SPLICE_PEER_KEY_FILE" to alphaKey.toString()),
                terminal = true,
            )
        }
        assertEquals(VerbExit.REFUSED, spoofRefused.code, spoofRefused.err)
        assertTrue(
            "cannot act as 'beta' from session bound to 'alpha'; cross-peer impersonation is not allowed" in
                spoofRefused.err,
            spoofRefused.err,
        )
    }

    @Test
    fun `unbound --as requires a readable management key`(@TempDir dir: Path) {
        val betaKey = Files.createDirectories(dir.resolve("peers/beta")).resolve("peer.key")
        Files.writeString(betaKey, "splp_beta_key\n")
        val capture = RequestCapture()
        val reply = StubReply(202, """{"msgId":"m-1","to":{"name":"target","sessionId":"s-t"}}""")

        val operatorAllowed = withServer(dir, reply, capture) { base ->
            runPeer(listOf("send", "--as", "beta", "target", "operator msg"), base, terminal = true)
        }
        assertEquals(VerbExit.DONE, operatorAllowed.code, operatorAllowed.err)
        assertEquals("Bearer splp_beta_key", capture.auth)

        val noKeyDir = Files.createDirectories(dir.resolve("unprivileged"))
        val noKeyConfig = noKeyDir.resolve("splice.toml")
        Files.writeString(noKeyConfig, "[daemon]\nstate_dir = \"${noKeyDir.resolve("state").toAbsolutePath()}\"\n")
        val unprivileged = runPeer(
            listOf("send", "--as", "beta", "target", "no mgmt key"),
            mapOf(
                "SPLICE_CONFIG" to noKeyConfig.toAbsolutePath().toString(),
                "SPLICE_STATE_DIR" to noKeyDir.resolve("state").toAbsolutePath().toString(),
                "SPLICE_CONTROL_PORT" to "1",
            ),
            terminal = true,
        )
        assertEquals(VerbExit.REFUSED, unprivileged.code, unprivileged.err)
        assertTrue("without a bound peer identity or readable management key" in unprivileged.err, unprivileged.err)
    }

    @Test
    fun `send without --as or peer env falls back to ancestor peer and refuses --as other`(@TempDir dir: Path) {
        val parentPid = ProcessHandle.current().parent().orElseThrow().pid()
        val parentOwner = checkNotNull(PeerOwnerProcesses().capture(parentPid))
        val store = PeerStore(dir)
        val request = PeerRequest("agy-owned", dir.toAbsolutePath().toString(), listOf("*"), parentOwner)
        val registered = runBlocking { store.register(request, emptySet()) }
        assertTrue(registered is PeerRegistration.Registered)
        val expectedKey = Files.readString(store.keyFile("agy-owned")).trim()

        val capture = RequestCapture()
        val reply = StubReply(202, """{"msgId":"m-2","to":{"name":"target","sessionId":"s-t"}}""")
        val ran = withServer(dir, reply, capture) { base ->
            runPeer(listOf("send", "target", "from ancestor"), base, terminal = true)
        }
        assertEquals(VerbExit.DONE, ran.code, ran.err)
        assertEquals("Bearer $expectedKey", capture.auth)

        val spoof = withServer(dir, reply, capture) { base ->
            runPeer(listOf("send", "--as", "other-peer", "target", "spoof"), base, terminal = true)
        }
        assertEquals(VerbExit.REFUSED, spoof.code, spoof.err)
        assertTrue(
            "cannot act as 'other-peer' from session bound to 'agy-owned'; cross-peer impersonation is not allowed" in
                spoof.err,
            spoof.err,
        )
    }

    @Test
    fun `multi-call seatd-pipe symlink attaches agy hook and resolves through PeerMcpStdio`(@TempDir dir: Path) {
        val parentPid = ProcessHandle.current().parent().orElseThrow().pid()
        val processes = multiCallSeatdPipeProcesses(dir, parentPid)
        val capture = RequestCapture()
        val reply = """{"name":"seatd-pipe-ab12cd34","sessionId":"s-agy",""" +
            """"keyFile":"${dir.resolve("k")}","socket":null,"pid":null}"""
        val code = attachWithProcesses(dir, processes, reply, capture, hook = true)
        assertEquals(VerbExit.DONE, code.code, code.err)
        assertEquals("", code.out)

        val body = Json.parseToJsonElement(capture.body).jsonObject
        val ownerJson = checkNotNull(body["owner"]?.jsonObject)
        assertEquals("seatd-pipe-ab12cd34", JsonScalars.str(body, "name"))
        assertEquals("antigravity", JsonScalars.str(body, "harness"))
        assertEquals("true", JsonScalars.str(body, "nativeInbox"))
        assertEquals(parentPid.toString(), JsonScalars.str(ownerJson, "pid"))

        val owner = NativeProcess(
            pid = parentPid,
            procStart = checkNotNull(JsonScalars.str(ownerJson, "procStart")),
            pidDomain = checkNotNull(JsonScalars.str(ownerJson, "pidDomain")),
        )
        val store = PeerStore(dir)
        val registered = runBlocking {
            val req = PeerRequest(
                name = "seatd-pipe-ab12cd34",
                cwd = dir.toAbsolutePath().toString(),
                sendTo = listOf("*"),
                owner = owner,
                nativeInbox = true,
                harness = "antigravity",
            )
            store.register(req, emptySet()) as PeerRegistration.Registered
        }
        val peerKey = Files.readString(registered.keyFile).trim()
        assertMcpListPeersResolves(dir, processes, peerKey)
    }

    @Test
    fun `standalone agy CLI attaches with antigravity harness and helper inbox and resolves through PeerMcpStdio`(
        @TempDir dir: Path,
    ) {
        val parentPid = ProcessHandle.current().parent().orElseThrow().pid()
        val proc = Files.createDirectories(dir.resolve("proc-agy"))
        val parentDir = Files.createDirectories(proc.resolve(parentPid.toString()))
        Files.createSymbolicLink(parentDir.resolve("exe"), Path.of("/home/someone/.local/bin/agy"))
        val processes = PeerOwnerProcesses(proc = proc)
        val capture = RequestCapture()
        val expectedName = "agy-$parentPid"
        val reply = """{"name":"$expectedName","sessionId":"s-agy-cli",""" +
            """"keyFile":"${dir.resolve("k")}","socket":null,"pid":null}"""
        val ran = attachWithProcesses(dir, processes, reply, capture)
        assertEquals(VerbExit.DONE, ran.code, ran.err)

        val body = Json.parseToJsonElement(capture.body).jsonObject
        val ownerJson = checkNotNull(body["owner"]?.jsonObject)
        assertEquals(expectedName, JsonScalars.str(body, "name"))
        assertEquals("antigravity", JsonScalars.str(body, "harness"))
        assertEquals("false", JsonScalars.str(body, "nativeInbox"))
        assertEquals(parentPid.toString(), JsonScalars.str(ownerJson, "pid"))

        val owner = NativeProcess(
            pid = parentPid,
            procStart = checkNotNull(JsonScalars.str(ownerJson, "procStart")),
            pidDomain = checkNotNull(JsonScalars.str(ownerJson, "pidDomain")),
        )
        val store = PeerStore(dir)
        val req = PeerRequest(expectedName, dir.toAbsolutePath().toString(), listOf("*"), owner, false, "antigravity")
        val registered = runBlocking { store.register(req, emptySet()) as PeerRegistration.Registered }
        assertMcpListPeersResolves(dir, processes, Files.readString(registered.keyFile).trim())
    }

    @Test
    fun `repeated attach beneath Desktop JVM preserves its native agy peer and key`(@TempDir dir: Path) {
        val proc = Files.createDirectory(dir.resolve("proc"))
        val agy = ProcessHandle.current()
        val launcher = agy.parent().orElseThrow()
        for ((process, binary) in listOf(agy to "agy", launcher to "java")) {
            val pidDir = Files.createDirectory(proc.resolve(process.pid().toString()))
            Files.createSymbolicLink(pidDir.resolve("exe"), Path.of("/bin", binary))
        }
        val caller = ProcessBuilder("/bin/sh", "-c", "read _").start()
        try {
            val processes = PeerOwnerProcesses(proc = proc, caller = caller.toHandle())
            val owner = checkNotNull(processes.capture(launcher.pid()))
            val store = PeerStore(dir)
            val request = PeerRequest("desktop", dir.toString(), listOf("*"), owner, true, "antigravity")
            val peer = runBlocking { store.register(request, emptySet()) as PeerRegistration.Registered }
            val key = Files.readAllBytes(peer.keyFile)
            DesktopPeerAttachServer(dir, store).use { server ->
                val base = envOf(dir, server.port)
                for (env in listOf(base + (PEER_NAME_ENV to "desktop"), base)) {
                    val result = runAttach(processes, env, listOf("--json"))
                    assertEquals(VerbExit.DONE, result.code, result.err)
                    val reply = Json.parseToJsonElement(result.out).jsonObject
                    assertEquals("desktop", JsonScalars.str(reply, "name"))
                    assertEquals(peer.config.sessionId, JsonScalars.str(reply, "sessionId"))
                    assertEquals(peer.keyFile.toString(), JsonScalars.str(reply, "keyFile"))
                    val current = PeerStore(dir)
                    assertEquals(listOf("desktop"), current.list().map { it.name })
                    assertEquals(setOf("desktop"), current.nativeInboxes)
                    assertEquals(owner, current.nativeOwners["desktop"])
                    val unchanged = key.contentEquals(Files.readAllBytes(peer.keyFile))
                    assertTrue(unchanged, "attach rotated the native peer key")
                }
            }
        } finally {
            caller.destroyForcibly().waitFor()
        }
    }

    // why: an empty proc root exposes no executable for any ancestor, so no harness is recognized and the answer
    // does not depend on whether a harness, Gradle or a plain shell started this JVM.
    private fun noHarnessProcesses(dir: Path): PeerOwnerProcesses =
        PeerOwnerProcesses(proc = Files.createDirectories(dir.resolve("proc-none")))

    private fun multiCallSeatdPipeProcesses(dir: Path, parentPid: Long): PeerOwnerProcesses {
        val proc = Files.createDirectories(dir.resolve("proc"))
        val parentDir = Files.createDirectories(proc.resolve(parentPid.toString()))
        Files.createSymbolicLink(parentDir.resolve("exe"), Path.of("/home/someone/.local/lib/seatd/seatd"))
        Files.write(parentDir.resolve("cmdline"), "/home/someone/.local/bin/seatd-pipe\u0000--acp\u0000".toByteArray())
        Files.writeString(parentDir.resolve("comm"), "seatd-pipe\n")
        return PeerOwnerProcesses(proc = proc)
    }

    private fun attachWithProcesses(
        dir: Path,
        processes: PeerOwnerProcesses,
        reply: String,
        capture: RequestCapture,
        hook: Boolean = false,
    ): PeerRun {
        val session = "ab12cd34-1111-2222-3333-444444444444"
        val hookPayload = """{"hook_event_name":"SessionStart","session_id":"$session",""" +
            """"cwd":"${dir.toAbsolutePath()}"}"""
        return withServer(dir, StubReply(201, reply), capture) { base ->
            runAttach(processes, base, if (hook) listOf("--hook") else emptyList(), if (hook) hookPayload else "")
        }
    }

    private fun runAttach(
        processes: PeerOwnerProcesses,
        env: Map<String, String>,
        args: List<String>,
        payload: String = "",
    ): PeerRun {
        val out = StringBuilder()
        val err = StringBuilder()
        val reader = EnvReader { env[it] }
        val errOut = TerminalOutput { err.appendLine(it) }
        val hooks = HarnessHook({ payload }, StreamTerminal { payload.isEmpty() }, errOut)
        val result = PeerAttachVerb(
            PeerCall(reader, errOut),
            TerminalOutput { out.appendLine(it) },
            errOut,
            reader,
            hooks,
            processes,
        ).run(args)
        return PeerRun(result ?: VerbExit.BAD_USAGE, out.toString(), err.toString())
    }

    private fun assertMcpListPeersResolves(dir: Path, processes: PeerOwnerProcesses, expectedKey: String) {
        var seenBearer = ""
        val okReply = """{"jsonrpc":"2.0","id":1,"result":{"isError":false,"content":[{"type":"text","text":"[]"}]}}"""
        val stdio = PeerMcpStdio(
            env = EnvReader { if (it == "SPLICE_CONFIG") dir.resolve("splice.toml").toString() else null },
            processes = LivePeerStdioProcesses(processes),
            post = { _, bearer, _, _ ->
                seenBearer = bearer
                PostReading.Answered(ControlReply(HttpURLConnection.HTTP_OK, okReply))
            },
            errors = TerminalOutput {},
        )
        val toolCall = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"list_peers"}}"""
        assertEquals(okReply, runBlocking { stdio.answer(toolCall) })
        assertEquals(expectedKey, seenBearer)
    }
}

private fun runPeer(
    args: List<String>,
    env: Map<String, String>,
    stdin: String = "",
    terminal: Boolean = true,
): PeerRun {
    val out = StringBuilder()
    val err = StringBuilder()
    val code = runBlocking {
        PeerCommand(
            out = TerminalOutput { out.appendLine(it) },
            err = TerminalOutput { err.appendLine(it) },
            env = EnvReader { env[it] },
            stdin = PeerStdin { stdin },
            terminal = StreamTerminal { terminal },
        ).run(args)
    }
    return PeerRun(code, out.toString(), err.toString())
}

private fun withServer(
    dir: Path,
    reply: StubReply,
    capture: RequestCapture,
    block: (Map<String, String>) -> PeerRun,
): PeerRun {
    val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
    server.createContext("/") { exchange ->
        capture.auth = exchange.requestHeaders.getFirst("Authorization").orEmpty()
        capture.body = exchange.requestBody.readBytes().decodeToString()
        val bytes = reply.body.encodeToByteArray()
        exchange.sendResponseHeaders(reply.status, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
    }
    server.start()
    return try {
        block(envOf(dir, server.address.port))
    } finally {
        server.stop(0)
    }
}

private fun envOf(dir: Path, port: Int): Map<String, String> {
    val state = Files.createDirectories(dir.resolve("state"))
    Files.writeString(state.resolve("mgmt-key"), "test-mgmt-key")
    val config = dir.resolve("splice.toml")
    Files.writeString(config, "[daemon]\nstate_dir = \"${state.toAbsolutePath()}\"\n")
    return mapOf(
        "SPLICE_CONFIG" to config.toAbsolutePath().toString(),
        "SPLICE_STATE_DIR" to state.toAbsolutePath().toString(),
        "SPLICE_CONTROL_PORT" to port.toString(),
    )
}

private data class StubReply(val status: Int, val body: String)

private class RequestCapture {
    var auth: String = ""
    var body: String = ""
}

private data class PeerRun(val code: Int, val out: String, val err: String)
