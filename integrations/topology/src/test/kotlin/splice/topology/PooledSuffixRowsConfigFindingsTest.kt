// A pooled provider ([server.upstreams.<provider>]) serves the ids its servers publish, and a declared row decorates
// the ids that spell it by its id with any tier suffix set aside. Rows that differ only by a suffix (`m` and `m[1m]`)
// therefore decorate the same ids and only the last applies. Boot serves past it, so it is a warning at the provider's
// rows, naming no value.
package splice.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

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
        id = "bonsai-2-27b"
        context_window = 131072

        [[providers.box.models]]
        id = "$second"
        context_window = 1000000
        """.trimIndent() + "\n" +
            (if (pooled) pool else "")

    private fun warnings(toml: String) = ConfigFindings.read(toml, directory, configDir = directory).let { read ->
        assertInstanceOf(ConfigRead.Ready::class.java, read, read.toString()).warnings
    }

    @Test
    fun `a pooled provider declaring a model with and without a tier suffix is warned at its rows`() {
        val rows = warnings(file("bonsai-2-27b[1m]")).filter { it.path == "providers.box.models" }
        assertEquals(1, rows.size, rows.toString())
        assertFalse("bonsai" in rows.single().message, rows.single().message)
    }

    @Test
    fun `distinct models on a pool, or a suffix pair on a provider that is not pooled, warn nothing`() {
        assertTrue(warnings(file("bonsai-2-9b")).none { it.path == "providers.box.models" })
        assertTrue(warnings(file("bonsai-2-27b[1m]", pooled = false)).none { it.path == "providers.box.models" })
    }
}
