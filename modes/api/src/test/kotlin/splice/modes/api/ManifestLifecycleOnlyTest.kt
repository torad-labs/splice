// Request-lifecycle-only (zero-tools, no-UI) mode manifest checks: `tools` (and `server` for door modes) may be
// omitted or empty when hooks or routes are declared; an empty mode with no tools, no hooks and no routes is rejected,
// and an mcp mode without tools or resources is rejected.
package splice.modes.api

import kotlinx.serialization.json.buildJsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.wire.HttpStatus
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.Path

class ManifestLifecycleOnlyTest {
    private class HookOnlyMode : Mode, ModeHooks {
        override fun hook(call: ModeHookCall): ModeHookAnswer = ModeHookAnswer.Pass
    }

    private class RouteOnlyMode : Mode {
        override val routes: List<ModeRoute> = listOf(
            ModeRoute("GET", "/api/demo/ping") { ModeResponse(HttpStatus.OK, buildJsonObject {}) },
        )
    }

    private class PlainMode : Mode

    private fun check(
        root: Path,
        manifestToml: String,
        handler: Mode,
        folderName: String = "demo",
    ): Pair<FoundMode?, List<String>> {
        val dir = root.resolve("splice-modes").resolve(folderName)
        Files.createDirectories(dir)
        Files.writeString(dir.resolve("mode.toml"), manifestToml)
        return URLClassLoader(arrayOf(root.toUri().toURL()), null).use { loader ->
            val handlers = mapOf(handler.javaClass.name to handler)
            ManifestCheck(ModeFolder(folderName, loader), handlers).check()
        }
    }

    @Test
    fun `hook-only door mode with explicit empty tools and omitted server loads cleanly`(@TempDir tmp: Path) {
        val handler = HookOnlyMode()
        val (mode, faults) = check(
            tmp,
            """
            name = "demo"
            summary = "Hook-only demo."
            handler = "${handler.javaClass.name}"
            kind = "door"
            tools = []
            on = false

            [hooks.session_start]
            timeout_s = 5
            on_failure = "open"
            """.trimIndent(),
            handler,
        )

        assertEquals(emptyList<String>(), faults)
        val found = checkNotNull(mode)
        assertEquals("demo", found.manifest.server)
        assertEquals(emptyList<ModeTool>(), found.tools)
        assertEquals(emptyList<ModeResource>(), found.resources)
        assertEquals(listOf(ModeHookMoment.SESSION_START), found.hooks.map { it.moment })
        assertTrue(found.lifecycleOnly)
    }

    @Test
    fun `hook-only door mode with omitted tools and omitted server loads cleanly`(@TempDir tmp: Path) {
        val handler = HookOnlyMode()
        val (mode, faults) = check(
            tmp,
            """
            name = "demo"
            summary = "Hook-only without tools key."
            handler = "${handler.javaClass.name}"
            kind = "door"

            [hooks.request]
            timeout_s = 10
            """.trimIndent(),
            handler,
        )

        assertEquals(emptyList<String>(), faults)
        val found = checkNotNull(mode)
        assertEquals("demo", found.manifest.server)
        assertTrue(found.tools.isEmpty())
        assertTrue(found.lifecycleOnly)
        assertEquals(listOf(ModeHookMoment.REQUEST), found.hooks.map { it.moment })
        assertTrue(handler.answer(dummyCall()) is ModeAnswer.Error)
    }

    @Test
    fun `mode with neither tools nor hooks nor routes is rejected`(@TempDir tmp: Path) {
        val handler = PlainMode()
        val (mode, faults) = check(
            tmp,
            """
            name = "demo"
            summary = "Empty demo."
            handler = "${handler.javaClass.name}"
            kind = "door"
            tools = []
            """.trimIndent(),
            handler,
        )

        assertNull(mode)
        assertTrue(faults.any { "no tools, no hooks and no routes" in it }, faults.joinToString("\n"))
    }

    @Test
    fun `route-only door mode with no tools and no hooks loads cleanly`(@TempDir tmp: Path) {
        val handler = RouteOnlyMode()
        val (mode, faults) = check(
            tmp,
            """
            name = "demo"
            summary = "Route-only demo."
            handler = "${handler.javaClass.name}"
            kind = "door"
            """.trimIndent(),
            handler,
        )

        assertEquals(emptyList<String>(), faults)
        val found = checkNotNull(mode)
        assertTrue(found.tools.isEmpty())
        assertTrue(found.hooks.isEmpty())
        assertFalse(found.lifecycleOnly)
    }

    @Test
    fun `mcp mode without tools or resources is rejected even when hooks are present`(@TempDir tmp: Path) {
        val handler = HookOnlyMode()
        val (mode, faults) = check(
            tmp,
            """
            name = "demo"
            summary = "Invalid empty mcp mode."
            server = "demo"
            handler = "${handler.javaClass.name}"
            kind = "mcp"
            tools = []

            [hooks.session_start]
            timeout_s = 5
            """.trimIndent(),
            handler,
        )

        assertNull(mode)
        assertTrue(faults.any { "an mcp mode needs at least one tool or resource" in it }, faults.joinToString("\n"))
    }

    @Test
    fun `mode declaring tools still requires server`(@TempDir tmp: Path) {
        val handler = PlainMode()
        val (mode, faults) = check(
            tmp,
            """
            name = "demo"
            summary = "Missing server."
            handler = "${handler.javaClass.name}"
            tools = ["ping"]
            """.trimIndent(),
            handler,
        )

        assertNull(mode)
        assertTrue(faults.any { "server is missing" in it }, faults.joinToString("\n"))
    }

    @Test
    fun `in-process hook whose handler does not implement ModeHooks is rejected`(@TempDir tmp: Path) {
        val handler = PlainMode()
        val (mode, faults) = check(
            tmp,
            """
            name = "demo"
            summary = "Missing ModeHooks."
            handler = "${handler.javaClass.name}"
            kind = "door"

            [hooks.session_start]
            timeout_s = 5
            """.trimIndent(),
            handler,
        )

        assertNull(mode)
        assertTrue(faults.any { "is not a ModeHooks" in it }, faults.joinToString("\n"))
    }

    private fun dummyCall(): ModeCall = ModeCall(
        tool = "unknown",
        input = buildJsonObject {},
        session = ModeSession("s1", null, "head", "model", ModeCaller.DOOR),
        store = object : ModeStore {
            override fun read(session: String): String? = null
            override fun write(session: String, text: String) = Unit
        },
    )
}
