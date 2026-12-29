package splice.head.perf

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertTrue
import splice.storage.io.AsyncFileIo
import java.nio.file.Files
import java.nio.file.Path

/** Every row written to [file] so far, oldest first, once the pending appends have landed. */
internal fun drainedPerfRows(file: Path): List<JsonObject> {
    assertTrue(AsyncFileIo.drain())
    return Files.readAllLines(file).filter { it.isNotBlank() }.map { Json.parseToJsonElement(it).jsonObject }
}
