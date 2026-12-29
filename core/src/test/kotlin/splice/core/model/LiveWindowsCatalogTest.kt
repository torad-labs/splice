// NEW: V4-162 — a running head's catalog answers every window from the declaration in force NOW.
//
// The catalog's declared windows and runtime usage sizing follow LiveWindows so edits reach a running
// daemon; live() hands a reader of the window FIELDS the same catalog; withWindowsOf changes the
// numbers and nothing else. NEVER-BELOW-STATUS-QUO: a live source with nothing newer than boot, and
// a catalog with no live source at all, answer exactly the windows the catalog was built with.
package splice.core.model

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class LiveWindowsCatalogTest {

    private val rates = ModelRates(input = 0.1, cacheRead = 0.01, output = 0.4)

    private val boot = ModelCatalog(
        discoveryPrefix = "claude-boreal--",
        models = listOf(
            ModelEntry(id = "boreal-27b", label = "Boreal 27B", contextWindow = 131_072, rates = rates),
            ModelEntry(id = "boreal-9b", label = "Boreal 9B", contextWindow = 65_536),
        ),
        windows = CatalogWindows(
            extraWindows = listOf(ExtraWindow("boreal-aux", 32_768)),
            windowRules = listOf(WindowRule("boreal-", 16_384)),
        ),
        defaultContextWindow = 131_072,
        pinnedModel = "boreal-27b",
    )

    /** splice.toml after the edit: the pinned row widened, the extra window, the rule and the default
     *  moved, and a label changed, which is a roster edit and must NOT reach the running head. */
    private val declared = boot.copy(
        models = listOf(
            ModelEntry(id = "boreal-27b", label = "renamed in the file", contextWindow = 245_760),
            ModelEntry(id = "boreal-9b", label = "Boreal 9B", contextWindow = 65_536),
        ),
        windows = CatalogWindows(
            extraWindows = listOf(ExtraWindow("boreal-aux", 49_152)),
            windowRules = listOf(WindowRule("boreal-", 24_576)),
        ),
        defaultContextWindow = 245_760,
    )

    private fun running(current: ModelCatalog?): ModelCatalog =
        boot.copy(windows = boot.windows.copy(liveWindows = LiveWindows { current }))

    @Test
    fun `every window method answers from the declaration in force now`() {
        val head = running(boot.withWindowsOf(declared))

        assertEquals(245_760, head.contextWindowFor("boreal-27b"))
        assertEquals(245_760, head.contextWindowFor("claude-boreal--boreal-27b"))
        assertEquals(49_152, head.contextWindowFor("boreal-aux"))
        assertEquals(24_576, head.contextWindowFor("boreal-unlisted"))
        assertEquals(245_760, head.contextWindowFor("elsewhere"))
        assertEquals(245_760, head.clientLaunchWindow)
        assertEquals(245_760, head.clientContextWindowFor("boreal-27b"))
        val sizing = WindowUsage(head).of("boreal-27b", ClientWindow.Stated(131_072))
        assertEquals(131_072L, sizing.scale(245_760))

        // A reader that saw the edited windows is overtaken by one that publishes newer ones: the newer ones stand.
        var inForce = boot.copy()
        var overtake = false
        lateinit var raced: ModelCatalog
        raced = boot.copy(
            windows = boot.windows.copy(
                liveWindows = LiveWindows {
                    inForce.also {
                        if (overtake) {
                            overtake = false
                            inForce = boot.copy(defaultContextWindow = 500_000)
                            raced.live()
                        }
                    }
                },
            ),
        )
        raced.live()
        inForce = boot.withWindowsOf(declared)
        overtake = true
        assertEquals(500_000, raced.contextWindowFor("elsewhere"))

        // A refresh in the middle of one sizing changes nothing of it: 100k with no reserve, never a target made of
        // the old window and the new reserve.
        val before = boot.copy(models = listOf(ModelEntry("boreal-27b", contextWindow = 100_000)))
        val row = ModelEntry("boreal-27b", contextWindow = 200_000, compactionReserveTokens = 20_000)
        val after = boot.copy(models = listOf(row))
        var readsBefore = Int.MAX_VALUE
        val refreshed = boot.copy(
            windows = boot.windows.copy(liveWindows = LiveWindows { if (readsBefore-- > 0) before else after }),
        )
        refreshed.live()
        readsBefore = 1
        val stated = ClientWindow.Stated(200_000)
        assertEquals(WindowUsage(before).of("boreal-27b", stated), WindowUsage(refreshed).of("boreal-27b", stated))
        assertEquals(WindowUsage(after).of("boreal-27b", stated), WindowUsage(refreshed).of("boreal-27b", stated))
    }

    @Test
    fun `the boot windows stand while nothing newer is declared`() {
        for (head in listOf(running(null), boot)) {
            assertEquals(131_072, head.contextWindowFor("boreal-27b"))
            assertEquals(32_768, head.contextWindowFor("boreal-aux"))
            assertEquals(16_384, head.contextWindowFor("boreal-unlisted"))
            assertEquals(131_072, head.clientLaunchWindow)
            assertSame(head, head.live())
        }
    }

    @Test
    fun `withWindowsOf changes the numbers and nothing else`() {
        val merged = boot.withWindowsOf(declared)

        assertEquals(listOf("Boreal 27B", "Boreal 9B"), merged.models.map { it.label })
        assertEquals(listOf(rates, null), merged.models.map { it.rates })
        assertEquals(listOf(245_760L, 65_536L), merged.models.map { it.contextWindow })
        assertEquals(declared.windows.extraWindows, merged.windows.extraWindows)
        assertEquals(declared.windows.windowRules, merged.windows.windowRules)
        assertEquals(245_760, merged.defaultContextWindow)
        assertEquals(boot.pinnedModel, merged.pinnedModel)
        assertEquals(boot.discoveryPrefix, merged.discoveryPrefix)
        assertNull(merged.windows.liveWindows)
    }

    @Test
    fun `a row the file no longer lists keeps its own window`() {
        val merged = boot.withWindowsOf(declared.copy(models = declared.models.take(1)))

        assertEquals(listOf("boreal-27b", "boreal-9b"), merged.models.map { it.id })
        assertEquals(listOf(245_760L, 65_536L), merged.models.map { it.contextWindow })
    }

    @Test
    fun `serve ceiling stays separate from the target and follows live explicit edits`() {
        val published = boot.copy(
            models = listOf(ModelEntry("boreal-27b", contextWindow = 400_000, maxContextWindow = 872_000)),
        )
        val edited = published.copy(
            windows = published.windows.copy(extraWindows = listOf(ExtraWindow("boreal-27b", 300_000, 800_000))),
        )
        val live = published.copy(
            windows = published.windows.copy(liveWindows = LiveWindows { published.withWindowsOf(edited) }),
        )
        assertEquals(300_000L, live.contextWindowFor("boreal-27b"))
        assertEquals(800_000L, ModelServeWindows.forRow(live, "claude-boreal--boreal-27b[500k]"))
        val withoutOverride = published.withWindowsOf(
            published.copy(models = listOf(ModelEntry("boreal-27b", contextWindow = 300_000))),
        )
        assertEquals(872_000L, ModelServeWindows.forRow(withoutOverride, "boreal-27b"))
        val sizing = WindowUsage(withoutOverride).of("boreal-27b", ClientWindow.Stated(131_072))
        assertEquals(131_072L, sizing.scale(300_000))
    }

    @Test
    fun `a row without a ceiling retains its target and suffixed rows retain their own override`() {
        val catalog = boot.copy(
            models = listOf(ModelEntry("boreal-27b", contextWindow = 400_000)),
            windows = boot.windows.copy(
                extraWindows = listOf(
                    ExtraWindow("boreal-27b", 400_000, 872_000),
                    ExtraWindow("boreal-27b[500k]", 300_000, 500_000),
                ),
            ),
        )
        assertEquals(872_000L, ModelServeWindows.forRow(catalog, "boreal-27b"))
        assertEquals(500_000L, ModelServeWindows.forRow(catalog, "claude-boreal--boreal-27b[500k]"))
        assertEquals(872_000L, ModelServeWindows.forRow(catalog, "boreal-27b[1m]"))
        assertEquals(32_768L, ModelServeWindows.forRow(boot, "boreal-aux"))
        assertEquals(16_384L, ModelServeWindows.forRow(boot, "boreal-unknown"))
    }

    @Test
    fun `a bare id served only by numeric tiers takes the same last row for target and ceiling`() {
        val catalog = boot.copy(
            models = listOf(
                ModelEntry("boreal-27b[500k]", contextWindow = 400_000),
                ModelEntry("boreal-27b[1m]", contextWindow = 600_000),
            ),
            windows = boot.windows.copy(
                extraWindows = listOf(
                    ExtraWindow("boreal-27b[500k]", 400_000, 500_000),
                    ExtraWindow("boreal-27b[1m]", 600_000, 872_000),
                ),
            ),
        )
        assertEquals(600_000L, catalog.contextWindowFor("boreal-27b"))
        assertEquals(872_000L, ModelServeWindows.forRow(catalog, "boreal-27b"))
        val windows = catalog.windows.extraWindows.map {
            if (it.id.endsWith("[1m]")) it.copy(maxContextWindow = null) else it
        }
        val noCeiling = catalog.copy(windows = catalog.windows.copy(extraWindows = windows))
        assertEquals(600_000L, ModelServeWindows.forRow(noCeiling, "boreal-27b"))
        val bare = catalog.copy(models = catalog.models + ModelEntry("boreal-27b", contextWindow = 300_000))
        assertEquals(300_000L, ModelServeWindows.forRow(bare, "boreal-27b"))
    }
}
