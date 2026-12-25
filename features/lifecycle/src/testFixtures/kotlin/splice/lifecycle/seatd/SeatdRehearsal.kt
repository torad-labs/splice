package splice.lifecycle.seatd

import kotlinx.serialization.json.Json
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import splice.core.util.EnvReader
import splice.lifecycle.upgrade.UpgradeFetch
import java.io.ByteArrayOutputStream
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.zip.GZIPOutputStream

private val REHEARSAL_SYMLINKS = listOf(
    "seat",
    "seatd-pipe",
    "seatd-daemon",
    "seatd-holder",
    "seatd-attach",
    "seatd-send",
    "seatd-web",
    "seatd-workflows",
)

private val REHEARSAL_LINUX_FILES = listOf(
    "libseatd_screen.so",
    "seatd.service",
    "seatd-holder.service",
    "seatd-web.service",
    "seatd-agy-mirror.service",
    "seatd-workflows.service",
)

private val REHEARSAL_DARWIN_FILES = listOf(
    "libseatd_screen.dylib",
    "ai.torad.seatd.plist",
    "ai.torad.seatd-holder.plist",
    "ai.torad.seatd-web.plist",
    "ai.torad.seatd-workflows.plist",
)

/** Offline scratch release: synthetic full-bundle archive bytes and matching pin, not a production download. */
public class SeatdRehearsal(private val env: EnvReader) {
    public fun installer(version: String = "0.1.0"): SeatdCompanion = fixture(version) { bytes -> { bytes } }
    public fun mismatched(): SeatdCompanion = fixture("0.1.0") { _ -> { "altered archive".toByteArray() } }
    public fun missingAsset(): SeatdCompanion = fixture("0.1.0") { _ -> { null } }

    /** Use the real pin, download and exchange with a process inventory owned by the rehearsal. */
    public fun pinnedInstaller(procRoot: Path): SeatdCompanion {
        val installer = SeatdInstaller(env)
        val platform = SeatdPlatform(procRoot = procRoot)
        return object : SeatdCompanion by installer {
            override fun install(retryCommand: String): SeatdInstaller.Result =
                installer.install(SeatdPins.current(), platform, retryCommand)
        }
    }

    public data class Release(val archive: ByteArray, val pin: String)

    public fun release(version: String, program: String): Release {
        val platform = SeatdPlatform()
        val key = requireNotNull(platform.key())
        val bytes = buildBundleArchive(version, key, platform.linux, program)
        return Release(bytes, Json.encodeToString(pin(version, key, bytes)))
    }

    private fun pin(version: String, key: String, archive: ByteArray): SeatdPin {
        val sum = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(archive))
        return requireNotNull(SeatdPins.bundled).copy(
            version = version,
            platforms = mapOf(key to SeatdAsset("seatd-$version-$key.tar.gz", sum)),
        )
    }

    private fun fixture(version: String, fetchFor: (ByteArray) -> UpgradeFetch): SeatdCompanion {
        val platform = SeatdPlatform()
        val key = requireNotNull(platform.key())
        val archive = buildBundleArchive(version, key, platform.linux)
        val installer = SeatdInstaller(env)
        val pin = pin(version, key, archive)
        val fetch = fetchFor(archive)
        return object : SeatdCompanion by installer {
            override fun installed(): SeatdInstaller.Location? = installer.installed(pin, platform)

            override fun ready(): Boolean = installer.ready(pin, platform)

            override fun current(): Boolean = installer.current(pin, platform)

            override fun install(retryCommand: String): SeatdInstaller.Result =
                installer.install(pin, platform, retryCommand, fetch)
        }
    }
}

private fun buildBundleArchive(
    version: String,
    platformKey: String,
    linux: Boolean,
    program: String = "seatd\n",
): ByteArray {
    val prefix = "seatd-$version-$platformKey/"
    val files = linkedMapOf(
        "seatd" to program.toByteArray(),
        "LICENSE" to "MIT (rehearsal fixture)\n".toByteArray(),
        "THIRD_PARTY_NOTICES.md" to "# Fixture notices\n".toByteArray(),
    )
    for (extra in if (linux) REHEARSAL_LINUX_FILES else REHEARSAL_DARWIN_FILES) {
        files[extra] = "fixture $extra\n".toByteArray()
    }
    val bytes = ByteArrayOutputStream()
    // Every entry carries one fixed time. An entry is stamped with the clock's second otherwise, so two builds of the
    // same release differed, and so did their checksums, whenever the second changed between them.
    TarArchiveOutputStream(GZIPOutputStream(bytes)).use { tar ->
        tar.putArchiveEntry(TarArchiveEntry(prefix, TarConstants.LF_DIR).apply { setModTime(0L) })
        tar.closeArchiveEntry()
        for ((name, content) in files) {
            val entry = TarArchiveEntry("$prefix$name", true).apply {
                size = content.size.toLong()
                setModTime(0L)
            }
            tar.putArchiveEntry(entry)
            tar.write(content)
            tar.closeArchiveEntry()
        }
        for (link in REHEARSAL_SYMLINKS) {
            val entry = TarArchiveEntry("$prefix$link", TarConstants.LF_SYMLINK).apply {
                linkName = "seatd"
                setModTime(0L)
            }
            tar.putArchiveEntry(entry)
            tar.closeArchiveEntry()
        }
    }
    return bytes.toByteArray()
}
