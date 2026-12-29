// A code-mode folder the daemon may not read, left by a head that is no longer in splice.toml. The daemon must still
// start, must not take the folder for an empty one, and Settings > Your data must say it could not be read rather than
// leave it out of the count. A REAL daemon starts over the state dir, and the count is asked over HTTP.
package splice.app

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.auth.RefreshAttempt
import splice.core.testing.TestPorts
import splice.head.MockChatGptUpstream
import splice.head.awaitListening
import splice.storage.config.CODE_MODE_DIR
import splice.storage.config.CODE_MODE_STATE_SUFFIX
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class UnreadableCodeModeStoreDaemonTest {
    @TempDir
    lateinit var tmp: Path

    private val mock = MockChatGptUpstream()
    private val controlPort = TestPorts.reserve()
    private val headPort = TestPorts.reserve()
    private val paths by lazy { StatePaths(baseOverride = tmp.resolve("state")) }

    @AfterEach
    fun tearDown() {
        mock.stop()
    }

    @Test
    fun `a folder that cannot be read inside a removed head's store does not stop the start`() {
        val store = paths.headsDir.resolve("removed").resolve(CODE_MODE_DIR)
        seed(store.resolve("conversation.json"))
        val backups = seed(store.resolve("backups").resolve("old.json")).parent

        whileUnreadable(backups) {
            val counted = countedOverHttp()

            assertTrue(Files.exists(store.resolve("conversation.json")), "a store not read whole was deleted in part")
            assertTrue("error" in counted, "$counted")
        }
    }

    @Test
    fun `a store whose folder cannot be entered is reported unread, never as absent`() {
        val single = seed(paths.stateDir.resolve("locked$CODE_MODE_STATE_SUFFIX"))
        val head = seed(paths.headsDir.resolve("locked").resolve(CODE_MODE_DIR).resolve("conversation.json"))
            .parent.parent

        whileUnreadable(head) {
            val counted = countedOverHttp()

            assertTrue(Files.exists(single), "the head's store was taken for removed while its folder stays")
            assertTrue("error" in counted, "$counted")
        }
    }

    /** Starts a daemon over the state dir, and answers what it counts of code mode work. */
    private fun countedOverHttp(): JsonObject = runBlocking {
        val auth = tmp.resolve("auth.json")
        Files.writeString(auth, """{"tokens":{"access_token":"tok-1","account_id":"acct-1","refresh_token":"r"}}""")
        val daemon = Daemon(
            topology = TopologyLoader.parse(topology(auth)),
            statePaths = paths,
            log = {},
            refreshCall = { _, _ -> RefreshAttempt.Denied("test-denied") },
        )
        val client = HttpClient(CIO)
        try {
            daemon.start()
            awaitListening(controlPort)
            val reply = client.get("http://127.0.0.1:$controlPort/api/kept/stores") {
                header("Authorization", "Bearer ${MgmtKey(paths).get()}")
            }.bodyAsText()
            Json.parseToJsonElement(reply).jsonObject.getValue("stores").jsonObject.getValue("code_mode").jsonObject
        } finally {
            daemon.stop()
            client.close()
        }
    }

    private fun whileUnreadable(dir: Path, block: () -> Unit) {
        Files.setPosixFilePermissions(dir, emptySet())
        try {
            assumeFalse(Files.isReadable(dir), "root reads whatever the mode")
            block()
        } finally {
            Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"))
        }
    }

    private fun seed(file: Path): Path {
        Files.createDirectories(file.parent)
        return Files.writeString(file, "{}\n")
    }

    private fun topology(auth: Path) = """
        [daemon]
        control_port = $controlPort

        [providers.plain]
        dialect = "openai-responses"
        base_url = "${mock.baseUrl}"
        auth = { kind = "chatgpt-oauth", file = "$auth" }
        quirks = { code_mode = false }

        [[providers.plain.models]]
        id = "gpt-5.6-sol"
        label = "Sol"
        context_window = 272000

        [heads.plain]
        provider = "plain"
        port = $headPort
        discovery_prefix = "claude-plain--"
        pinned_model = "gpt-5.6-sol"
    """.trimIndent()
}
