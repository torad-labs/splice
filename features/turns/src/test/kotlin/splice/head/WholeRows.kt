package splice.head

import java.nio.file.Files
import java.nio.file.Path

/** The newline-terminated rows of [file], none when it does not exist yet. The writer appends asynchronously, so the
 *  last line can still be mid-write, and a reader of an append-only log takes a row once its newline is there. */
internal fun wholeRows(file: Path): List<String> {
    if (!Files.exists(file)) return emptyList()
    val text = Files.readString(file)
    return text.substring(0, text.lastIndexOf('\n') + 1).lines().filter { it.isNotBlank() }
}
