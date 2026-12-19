// NEW: v0.4.0 FEATURES.md §6 — how the doctor report reads a rotated file: a BOUNDED tail of the
// rotated generation (.1) then of the active file, through the repo's one tail reader
// (JsonlSink.readTail), never a whole 64 MiB generation; an absent file is simply empty, any other
// failure is reported (rendered through DoctorRedaction), never swallowed. Shared by the perf tail
// and the log tail (split from DoctorReportTail.kt, concentration, 2026-09-13).
package splice.diagnostics.doctor.report

import splice.core.util.Cancellables
import splice.storage.io.AsyncFileIo
import splice.storage.io.JsonlSink
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.time.Instant

/** What the tails yielded: their lines, or the reason a generation could not be read (absence is empty), and each
 *  generation apart, which the log tail judges one at a time (DoctorLogPayloads). */
internal data class FileLines(
    val lines: List<String>,
    val error: String?,
    val generations: List<GenerationTail> = emptyList(),
)

/** One generation's bounded tail, and the first bytes of the file: its first line's opening, which the tail never sees. */
internal data class GenerationTail(val head: String, val lines: List<String>)

// why: the first line's stamp and tag fit in 64 bytes; the head is read only to judge that opening, never shown.
private const val HEAD_BYTES = 64

internal class DoctorReportFiles(private val redaction: DoctorRedaction) {

    /** The last [maxBytes] of each generation, older first. The read is attempted, never predicted:
     *  a genuinely absent generation (nothing there, not even a dangling link) is quiet, a dangling
     *  symlink or any other failure is reported under the generation's FIXED label (the file name is
     *  head-derived and never printed here). */
    fun tails(file: Path, maxBytes: Int): FileLines {
        val errors = mutableListOf<String>()
        val settle = AsyncFileIo.settleFile(file)
        if (!settle.settled) errors += "pending file write did not settle"
        settle.lostAtMs?.let { errors += "a write was lost (refused or failed), latest at ${Instant.ofEpochMilli(it)}" }
        val generations = listOf("rotated" to file.resolveSibling("${file.fileName}.1"), "active" to file)
        val tails = generations.map { (label, generation) ->
            Cancellables.runCatchingCancellable {
                val head = Files.newInputStream(generation).use { String(it.readNBytes(HEAD_BYTES), Charsets.UTF_8) }
                GenerationTail(head, JsonlSink.readTail(generation, maxBytes).filter { it.isNotEmpty() })
            }.getOrElse { e ->
                failure(label, generation, e)?.let { errors += it }
                GenerationTail("", emptyList())
            }
        }
        return FileLines(tails.flatMap { it.lines }, errors.takeIf { it.isNotEmpty() }?.joinToString("; "), tails)
    }

    private fun failure(label: String, generation: Path, e: Throwable): String? = when {
        e !is NoSuchFileException -> "$label: ${redaction.failure(e)}"
        Files.exists(generation, LinkOption.NOFOLLOW_LINKS) -> "$label: dangling symlink"
        else -> null
    }

    /** A system property is overridable on the JVM command line: it passes the same redaction as
     *  every other string and is emitted only when it is a bounded plain token. */
    fun systemProperty(key: String): String =
        System.getProperty(key)?.let(redaction::text)?.takeIf { SYSTEM_VALUE.matches(it) } ?: OMITTED
}

/** What a JVM/OS property may look like in the report: a bounded plain token, else omitted. */
private val SYSTEM_VALUE = Regex("^[A-Za-z0-9][A-Za-z0-9 ._+-]{0,63}$")
private const val OMITTED = "<omitted>"

/** The probe's BYTE write, as a named seam (the [WrapperClaim] precedent, and a fun interface
 *  rather than a raw lambda type for the same reason that one is). Split out of DoctorProbeWrite
 *  so that file stays out of HIGH.
 *
 *  DR-171 redo, on codex-splice's review: creating the file and writing bytes into it are two
 *  different claims, and this probe makes the second one — its non-access remedy is `df`, which is
 *  advice about SPACE. Metadata can succeed where data cannot (ENOSPC, a quota, a failing device),
 *  so an exclusive create alone would report INFO over a directory that cannot actually take a
 *  byte. Nothing could prove the write survived the DR-171 port while it was an unmockable direct
 *  call — the mutant that deleted it passed every arm — so the seam exists to make that property
 *  testable, not to make the probe configurable. */
internal fun interface ProbeWrite {
    operator fun invoke(probe: Path, content: String)
}

/** The production write. */
internal object FileProbeWrite : ProbeWrite {
    override fun invoke(probe: Path, content: String) {
        Files.writeString(probe, content)
    }
}
