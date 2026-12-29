package splice.lifecycle.seatd

import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.archivers.tar.TarConstants
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPOutputStream

internal class SeatdArchiveFixture(
    binary: ByteArray,
    version: String,
    private val platform: SeatdPlatform,
) {
    val license = "Stand-in license"
    val notices = "Stand-in third-party notices"
    private val key = requireNotNull(platform.key())
    private val prefix = "seatd-$version-$key/"
    private val platformFiles = SeatdBundleFiles.beside(platform.linux)
        .associate { "$prefix$it" to "fixture $it\n".toByteArray() }
    private val regular = mapOf(
        "${prefix}seatd" to binary,
        "${prefix}LICENSE" to license.toByteArray(),
        "${prefix}THIRD_PARTY_NOTICES.md" to notices.toByteArray(),
    ) + platformFiles

    fun bytes(kind: String = "valid"): ByteArray {
        val bytes = ByteArrayOutputStream()
        TarArchiveOutputStream(GZIPOutputStream(bytes)).use { tar ->
            tar.putArchiveEntry(TarArchiveEntry(dirPrefix(kind), TarConstants.LF_DIR))
            tar.closeArchiveEntry()
            writeRegularFiles(tar, kind)
            writeSymlinks(tar, kind)
            special(kind)?.let {
                tar.putArchiveEntry(it)
                tar.closeArchiveEntry()
            }
        }
        return bytes.toByteArray()
    }

    private fun dirPrefix(kind: String): String =
        if (kind == "wrong prefix") "seatd-9.9.9-$key/" else prefix

    private fun writeRegularFiles(tar: TarArchiveOutputStream, kind: String) {
        for ((name, content) in files(kind)) {
            val entry = TarArchiveEntry(name, true).apply { size = content.size.toLong() }
            if (kind == "pax metadata") entry.addPaxHeader("comment", "unexpected extended header")
            tar.putArchiveEntry(entry)
            tar.write(content)
            tar.closeArchiveEntry()
        }
    }

    private fun writeSymlinks(tar: TarArchiveOutputStream, kind: String) {
        val links = if (kind == "missing pipe symlink") {
            SeatdBundleFiles.links.filterNot { it == "seatd-pipe" }
        } else {
            SeatdBundleFiles.links
        }
        for (link in links) {
            val target = if (kind == "symlink escape" && link == "seatd-pipe") "../seatd" else "seatd"
            val entry = TarArchiveEntry("${dirPrefix(kind)}$link", TarConstants.LF_SYMLINK).apply {
                linkName = target
            }
            tar.putArchiveEntry(entry)
            tar.closeArchiveEntry()
        }
    }

    private fun files(kind: String): Map<String, ByteArray> {
        val extras = mapOf(
            "path traversal" to "../x",
            "nested traversal" to "$prefix../x",
            "absolute path" to "/x",
            "extra file" to "${prefix}EXTRA",
            "wrong platform file" to "$prefix${otherPlatformLib()}",
        )
        val removed = mapOf(
            "missing program" to "${prefix}seatd",
            "unexpected symlink" to "${prefix}LICENSE",
            "device" to "${prefix}LICENSE",
        )
        return when {
            kind == "wrong prefix" -> regular.mapKeys { (name, _) -> name.replaceFirst(prefix, "seatd-9.9.9-$key/") }
            kind in extras -> regular + (extras.getValue(kind) to byteArrayOf(1))
            kind in removed -> regular - removed.getValue(kind)
            else -> regular
        }
    }

    private fun otherPlatformLib(): String =
        if (platform.linux) "libseatd_screen.dylib" else "libseatd_screen.so"

    private fun special(kind: String): TarArchiveEntry? = when (kind) {
        "unexpected symlink" -> TarArchiveEntry("${prefix}LICENSE", TarConstants.LF_SYMLINK).apply {
            linkName = "seatd"
        }
        "device" -> TarArchiveEntry("${prefix}LICENSE", TarConstants.LF_CHR)
        else -> null
    }
}
