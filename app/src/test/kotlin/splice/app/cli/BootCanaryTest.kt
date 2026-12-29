// The install boot canary (`splice check-boot`): renders the sanitized topology, boots the candidate daemon in a
// scratch home/state on free ports, waits for its own healthy /health, never touches the live install, and fails
// clearly when the candidate cannot boot or never answers.
package splice.app.cli

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.daemon.CONFIG_REFUSED_EXIT
import splice.core.terminal.TerminalOutput
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.topology.TopologyLoader
import splice.topology.TopologyToml
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission

private const val PROBE_HEADER_VALUE = "probe-header-value"
private const val PROBE_PROMPT_VALUE = "probe-prompt-value"
private const val PROBE_ENV_VALUE = "probe-env-value"
private const val BEARER_MARKER = "bearer-marker-value"
private const val KEY_MARKER = "key-marker-value"
private const val SK_MARKER = "sk-synthetic-marker"
private const val SAMPLE_MODEL = "demo-1"

class BootCanaryTest {
    private data class Ran(val code: Int, val said: String, val lines: List<String>)

    private fun run(
        env: Map<String, String>,
        child: CanaryChild = SelfCanaryChild(),
        timeoutMs: Long = 90_000L,
    ): Ran {
        val lines = mutableListOf<String>()
        val code = BootCanary(
            EnvReader { env[it] },
            TerminalOutput { lines += it },
            child = child,
            timeoutMs = timeoutMs,
        ).check()
        return Ran(code, lines.joinToString("\n"), lines)
    }

    private fun sampleConfig(control: Int, head: Int) = """
        [daemon]
        control_port = $control
        refresh_prices = true

        [defaults]
        historyRetentionDays = "35"

        [providers.demo]
        dialect = "openai-chat"
        base_url = "http://127.0.0.1:1/v1"
        auth = { kind = "api-key", env = "CANARY_API_KEY" }
        local = false
        extra_headers = { x_probe = "$PROBE_HEADER_VALUE" }
        system_prompt = "$PROBE_PROMPT_VALUE"

        [providers.demo.discovery]
        exclude = ["*"]

        [[providers.demo.models]]
        id = "$SAMPLE_MODEL"
        label = "Demo \"quoted\"\nline"
        context_window = 200000

        [[providers.demo.extra_windows]]
        id = "demo-aux"
        context_window = 150000

        [[providers.demo.window_rules]]
        prefix = "demo-"
        context_window = 140000

        [heads.demo]
        provider = "demo"
        port = $head
        discovery_prefix = "claude-demo--"
        pinned_model = "$SAMPLE_MODEL"
        context_window = 180000

        [heads.demo.model_slots]
        opus = "$SAMPLE_MODEL"

        [heads.demo.overrides]
        effort = "medium"
    """.trimIndent() + "\n"

    private fun writeConfig(root: Path, text: String): Path {
        val config = root.resolve("splice.toml")
        Files.writeString(config, text)
        return config
    }

    private fun envOf(config: Path, extra: Map<String, String> = emptyMap()): Map<String, String> =
        mapOf("SPLICE_CONFIG" to config.toString(), "PATH" to (System.getenv("PATH") ?: "/usr/bin:/bin")) + extra

    @Test
    fun `the whole topology TOML round trips through the loader`() {
        val parsed = TopologyLoader.parse(sampleConfig(TestPorts.reserve(), TestPorts.reserve()))

        val rendered = TopologyToml().render(parsed)
        val again = TopologyLoader.parse(rendered)

        assertEquals(parsed, again)
        assertTrue(rendered.contains("[[providers.demo.models]]"), rendered)
    }

    @Test
    fun `check-boot boots a candidate with the real topology checks in scratch and touches nothing live`(
        @TempDir root: Path,
    ) {
        val home = Files.createDirectories(root.resolve("home"))
        val configHome = Files.createDirectories(root.resolve("config"))
        val liveControl = TestPorts.reserve()
        val liveHead = TestPorts.reserve()
        val configDir = Files.createDirectories(configHome.resolve("splice"))
        val config = writeConfig(configDir, sampleConfig(liveControl, liveHead))
        val env = envOf(
            config,
            mapOf(
                "HOME" to home.toString(),
                "XDG_CONFIG_HOME" to configHome.toString(),
                "SPLICE_STATE_DIR" to root.resolve("state").toString(),
                "SPLICE_CONTROL_PORT" to liveControl.toString(),
                "CANARY_API_KEY" to PROBE_ENV_VALUE,
            ),
        )

        val ran = run(env)

        assertEquals(0, ran.code, ran.said)
        assertEquals("", ran.said)
        assertTrue(Files.list(home).use { it.count() == 0L }, "the canary wrote into the live home")
        assertFalse(Files.exists(root.resolve("state")), "the canary wrote into the live state")
        ServerSocket(liveControl, 1, InetAddress.getLoopbackAddress()).use { }
        ServerSocket(liveHead, 1, InetAddress.getLoopbackAddress()).use { }
    }

    @Test
    fun `a healthy candidate's class archive is kept where the installer asked, and a failed one's is not`(
        @TempDir root: Path,
    ) {
        val config = writeConfig(root, sampleConfig(TestPorts.reserve(), TestPorts.reserve()))
        val kept = root.resolve("splice.jsa")
        val env = envOf(config, mapOf(SPLICE_BOOT_ARCHIVE to kept.toString()))
        val recorded = { scratch: CanaryScratch -> Files.writeString(scratch.archive, "recorded") }

        val failed = run(env, CanaryChild { recorded(it).let { listOf("/bin/sh", "-c", "exit 7") } })
        assertEquals(1, failed.code, failed.said)
        assertFalse(Files.exists(kept), "a candidate that never became healthy left its archive")

        // The daemon under test runs from class folders, which java cannot archive, so its file is written for it.
        val healthy = run(env, CanaryChild { recorded(it).let { _ -> SelfCanaryChild().command(it) } })
        assertEquals(0, healthy.code, healthy.said)
        assertEquals("recorded", Files.readString(kept))
    }

    @Test
    fun `an archive that can't be put in place leaves a healthy candidate's verdict alone`(@TempDir root: Path) {
        val config = writeConfig(root, sampleConfig(TestPorts.reserve(), TestPorts.reserve()))
        val kept = root.resolve("splice.jsa")
        // What the archive is written beside is taken by a folder with something in it: no copy lands on it, and no
        // cleanup removes it.
        val beside = Files.createDirectories(root.resolve("splice.jsa.${ProcessHandle.current().pid()}"))
        Files.writeString(beside.resolve("held"), "")
        val child = CanaryChild { scratch ->
            Files.writeString(scratch.archive, "recorded")
            SelfCanaryChild().command(scratch)
        }

        val ran = run(envOf(config, mapOf(SPLICE_BOOT_ARCHIVE to kept.toString())), child)

        assertEquals(0, ran.code, ran.said)
        assertFalse(Files.exists(kept))
    }

    @Test
    fun `a secret on a line longer than the tail that is read is not printed`(@TempDir root: Path) {
        val config = writeConfig(root, sampleConfig(TestPorts.reserve(), TestPorts.reserve()))
        val script = "printf token=; head -c 9000 /dev/zero | tr '\\0' x; exit 7"

        val ran = run(envOf(config), CanaryChild { listOf("/bin/sh", "-c", script) })

        assertEquals(1, ran.code, ran.said)
        assertFalse("xxxx" in ran.said, ran.said)
        assertTrue("not shown" in ran.said, "the line that was left out is said: ${ran.said}")
    }

    @Test
    fun `a lineup of 256 heads gets a port for each head and the control plane`(@TempDir root: Path) {
        val one = sampleConfig(TestPorts.reserve(), 0)
        val head = one.substring(one.indexOf("[heads.demo]"))
        val heads = (0 until 256).joinToString("\n") { n ->
            head.replace("heads.demo", "heads.demo$n").replace("port = 0", "port = ${10_000 + n}")
                .replace("claude-demo--", "claude-demo$n--")
        }
        val config = writeConfig(root, one.substringBefore("[heads.demo]") + heads)
        var headPorts = 0
        val child = CanaryChild { scratch ->
            headPorts = TopologyLoader.parse(Files.readString(scratch.config)).heads.values.map { it.port }.toSet().size
            listOf("/bin/sh", "-c", "exit 7")
        }

        val ran = run(envOf(config), child)

        assertEquals(256, headPorts, ran.said)
    }

    @Test
    fun `a topology that refuses boot exits 3 with its findings and never starts the child`(@TempDir root: Path) {
        val live = TestPorts.reserve()
        val broken = sampleConfig(live, TestPorts.reserve()).replace("control_port = $live", "control_port = true")
        val config = writeConfig(root, broken)
        val child = CanaryChild { error("the child must not start when the topology refuses boot") }

        val ran = run(envOf(config), child)

        assertEquals(CONFIG_REFUSED_EXIT, ran.code, ran.said)
        assertTrue(ran.said.contains("daemon.control_port"), ran.said)
        assertFalse(ran.said.contains(PROBE_HEADER_VALUE), "no config value reaches the refusal: ${ran.said}")
        assertFalse(ran.said.contains(PROBE_PROMPT_VALUE), "no config value reaches the refusal: ${ran.said}")
    }

    @Test
    fun `the scratch config has no secret, keeps the topology, uses fresh 0600 ports and is removed`(
        @TempDir root: Path,
    ) {
        val liveControl = TestPorts.reserve()
        val liveHead = TestPorts.reserve()
        val config = writeConfig(root, sampleConfig(liveControl, liveHead))
        val captured = root.resolve("captured.toml")
        var scratchRoot: Path? = null
        var scratchPort = 0
        var perms: Set<PosixFilePermission> = emptySet()
        val child = CanaryChild { scratch ->
            scratchRoot = scratch.root
            scratchPort = scratch.port
            perms = Files.getPosixFilePermissions(scratch.config)
            Files.copy(scratch.config, captured)
            listOf("/bin/sh", "-c", "exit 7")
        }

        val ran = run(envOf(config), child)

        assertEquals(1, ran.code, ran.said)
        assertTrue(ran.said.contains("exited with status 7"), ran.said)
        assertFalse(Files.exists(scratchRoot!!), "the scratch directory outlived the check")
        assertEquals(setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE), perms)
        assertTrue(scratchPort != liveControl && scratchPort != liveHead, "scratch picked a live listener port")
        assertTrue(scratchPort < 32_768, "the kernel can give $scratchPort to another program first")
        val text = Files.readString(captured)
        for (secret in listOf(PROBE_HEADER_VALUE, PROBE_PROMPT_VALUE)) {
            assertFalse(text.contains(secret), "$secret crossed into the scratch config")
        }
        assertTrue(text.contains("control_port = $scratchPort"), text)
        assertFalse(text.contains("control_port = $liveControl"), text)
        assertFalse(text.contains("port = $liveHead"), text)
        assertTrue(text.contains("context_window = 200000"), text)
        assertTrue(text.contains("claude-demo--"), text)
        assertTrue(text.contains(SAMPLE_MODEL), text)
        assertEquals(sampleConfig(liveControl, liveHead), Files.readString(config))
    }

    @Test
    fun `the candidate environment carries only scratch home, state and config, never live secrets`(
        @TempDir root: Path,
    ) {
        val liveControl = TestPorts.reserve()
        val config = writeConfig(root, sampleConfig(liveControl, TestPorts.reserve()))
        val envOut = root.resolve("env.txt")
        val script = root.resolve("capture-env.sh")
        Files.writeString(script, "#!/bin/sh\nenv > '$envOut'\n")
        Files.setPosixFilePermissions(
            script,
            setOf(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE, PosixFilePermission.OWNER_EXECUTE),
        )
        var scratchRoot: Path? = null
        var expectedHome = ""
        var expectedConfig = ""
        var expectedState = ""
        val child = CanaryChild { scratch ->
            scratchRoot = scratch.root
            expectedHome = scratch.home.toString()
            expectedConfig = scratch.config.toString()
            expectedState = scratch.stateDir.toString()
            listOf(script.toString())
        }
        val env = envOf(
            config,
            mapOf(
                "HOME" to root.resolve("live-home").toString(),
                "SPLICE_STATE_DIR" to root.resolve("live-state").toString(),
                "SPLICE_SHARE_DIR" to root.resolve("live-share").toString(),
                "SPLICE_JAVA" to "/live/java",
                "CANARY_API_KEY" to PROBE_ENV_VALUE,
                "OPENAI_API_KEY" to KEY_MARKER,
                "SPLICE_TEST_SECRET" to PROBE_ENV_VALUE,
            ),
        )

        val ran = run(env, child)

        assertEquals(1, ran.code, ran.said)
        assertFalse(Files.exists(scratchRoot!!), "the scratch directory outlived the check")
        val text = Files.readString(envOut)
        for (secret in listOf(PROBE_ENV_VALUE, KEY_MARKER, "live-home", "live-state", "live-share", "/live/java")) {
            assertFalse(text.contains(secret), "$secret reached the candidate environment: $text")
        }
        assertTrue(text.contains("HOME=$expectedHome"), text)
        assertTrue(text.contains("SPLICE_CONFIG=$expectedConfig"), text)
        assertTrue(text.contains("SPLICE_STATE_DIR=$expectedState"), text)
        assertTrue(text.contains("SPLICE_HANDOVER=off"), text)
        assertTrue(text.contains("NO_COLOR=1"), text)
    }

    @Test
    fun `a candidate that exits before healthy fails with its bounded redacted output and clean scratch`(
        @TempDir root: Path,
    ) {
        val config = writeConfig(root, sampleConfig(TestPorts.reserve(), TestPorts.reserve()))
        var scratchRoot: Path? = null
        val output = "Authorization: Bearer $BEARER_MARKER\\napi_key=$KEY_MARKER\\n$SK_MARKER\\nboom\\n"
        val child = CanaryChild { scratch ->
            scratchRoot = scratch.root
            listOf("/bin/sh", "-c", "printf '$output' >&2; exit 7")
        }

        val ran = run(envOf(config), child)

        assertEquals(1, ran.code, ran.said)
        assertTrue(ran.said.contains("the test daemon exited with status 7 before becoming healthy"), ran.said)
        assertTrue(ran.said.contains("Bearer [redacted]"), ran.said)
        assertTrue(ran.said.contains("api_key=[redacted]"), ran.said)
        assertTrue(ran.said.contains("boom"), ran.said)
        for (secret in listOf(BEARER_MARKER, KEY_MARKER, SK_MARKER)) {
            assertFalse(ran.said.contains(secret), "$secret reached the failure message: ${ran.said}")
        }
        assertFalse(Files.exists(scratchRoot!!), "the scratch directory outlived the check")
    }

    @Test
    fun `a candidate that never answers health is stopped at the timeout and its scratch removed`(@TempDir root: Path) {
        val config = writeConfig(root, sampleConfig(TestPorts.reserve(), TestPorts.reserve()))
        val pidFile = root.resolve("child.pid")
        var scratchRoot: Path? = null
        val child = CanaryChild { scratch ->
            scratchRoot = scratch.root
            listOf("/bin/sh", "-c", "echo $$ > '$pidFile'; exec /bin/sleep 30")
        }

        val ran = run(envOf(config), child, timeoutMs = 1000L)

        assertEquals(1, ran.code, ran.said)
        assertTrue(ran.said.contains("did not answer /health"), ran.said)
        assertFalse(Files.exists(scratchRoot!!), "the scratch directory outlived the check")
        val pid = Files.readString(pidFile).trim().toLong()
        assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false), "the timed-out child kept running")
    }
}
