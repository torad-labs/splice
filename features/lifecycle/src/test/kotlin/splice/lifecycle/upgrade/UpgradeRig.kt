// The fixture `splice upgrade`'s tests share: a fake share dir, a file:// release, and the processes the upgrade
// shells out to (gh, systemctl, java), so each test file states only what it proves.
package splice.lifecycle.upgrade

import org.junit.jupiter.api.Assertions.assertTrue
import splice.core.GATEWAY_VERSION
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest

internal const val STOCK = "#!/bin/sh\necho stock\n"
internal const val PATCHED = "#!/bin/sh\necho patched\n"
internal const val NEWER = "#!/bin/sh\necho newer\n"

// A flat install has no `current` pointer, so upgrade records it under the running binary's version
// (UpgradeLayout.installedVersion). Spelled as a literal, this file went red at the 0.4.0 bump.
internal const val INSTALLED = GATEWAY_VERSION

internal abstract class UpgradeRig {

    protected val calls = mutableListOf<List<String>>()
    protected var unitRestarts = 0
    protected var verbRestarts = 0

    // Each line through println, so `captured` reads the verb's output off System.out as before.
    protected val out = TerminalOutput(::println)
    protected var duringWait: () -> Unit = {}
    protected var inflightAnswers = ArrayDeque<InflightRead>()
    protected var inflightAfter: InflightRead = InflightRead.NoDaemon
    protected var reportedVersion = "9.9.9"
    protected var unitActive = true

    protected var beforeRed = false
    protected var afterRed = false
    protected var beforeReady = true
    protected var afterReady = true
    protected var offlineVersion: String? = null
    protected var confirm: UpgradeConfirm? = null
    protected var draftCheck: ((Path) -> UpgradeExit)? = null
    protected var noReport = false

    /** The activated release's whole health report, instead of the one [afterRed] picks. */
    protected var doctorAfter: String? = null

    /** How long the daemon wait may spend on an in-flight count before it gives up. */
    protected var maxWaitMs = 60_000L

    /** What /health reports after a restart: the release `current` points at, unless a test pins it. */
    protected var servingBuild: String? = null
    protected var fixedServingPid: Long? = null
    protected var servingVersion: ((Path) -> String?)? = null

    /** The `gh` CLI as the upgrade sees it: [auth] is `gh auth status`'s exit (127 = gh not installed),
     *  [verify] `gh attestation verify`'s. */
    internal class FakeGh(private val auth: Int = 0, private val verify: Int = 0) {
        fun exit(cmd: List<String>) = UpgradeExit(if (cmd[1] == "auth") auth else verify, "")
    }

    /** [unitJar] is what the fake user unit's ExecStart names; null = no unit supervises this install. */
    protected fun process(gh: FakeGh = FakeGh(), unitJar: Path? = null) = UpgradeProcess { cmd, _ ->
        calls += cmd
        when (cmd[0]) {
            "gh" -> gh.exit(cmd)
            "diff" -> diff(Path.of(cmd[cmd.size - 2]), Path.of(cmd.last()))
            "systemctl" -> systemctl(cmd, unitJar)
            "env" -> if (cmd.last() == "check-config") {
                checkNotNull(draftCheck)(Path.of(cmd[1].substringAfter("=")))
            } else {
                checkBoot(cmd)
            }
            else -> java(cmd)
        }
    }

    private fun diff(from: Path, to: Path): UpgradeExit {
        // As diff itself does, whatever the bytes: a launcher someone edited need not be UTF-8.
        val (gone, added) = listOf(from, to).map { String(Files.readAllBytes(it)).lines() }
        val body = (gone - added.toSet()).map { "-$it" } + (added - gone.toSet()).map { "+$it" }
        return UpgradeExit(if (body.isEmpty()) 0 else 1, (listOf("--- $from", "+++ $to") + body).joinToString("\n"))
    }

    /** Whether the candidate's `check-boot` writes the class archive it is asked for: the path of the jar it ran from,
     *  which Java 21 requires to stay. */
    protected var recordsArchive = false

    private fun checkBoot(cmd: List<String>): UpgradeExit {
        val asked = cmd.single { it.startsWith("SPLICE_BOOT_ARCHIVE=") }.substringAfter("=")
        if (recordsArchive) Files.writeString(Path.of(asked), cmd[cmd.indexOf("-jar") + 1])
        return UpgradeExit(0, "")
    }

    private fun unitState(unitJar: Path?) = if (unitJar != null && unitActive) "active\n" else "inactive\n"

    protected fun systemctl(cmd: List<String>, unitJar: Path?): UpgradeExit = when (cmd[2]) {
        "show" -> UpgradeExit(0, unitJar?.let { "java -jar $it daemon" } ?: "")
        "is-active" -> UpgradeExit(0, unitState(unitJar))
        "restart", "kill" -> UpgradeExit(0, "").also { unitRestarts++ }
        else -> error("unexpected systemctl verb: $cmd")
    }

    /** What the candidate's `check-config` answers: 0 for a splice.toml it boots on, 3 with the findings it refuses. */
    protected var configCheck = UpgradeExit(0, "")

    /** What the candidate's `check-config` answers once its fix session (`check-config --fix`) has run; null leaves it. */
    protected var fixLeaves: UpgradeExit? = null

    /** Whether a person is at the terminal the upgrade runs on, who can answer the release's fix session. */
    protected var atTerminal = false

    protected fun java(cmd: List<String>) = when {
        cmd.last() == "check-config" -> configCheck
        cmd.takeLast(2) == listOf("check-config", "--fix") -> {
            fixLeaves?.let { configCheck = it }
            UpgradeExit(0, "")
        }
        cmd.last() == "version" -> UpgradeExit(0, "splice ${versionOf(Path.of(cmd[cmd.indexOf("-jar") + 1]))}\n")
        cmd.contains("doctor") -> doctor(cmd)

        else -> UpgradeExit(0, "")
    }

    private fun doctor(cmd: List<String>): UpgradeExit {
        if (noReport) return UpgradeExit(2, "no doctor")
        val live = Path.of(cmd[cmd.indexOf("-jar") + 1]).parent.fileName.toString() == "share"
        doctorAfter?.takeIf { live }?.let { return UpgradeExit(1, it) }
        val red = if (live) afterRed else beforeRed
        val row = """{"id":"installation/PATH","status":"fail","detail":"behind","fix":"edit PATH"}"""
        return UpgradeExit(if (red) 1 else 0, """{"checks":[${if (red) row else ""}]}""")
    }

    private fun versionOf(jar: Path): String =
        if (Files.isRegularFile(jar) && Files.readAllBytes(jar).contentEquals("old-jar".encodeToByteArray())) {
            INSTALLED
        } else {
            reportedVersion
        }

    protected fun env(home: Path, base: String) = EnvReader { name ->
        when (name) {
            "SPLICE_SHARE_DIR" -> home.resolve("share").toString()
            "SPLICE_BIN_DIR" -> home.resolve("bin").toString()
            "SPLICE_RELEASE_BASE_URL" -> base
            "HOME" -> home.toString()
            else -> null
        }
    }

    protected fun command(
        home: Path,
        base: String,
        fetch: UpgradeFetch = JdkUpgradeFetch(),
        gh: FakeGh = FakeGh(),
        supervised: Boolean = false,
    ): UpgradeCommand {
        val env = env(home, base)
        val unitJar = home.resolve("share/splice.jar").takeIf { supervised }
        val daemon = UpgradeDaemon(
            out,
            process(unitJar = unitJar),
            {
                duringWait()
                inflightAnswers.removeFirstOrNull() ?: inflightAfter
            },
            restartVerb = {
                verbRestarts++
                true
            },
            status = DaemonStatusRead(
                health = {
                    val pid = fixedServingPid ?: (1L + unitRestarts + verbRestarts)
                    val slot = home.resolve("share/releases/current")
                    val version = if (Files.isSymbolicLink(slot)) {
                        servingVersion?.invoke(home) ?: link(home, "current")
                    } else {
                        INSTALLED
                    }
                    val ready = if (unitRestarts + verbRestarts == 0) beforeReady else afterReady
                    DaemonHealth(version, ready, pid).takeUnless { version == offlineVersion }
                },
                servingBuild = { servingBuild },
            ),
            pacing = UpgradePacing(pollMs = 1, maxWaitMs = maxWaitMs, confirmPollMs = 1),
            userUnit = "splice.service",
        )
        return UpgradeCommand(
            output = out,
            env = env,
            java = "java",
            release = UpgradeRelease(
                out,
                fetch,
                process(gh),
                "java",
                ask = confirm ?: if (atTerminal) UpgradeConfirm { _, default -> default } else null,
            ),
            wrapper = UpgradeWrapper(out, process()),
            daemon = daemon,
            layout = UpgradeLayout(env),
        )
    }

    protected fun sha(bytes: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /** A flat install as install.sh wrote it before 0.4.0, plus config and a credential elsewhere. */
    protected fun flatInstall(home: Path, shim: String = STOCK): Map<Path, ByteArray> {
        val share = Files.createDirectories(home.resolve("share"))
        Files.writeString(share.resolve("splice.jar"), "old-jar")
        Files.writeString(share.resolve("splice-launch"), shim)
        val config = Files.createDirectories(home.resolve(".config/splice"))
        Files.writeString(config.resolve("splice.toml"), "[daemon]\ncontrol_port = 1\n")
        Files.writeString(config.resolve("codex.json"), "{\"token\":\"secret\"}")
        return listOf(config.resolve("splice.toml"), config.resolve("codex.json"))
            .associateWith { Files.readAllBytes(it) }
    }

    /** install.sh 0.4.0 keeps a pristine copy of the installed release's shim. */
    protected fun pristine(home: Path, shim: String = STOCK) {
        val dir = Files.createDirectories(home.resolve("share/releases/$INSTALLED"))
        Files.writeString(dir.resolve("splice-launch"), shim)
    }

    /** A release directory served over file://; [sums] overrides the published checksums. */
    protected fun release(home: Path, shim: String = NEWER, sums: Map<String, ByteArray>? = null): String {
        val dir = Files.createDirectories(home.resolve("release"))
        val assets = mapOf("splice.jar" to "new-jar".toByteArray(), "splice-launch" to shim.toByteArray())
        assets.forEach { (name, bytes) -> Files.write(dir.resolve(name), bytes) }
        val lines = (sums ?: assets).entries.joinToString("") { (name, bytes) -> "${sha(bytes)}  $name\n" }
        Files.writeString(dir.resolve("sha256sums.txt"), lines)
        return dir.toUri().toString().trimEnd('/')
    }

    protected fun captured(block: () -> Int): Pair<Boolean, String> = exit(block).let { (code, said) ->
        (code == 0) to said
    }

    protected fun exit(block: () -> Int): Pair<Int, String> {
        val buffer = ByteArrayOutputStream()
        val prev = System.out
        System.setOut(PrintStream(buffer, true))
        val ok = try {
            block()
        } finally {
            System.setOut(prev)
        }
        return ok to buffer.toString()
    }

    protected fun assertIntact(files: Map<Path, ByteArray>) =
        files.forEach { (path, bytes) -> assertTrue(bytes.contentEquals(Files.readAllBytes(path)), "$path changed") }

    protected fun releaseDirs(home: Path): Set<String> = Files.list(home.resolve("share/releases")).use { entries ->
        entries.filter { Files.isDirectory(it) && !Files.isSymbolicLink(it) }
            .map { it.fileName.toString() }
            .toList()
            .toSet()
    }

    protected fun read(home: Path, name: String): String = Files.readString(home.resolve("share").resolve(name))

    protected fun link(home: Path, name: String): String =
        Files.readSymbolicLink(home.resolve("share/releases").resolve(name)).toString()

    protected fun stagingDirs(home: Path): Long = Files.list(home.resolve("share/releases")).use { entries ->
        entries.filter { it.fileName.toString().startsWith(".staging") }.count()
    }
}
