// NEW: server mode (docs/specs/server-mode.md). One JSON file under splice's state directory read when
// needed and written whole, owner-only and atomically. The port lives in :core; the filesystem form in :integrations-storage.
package splice.core.storage

import java.nio.file.Path

public interface StateFile<T> {
    public val path: Path

    /** What the file holds, or null when there is no file yet. Throws when one is there and cannot be read. */
    public fun read(): T?

    public fun write(value: T)
}
