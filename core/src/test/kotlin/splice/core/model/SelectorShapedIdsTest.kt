// A provider whose own model ids are another splice door's selectors: one machine's door served to another as an
// `anthropic-passthrough` provider lists ids such as `claude-oai--6.2-sol`, with `--` in them. Building that catalog
// crashed the daemon at start (ModelCatalog read its names while they were still being built), and `splice
// check-config` passed the file. These pin that such a catalog builds and reads its ids as the upstream's own.
package splice.core.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class SelectorShapedIdsTest {
    private val ids = listOf(
        "claude-opus-5-5",
        "claude-oai--6.2-sol",
        "claude-xai--4.7",
        "claude-muse--muse-spark-1.3[1m]",
    )

    private fun remoteDoor() = ModelCatalog(
        discoveryPrefix = "claude-torad--",
        models = ids.map { ModelEntry(id = it, contextWindow = if (it.endsWith("[1m]")) 1_000_000 else 400_000) },
        defaultContextWindow = 200_000,
    )

    @Test
    fun `a catalog of another door's selectors builds`() {
        val catalog = remoteDoor()
        assertEquals(ids, catalog.availableModelIds())
    }

    @Test
    fun `each selector-shaped id is its own upstream id, bare or behind this provider's prefix`() {
        val catalog = remoteDoor()
        assertEquals("claude-oai--6.2-sol", catalog.unwrap("claude-oai--6.2-sol"))
        assertEquals("claude-oai--6.2-sol", catalog.unwrap("claude-torad--claude-oai--6.2-sol"))
        assertEquals("claude-xai--4.7", catalog.stripSuffixes("claude-torad--claude-xai--4.7"))
        assertEquals("claude-muse--muse-spark-1.3", catalog.stripSuffixes("claude-muse--muse-spark-1.3[1m]"))
        assertTrue(catalog.contains("claude-oai--6.2-sol"))
        assertTrue(catalog.contains("claude-torad--claude-xai--4.7"))
    }

    @Test
    fun `each selector-shaped id keeps its own window`() {
        val catalog = remoteDoor()
        assertEquals(400_000, catalog.contextWindowFor("claude-oai--6.2-sol"))
        assertEquals(400_000, catalog.contextWindowFor("claude-torad--claude-xai--4.7"))
        assertEquals(1_000_000, catalog.contextWindowFor("claude-muse--muse-spark-1.3[1m]"))
    }

    @Test
    fun `the name a client is given for a selector-shaped id leads back to that id`() {
        val catalog = remoteDoor()
        val upstream = listOf(
            "claude-opus-5-5",
            "claude-oai--6.2-sol",
            "claude-xai--4.7",
            "claude-muse--muse-spark-1.3",
        )
        assertEquals(upstream, ids.map { catalog.stripSuffixes(catalog.names.nameOf(it)) })
        assertEquals(upstream, ids.map { catalog.stripSuffixes(catalog.wrap(it)) })
    }

    @Test
    fun `a running provider's catalog, read through its live windows, builds and answers the same`() {
        val boot = remoteDoor()
        val running = boot.copy(windows = boot.windows.copy(liveWindows = LiveWindows { boot }))
        assertEquals(ids, running.availableModelIds())
        assertEquals("claude-oai--6.2-sol", running.unwrap("claude-torad--claude-oai--6.2-sol"))
        assertEquals(1_000_000, running.contextWindowFor("claude-muse--muse-spark-1.3[1m]"))
    }
}
