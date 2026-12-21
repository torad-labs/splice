package splice.usage.testing

import splice.usage.sources.observability.cursor.PerfCursorPruning
import java.nio.file.Path

/** Release open sweep handles before the test deletes its temporary directory. */
object CursorFixture {
    fun closeRoot(root: Path) = PerfCursorPruning.closeRoot(root)
}
