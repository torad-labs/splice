// NEW: v0.4.0 FEATURES.md §5 — fetch + verify a release EXACTLY as install.sh does — sha256 of
// every asset against the published sha256sums.txt on splice.torad.ai/download, then the candidate
// must answer `version` like a splice jar and run its own doctor. Everything lands in a staging
// directory; a refusal at any step leaves nothing activated.
// Oct 13: on Linux x86-64, the MCP hub's holder and front too, when the sums list both (UpgradeHub).
// Nov 10: each asset streams into staging, hashed on the way, and lands only on its published sum (UpgradeTransfer).
// Network and processes go through two seams so the command is tested without a socket.
package splice.lifecycle.upgrade

import splice.core.terminal.GREEN
import splice.core.terminal.RESET
import splice.core.terminal.TerminalOutput
import splice.core.terminal.YELLOW
import splice.core.util.EnvReader
import splice.lifecycle.SafeOverrideUrl
import splice.lifecycle.release.ReleaseDirectories
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

internal const val SUMS_ASSET = "sha256sums.txt"

/** Where releases are downloaded from since Oct 31, 2026 (the release download belongs at Cloudflare, not
 *  GitHub): /latest/ follows the newest stable release, /v<version>/ holds each release, /releases.json lists them. */
internal const val RELEASE_SITE = "https://splice.torad.ai/download"
private const val SHIM_MODE = "rwxr-xr-x"

/** `doctor --json` shipped in 0.4.0. */
private const val JSON_DOCTOR_MINOR = 4

internal object ReleaseUrls {
    /** Validated release site root (`SPLICE_RELEASE_URL` when HTTPS or loopback HTTP, else [RELEASE_SITE]). */
    fun site(env: EnvReader = EnvReader(System::getenv)): String =
        SafeOverrideUrl().parse(env("SPLICE_RELEASE_URL"), allowQuery = false)
            ?.toASCIIString()
            ?.trimEnd('/')
            ?: RELEASE_SITE

    /** The installer's explicit override wins, then `SPLICE_RELEASE_URL`, else an exact tag or latest release. */
    fun base(
        to: String?,
        override: String? = null,
        env: EnvReader = EnvReader(System::getenv),
    ): String {
        val explicit = override?.trim()?.takeIf { it.isNotEmpty() }?.trimEnd('/')
        if (explicit != null) return explicit
        val root = site(env)
        return if (to == null) "$root/latest" else "$root/v${to.removePrefix("v")}"
    }
}

/** A release file by the name it is published under and the name it takes in staging. Only the jar has two: a
 *  platform's own jar lands as the one jar every later step reads. */
private data class Published(val name: String, val lands: String = name)

/** A validated candidate staged for activation. */
internal data class Staged(val version: String)

public class UpgradeRelease internal constructor(
    private val output: TerminalOutput,
    private val fetch: UpgradeFetch,
    private val process: UpgradeProcess,
    private val java: String,
    private val platform: PlatformJarName = PlatformJarName(),
    internal val ask: UpgradeConfirm? = null,
) {
    internal val health = UpgradeHealth(process, java, output)

    /** The line of the published launch shim that names its release; the workflow tags the release from the same line. */
    private val launchVersion = Regex("SPLICE_GATEWAY_VERSION=\"(\\d+\\.\\d+\\.\\d+[-+.0-9A-Za-z]*)\"")

    /** Fetch, verify and validate the release into [staging]. Every asset is checked against the release's
     *  `sha256sums.txt` on `splice.torad.ai/download` without invoking `gh`. */
    internal fun stage(base: String, staging: Path): Upgraded<Staged> =
        fetched(base, SUMS_ASSET).then { sums ->
            Files.createDirectories(staging)
            val fetching = Fetching(base, staging, String(sums))
            stageAssets(fetching).then {
                listOf(SHIM_ASSET, HUB_HOLDER, HUB_FRONT).map(staging::resolve).filter { Files.exists(it) }
                    .forEach { Files.setPosixFilePermissions(it, PosixFilePermissions.fromString(SHIM_MODE)) }
                val jar = staging.resolve(JAR_ASSET)
                reportedVersion(jar).then { version ->
                    Upgraded.Ok(Staged(version))
                }
            }
        }

    /** The release folder's [jar] boots once in isolation and leaves its class archive beside itself, where the launcher
     *  looks, so the restart onto it does not read every class from the jar. Java 21 takes an archive only while the jar
     *  it was recorded from is still at that path, so this follows the move out of staging. A release that cannot is
     *  started as before. */
    internal fun recordArchive(jar: Path) {
        val archive = jar.resolveSibling(ARCHIVE_ASSET)
        val check = listOf("env", "SPLICE_BOOT_ARCHIVE=$archive", java, "-jar", jar.toString(), "check-boot")
        val said = process(check, false)
        if (said.code == 0 && Files.exists(archive)) {
            output.line("  $GREEN✓$RESET ${"start archive".padEnd(UPGRADE_PAD)} recorded")
        }
    }

    /** The newest published version, learned the way a stage learns anything: the published sums, then the launch
     *  shim checked against them, whose SPLICE_GATEWAY_VERSION line the release workflow derives its tag from. No jar
     *  is run and nothing is activated; [staging] holds one small file the caller deletes. */
    internal fun latest(base: String, staging: Path): Upgraded<String> =
        fetched(base, SUMS_ASSET).then { sums ->
            Files.createDirectories(staging)
            stageAsset(Fetching(base, staging, String(sums)), Published(SHIM_ASSET)).then {
                val version = Files.readAllLines(staging.resolve(SHIM_ASSET))
                    .firstNotNullOfOrNull { launchVersion.matchEntire(it)?.groupValues?.get(1) }
                    ?.takeIf(ReleaseDirectories::isVersion)
                version?.let { Upgraded.Ok(it) } ?: Upgraded.Refused("no version line in the published $SHIM_ASSET")
            }
        }

    /** What one stage reads: where from, where to, and the published sums. */
    private data class Fetching(
        val base: String,
        val staging: Path,
        val sums: String,
    ) {
        /** Whether the release's sums list [name]. */
        fun lists(name: String): Boolean = sums.lineSequence().any { it.trim().endsWith(" $name") }
    }

    /** The jar and shim, then the MCP hub's holder and front the way install.sh gets them: on Linux x86-64 only,
     *  and only when the release's sums list both, each checked against them like the jar. A release without the pair
     *  stages neither, and the installed pair stays as it is (UpgradeHub).
     *
     *  THE JAR IS THIS PLATFORM'S OWN WHEN THE RELEASE LISTS ONE (Nov 12, 2026): it holds only this platform's native
     *  code-mode host where splice.jar holds all four. A release before that, and a platform no host is published for,
     *  take splice.jar as every upgrade did. */
    private fun stageAssets(fetching: Fetching): Upgraded<Unit> {
        val hub = listOf(HUB_HOLDER, HUB_FRONT)
        val onPlatform = platform.host.supportsMcpHub
        val listed = hub.all(fetching::lists)
        if (onPlatform && !listed) {
            val label = "mcp hub".padEnd(UPGRADE_PAD)
            output.line("  $YELLOW!$RESET $label not in this release; the installed pair stays as it is")
        }
        val jar = Published(platform.jar()?.takeIf(fetching::lists) ?: JAR_ASSET, lands = JAR_ASSET)
        val rest = listOf(SHIM_ASSET) + hub.takeIf { onPlatform && listed }.orEmpty()
        return stageAll(fetching, listOf(jar) + rest.map { Published(it) })
    }

    private fun stageAll(fetching: Fetching, assets: List<Published>): Upgraded<Unit> {
        for (asset in assets) {
            when (val outcome = stageAsset(fetching, asset)) {
                is Upgraded.Refused -> return outcome
                is Upgraded.Ok -> Unit
            }
        }
        return Upgraded.Ok(Unit)
    }

    private fun stageAsset(fetching: Fetching, published: Published): Upgraded<Unit> =
        downloaded(fetching, published).then {
            val asset = published.name
            output.line("  $GREEN✓$RESET ${asset.padEnd(UPGRADE_PAD)} sha256 ok")
            Upgraded.Ok(Unit)
        }

    /** Absent (null) and failed (a status class, a transport class) are different refusals: a 403
     *  or a DNS failure is not "no asset", and the operator's next step differs (review 2026-09-14). */
    private fun fetched(base: String, asset: String): Upgraded<ByteArray> = try {
        fetch("$base/$asset")?.let { Upgraded.Ok(it) } ?: Upgraded.Refused("no $asset at $base")
    } catch (failed: UpgradeFetchFailed) {
        Upgraded.Refused("fetching $asset from $base failed: ${failed.why}")
    }

    /** The asset's published sum, then the asset in staging, hashed as it streamed in: bytes whose sha256 is not that
     *  sum never land there. Absent and failed are different refusals, as for [fetched]. */
    private fun downloaded(fetching: Fetching, published: Published): Upgraded<Path> {
        val asset = published.name
        val expected = fetching.sums.lineSequence().map { it.trim() }.firstOrNull { it.endsWith(" $asset") }
            ?.substringBefore(' ')
            ?: return Upgraded.Refused("no $asset entry in $SUMS_ASSET")
        val target = fetching.staging.resolve(published.lands)
        return try {
            when (val got = fetch.download("${fetching.base}/$asset", target, expected, ProgressLines(output, asset))) {
                Downloaded.Landed -> Upgraded.Ok(target)
                Downloaded.Absent -> Upgraded.Refused("no $asset at ${fetching.base}")
                is Downloaded.Mismatch ->
                    Upgraded.Refused("sha256 verification FAILED for $asset (expected $expected, got ${got.actual})")
            }
        } catch (failed: UpgradeFetchFailed) {
            Upgraded.Refused("fetching $asset from ${fetching.base} failed: ${failed.why}")
        }
    }

    internal fun reportedVersion(jar: Path): Upgraded<String> {
        val version = process(listOf(java, "-jar", jar.toString(), "version"), false)
        val line = version.stdout.trim()
        if (version.code != 0 || !line.startsWith("splice ")) {
            return Upgraded.Refused("candidate jar failed validation: ${line.ifEmpty { "<empty>" }}")
        }
        return Upgraded.Ok(line.removePrefix("splice ").trim())
    }

    /** Run both checks with the target, so the same check names mean the same things before and after. */
    internal fun check(
        jar: Path,
        version: String,
        env: EnvReader,
        daemon: UpgradeDaemon,
        questions: UpgradeQuestions,
    ): Upgraded<TargetChecks> {
        if (predatesJsonDoctor(version)) {
            output.line("  $version predates doctor --json; preflight skipped")
            return Upgraded.Ok(TargetChecks(daemon.health()?.ready == true, null, null, hasDoctor = false))
        }
        val config = ConfigForTarget(process, java, output, env, daemon, questions)
        return config.settle(jar, version).then { change ->
            val before = health.red(jar)
            Upgraded.Ok(TargetChecks(daemon.health()?.ready == true, before, change) { config.settle(it, version) })
        }
    }

    private fun predatesJsonDoctor(version: String): Boolean {
        val parts = version.substringBefore('-').substringBefore('+').split('.')
        val major = parts.getOrNull(0)?.toIntOrNull() ?: return false
        val minor = parts.getOrNull(1)?.toIntOrNull() ?: return false
        return major == 0 && minor < JSON_DOCTOR_MINOR
    }
}
