// NEW: V4-162 — TopologyWindows, the re-read that makes a context_window edit live.
//
// WHAT IT PINS, one test per outcome the watcher can reach:
//   · a window-only edit is live on the attached catalog and leaves nothing stale; the running
//     digest moves to the edited bytes, which is what /health publishes and doctor compares;
//   · an edit to anything else still reads stale, and its windows apply anyway;
//   · a comment-only edit is not stale and moves no window;
//   · a file that does not parse keeps the windows in force (NEVER-BELOW-STATUS-QUO) and says so;
//   · a local-runtime head's new window serves only after its runtime accepts it, and a refusal
//     keeps the old one. The runtime's answer is a gate the test opens, and the question runs on a
//     scope the test joins, so nothing here waits on the wall clock.
package splice.app.daemon

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.provider.ProviderBuild
import splice.app.provider.UpstreamFaultPlan
import splice.core.model.ModelCatalog
import splice.core.turn.WatchdogBudget
import splice.storage.compaction.CompactionInstructions
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.topology.TopologyLoader
import splice.upstream.LifecycleScope
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import kotlin.time.Duration.Companion.seconds

private const val BIG = "id = \"big\"\nlabel = \"Big\"\ncontext_window = 131072"
private const val BOREAL = "id = \"boreal\"\nlabel = \"Boreal\"\ncontext_window = 131072"

// The local provider is local by the loopback rule (LocalProviderRule), the remote one is not.
private const val BOOT = """
[providers.remote]
dialect = "openai-chat"
base_url = "https://api.example.test/v1"
auth = { kind = "api-key", env = "REMOTE_KEY" }

[[providers.remote.models]]
$BIG

[[providers.remote.models]]
id = "small"
label = "Small"
context_window = 65536

[providers.local]
dialect = "openai-chat"
base_url = "http://127.0.0.1:8099/v1"
auth = { kind = "api-key", env = "LOCAL_KEY" }

[[providers.local.models]]
$BOREAL

[heads.remote]
provider = "remote"
port = 3201
discovery_prefix = "claude-remote--"
pinned_model = "big"

[heads.local]
provider = "local"
port = 3202
discovery_prefix = "claude-local--"
pinned_model = "boreal"
"""

class TopologyWindowsTest {

    @TempDir
    lateinit var tmp: Path

    private val lines = mutableListOf<String>()
    private val scope = LifecycleScope(Dispatchers.Default)
    private val answer = CompletableDeferred<List<String>>()
    private var stamp = 1_000L

    private val file by lazy { tmp.resolve("splice.toml").also { Files.writeString(it, BOOT) } }

    private val windows by lazy {
        TopologyWindows(
            file,
            TopologyLoader.parse(BOOT),
            TopologyLoader.sha256Hex(BOOT.toByteArray()),
            HeadCatalogs { _, head, provider, _ -> provider.catalogFor(head) },
            { lines += it },
            LocalWindowCheck { _, _, _ -> runBlocking { answer.await() } },
            scope,
        )
    }

    /** The two heads' catalogs as the daemon attaches them: provider, launch spec and statusline
     *  all hold these. */
    private val catalogs: Map<String, ModelCatalog> by lazy {
        val boot = TopologyLoader.parse(BOOT)
        val config = ConfigService(StatePaths(baseOverride = tmp.resolve("state")), envReader = { null })
        boot.heads.mapValues { (key, head) ->
            val provider = boot.providers.getValue(head.provider)
            val build = ProviderBuild(
                key = key,
                head = head,
                providerCfg = provider,
                catalog = provider.catalogFor(head),
                faultPlan = UpstreamFaultPlan(
                    watchdog = WatchdogBudget(60.seconds, 60.seconds, 600.seconds),
                    loginCommand = "",
                ),
                cfg = config.getConfig(key),
            )
            windows.attach(build, legacyKnobsGovern = false).catalog
        }
    }

    /** Save [text] the way an editor does: new bytes and a modification time that moved. */
    private fun save(text: String) {
        Files.writeString(file, text)
        stamp += 1_000
        Files.setLastModifiedTime(file, FileTime.fromMillis(stamp))
    }

    private fun settle() = runBlocking {
        scope.coroutineContext[Job]?.children?.toList().orEmpty().joinAll()
    }

    /** A test that failed before the runtime answered leaves a worker waiting for it: that answer is called off here,
     *  and every worker is waited out. */
    @AfterEach
    fun stopAsking() {
        answer.cancel()
        settle()
    }

    private fun logged(text: String) = assertTrue(lines.any { text in it }, lines.toString())

    @Test
    fun `an edit to anything else stays stale while its windows still apply`() {
        val remote = catalogs.getValue("remote")
        val bootDigest = windows.digest()
        save(BOOT.replace("port = 3201", "port = 3299").replace("= 65536", "= 98304"))

        assertEquals(98_304, remote.contextWindowFor("small"))
        assertTrue(windows.stale())
        assertEquals(bootDigest, windows.digest())

        // compaction rules follow the file too, so one the daemon refused is not what it runs
        val rule = "\n[[compaction.model]]\nmodel = \"big\"\ninstructions = \"Keep the plan\"\n"
        val rules = CompactionInstructions(configDir = tmp, log = { lines += it })
        val running = TopologyWindows(
            file,
            TopologyLoader.parse(BOOT),
            TopologyLoader.sha256Hex(BOOT.toByteArray()),
            HeadCatalogs { _, head, provider, _ -> provider.catalogFor(head) },
            { lines += it },
            compaction = rules,
        )
        save(BOOT + rule)
        assertFalse(running.stale(), "rules that are taken are in force")
        save(BOOT + rule + rule)
        assertTrue(running.stale(), "two rules for one model are refused, and the old ones stay: $lines")
        running.close()
    }

    @Test
    fun `a comment-only edit is not stale and moves no window`() {
        val remote = catalogs.getValue("remote")
        val edited = "# the operator's note\n$BOOT"
        save(edited)
        val readable = Files.getPosixFilePermissions(file)
        Files.setPosixFilePermissions(file, emptySet())
        assertEquals(TopologyLoader.sha256Hex(BOOT.toByteArray()), windows.digest(), "it cannot be read yet")
        Files.setPosixFilePermissions(file, readable)

        assertEquals(131_072, remote.clientLaunchWindow)
        assertFalse(windows.stale())
        assertEquals(TopologyLoader.sha256Hex(edited.toByteArray()), windows.digest())
    }

    @Test
    fun `a file that does not parse keeps the windows in force`() {
        val remote = catalogs.getValue("remote")
        save(BOOT.replace(BIG, BIG.replace("131072", "[245760")))

        assertEquals(131_072, remote.clientLaunchWindow)
        assertTrue(windows.stale())
        logged("splice.toml does not parse")
    }

    @Test
    fun `a local head's new window serves once its runtime accepts it`() {
        val local = catalogs.getValue("local")
        save(BOOT.replace(BOREAL, BOREAL.replace("131072", "245760")))

        assertEquals(131_072, local.clientLaunchWindow)
        assertTrue(windows.stale())
        answer.complete(emptyList())
        settle()

        assertEquals(245_760, local.clientLaunchWindow)
        assertFalse(windows.stale())
        logged("[local] context windows re-read from splice.toml: boreal 131072 -> 245760")
    }

    @Test
    fun `a local runtime that refuses the new window keeps the old one`() {
        val local = catalogs.getValue("local")
        save(BOOT.replace(BOREAL, BOREAL.replace("131072", "245760")))

        assertEquals(131_072, local.clientLaunchWindow)
        answer.complete(listOf("'boreal': declares context_window 245760, the runtime serves 131072"))
        settle()

        assertEquals(131_072, local.clientLaunchWindow)
        assertTrue(windows.stale())
        logged("[local] local runtime refuses the edited context window ('boreal': declares")
    }
}
