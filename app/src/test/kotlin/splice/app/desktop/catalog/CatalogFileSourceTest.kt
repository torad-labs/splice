// NEW: 2026-12-15 — model-catalog.json is written when what it holds changes, not when a model's transient source
// (its provider's raw row) does: an OpenRouter price tick rewrote the same bytes every 15 minutes.
package splice.app.desktop.catalog

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.models.catalog.CatalogModel
import splice.models.catalog.ProviderCatalog
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.FileTime

class CatalogFileSourceTest {
    private fun row(price: String, label: String = "DeepSeek V4 Pro") = CatalogModel(
        provider = "openrouter",
        id = "deepseek/deepseek-v4-pro",
        label = label,
        source = buildJsonObject { put("prompt_price", price) },
    )

    @Test
    fun `a catalog that differs only in its models' sources is not written again`(@TempDir tmp: Path) {
        val path = tmp.resolve("model-catalog.json")
        val file = CatalogFile(path) {}
        file.keep(ProviderCatalog(listOf(row("0.65755"))))
        val aged = FileTime.fromMillis(Files.getLastModifiedTime(path).toMillis() - 60_000)
        Files.setLastModifiedTime(path, aged)
        file.keep(ProviderCatalog(listOf(row("0.64741"))))
        assertEquals(aged, Files.getLastModifiedTime(path), "the same bytes are not written again")
        file.keep(ProviderCatalog(listOf(row("0.64741", label = "DeepSeek V4 Pro (new)"))))
        assertNotEquals(aged, Files.getLastModifiedTime(path), "a change the file holds is written")
    }
}
