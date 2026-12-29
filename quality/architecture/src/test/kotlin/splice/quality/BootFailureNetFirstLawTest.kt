// NEW: JW-01's ordering half — the boot-failure net is installed BEFORE the topology parse
// (ported from the jw_01_boot_stderr_not_devnull wall, restructure PR 6 §2.7).
//
// WHY THIS EXISTS. A pre-logger boot throwable (broken TOML, an unwritable state dir) used to die
// with nothing tailable: runDaemon parsed the topology before any sink existed. The net's own
// behaviour is pinned in app's DaemonBootFailureTest; the shim's redirect and tail are rehearsed
// in tools/release's launcher harness; DaemonLaunch's redirect is pinned in AdminSupportTest. What
// no runtime test can observe is the ORDER of two statements in Main.runDaemon — a net installed
// one line below the parse catches nothing the parse throws, and every runtime arm stays green.
// So this is a text law over Main.kt, comments and strings blanked: inside runDaemon the install call precedes the
// parse, which runDaemon makes itself or through a function of the same file it calls (prepare).
package splice.quality

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.File

internal object BootFailureNetFirst {
    const val MAIN_IN_APP = "splice/app/Main.kt"
    private const val ENTRY = "runDaemon"
    private const val PARSE = "TopologyLoader.loadForBoot"
    private val INSTALL =
        Regex("Thread\\s*\\.\\s*setDefaultUncaughtExceptionHandler\\s*\\(\\s*bootFailureHandler\\s*\\(")

    fun audit(source: String?, rel: String): List<String> {
        if (source == null) return listOf("$rel: missing — the daemon entry point is the subject of this law")
        val scopes = KotlinScopes(source)
        val entry = scopes.functions.firstOrNull { it.name == ENTRY }
            ?: return listOf("$rel: no $ENTRY — the start this law orders has moved; refusing to pass vacuously")
        val install = INSTALL.find(scopes.code, entry.body.first)?.range?.first?.takeIf { it in entry.body }
        val parse = parseIn(scopes, entry)
        return buildList {
            if (install == null) {
                add(
                    "$rel: no boot-failure net — a pre-logger boot throwable (broken TOML, unwritable state dir) " +
                        "leaves no trace anywhere",
                )
            }
            if (parse == null) {
                add(
                    "$rel: $ENTRY reaches no $PARSE call — the parse the net exists to cover has moved; refusing to " +
                        "pass vacuously",
                )
            }
            if (parse != null && parse < (install ?: 0)) {
                add(
                    "$rel: the boot-failure net is installed AFTER the topology parse — exactly the throw it " +
                        "exists to catch happens before it",
                )
            }
        }
    }

    /** Where [function] first parses the topology: its own call, or its call of a function in this file that does. */
    private fun parseIn(scopes: KotlinScopes, function: KotlinScopes.Header, seen: Set<String> = emptySet()): Int? {
        val visited = seen + function.name
        val body = scopes.text(function.body)
        val direct = body.indexOf(PARSE).takeIf { it >= 0 }
        val through = scopes.functions.filter { it.name !in visited }.mapNotNull { called ->
            val call = Regex("(?<![\\w.])${Regex.escape(called.name)}\\s*\\(").find(body)
            call?.range?.first?.takeIf { parseIn(scopes, called, visited) != null }
        }
        return (through + listOfNotNull(direct)).minOrNull()?.plus(function.body.first)
    }
}

class BootFailureNetFirstLawTest {
    private val map = ProjectMap.fromSystemProperties()

    @Test
    fun `Main installs the boot-failure net before the topology parse - JW-01`() {
        val main = File(map.mainSources(":app"), BootFailureNetFirst.MAIN_IN_APP)
        val problems = BootFailureNetFirst.audit(main.takeIf { it.isFile }?.readText(), KotlinText.rel(map, main))
        assertEquals(emptyList<String>(), problems) {
            problems.joinToString(separator = "\n  - ", prefix = "BOOT FAILURE NET FIRST (JW-01) violated:\n  - ")
        }
    }

    @Test
    fun `the law reports wrong order, absence, and a net that survives only as a comment`() {
        val prepare = "fun prepare() {\n$PARSE_LINE}\n"
        val decoy = "fun unused() {\n$INSTALL_LINE}\n"
        mapOf(
            runDaemon(INSTALL_LINE + PARSE_LINE) to 0,
            runDaemon(INSTALL_LINE + "val start = prepare()\n") + prepare to 0,
            runDaemon(PARSE_LINE + INSTALL_LINE) to 1,
            runDaemon("val start = prepare()\n" + INSTALL_LINE) + prepare to 1,
            runDaemon(PARSE_LINE) to 1,
            runDaemon(INSTALL_LINE) to 1,
            runDaemon("// $INSTALL_LINE$PARSE_LINE") to 1,
            // An install in a function the start never enters orders nothing.
            decoy + runDaemon(PARSE_LINE + INSTALL_LINE) to 1,
            decoy + runDaemon(PARSE_LINE) to 1,
            INSTALL_LINE + PARSE_LINE to 1,
        ).forEach { (source, count) -> assertEquals(count, audit(source).size, source) }
        assertEquals(1, audit(null).size)
    }

    private fun runDaemon(body: String): String = "internal suspend fun runDaemon() {\n$body}\n"

    private fun audit(source: String?) = BootFailureNetFirst.audit(source, "app/src/main/kotlin/splice/app/Main.kt")

    private companion object {
        const val INSTALL_LINE = "Thread.setDefaultUncaughtExceptionHandler(bootFailureHandler(bootstrapPaths))\n"
        const val PARSE_LINE = "val loaded = TopologyLoader.loadForBoot(topologyPath)\n"
    }
}
