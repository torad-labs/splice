package splice.head.perf

import splice.core.perf.PerfFiles
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path

/** The record files in one turn-statistics folder, found the same way by the count a person agrees to and by the
 *  deletion that keeps to it. */
internal class RecordFolder {
    /** Only a folder proven absent holds nothing. A link, or a folder that cannot be looked up or listed, throws. */
    fun files(dir: Path): List<Path> {
        if (Files.isSymbolicLink(dir)) throw IOException("the turn-statistics directory is a symlink")
        return try {
            Files.newDirectoryStream(dir).use { entries ->
                entries.filter { PerfFiles.isRecord(it.fileName.toString()) }
            }
        } catch (failure: NoSuchFileException) {
            HandledFailures.record("record_folder.absent", failure, LogSink {})
            emptyList()
        }
    }
}
