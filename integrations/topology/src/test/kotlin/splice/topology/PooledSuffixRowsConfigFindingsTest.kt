// A pooled provider ([server.upstreams.<provider>]) serves the ids its servers publish, and a declared row decorates
// the ids that spell it by its id with any tier suffix set aside. Rows that differ only by a suffix (`m` and `m[1m]`)
// therefore decorate the same ids and only the last applies. Boot serves past it, so it is a warning at the row that
// does not apply, naming no value in its words.
package splice.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

private const val COMMENTED = "[[providers.box.models]] # the small one\nid = 'boreal-2-27b'"

class PooledSuffixRowsConfigFindingsTest {
    @TempDir lateinit var directory: Path

    private val pool = """

        [server]
        listen = "127.0.0.1:3443"
        commands = ["box"]

        [server.upstreams.box]
        url = "http://127.0.0.1:9/pool.json"
    """.trimIndent() + "\n"

    private fun file(second: String, pooled: Boolean = true): String =
        """
        [providers.box]
        dialect = "openai-chat"
        base_url = "http://127.0.0.1:8080/v1"
        auth = { kind = "api-key", env = "BOX_KEY" }

        [[providers.box.models]]
        id = "boreal-2-27b"
        context_window = 131072

        [[providers.box.models]]
        id = "$second"
        context_window = 1000000
        """.trimIndent() + "\n" +
            (if (pooled) pool else "")

    private fun warnings(toml: String) = ConfigFindings.read(toml, directory, configDir = directory).let { read ->
        assertInstanceOf(ConfigRead.Ready::class.java, read, read.toString()).warnings
    }.filter { it.path.startsWith("providers.box.models") }

    @Test
    fun `a suffix pair on a pooled provider is warned at the row that does not apply`() {
        val rows = warnings(file("boreal-2-27b[1m]"))
        assertEquals(listOf("providers.box.models[boreal-2-27b]"), rows.map { it.path }, rows.toString())
        assertEquals(6, rows.single().line, "the first [[providers.box.models]] header")
        assertFalse("boreal" in rows.single().message, rows.single().message)

        val example = "system_prompt = '''\n[[providers.box.models]]\nid = \"boreal-2-27b\"\n'''\n\n"
        val told = file("boreal-2-27b[1m]")
            .replaceFirst("[[providers.box.models]]", "$example[[providers.box.models]] # the small one")
            .replaceFirst("[[providers.box.models]] # the small one\nid = \"boreal-2-27b\"", COMMENTED)
        assertEquals(11, warnings(told).single().line, "a row in a prompt is text, and a comment hides no header")
    }

    @Test
    fun `distinct models on a pool, or a suffix pair on a provider that is not pooled, warn nothing`() {
        assertTrue(warnings(file("boreal-2-9b")).isEmpty())
        assertTrue(warnings(file("boreal-2-27b[1m]", pooled = false)).isEmpty())
    }
}
