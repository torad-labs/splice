// DR-22a: StatuslineRenderer captures the head label at construction, and the route's cache used
// to invalidate on git roots only — a head renamed at runtime rendered its stale label for the
// daemon's lifetime. The cache contract pinned here: same inputs reuse, a label change rebuilds.
package splice.usage.statusline

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.usage.UsageHead
import splice.usage.UsageHeadWarn
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView

class RendererCacheTest {
    private val cache = RendererCache()
    private var built = 0

    private fun rendererOf(label: String, root: String): StatuslineRenderer {
        val head = UsageHead("h", label, HeadUsageSource { UsageView(0, 0, null) }, UsageHeadWarn(0, 0))
        return cache.get(head, listOf(root)) {
            built++
            StatuslineRenderer(label, StatuslineGit(listOf(root)))
        }
    }

    @Test
    fun `a renamed head gets a renderer carrying the new label`() {
        val first = rendererOf("old-name", "/root")
        val second = rendererOf("old-name", "/root")
        assertSame(first, second, "unchanged inputs must reuse the renderer")
        assertEquals(1, built)

        // A post that is not JSON draws the renderer's own label and nothing else.
        val line = rendererOf("new-name", "/root").render("not json", null, StatuslineWarn(0, 0))
        assertTrue("new-name" in line, "a label change must rebuild the renderer (DR-22a): $line")
        assertEquals(2, built)
    }

    @Test
    fun `changed git roots still rebuild`() {
        rendererOf("name", "/a")
        rendererOf("name", "/b")
        assertEquals(2, built, "the pre-existing roots invalidation must survive the label fix")
    }
}
