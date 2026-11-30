package splice.app.cli.peer

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import splice.daemonclient.ControlReply
import splice.daemonclient.PostReading
import splice.sessions.peer.codex.NativeProcess
import splice.sessions.peer.store.PeerRegistration
import splice.sessions.peer.store.PeerRequest
import splice.sessions.peer.store.PeerStore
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
        )

        assertEquals(OK_REPLY, stdio.answer(TOOL_CALL))
        val answer = checkNotNull(stdio.answer(TOOL_CALL))
        assertEquals(2, calls, "CutAfterSending must not trigger a retry")
        assertTrue("the message may have gone out" in answer, answer)
    }

    private suspend fun registerKey(store: PeerStore, name: String, owner: NativeProcess): String {
        val request = PeerRequest(name, dir.toString(), listOf("*"), owner, harness = "agy")
        val registered = store.register(request, emptySet()) as PeerRegistration.Registered
        return Files.readString(registered.keyFile).trim()
    }

    private class FakePeerStdioProcesses(
        private val ancestors: () -> List<NativeProcess>,
        private val live: (NativeProcess) -> Boolean,
    ) : PeerStdioProcesses {
        override fun ancestors(): List<NativeProcess> = ancestors.invoke()

        override fun live(owner: NativeProcess): Boolean = live.invoke(owner)
    }
}

private const val OWNER_ROTATE_PID = 4101L
private const val OWNER_REVOKE_PID = 4102L
private const val OWNER_DEAD_PID = 4201L
private const val OWNER_LIVE_PID = 4202L
private const val OWNER_CUT_PID = 4301L
private const val TOOL_CALL = """{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"list_peers"}}"""
private const val OK_REPLY = """{"jsonrpc":"2.0","id":1,"result":{"isError":false}}"""
