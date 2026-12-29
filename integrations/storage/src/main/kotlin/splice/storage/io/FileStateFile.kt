// NEW: server mode (docs/specs/server-mode.md). One JSON file under splice's state directory that a record of server
// mode lives in (on the server, the keys and each person's limits; on a laptop, what a sign-in to a server keeps):
// read when it is needed, and written whole, owner-only and atomically, at each change. A file that is there but
// cannot be read is a failure the caller hears, so a damaged file is never taken for an empty one and written over.
package splice.storage.io

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import splice.core.storage.StateFile
import splice.core.util.HandledFailures
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path

public class FileStateFile<T>(override val path: Path, private val serializer: KSerializer<T>) : StateFile<T> {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    override fun read(): T? {
        if (Files.notExists(path, NOFOLLOW_LINKS)) return null
        val text = try {
            Files.readString(path)
        } catch (failure: NoSuchFileException) {
            if (Files.isSymbolicLink(path)) throw failure // a link to nothing is not a file that was never written
            HandledFailures.record("state_file.read_absent", failure)
            return null
        }
        return json.decodeFromString(serializer, text)
    }

    override fun write(value: T) {
        SecureFile.writeAtomic0600(path, json.encodeToString(serializer, value))
    }
}
