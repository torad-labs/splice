// NEW: Jan 2, 2027. One catalog. `GET /api/mods` lists every extension a running daemon has, whatever runs it: a
// TypeScript mod, a built-in mode, a JAR `[[mods.jar]]` pins, a JAR dropped into the mods folder, a trusted project's
// archive and a capability of splice.toml. `splice mod list` prints that list, and the routes that were there before
// answer as they did. All of it is asked of a daemon started here, over its control port.
package splice.app.modes

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.Daemon
import splice.app.DaemonProcess
import splice.app.DaemonStartup
import splice.app.mods.writeTrusts
import splice.core.testing.TestPorts
import splice.core.util.EnvReader
import splice.daemonclient.ControlPlaneClient
import splice.mods.command.ModCommand
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

private const val CAPABILITIES = """
[capabilities.ledger]
worker = { kind = "http", url = "http://127.0.0.1:8998/apply" }

[capabilities.brief]
worker = { kind = "mcp", server = "notes", tool = "brief" }
"""

/** The fields every entry of the catalog has, whatever kind it is. */
private val SHARED = setOf("id", "extension", "runtime", "runs", "declared")

class ExtensionCatalogTest {
    private val ownerFolder = PosixFilePermissions.fromString("rwx------")
    private val ownerFile = PosixFilePermissions.fromString("rw-------")

    @Test
    fun `the catalog lists every extension of every kind once, and the terminal prints the same list`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val home = Files.createDirectory(tmp.resolve("home")).toRealPath()
        val fixture = ModFixture(home)
        val dropped = drop(home)
        val pinned = modJar(name = "pinned")
        val pinnedFile = fixture.store("pinned.jar", pinned)
        val project = Files.createDirectory(tmp.resolve("alpha")).toRealPath()
        val archive = Files.createDirectories(project.resolve(".splice/mods")).resolve("local.jar")
        Files.write(archive, modJar(name = "local", kind = "mcp"))
        writeTrusts(home, listOf(project))
        val port = TestPorts.reserve()
        fixture.config(modRow("pinned", "path", "pinned.jar", pin(pinned)) + CAPABILITIES, "control_port = $port")
        val start = DaemonProcess().prepare(fixture.env)
        val daemon = Daemon(
            start.loaded.topology,
            start.statePaths,
            log = {},
            startup = DaemonStartup(modeBoot = start.boot.modes),
        )
        daemon.start()
        try {
            val key = Files.readString(start.statePaths.mgmtKeyFile).trim()
            fun ask(path: String) = requireNotNull(ControlPlaneClient.send("http://127.0.0.1:$port$path", "GET", key))
            fun read(path: String) = Json.parseToJsonElement(ask(path).body).jsonObject
            val before = read("/api/mods")
            requireNotNull(daemon.modes?.projectModes).catalog(project)
            val terminal = Terminal(home, fixture.state, port)
            terminal.run("install", board(tmp).toString())

            val rows = read("/api/modes").getValue("modes").jsonArray.map { it.jsonObject }
            val entries = read("/api/mods").getValue("mods").jsonArray.map { it.jsonObject }
            val byId = entries.associateBy { text(it, "id") }
            assertEquals(entries.size, byId.size, "no two entries share an id")
            entries.forEach { entry -> assertTrue(entry.keys.containsAll(SHARED), entry.toString()) }
            val board = typescript(byId)
            olderRows(rows, byId)
            ownArchives(byId, pinnedFile, dropped)
            val local = projectArchive(entries, rows, project, archive)
            capabilities(byId)

            val kinds = entries.groupingBy { text(it, "extension") }.eachCount()
            val expected = mapOf("mod" to 1, "mode" to rows.size + 1, "capability" to 2)
            assertEquals(expected, kinds, "nothing is listed twice")
            assertEquals(
                entries.filterNot { it === board || it === local },
                before.getValue("mods").jsonArray.map { it.jsonObject },
                "before the install and the project's first session the list was the same without those two",
            )

            // The routes that were there before answer as they did: one mod by name, and nothing else by that route.
            assertEquals("board", text(read("/api/mods/board"), "name"))
            assertEquals(404, ask("/api/mods/pinned").status, "a mode is not a TypeScript mod to look up by name")
            assertEquals(404, ask("/api/mods/ledger").status)

            val printed = terminal.run("list")
            printedList(printed, entries)
            assertTrue("local (project $project): mode (mcp); " in printed, printed)
        } finally {
            daemon.stop()
        }
    }

    /** The TypeScript mod keeps every field it had, and says how it runs and where its manifest is. */
    private fun typescript(byId: Map<String, JsonObject>): JsonObject {
        val board = byId.getValue("mod:board")
        assertEquals(listOf("mod", "ts", "its own Bun process"), texts(board, "extension", "runtime", "runs"))
        assertEquals(listOf("board", "1.2.3", "Track sessions."), texts(board, "name", "version", "description"))
        assertTrue(board.keys.containsAll(setOf("enabled", "state", "source", "linked", "capabilities")), "$board")
        assertEquals("installed", where(board))
        assertTrue(text(declared(board), "path").endsWith("board/.splice-mod/mod.json"), "$board")
        return board
    }

    /** Every mode of the older route is here once, as that route's own row with the shared fields added. */
    private fun olderRows(rows: List<JsonObject>, byId: Map<String, JsonObject>) {
        assertTrue(rows.isNotEmpty())
        rows.forEach { row ->
            assertTrue(row.keys.none(SHARED::contains), "the older route's row is as it was: $row")
            val entry = byId.getValue("mode:${text(row, "name")}")
            assertEquals(row, JsonObject(entry - SHARED), "the entry is the older route's row")
            assertEquals("mode", text(entry, "extension"))
        }
        val builtIn = rows.map { byId.getValue("mode:${text(it, "name")}") }.filter { where(it) == "splice.jar" }
        assertEquals(setOf("builtin"), builtIn.map { text(it, "runtime") }.toSet())
        assertEquals(setOf("door", "mcp"), builtIn.map { text(it, "kind") }.toSet(), "built-in modes of both kinds")
    }

    /** The two JARs this daemon loaded for itself: the one splice.toml pins and the one in the mods folder. */
    private fun ownArchives(byId: Map<String, JsonObject>, pinnedFile: Path, dropped: Path) {
        val pin = byId.getValue("mode:pinned")
        assertEquals(listOf("jar", "splice.toml", "mods.jar"), listOf(text(pin, "runtime"), where(pin), table(pin)))
        assertEquals(pinnedFile.toRealPath().toString(), text(declared(pin), "path"))
        val drop = byId.getValue("mode:dropped")
        assertEquals(listOf("jar", "mods-folder"), listOf(text(drop, "runtime"), where(drop)))
        assertEquals(dropped.toString(), text(declared(drop), "path"))
    }

    /** A trusted project's archive was listed by no route; it says whose it is and does not join the modes. */
    private fun projectArchive(
        entries: List<JsonObject>,
        rows: List<JsonObject>,
        project: Path,
        archive: Path,
    ): JsonObject {
        val local = entries.single { text(it, "project") == project.toString() && text(it, "extension") == "mode" }
        val facts = texts(local, "name", "kind", "runtime") + where(local)
        assertEquals(listOf("local", "mcp", "jar", "project"), facts)
        assertEquals(listOf(project.toString(), archive.toString()), texts(declared(local), "project", "path"))
        assertFalse(rows.any { text(it, "name") == "local" }, "the older route still lists the daemon's own modes")
        return local
    }

    /** The capabilities splice.toml declares, each with the worker that runs it. */
    private fun capabilities(byId: Map<String, JsonObject>) {
        val ledger = byId.getValue("capability:ledger")
        val facts = texts(ledger, "extension", "runtime") + where(ledger)
        assertEquals(listOf("capability", "http", "splice.toml"), facts)
        assertEquals("capabilities.ledger", table(ledger))
        assertEquals("http://127.0.0.1:8998/apply", text(ledger.getValue("worker").jsonObject, "url"))
        val brief = byId.getValue("capability:brief")
        assertEquals(listOf("mcp", "a tool of an MCP server Splice calls"), texts(brief, "runtime", "runs"))
        assertEquals(listOf("notes", "brief"), texts(brief.getValue("worker").jsonObject, "server", "tool"))
    }

    /** `splice mod list` prints one line for each entry of the route, with the route's own words under it. */
    private fun printedList(printed: String, entries: List<JsonObject>) {
        val lines = printed.lines()
        val named = lines.filterNot { it.startsWith("  ") }
        assertEquals(entries.size, named.size, printed)
        entries.forEachIndexed { at, entry ->
            val line = named[at]
            assertTrue(line.startsWith(text(entry, "name")), "entry $at of the route is line $at: $line")
            val about = "  Runs as ${text(entry, "runs")}. Declared in ${text(declared(entry), "text")}."
            assertEquals(about, lines[lines.indexOf(line) + 1], printed)
        }
        assertTrue(named.first().startsWith("board 1.2.3:"), "a TypeScript mod keeps the line it had: $printed")
        assertTrue("pinned: mode (door); " in printed, printed)
        assertTrue("ledger: capability; " in printed, printed)
    }

    /** A JAR a person dropped into their own mods folder, private to them as Splice requires. */
    private fun drop(home: Path): Path {
        val folder = Files.createDirectories(home.resolve(".splice/mods"))
        listOf(folder, folder.parent).forEach { Files.setPosixFilePermissions(it, ownerFolder) }
        val jar = Files.write(folder.resolve("dropped.jar"), modJar(name = "dropped"))
        Files.setPosixFilePermissions(jar, ownerFile)
        return jar
    }

    /** The folder of a TypeScript mod, as `splice mod install` takes it. */
    private fun board(tmp: Path): Path {
        val source = tmp.resolve("board")
        val manifest = """{"name":"board","version":"1.2.3","description":"Track sessions.","capabilities":[]}"""
        Files.writeString(Files.createDirectories(source.resolve(".splice-mod")).resolve("mod.json"), manifest)
        return source
    }

    private fun text(row: JsonObject, key: String): String = (row[key] as? JsonPrimitive)?.content.orEmpty()

    private fun texts(row: JsonObject, vararg keys: String): List<String> = keys.map { text(row, it) }

    private fun declared(row: JsonObject): JsonObject = row.getValue("declared").jsonObject

    private fun where(row: JsonObject): String = declared(row).getValue("where").jsonPrimitive.content

    private fun table(row: JsonObject): String = text(declared(row), "table")

    /** `splice mod` as a terminal on this machine runs it, against the daemon on [port]. */
    private class Terminal(home: Path, state: Path, port: Int) {
        private val output = mutableListOf<String>()
        private val errors = mutableListOf<String>()
        private val env = mapOf(
            "HOME" to home.toString(),
            "SPLICE_STATE_DIR" to state.toString(),
            "SPLICE_CONFIG" to home.resolve("splice.toml").toString(),
            "SPLICE_BUN" to home.resolve("no-bun").toString(),
            "SPLICE_CONTROL_PORT" to port.toString(),
        )
        private val command = ModCommand(EnvReader(env::get), { output.add(it) }, { errors.add(it) })

        fun run(vararg args: String): String {
            output.clear()
            assertEquals(0, command.run(args.toList()), errors.toString())
            return output.joinToString("\n")
        }
    }
}
