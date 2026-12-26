package splice.usage.sources

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.model.TurnPrice
import splice.core.perf.PerfRowWire
import splice.head.usage.BucketCost
import splice.usage.perf.PerfRow
import java.nio.file.Files
import java.nio.file.Path
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

/** Kept hourly costs are good only for the build that priced them. */
class RunningBuildTest {
    /** One class from each place a repriced hour's figures come from, named where it is today. */
    private val pricing = listOf(
        TurnPrice::class.java,
        PerfRowWire::class.java,
        BucketCost::class.java,
        PerfRow::class.java,
        EconomicsFromRows::class.java,
        EconomicsReprice::class.java,
        RepriceKept::class.java,
    ).map { it.name }

    @Test
    fun `a change to any pricing class is another build, and a change elsewhere is not`(@TempDir dir: Path) {
        val installed = RunningBuild.of(jar(dir.resolve("installed.jar"), changed = null))
        pricing.forEachIndexed { index, name ->
            assertNotEquals(installed, RunningBuild.of(jar(dir.resolve("$index.jar"), changed = name)), name)
        }
        assertEquals(installed, RunningBuild.of(jar(dir.resolve("elsewhere.jar"), changed = ELSEWHERE)))
    }

    private fun jar(path: Path, changed: String?): Path {
        JarOutputStream(Files.newOutputStream(path)).use { out ->
            (pricing + ELSEWHERE).forEach { name ->
                out.putNextEntry(JarEntry(name.replace('.', '/') + ".class"))
                out.write((if (name == changed) "changed" else "installed").toByteArray())
                out.closeEntry()
            }
        }
        return path
    }
}

private const val ELSEWHERE = "splice.usage.statusline.StatuslineRow"
