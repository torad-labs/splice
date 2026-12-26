// doctor: hermetic scenarios over a tmp install tree + fake PATH binaries. Assertions avoid the
// daemon section (a live local daemon must not flip a test) — daemon state can never be a FAIL,
// so the return value stays deterministic.
package splice.diagnostics.doctor

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.SHIM_VERSION
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

// Generous relative to OVERALL_BOUND_SECONDS (PROBE_SECONDS * 3): proves a hang is bounded at
// all, not a tight race against it.
private const val HANG_BOUND_SECONDS = 20.0
private const val NANOS_PER_SECOND = 1_000_000_000.0

// The install fixture is file-level, not a member: DoctorCommandTest sits at detekt's
// LargeClass ceiling, and the sibling classes below grade the same hermetic tree. One harness
// with one contract beats a mini-harness per class, and hoisting costs no call site.
private fun runDoctor(env: Map<String, String?>): Pair<Boolean, String> {
    val reader: (String) -> String? = { env[it] }
    val buffer = ByteArrayOutputStream()
    val original = System.out
    System.setOut(PrintStream(buffer, true, Charsets.UTF_8))
    return try {
        DoctorTestPorts.doctor().doctor(reader) to buffer.toString(Charsets.UTF_8)
    } finally {
        System.setOut(original)
    }
}

private fun fakeBinaries(dir: Path, vararg names: String) {
    names.forEach { name ->
        val script = dir.resolve(name)
        Files.writeString(script, "#!/bin/sh\necho fake-$name 1.0\n")
        script.toFile().setExecutable(true)
    }
}

private fun env(tmp: Path, bin: Path, share: Path, extra: Map<String, String?> = emptyMap()) = mapOf(
    "XDG_CONFIG_HOME" to tmp.resolve("config").toString(),
    "SPLICE_BIN_DIR" to bin.toString(),
    "SPLICE_SHARE_DIR" to share.toString(),
    "PATH" to bin.toString(),
) + extra

// Pin the daemon section to an empty temp state dir and a free (nothing-listening) control port
// so an ambient local daemon can never inject a split-brain FAIL or a real mgmt-key into a
// hermetic run — the port resolves via the fake env, StatePaths reads CLAUDEX_STATE_DIR.
private fun hermetic(tmp: Path, extra: Map<String, String?> = emptyMap()): Map<String, String?> = mapOf(
    "CLAUDEX_STATE_DIR" to Files.createDirectories(tmp.resolve("state")).toString(),
    "SPLICE_CONTROL_PORT" to TestPorts.reserve().toString(),
) + extra

class DoctorCommandTest {

    // DR-69 redo (codex replay): the exists() pre-gate read a denied config parent as Absent,
    // and doctor said "no topology yet — splice init" over a PRESENT operator config. Only
    // proven absence is first-run; indeterminate access is a Broken FAIL naming the path.
    @Test
    fun `an inaccessible config parent reports broken, never first-run`(@TempDir tmp: Path) {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val share = Files.createDirectories(tmp.resolve("share"))
        val configDir = Files.createDirectories(tmp.resolve("config").resolve("splice"))
        Files.writeString(configDir.resolve("splice.toml"), starterToml)
        Files.setPosixFilePermissions(configDir, PosixFilePermissions.fromString("---------"))
        val output = try {
            runDoctor(env(tmp, bin, share, hermetic(tmp))).second
        } finally {
            Files.setPosixFilePermissions(configDir, PosixFilePermissions.fromString("rwx------"))
        }
        assertTrue(output.contains("does not parse"), output)
        assertFalse(output.contains("no topology yet"), output)
    }

    private val starterToml = """
        [daemon]
        control_port = 4499

        [providers.openrouter]
        dialect = "openai-chat"
        base_url = "https://openrouter.example/api/v1"
        auth = { kind = "api-key", env = "OPENROUTER_API_KEY" }

        [[providers.openrouter.models]]
        id = "m"
        context_window = 200000

        [heads.openrouter]
        provider = "openrouter"
        port = 4501
        discovery_prefix = "claude-openrouter--"
        pinned_model = "m"

        [heads.openrouter.claude]
        command = "claude-openrouter"
    """.trimIndent()

    // Same starter, but the api-key provider omits an explicit `env` — auth resolves through the
    // derived <KEY>_API_KEY default (head key `openrouter` → OPENROUTER_API_KEY).
    private val starterTomlDerivedEnv = starterToml.replace(
        """auth = { kind = "api-key", env = "OPENROUTER_API_KEY" }""",
        """auth = { kind = "api-key" }""",
    )

    // JW-13: a second head copy-pasted onto the same port (4501) — the most likely TOML mistake.
    private val starterTomlDupPort = starterToml + "\n" + """
        [heads.openrouter2]
        provider = "openrouter"
        port = 4501
        discovery_prefix = "claude-openrouter2--"
        pinned_model = "m"

        [heads.openrouter2.claude]
        command = "claude-openrouter2"
    """.trimIndent()

    // A client-auth head holds NO splice credential by design (campaign claude-head). Falling
    // through to the api-key branch made doctor FAIL a working head and offer
    // `export CLAUDE-MAX_API_KEY=…` as the fix — a name `export` cannot even accept.
    private val clientAuthToml = """
        [daemon]
        control_port = 4499

        [providers.anthropic]
        dialect = "anthropic-passthrough"
        base_url = "https://api.anthropic.com"
        auth = { kind = "client" }

        [[providers.anthropic.models]]
        id = "claude-fable-5"
        context_window = 200000

        [heads.claude-splice]
        provider = "anthropic"
        port = 4599
        discovery_prefix = "claude-splice--"
        pinned_model = "claude-fable-5"

        [heads.claude-splice.claude]
        command = "claude-splice"
    """.trimIndent()

    @Test
    fun `a client-auth head reads as configured, never as a missing api key`(@TempDir tmp: Path) {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val share = Files.createDirectories(tmp.resolve("share"))
        val configDir = Files.createDirectories(tmp.resolve("config").resolve("splice"))
        Files.writeString(configDir.resolve("splice.toml"), clientAuthToml)
        val shim = share.resolve("splice-launch")
        Files.writeString(shim, "#!/usr/bin/env node\nconst SPLICE_SHIM_VERSION = \"$SHIM_VERSION\";\n")
        shim.toFile().setExecutable(true)
        fakeBinaries(bin, "claude", "node", "curl", "bash")
        Files.createSymbolicLink(bin.resolve("claude-splice"), shim)
        Files.createSymbolicLink(bin.resolve("splice"), shim)

        // no credential env at all — the caller supplies it per request, not the environment
        val (ok, out) = runDoctor(env(tmp, bin, share, hermetic(tmp, emptyMap())))
        assertTrue(ok, "a client-auth head must not fail doctor:\n$out")
        assertTrue(out.contains("client-native"), out)
        assertFalse(out.contains("CLAUDE-MAX_API_KEY"), "never offer an illegal env var name:\n$out")
        assertFalse(out.contains("export CLAUDE"), out)
    }

    @Test
    fun `an api-key head with no explicit env resolves the derived KEY_API_KEY`(@TempDir tmp: Path) {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val share = Files.createDirectories(tmp.resolve("share"))
        val configDir = Files.createDirectories(tmp.resolve("config").resolve("splice"))
        Files.writeString(configDir.resolve("splice.toml"), starterTomlDerivedEnv)
        val shim = share.resolve("splice-launch")
        Files.writeString(shim, "#!/usr/bin/env node\nconst SPLICE_SHIM_VERSION = \"$SHIM_VERSION\";\n")
        shim.toFile().setExecutable(true)
        fakeBinaries(bin, "claude", "node", "curl", "bash")
        Files.createSymbolicLink(bin.resolve("claude-openrouter"), shim)
        Files.createSymbolicLink(bin.resolve("splice"), shim)

        val (ok, out) = runDoctor(env(tmp, bin, share, hermetic(tmp, mapOf("OPENROUTER_API_KEY" to "k"))))
        assertTrue(ok, "expected the derived OPENROUTER_API_KEY to satisfy auth:\n$out")
        assertTrue(out.contains("OPENROUTER_API_KEY is set"), out)
    }

    @Test
    fun `a complete install with auth passes`(@TempDir tmp: Path) {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val share = Files.createDirectories(tmp.resolve("share"))
        val configDir = Files.createDirectories(tmp.resolve("config").resolve("splice"))
        Files.writeString(configDir.resolve("splice.toml"), starterToml)
        val shim = share.resolve("splice-launch")
        Files.writeString(shim, "#!/usr/bin/env node\nconst SPLICE_SHIM_VERSION = \"$SHIM_VERSION\";\n")
        shim.toFile().setExecutable(true)
        fakeBinaries(bin, "claude", "node", "curl", "bash")
        Files.createSymbolicLink(bin.resolve("claude-openrouter"), shim)
        Files.createSymbolicLink(bin.resolve("splice"), shim)

        val (ok, out) = runDoctor(env(tmp, bin, share, hermetic(tmp, mapOf("OPENROUTER_API_KEY" to "k"))))
        assertTrue(ok, "expected no failures:\n$out")
        assertTrue(out.contains("OPENROUTER_API_KEY is set"), out)
        assertTrue(out.contains("1 provider(s): openrouter"), out)
        assertFalse(out.contains("→ claude-openrouter"), "a head is not shown:\n$out")
    }

    @Test
    fun `an absent mgmt-key with the daemon stopped is an INFO, never a failure`(@TempDir tmp: Path) {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val share = Files.createDirectories(tmp.resolve("share"))
        val configDir = Files.createDirectories(tmp.resolve("config").resolve("splice"))
        Files.writeString(configDir.resolve("splice.toml"), starterToml)
        val shim = share.resolve("splice-launch")
        Files.writeString(shim, "#!/usr/bin/env node\nconst SPLICE_SHIM_VERSION = \"$SHIM_VERSION\";\n")
        shim.toFile().setExecutable(true)
        fakeBinaries(bin, "claude", "node", "curl", "bash")
        Files.createSymbolicLink(bin.resolve("claude-openrouter"), shim)
        Files.createSymbolicLink(bin.resolve("splice"), shim)

        // Empty state dir (hermetic) → no mgmt-key file; free control port → daemon reads as stopped.
        val (ok, out) = runDoctor(env(tmp, bin, share, hermetic(tmp, mapOf("OPENROUTER_API_KEY" to "k"))))
        assertTrue(ok, "a stopped daemon with no minted key must not fail doctor:\n$out")
        assertTrue(out.contains("minted on first launch"), out)
        assertFalse(out.contains("admin endpoints will 401"), out)
    }

    @Test
    fun `a readable zero-head topology offers setup without a false ready verdict`(@TempDir tmp: Path) {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val share = Files.createDirectories(tmp.resolve("share"))
        val configDir = Files.createDirectories(tmp.resolve("config/splice"))
        Files.writeString(configDir.resolve("splice.toml"), "[daemon]\ncontrol_port = 4499\n")

        val (_, out) = runDoctor(env(tmp, bin, share, hermetic(tmp)))
        assertTrue(out.contains("not set up yet"), out)
        assertTrue(out.contains("splice setup"), out)
        assertFalse(out.contains("0 of 0 head(s) ready"), out)
        assertFalse(out.contains("0 head(s):"), out)
    }

    @Test
    fun `a fresh machine names every fix`(@TempDir tmp: Path) {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val share = Files.createDirectories(tmp.resolve("share"))

        val (ok, out) = runDoctor(env(tmp, bin, share))
        assertFalse(ok)
        assertTrue(out.contains("no topology yet"), out)
        assertTrue(out.contains("splice init"), out)
        assertTrue(out.contains("splice's launcher is missing"), out)
        assertTrue(out.contains("splice install --all"), out) // the 'splice' wrapper itself
        assertTrue(out.contains("install bash with your package manager"), out)
    }

    /** Nov 30, 2026: rewritten from a foreign file at a head's launcher (`claude-openrouter`), a command doctor no
     *  longer checks; the one command it links is `splice`, and a foreign file there still gets the fix. */
    @Test
    fun `a foreign non-symlink wrapper file gets a move-aside fix`(@TempDir tmp: Path) {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val share = Files.createDirectories(tmp.resolve("share"))
        val configDir = Files.createDirectories(tmp.resolve("config").resolve("splice"))
        Files.writeString(configDir.resolve("splice.toml"), starterToml)
        val shim = share.resolve("splice-launch")
        Files.writeString(shim, "#!/usr/bin/env node\nconst SPLICE_SHIM_VERSION = \"$SHIM_VERSION\";\n")
        shim.toFile().setExecutable(true)
        fakeBinaries(bin, "claude", "node", "curl", "bash")
        Files.writeString(bin.resolve("splice"), "#!/bin/sh\necho foreign\n")
        bin.resolve("splice").toFile().setExecutable(true)

        val (_, out) = runDoctor(env(tmp, bin, share, mapOf("OPENROUTER_API_KEY" to "k")))
        assertTrue(out.contains("not a splice-managed symlink"), out)
        assertTrue(out.contains("move the foreign file aside, then: splice install --all"), out)
    }

    @Test
    fun `NO_COLOR in doctor's own environment reaches the report`(@TempDir tmp: Path) {
        // The palette used to resolve from System::getenv while every check read the env handed to
        // doctor(), so NO_COLOR set in that env changed nothing and no test could prove otherwise.
        // The control arm is what makes this one able to fail: a doctor that never coloured
        // anything would pass the first assertion for free.
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val share = Files.createDirectories(tmp.resolve("share"))
        val coloured = env(tmp, bin, share, mapOf("TERM" to "xterm-256color"))
        val (_, plain) = runDoctor(coloured + ("NO_COLOR" to ""))
        val (_, painted) = runDoctor(coloured)
        assertFalse(plain.contains(ESC), "an SGR sequence reached a NO_COLOR report:\n$plain")
        assertTrue(painted.contains(ESC), "the control run carried no colour, so the arm above proves nothing")
    }

    @Test
    fun `a probe that blocks on its inherited stdin cannot hang doctor`(@TempDir tmp: Path) {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val share = Files.createDirectories(tmp.resolve("share"))
        // `cat` with a never-closed, never-written stdin pipe blocks forever — exactly the
        // inherited-stdin hang the restructured capturedVersion()/probe pool must survive.
        Files.writeString(bin.resolve("claude"), "#!/bin/sh\ncat\n")
        bin.resolve("claude").toFile().setExecutable(true)
        fakeBinaries(bin, "node", "curl", "bash")

        val start = System.nanoTime()
        val (_, out) = runDoctor(env(tmp, bin, share))
        val elapsedSeconds = (System.nanoTime() - start) / NANOS_PER_SECOND

        assertTrue(elapsedSeconds < HANG_BOUND_SECONDS, "doctor took ${elapsedSeconds}s, expected a bound:\n$out")
        assertTrue(out.contains("probe timed out"), out)
    }

    @Test
    fun `a broken topology reports the parse error with a fix`(@TempDir tmp: Path) {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val share = Files.createDirectories(tmp.resolve("share"))
        val configDir = Files.createDirectories(tmp.resolve("config").resolve("splice"))
        Files.writeString(configDir.resolve("splice.toml"), "[daemon\ncontrol_port = nope")

        val (ok, out) = runDoctor(env(tmp, bin, share))
        assertFalse(ok)
        assertTrue(out.contains("does not parse"), out)
    }

    @Test
    fun `a missing api key is the failure and the fix names splice key set`(@TempDir tmp: Path) {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val share = Files.createDirectories(tmp.resolve("share"))
        val configDir = Files.createDirectories(tmp.resolve("config").resolve("splice"))
        Files.writeString(configDir.resolve("splice.toml"), starterToml)
        val shim = share.resolve("splice-launch")
        Files.writeString(shim, "#!/usr/bin/env node\nconst SPLICE_SHIM_VERSION = \"$SHIM_VERSION\";\n")
        shim.toFile().setExecutable(true)
        fakeBinaries(bin, "claude", "node", "curl", "bash")
        Files.createSymbolicLink(bin.resolve("claude-openrouter"), shim)
        Files.createSymbolicLink(bin.resolve("splice"), shim)

        val (ok, out) = runDoctor(env(tmp, bin, share))
        assertFalse(ok)
        assertTrue(out.contains("OPENROUTER_API_KEY is not set"), out)
        assertTrue(out.contains("splice key set OPENROUTER_API_KEY"), out)
    }

    /** Nov 30, 2026: rewritten from "2 of 3 head(s) FAILED to start", a head row doctor no longer draws. What a
     *  failed start costs a person now is a provider the gateway cannot serve, said with the daemon's reason. */
    @Test
    fun `a provider the gateway could not start is a warning, never everything-checks-out`(@TempDir tmp: Path) {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val share = Files.createDirectories(tmp.resolve("share"))
        val configDir = Files.createDirectories(tmp.resolve("config").resolve("splice"))
        Files.writeString(configDir.resolve("splice.toml"), starterToml)
        val shim = share.resolve("splice-launch")
        Files.writeString(shim, "#!/usr/bin/env node\nconst SPLICE_SHIM_VERSION = \"$SHIM_VERSION\";\n")
        shim.toFile().setExecutable(true)
        fakeBinaries(bin, "claude", "node", "curl", "bash")
        Files.createSymbolicLink(bin.resolve("claude-openrouter"), shim)
        Files.createSymbolicLink(bin.resolve("splice"), shim)

        // A live daemon whose gateway could not build the one provider splice.toml declares.
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val healthJson =
            """{"ok":true,"version":"${splice.core.GATEWAY_VERSION}","heads":0,"readyHeads":0,"failedHeads":0}"""
        val gatewayJson = """{"providers":[],"unbuilt_providers":[{"key":"openrouter","reason":"no models listed"}]}"""
        for ((route, json) in listOf("/health" to healthJson, "/api/gateway" to gatewayJson)) {
            server.createContext(route) { ex ->
                val bytes = json.toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
        }
        server.start()
        try {
            // state dir carries a mgmt-key so the running-daemon key check stays green and /api/gateway is read.
            val state = Files.createDirectories(tmp.resolve("state"))
            Files.writeString(state.resolve("mgmt-key"), "k\n")
            val envMap = env(
                tmp,
                bin,
                share,
                mapOf(
                    "OPENROUTER_API_KEY" to "k",
                    "CLAUDEX_STATE_DIR" to state.toString(),
                    "SPLICE_CONTROL_PORT" to server.address.port.toString(),
                ),
            )
            val (_, out) = runDoctor(envMap)
            assertTrue(out.contains("! provider openrouter") && out.contains("not running: no models listed"), out)
            assertTrue(out.contains("! gateway") && out.contains("serves no provider"), out)
            assertTrue(!out.contains("Everything checks out"), out)
            assertFalse(out.contains("head(s)"), out)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `an edited splice_toml shows a stale-topology WARN with the restart fix`(@TempDir tmp: Path) {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val share = Files.createDirectories(tmp.resolve("share"))
        val configDir = Files.createDirectories(tmp.resolve("config").resolve("splice"))
        Files.writeString(configDir.resolve("splice.toml"), starterToml)
        val shim = share.resolve("splice-launch")
        Files.writeString(shim, "#!/usr/bin/env node\nconst SPLICE_SHIM_VERSION = \"$SHIM_VERSION\";\n")
        shim.toFile().setExecutable(true)
        fakeBinaries(bin, "claude", "node", "curl", "bash")
        Files.createSymbolicLink(bin.resolve("claude-openrouter"), shim)
        Files.createSymbolicLink(bin.resolve("splice"), shim)

        // A healthy daemon whose booted digest does NOT match the file on disk (the operator
        // edited splice.toml after boot). Pre-fix: no consumer ever compared them.
        val server = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress("127.0.0.1", 0), 0)
        val healthJson =
            """{"ok":true,"version":"${splice.core.GATEWAY_VERSION}","heads":1,"readyHeads":1,""" +
                """"failedHeads":0,"topologyDigest":"digest-of-what-it-booted-with","topologyStale":true}"""
        server.createContext("/health") { ex ->
            val bytes = healthJson.toByteArray()
            ex.sendResponseHeaders(200, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        try {
            val state = Files.createDirectories(tmp.resolve("state"))
            Files.writeString(state.resolve("mgmt-key"), "k\n")
            val (ok, out) = runDoctor(
                env(
                    tmp,
                    bin,
                    share,
                    mapOf(
                        "OPENROUTER_API_KEY" to "k",
                        "CLAUDEX_STATE_DIR" to state.toString(),
                        "SPLICE_CONTROL_PORT" to server.address.port.toString(),
                    ),
                ),
            )
            assertTrue(ok, "a stale topology is a WARN, not a failure:\n$out")
            assertTrue(out.contains("running topology is stale"), out)
            assertTrue(out.contains("splice restart"), out)
            assertTrue(!out.contains("Everything checks out"), out)
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `doctor names the logs path in the logs dir, not the state dir`(@TempDir tmp: Path) {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val share = Files.createDirectories(tmp.resolve("share"))
        fakeBinaries(bin, "claude", "node", "curl", "bash")
        val (_, out) = runDoctor(env(tmp, bin, share, hermetic(tmp)))
        // the row must point at <root>/logs/daemon.log and mention the verb — NOT the state dir
        assertTrue(out.contains("logs/daemon.log"), out)
        assertTrue(out.contains("splice logs"), out)
    }

    @Test
    fun `two heads on one port is a config FAIL naming both`(@TempDir tmp: Path) {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val share = Files.createDirectories(tmp.resolve("share"))
        val configDir = Files.createDirectories(tmp.resolve("config").resolve("splice"))
        Files.writeString(configDir.resolve("splice.toml"), starterTomlDupPort)
        fakeBinaries(bin, "claude", "node", "curl", "bash")
        val (ok, out) = runDoctor(env(tmp, bin, share, hermetic(tmp, mapOf("OPENROUTER_API_KEY" to "k"))))
        assertTrue(!ok, "a duplicate port must be a doctor FAILURE:\n$out")
        assertTrue(out.contains("heads.openrouter2 is off"), out)
        assertTrue(out.contains("port 4501 is shared by openrouter, openrouter2"), out)
        assertTrue(out.contains("give each its own port"), out)
    }
}

// JW-17 (retired wall jw_17_state_dir_writable): doctor probes the dirs it will later write,
// and an install it cannot write to is a FAILURE with a chmod fix — never a green run that
// prints a path nobody can use. Two dirs, two arms: StatePaths puts logs BESIDE state, so a
// state-dir-only probe blesses an install whose daemon.log can never be written.
class DoctorWritableDirsTest {

    @Test
    fun `an unwritable state dir is a FAIL with a chmod fix, and the probe is cleaned up`(@TempDir tmp: Path) {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val share = Files.createDirectories(tmp.resolve("share"))
        fakeBinaries(bin, "claude", "node", "curl", "bash")
        val state = Files.createDirectories(tmp.resolve("state"))
        // 0500: readable + executable, NOT writable. Skip if the test user is root (chmod is
        // advisory for uid 0).
        org.junit.jupiter.api.Assumptions.assumeFalse(System.getProperty("user.name") == "root")
        Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("r-x------"))
        try {
            val env = mapOf(
                "XDG_CONFIG_HOME" to tmp.resolve("config").toString(),
                "SPLICE_BIN_DIR" to bin.toString(),
                "SPLICE_SHARE_DIR" to share.toString(),
                "PATH" to bin.toString(),
                "CLAUDEX_STATE_DIR" to state.toString(),
                "SPLICE_CONTROL_PORT" to TestPorts.reserve().toString(),
                "OPENROUTER_API_KEY" to "k",
            )
            val (ok, out) = runDoctor(env)
            assertTrue(!ok, "an unwritable state dir must be a doctor FAILURE:\n$out")
            assertTrue(out.contains("state dir") && out.contains("not writable"), out)
            assertTrue(out.contains("chmod u+rwx"), out)
            // non-mutating in spirit: no probe file survives
            val noProbe = Files.list(state).use { s ->
                s.noneMatch { it.fileName.toString().contains("probe") }
            }
            assertTrue(noProbe, "probe leaked")
        } finally {
            Files.setPosixFilePermissions(state, PosixFilePermissions.fromString("rwx------"))
        }
    }

    // JW-17's second dir, and the reason the wall pinned two probes rather than one: daemon.log
    // lives in the SIBLING logs dir, so a state-dir-only probe blesses an install whose logs can
    // never be written. The arm above proves the state dir is probed; this one proves the logs dir
    // is too, and that it fails the run rather than printing a path nobody can write to.
    @Test
    fun `an unwritable logs dir is a FAIL of its own`(@TempDir tmp: Path) {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val share = Files.createDirectories(tmp.resolve("share"))
        fakeBinaries(bin, "claude", "node", "curl", "bash")
        org.junit.jupiter.api.Assumptions.assumeFalse(System.getProperty("user.name") == "root")
        // StatePaths puts the logs dir beside the state dir, so <root>/state and <root>/logs.
        val state = Files.createDirectories(tmp.resolve("state"))
        val logs = Files.createDirectories(tmp.resolve("logs"))
        Files.setPosixFilePermissions(logs, PosixFilePermissions.fromString("r-x------"))
        try {
            val envMap = env(
                tmp,
                bin,
                share,
                mapOf(
                    "CLAUDEX_STATE_DIR" to state.toString(),
                    "SPLICE_CONTROL_PORT" to TestPorts.reserve().toString(),
                    "OPENROUTER_API_KEY" to "k",
                ),
            )
            val (ok, out) = runDoctor(envMap)
            assertTrue(!ok, "an unwritable logs dir must be a doctor FAILURE:\n$out")
            assertTrue(out.contains("logs dir") && out.contains("not writable"), out)
            assertTrue(out.contains("chmod u+rwx"), out)
            val noProbe = Files.list(logs).use { s -> s.noneMatch { it.fileName.toString().contains("probe") } }
            assertTrue(noProbe, "probe leaked into the logs dir")
        } finally {
            Files.setPosixFilePermissions(logs, PosixFilePermissions.fromString("rwx------"))
        }
    }

    // 2026-10-04: the probe made a missing dir "as the daemon would", then deleted its own file, so a
    // doctor run on a home with no state root left exactly the empty state dir that took over the
    // operator's root at a restart. Doctor answers writability and creates nothing.
    @Test
    fun `a missing state root is answered writable and doctor leaves it missing`(@TempDir tmp: Path) {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val share = Files.createDirectories(tmp.resolve("share"))
        fakeBinaries(bin, "claude", "node", "curl", "bash")
        val home = Files.createDirectories(tmp.resolve("home"))
        val root = home.resolve("splice-root")
        val extra = mapOf(
            "CLAUDEX_STATE_DIR" to root.resolve("state").toString(),
            "SPLICE_CONTROL_PORT" to TestPorts.reserve().toString(),
            "OPENROUTER_API_KEY" to "k",
        )

        val (_, out) = runDoctor(env(tmp, bin, share, extra))

        assertFalse(Files.exists(root.resolve("state")), "doctor created the state dir:\n$out")
        assertFalse(Files.exists(root.resolve("logs")), "doctor created the logs dir:\n$out")
        assertTrue(Files.list(home).use { it.toList() }.isEmpty(), "doctor left something in the home:\n$out")
        assertTrue(out.contains("state dir") && out.contains("creates it on its first start"), out)
    }
}

// DR-92 (codex adjudication under the DR-65 law): splice.toml legally carries credential-like
// values (extra_headers Authorization on non-client topologies), and ktoml/kotlinx parse
// failures can quote the offending value — doctor rendered e.message verbatim into its table.
// Sibling class (the main class sits at detekt's LargeClass ceiling), on the file-level fixture.
class DoctorTopologyLeakTest {

    // The sentinel IS the value the parser trips on (an invalid Dialect), so a verbatim
    // e.message render must leak it — red on the raw-message shape, green through render().
    @Test
    fun `a broken topology's parse text never quotes config bytes`(@TempDir tmp: Path) {
        val configDir = Files.createDirectories(tmp.resolve("config").resolve("splice"))
        Files.writeString(
            configDir.resolve("splice.toml"),
            """
            [daemon]
            control_port = 4499

            [providers.p]
            dialect = "Bearer sk-SENT-99"
            base_url = "https://x.example"
            auth = { kind = "api-key", env = "K" }

            [[providers.p.models]]
            id = "m"
            context_window = 1000

            [heads.h]
            provider = "p"
            port = 3111
            """.trimIndent(),
        )
        val (_, output) = runDoctor(
            mapOf(
                "XDG_CONFIG_HOME" to tmp.resolve("config").toString(),
                "SPLICE_BIN_DIR" to Files.createDirectories(tmp.resolve("bin")).toString(),
                "SPLICE_SHARE_DIR" to Files.createDirectories(tmp.resolve("share")).toString(),
                "PATH" to tmp.resolve("bin").toString(),
                "CLAUDEX_STATE_DIR" to Files.createDirectories(tmp.resolve("state")).toString(),
                "SPLICE_CONTROL_PORT" to TestPorts.reserve().toString(),
            ),
        )
        assertTrue(output.contains("providers.p is off (line 5)"), output)
        assertFalse(output.contains("not set up yet"), output)
        assertFalse(output.contains("sk-SENT-99"), "the reason must not quote config bytes: $output")
    }
}

/** The report's `claude_code.version` is the claude the doctor's own PATH resolves, the same one the
 *  prerequisites row probes. It ran the bare name on the JVM's PATH instead, and a missing binary's
 *  failure to start read "present (version probe failed: ...)" (CI run 36184525303). */
class DoctorClaudeVersionTest {
    @Test
    fun `the report's claude version is the claude on the doctor's PATH`(@TempDir tmp: Path) {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        Files.writeString(bin.resolve("claude"), "#!/bin/sh\necho '9.9.9 (Claude Code)'\n")
        bin.resolve("claude").toFile().setExecutable(true)
        assertEquals("9.9.9 (Claude Code)", claudeVersionIn(tmp, bin))
    }

    @Test
    fun `a claude missing from the doctor's PATH reads not found, never present`(@TempDir tmp: Path) {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        assertEquals("not found on PATH", claudeVersionIn(tmp, bin))
    }

    private fun claudeVersionIn(tmp: Path, bin: Path): String {
        val env = hermetic(tmp, env(tmp, bin, Files.createDirectories(tmp.resolve("share"))))
        val report = Json.parseToJsonElement(DoctorTestPorts.doctor().reportJson(EnvReader { env[it] })).jsonObject
        return report.getValue("claude_code").jsonObject.getValue("version").jsonPrimitive.content
    }
}

/** The escape byte every SGR sequence opens with. */
private const val ESC = "\u001B"
