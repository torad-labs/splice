package splice.sessions.command.peer

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.mcp.McpHarness
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.JsonScalars
import splice.core.util.LogSink
import splice.daemonclient.ControlReply
import splice.daemonclient.PostReading
import splice.sessions.peer.codex.NativeProcess
import splice.sessions.peer.store.OwnedHarness
import splice.sessions.peer.store.PeerOwnerProcesses
import splice.sessions.peer.store.PeerRegistration
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerStore
import splice.sessions.peerhost.DESKTOP_PEER_BRIDGE
import splice.sessions.peerhost.LivePeerStdioProcesses
import splice.sessions.peerhost.PeerMcpPost
import splice.sessions.peerhost.PeerStdioProcesses
import splice.sessions.testing.PeerRetirementFixture
import java.net.HttpURLConnection
import java.nio.file.Files
import java.nio.file.Path

class PeerMcpStdioTest {
    @TempDir
    lateinit var dir: Path

    private val env get() = EnvReader { key ->
        when (key) {
            "SPLICE_CONFIG" -> dir.resolve("splice.toml").toString()
            else -> null
        }
    }

    @Test
    fun `cached binding rejected with 401 clears binding, re-resolves fresh peer key, and retries once`() =
        runBlocking {
            val store = PeerStore(dir)
            val owner = NativeProcess(pid = OWNER_ROTATE_PID, procStart = "100", pidDomain = "host")
            val firstKey = registerKey(store, "peer-old", owner)
            var freshKey = ""
            val seenTokens = mutableListOf<String>()
            var rejectFirst = false
            val processes = FakePeerStdioProcesses(ancestors = { listOf(owner) }, live = { true })
            val stdio = PeerMcpStdio(
                env = env,
                processes = processes,
                post = { _, bearer, _, _ ->
                    seenTokens += bearer
                    if (rejectFirst && bearer == firstKey) {
                        runBlocking {
                            store.revoke("peer-old")
                            freshKey = registerKey(store, "peer-new", owner)
                        }
                        PostReading.Answered(ControlReply(HttpURLConnection.HTTP_UNAUTHORIZED, "unauthorized"))
                    } else {
                        PostReading.Answered(ControlReply(HttpURLConnection.HTTP_OK, OK_REPLY))
                    }
                },
                errors = TerminalOutput {},
            )

            assertEquals(OK_REPLY, stdio.answer(TOOL_CALL))
            assertEquals(listOf(firstKey), seenTokens)

            rejectFirst = true
            assertEquals(OK_REPLY, stdio.answer(TOOL_CALL))
            assertEquals(listOf(firstKey, firstKey, freshKey), seenTokens)
        }

    @Test
    fun `cached binding whose key disappears clears binding, re-resolves replacement peer, and succeeds`() =
        runBlocking {
            val store = PeerStore(dir)
            val owner = NativeProcess(pid = OWNER_REVOKE_PID, procStart = "100", pidDomain = "host")
            val firstKey = registerKey(store, "peer-first", owner)
            val seenTokens = mutableListOf<String>()
            val processes = FakePeerStdioProcesses(ancestors = { listOf(owner) }, live = { true })
            val stdio = PeerMcpStdio(
                env = env,
                processes = processes,
                post = { _, bearer, _, _ ->
                    seenTokens += bearer
                    PostReading.Answered(ControlReply(HttpURLConnection.HTTP_OK, OK_REPLY))
                },
                errors = TerminalOutput {},
            )

            assertEquals(OK_REPLY, stdio.answer(TOOL_CALL))
            store.revoke("peer-first")
            val secondKey = registerKey(store, "peer-second", owner)

            assertEquals(OK_REPLY, stdio.answer(TOOL_CALL))
            assertEquals(listOf(firstKey, secondKey), seenTokens)
        }

    @Test
    fun `dead cached owner clears binding, re-resolves live owner, and succeeds`() = runBlocking {
        val store = PeerStore(dir)
        val deadOwner = NativeProcess(pid = OWNER_DEAD_PID, procStart = "100", pidDomain = "host")
        val liveOwner = NativeProcess(pid = OWNER_LIVE_PID, procStart = "200", pidDomain = "host")
        val firstKey = registerKey(store, "peer-a", deadOwner)
        val secondKey = registerKey(store, "peer-b", liveOwner)
        var ownerDead = false
        val seenTokens = mutableListOf<String>()
        val processes = FakePeerStdioProcesses(
            ancestors = { if (ownerDead) listOf(liveOwner) else listOf(deadOwner, liveOwner) },
            live = { proc -> proc == liveOwner || (!ownerDead && proc == deadOwner) },
        )
        val stdio = PeerMcpStdio(
            env = env,
            processes = processes,
            post = { _, bearer, _, _ ->
                seenTokens += bearer
                PostReading.Answered(ControlReply(HttpURLConnection.HTTP_OK, OK_REPLY))
            },
            errors = TerminalOutput {},
        )

        assertEquals(OK_REPLY, stdio.answer(TOOL_CALL))
        ownerDead = true
        assertEquals(OK_REPLY, stdio.answer(TOOL_CALL))
        assertEquals(listOf(firstKey, secondKey), seenTokens)
    }

    @Test
    fun `CutAfterSending never retries to avoid duplicate message sends`() = runBlocking {
        val store = PeerStore(dir)
        val owner = NativeProcess(pid = OWNER_CUT_PID, procStart = "100", pidDomain = "host")
        registerKey(store, "peer-cut", owner)
        var calls = 0
        val processes = FakePeerStdioProcesses(ancestors = { listOf(owner) }, live = { true })
        val stdio = PeerMcpStdio(
            env = env,
            processes = processes,
            post = { _, _, _, _ ->
                calls += 1
                if (calls == 1) {
                    PostReading.Answered(ControlReply(HttpURLConnection.HTTP_OK, OK_REPLY))
                } else {
                    PostReading.CutAfterSending
                }
            },
            errors = TerminalOutput {},
        )

        assertEquals(OK_REPLY, stdio.answer(TOOL_CALL))
        val answer = checkNotNull(stdio.answer(TOOL_CALL))
        assertEquals(2, calls, "CutAfterSending must not trigger a retry")
        assertTrue("the message may have gone out" in answer, answer)
    }

    @Test
    fun `standalone agy CLI auto-attaches live ancestor, resolves tools, and stops once owner exits`() = runBlocking {
        val state = Files.createDirectories(dir.resolve("state"))
        Files.writeString(state.resolve("mgmt-key"), "mgmt-secret")
        val agyEnv = agyEnv(state)
        val harness = ProcessBuilder("/bin/sh", "-c", "read _").start()
        try {
            val owners = PeerOwnerProcesses()
            val owner = checkNotNull(owners.capture(harness.pid()))
            val name = "agy-${owner.pid}"
            val store = PeerStore(dir)
            val outer = checkNotNull(owners.capture(ProcessHandle.current().pid()))
            registerKey(store, "outer", outer)
            val registeredBodies = mutableListOf<String>()
            val seenBearers = mutableListOf<String>()
            val processes = FakePeerStdioProcesses(
                ancestors = { listOf(owner, outer) },
                live = owners::live,
                standaloneAgy = { owner },
            )
            val stdio = PeerMcpStdio(
                env = agyEnv,
                processes = processes,
                post = agyAttachPost(store, owner, registeredBodies, seenBearers),
                errors = TerminalOutput {},
            )

            assertEquals(OK_REPLY, stdio.answer(TOOL_CALL))
            val body = Json.parseToJsonElement(registeredBodies.single()).jsonObject
            assertEquals(name, JsonScalars.str(body, "name"))
            assertEquals(McpHarness.AGY.definition.wire, JsonScalars.str(body, "harness"))
            assertEquals(false, body["nativeInbox"]?.jsonPrimitive?.booleanOrNull)
            val expectedKey = Files.readString(store.keyFile(name)).trim()
            assertEquals(listOf(expectedKey), seenBearers)

            assertEquals(OK_REPLY, stdio.answer(TOOL_CALL))
            assertEquals(1, registeredBodies.size, "subsequent calls reuse the attached standalone agy peer")

            val retirement = PeerRetirementFixture(store, LogSink {})
            assertFalse(retirement.retired(name))
            harness.outputStream.close()
            harness.waitFor()
            val denied = checkNotNull(stdio.answer(TOOL_CALL))
            assertTrue("no live auto-subscribed harness owns this MCP session" in denied, denied)
            assertTrue(retirement.retired(name))
            assertNull(store.get(name))
            assertFalse(Files.exists(store.keyFile(name)))
        } finally {
            harness.destroyForcibly().waitFor()
        }
    }

    // Dec 22, 2026: `/launch` registers the Claude Code it starts, and Claude Desktop's Code tab starts its own, so every
    // one of its sessions was refused by these tools.
    @Test
    fun `a Claude Code session nothing registered sends as itself, never as the one it runs inside`() = runBlocking {
        val state = Files.createDirectories(dir.resolve("state"))
        Files.writeString(state.resolve("mgmt-key"), "mgmt-secret")
        val store = PeerStore(dir)
        val proc = Files.createDirectories(dir.resolve("proc"))
        val inner = ProcessHandle.current()
        val outer = inner.parent().orElseThrow()
        nameProcess(proc, inner, "claude")
        nameProcess(proc, outer, "claude")
        val caller = ProcessBuilder("/bin/sh", "-c", "read _").start()
        try {
            val owners = PeerOwnerProcesses(proc = proc, caller = caller.toHandle())
            registerKey(store, "outer", checkNotNull(owners.capture(outer.pid())))
            val bodies = mutableListOf<String>()
            val bearers = mutableListOf<String>()
            val stdio = PeerMcpStdio(
                env = agyEnv(state),
                processes = LivePeerStdioProcesses(owners),
                post = agyAttachPost(store, checkNotNull(owners.capture(inner.pid())), bodies, bearers),
                errors = TerminalOutput {},
            )
            assertEquals(OK_REPLY, stdio.answer(TOOL_CALL))
            assertEquals(OK_REPLY, stdio.answer(TOOL_CALL))
            val name = "cc-${inner.pid()}"
            val body = Json.parseToJsonElement(bodies.single()).jsonObject
            assertEquals(name, JsonScalars.str(body, "name"))
            assertEquals(McpHarness.CLAUDE.definition.wire, JsonScalars.str(body, "harness"))
            assertEquals(true, body["nativeInbox"]?.jsonPrimitive?.booleanOrNull)
            val key = Files.readString(store.keyFile(name)).trim()
            assertEquals(listOf(key, key), bearers)
        } finally {
            caller.destroyForcibly().waitFor()
        }
    }

    @Test
    fun `unregistered seatd-pipe self-heals with nativeInbox once daemon answers and keeps existing hooks`() =
        runBlocking {
            val state = Files.createDirectories(dir.resolve("state"))
            Files.writeString(state.resolve("mgmt-key"), "mgmt-secret")
            val bridgeProc = ProcessBuilder("/bin/sh", "-c", "read _").start()
            try {
                val owners = PeerOwnerProcesses()
                val bridge = checkNotNull(owners.capture(bridgeProc.pid()))
                val store = PeerStore(dir)
                val registeredBodies = mutableListOf<String>()
                val seenBearers = mutableListOf<String>()
                var daemonUp = false
                val delegate = agyAttachPost(store, bridge, registeredBodies, seenBearers)
                val processes = FakePeerStdioProcesses(
                    ancestors = { listOf(bridge) },
                    live = owners::live,
                    agy = { OwnedHarness(DESKTOP_PEER_BRIDGE, bridge) },
                )
                val stdio = PeerMcpStdio(
                    env = agyEnv(state),
                    processes = processes,
                    post = { endpoint, bearer, body, timeoutMs ->
                        if (!daemonUp) PostReading.NotConnected else delegate(endpoint, bearer, body, timeoutMs)
                    },
                    errors = TerminalOutput {},
                )

                val whileDown = checkNotNull(stdio.answer(TOOL_CALL))
                assertTrue("the control plane is not reachable" in whileDown, whileDown)
                assertTrue(registeredBodies.isEmpty())

                daemonUp = true
                assertEquals(OK_REPLY, stdio.answer(TOOL_CALL))
                val name = "seatd-pipe-${bridge.pid}"
                val body = Json.parseToJsonElement(registeredBodies.single()).jsonObject
                assertEquals(name, JsonScalars.str(body, "name"))
                assertEquals(McpHarness.AGY.definition.wire, JsonScalars.str(body, "harness"))
                assertEquals(true, body["nativeInbox"]?.jsonPrimitive?.booleanOrNull)
                assertEquals(listOf(Files.readString(store.keyFile(name)).trim()), seenBearers)

                assertEquals(OK_REPLY, stdio.answer(TOOL_CALL))
                assertEquals(1, registeredBodies.size, "subsequent calls reuse the self-healed seatd-pipe peer")

                bridgeProc.outputStream.close()
                bridgeProc.waitFor()
                val afterExit = checkNotNull(stdio.answer(TOOL_CALL))
                assertTrue("no live auto-subscribed harness owns this MCP session" in afterExit, afterExit)
            } finally {
                bridgeProc.destroyForcibly().waitFor()
            }
        }

    @Test
    fun `a peer registered below a Desktop bridge or Claude Code speaks as itself`() = runBlocking {
        val store = PeerStore(dir)
        val own = NativeProcess(pid = OWNER_ROTATE_PID, procStart = "100", pidDomain = "host")
        val outer = NativeProcess(pid = OWNER_REVOKE_PID, procStart = "100", pidDomain = "host")
        val key = registerKey(store, "inner-agent", own)
        val underBridge = FakePeerStdioProcesses(
            ancestors = { listOf(own, outer) },
            live = { true },
            agy = { OwnedHarness(DESKTOP_PEER_BRIDGE, outer) },
        )
        val underClaude = object : PeerStdioProcesses by FakePeerStdioProcesses({ listOf(own, outer) }, { true }) {
            override fun claudeHarness(): NativeProcess = outer
        }

        for (processes in listOf(underBridge, underClaude)) {
            val bearers = mutableListOf<String>()
            val stdio = PeerMcpStdio(
                env = env,
                processes = processes,
                post = { _, bearer, _, _ ->
                    bearers += bearer
                    PostReading.Answered(ControlReply(HttpURLConnection.HTTP_OK, OK_REPLY))
                },
                errors = TerminalOutput {},
            )
            assertEquals(OK_REPLY, stdio.answer(TOOL_CALL))
            assertEquals(listOf(key), bearers)
        }
    }

    @Test
    fun `already-registered seatd-pipe session peer is reused without re-registering`() = runBlocking {
        val state = Files.createDirectories(dir.resolve("state"))
        Files.writeString(state.resolve("mgmt-key"), "mgmt-secret")
        val owners = PeerOwnerProcesses()
        val bridge = checkNotNull(owners.capture(ProcessHandle.current().pid()))
        val store = PeerStore(dir)
        val hookReq = PeerRequest(
            name = "seatd-pipe-ab12cd34",
            cwd = dir.toString(),
            sendTo = listOf("*"),
            owner = bridge,
            nativeInbox = true,
            harness = McpHarness.AGY.definition.wire,
        )
        val registered = store.register(hookReq, emptySet()) as PeerRegistration.Registered
        val expectedKey = Files.readString(registered.keyFile).trim()
        val registeredBodies = mutableListOf<String>()
        val seenBearers = mutableListOf<String>()
        val processes = FakePeerStdioProcesses(
            ancestors = { listOf(bridge) },
            live = owners::live,
            agy = { OwnedHarness(DESKTOP_PEER_BRIDGE, bridge) },
        )
        val stdio = PeerMcpStdio(
            env = agyEnv(state),
            processes = processes,
            post = agyAttachPost(store, bridge, registeredBodies, seenBearers),
            errors = TerminalOutput {},
        )

        assertEquals(OK_REPLY, stdio.answer(TOOL_CALL))
        assertTrue(registeredBodies.isEmpty(), "existing SessionStart seatd-pipe peer must not trigger re-register")
        assertEquals(listOf(expectedKey), seenBearers)
    }

    private fun agyEnv(state: Path): EnvReader = EnvReader { key ->
        when (key) {
            "SPLICE_CONFIG" -> dir.resolve("splice.toml").toString()
            "SPLICE_STATE_DIR" -> state.toString()
            else -> null
        }
    }

    private fun agyAttachPost(
        store: PeerStore,
        owner: NativeProcess,
        registeredBodies: MutableList<String>,
        seenBearers: MutableList<String>,
    ): PeerMcpPost = PeerMcpPost { endpoint, bearer, body, _ ->
        if (endpoint.endsWith("/api/peers")) {
            assertEquals("mgmt-secret", bearer)
            registeredBodies += body
            val req = Json.parseToJsonElement(body).jsonObject
            val registered = runBlocking {
                val peerReq = PeerRequest(
                    name = checkNotNull(JsonScalars.str(req, "name")),
                    cwd = checkNotNull(JsonScalars.str(req, "cwd")),
                    sendTo = listOf("*"),
                    owner = owner,
                    nativeInbox = req["nativeInbox"]?.jsonPrimitive?.booleanOrNull == true,
                    harness = JsonScalars.str(req, "harness"),
                )
                store.register(peerReq, emptySet()) as PeerRegistration.Registered
            }
            val reply = """{"name":"${registered.config.name}","sessionId":"${registered.config.sessionId}"}"""
            PostReading.Answered(ControlReply(HttpURLConnection.HTTP_CREATED, reply))
        } else {
            seenBearers += bearer
            PostReading.Answered(ControlReply(HttpURLConnection.HTTP_OK, OK_REPLY))
        }
    }

    @Test
    fun `LivePeerStdioProcesses detects standalone agy and defers to Desktop seatd-pipe or closer harnesses`() {
        val parent = ProcessHandle.current().parent().orElseThrow().pid()
        val grandparent = ProcessHandle.current().parent().flatMap { it.parent() }.orElse(null)?.pid()

        val agyProc = Files.createDirectories(dir.resolve("proc-agy"))
        val agyParent = Files.createDirectories(agyProc.resolve(parent.toString()))
        Files.createSymbolicLink(agyParent.resolve("exe"), Path.of("/home/someone/.local/bin/agy"))
        val standalone = LivePeerStdioProcesses(PeerOwnerProcesses(proc = agyProc)).agyHarness()
        assertEquals(parent, standalone?.process?.pid)

        if (grandparent != null) {
            val desktopProc = Files.createDirectories(dir.resolve("proc-desktop"))
            val gpDir = Files.createDirectories(desktopProc.resolve(grandparent.toString()))
            Files.createSymbolicLink(gpDir.resolve("exe"), Path.of("/home/someone/.local/lib/seatd/seatd"))
            Files.write(gpDir.resolve("cmdline"), "/home/someone/.local/bin/seatd-pipe\u0000--acp\u0000".toByteArray())
            val pDir = Files.createDirectories(desktopProc.resolve(parent.toString()))
            Files.createSymbolicLink(pDir.resolve("exe"), Path.of("/home/someone/.local/bin/agy"))
            assertEquals(
                grandparent,
                LivePeerStdioProcesses(PeerOwnerProcesses(proc = desktopProc)).agyHarness()?.process?.pid,
                "Desktop seatd-pipe sessions must not auto-attach as standalone agy",
            )

            val nestedClaudeProc = Files.createDirectories(dir.resolve("proc-nested-claude"))
            val agyGp = Files.createDirectories(nestedClaudeProc.resolve(grandparent.toString()))
            Files.createSymbolicLink(agyGp.resolve("exe"), Path.of("/home/someone/.local/bin/agy"))
            val claudeP = Files.createDirectories(nestedClaudeProc.resolve(parent.toString()))
            Files.createSymbolicLink(claudeP.resolve("exe"), Path.of("/usr/local/bin/claude"))
            assertNull(
                LivePeerStdioProcesses(PeerOwnerProcesses(proc = nestedClaudeProc)).agyHarness(),
                "a closer claude ancestor must not be hijacked as standalone agy",
            )
        }
    }

    @Test
    fun `Desktop JVM launcher supplies its native agy peer without creating a helper peer`() =
        checkAgyTree(nested = false)

    @Test
    fun `nested agy opens its own peer instead of using the outer session's seatd-pipe inbox`() =
        checkAgyTree(nested = true)

    private fun checkAgyTree(nested: Boolean) = runBlocking {
        val state = Files.createDirectories(dir.resolve("state"))
        Files.writeString(state.resolve("mgmt-key"), "mgmt-secret")
        val store = PeerStore(dir)
        val proc = Files.createDirectories(dir.resolve("proc"))
        val inner = ProcessHandle.current()
        val parent = inner.parent().orElseThrow()
        val bridge = if (nested) parent.parent().orElseThrow() else parent
        nameProcess(proc, inner, "agy")
        if (nested) nameProcess(proc, parent, "agy")
        nameProcess(proc, bridge, if (nested) "seatd-pipe" else "java")

        val caller = ProcessBuilder("/bin/sh", "-c", "read _").start()
        try {
            val owners = PeerOwnerProcesses(proc = proc, caller = caller.toHandle())
            val native = PeerRequest(
                "desktop",
                dir.toString(),
                listOf("*"),
                checkNotNull(owners.capture(bridge.pid())),
                nativeInbox = true,
                harness = McpHarness.AGY.definition.wire,
            )
            val desktop = store.register(native, emptySet()) as PeerRegistration.Registered
            val bearers = mutableListOf<String>()
            val innerOwner = checkNotNull(owners.capture(inner.pid()))
            val stdio = PeerMcpStdio(
                env = agyEnv(state),
                processes = LivePeerStdioProcesses(owners),
                post = agyAttachPost(store, innerOwner, mutableListOf(), bearers),
                errors = TerminalOutput {},
            )
            assertEquals(OK_REPLY, stdio.answer(TOOL_CALL))
            val name = "agy-${inner.pid()}"
            val expectedKey = if (nested) store.keyFile(name) else desktop.keyFile
            assertEquals(listOf(Files.readString(expectedKey).trim()), bearers)
            val names = store.list().map { it.name }.toSet()
            assertEquals(if (nested) setOf("desktop", name) else setOf("desktop"), names)
        } finally {
            caller.destroyForcibly().waitFor()
        }
    }

    private fun nameProcess(proc: Path, process: ProcessHandle, name: String) {
        val pidDir = Files.createDirectories(proc.resolve(process.pid().toString()))
        Files.createSymbolicLink(pidDir.resolve("exe"), Path.of("/bin", name))
    }

    private suspend fun registerKey(store: PeerStore, name: String, owner: NativeProcess): String {
        val request = PeerRequest(name, dir.toString(), listOf("*"), owner, harness = "agy")
        val registered = store.register(request, emptySet()) as PeerRegistration.Registered
        return Files.readString(registered.keyFile).trim()
    }

    private class FakePeerStdioProcesses(
        private val ancestors: () -> List<NativeProcess>,
        private val live: (NativeProcess) -> Boolean,
        private val standaloneAgy: () -> NativeProcess? = { null },
        private val agy: () -> OwnedHarness? = { standaloneAgy.invoke()?.let { OwnedHarness("agy", it) } },
    ) : PeerStdioProcesses {
        override fun ancestors(): List<NativeProcess> = ancestors.invoke()

        override fun live(owner: NativeProcess): Boolean = live.invoke(owner)

        override fun agyHarness(): OwnedHarness? = agy.invoke()
    }
}

private const val OWNER_ROTATE_PID = 4101L
private const val OWNER_REVOKE_PID = 4102L
private const val OWNER_DEAD_PID = 4201L
private const val OWNER_LIVE_PID = 4202L
private const val OWNER_CUT_PID = 4301L
private const val TOOL_CALL = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"list_peers"}}"""
private const val OK_REPLY = """{"jsonrpc":"2.0","id":1,"result":{"isError":false}}"""
