package splice.app.mods

import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.mods.install.ModInstall
import splice.mods.install.ModRefusal
import splice.mods.install.ModSwitch
import splice.mods.run.ModSurface
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission.GROUP_WRITE
import java.nio.file.attribute.PosixFilePermission.OTHERS_WRITE
import java.nio.file.attribute.PosixFilePermissions

private const val READER = "reader"
private const val VALUE = "value.txt"
private const val ORIGINAL = "first"
private const val GLOBAL = ".splice/mods"

class ModFolderWatchTest {
    @TempDir lateinit var home: Path
    private val directoryMode = PosixFilePermissions.fromString("rwx------")
    private val fileMode = PosixFilePermissions.fromString("rw-------")

    @BeforeEach
    fun privateHome() {
        Files.setPosixFilePermissions(home, directoryMode)
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a new global folder serves without an install and disappears when moved away`() = testApplication {
        val rig = RunnerTestRig(home)
        application { routing { rig.mount.register(this) } }
        rig.runner.start()
        try {
            val source = move(fixture(rig, READER), "some-folder")
            val surface = live(rig)
            assertEquals(JsonPrimitive(ORIGINAL), answer(surface))
            val row = rig.rows(client).single()
            assertEquals(JsonPrimitive(source.toString()), row["source"])
            assertEquals(JsonPrimitive("running"), row["state"])
            assertTrue(rig.mods.presence.value)
            assertThrows(ModRefusal::class.java) { rig.mods.remove(READER) }
            assertThrows(ModRefusal::class.java) { rig.mods.switch(READER, ModSwitch(false, false)) }
            assertFalse(Files.exists(rig.paths.modsDir.resolve("mods.json")))
            assertFalse(Files.exists(rig.paths.modsDir.resolve("installed")))
            Files.move(source, home.resolve("away"))
            rig.eventually { true.takeIf { rig.rows(client).isEmpty() } }
            assertFalse(rig.mods.presence.value)
            assertTrue(rig.runner.surfaces().isEmpty())
            assertWithdrawn(surface)
        } finally {
            rig.runner.stop()
        }
    }

    @Test
    fun `a folder whose manifest is deleted stops serving, and serves again once it is back`() = testApplication {
        val rig = RunnerTestRig(home)
        application { routing { rig.mount.register(this) } }
        val manifest = move(fixture(rig, READER), READER).resolve(".splice-mod/mod.json")
        rig.runner.start()
        try {
            val surface = live(rig)
            val kept = Files.readString(manifest)
            Files.delete(manifest)
            rig.eventually { true.takeIf { rig.rows(client).isEmpty() } }
            assertWithdrawn(surface)

            Files.writeString(manifest, kept)
            Files.setPosixFilePermissions(manifest, fileMode)
            assertEquals(JsonPrimitive(ORIGINAL), answer(live(rig, surface)))
        } finally {
            rig.runner.stop()
        }
    }

    @Test
    fun `failed import and failed start preserve the working snapshot until a good edit boots`() = testApplication {
        val rig = RunnerTestRig(home)
        val source = move(fixture(rig, READER), READER)
        rig.runner.start()
        try {
            val original = live(rig)
            val hooks = source.resolve("hooks/register.ts")
            val working = Files.readString(hooks)
            Files.writeString(hooks, """throw Error("broken import");""")
            Files.writeString(source.resolve(VALUE), "replacement")
            rig.eventually { rig.log(READER).takeIf { "broken import" in it } }
            assertEquals(JsonPrimitive(ORIGINAL), answer(original))
            Files.writeString(
                hooks,
                """export function register(on) {
                on("mod.start", () => { throw Error("broken start"); });
            }""",
            )
            rig.eventually { rig.log(READER).takeIf { "could not load: mod.start: broken start" in it } }
            assertEquals(JsonPrimitive(ORIGINAL), answer(original))
            Files.writeString(hooks, working)
            val updated = live(rig, original)
            assertEquals(JsonPrimitive("replacement"), answer(updated))
            assertWithdrawn(original)
        } finally {
            rig.runner.stop()
        }
    }

    @Test
    fun `an accepted command completes on its old files while new commands see a changed asset`() = testApplication {
        val rig = RunnerTestRig(home)
        val source = move(fixture(rig, READER), READER)
        rig.runner.start()
        try {
            val original = live(rig)
            coroutineScope {
                val pending = async { answer(original, "hold") }
                rig.eventually { rig.log(READER).takeIf { "holding command" in it } }
                Files.writeString(source.resolve(VALUE), "second")
                val updated = live(rig, original)
                assertEquals(JsonPrimitive("second"), answer(updated))
                assertWithdrawn(original)
                Files.writeString(rig.paths.modsDir.resolve("data/reader/release"), "")
                assertEquals(JsonPrimitive(ORIGINAL), pending.await())
            }
            rig.eventually { rig.log(READER).takeIf { "retired first" in it } }
        } finally {
            rig.runner.stop()
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `only direct real folders enter the catalog and a disabled install reserves its name`() = testApplication {
        val rig = RunnerTestRig(home)
        application { routing { rig.mount.register(this) } }
        val source = move(fixture(rig, READER), "collision")
        val managed = fixture(rig, READER)
        rig.mods.install(ModInstall(managed, false, null))
        rig.mods.switch(READER, ModSwitch(false, false))
        val state = rig.paths.modsDir.resolve("mods.json")
        val before = Files.readString(state)
        val global = source.parent
        Files.createSymbolicLink(global.resolve("linked"), fixture(rig, "linked"))
        val symlink = move(fixture(rig, "indirect"), "indirect")
        Files.createSymbolicLink(symlink.resolve("extra"), managed.resolve(VALUE))
        val container = Files.createDirectory(global.resolve("container"))
        Files.setPosixFilePermissions(container, directoryMode)
        Files.move(fixture(rig, "nested"), container.resolve("nested"))
        move(fixture(rig, "visible"), "visible")
        rig.runner.start()
        try {
            rig.eventually { rig.runner.surfaces().singleOrNull()?.takeIf { it.name == "visible" } }
            val rows = rig.rows(client).associateBy { it["name"] }
            assertEquals(setOf(JsonPrimitive(READER), JsonPrimitive("visible")), rows.keys)
            assertEquals(JsonPrimitive(false), rows.getValue(JsonPrimitive(READER))["enabled"])
            assertEquals(before, Files.readString(state))
        } finally {
            rig.runner.stop()
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a writable package directory or hook stays out until its permissions are repaired`() = testApplication {
        val rig = RunnerTestRig(home)
        application { routing { rig.mount.register(this) } }
        val group = move(fixture(rig, "group"), "a")
        val hook = move(fixture(rig, "other"), "b").resolve("hooks/register.ts")
        Files.setPosixFilePermissions(group, directoryMode + GROUP_WRITE)
        Files.setPosixFilePermissions(hook, fileMode + OTHERS_WRITE)
        // The last folder in scan order gives a positive signal that both refusals have been evaluated.
        val sentinel = "sentinel"
        move(fixture(rig, sentinel), "z")
        rig.runner.start()
        try {
            rig.eventually { rig.runner.surfaces().find { it.name == sentinel } }
            assertEquals(listOf(JsonPrimitive(sentinel)), rig.rows(client).map { it["name"] })
            Files.setPosixFilePermissions(group, directoryMode)
            Files.setPosixFilePermissions(hook, fileMode)
            val expected = setOf("group", "other", sentinel)
            val live = rig.eventually {
                rig.runner.surfaces().takeIf { surfaces -> surfaces.map(ModSurface::name).toSet() == expected }
            }
            live.forEach { assertEquals(JsonPrimitive(ORIGINAL), answer(it)) }
        } finally {
            rig.runner.stop()
        }
    }

    @Test
    fun `copies a killed daemon left are deleted once every earlier mod has ended`() = runBlocking {
        val earlier = RunnerTestRig(home)
        move(fixture(earlier, READER), READER)
        val later = RunnerTestRig(home)
        val copies = home.resolve("state/mods/generations")
        earlier.runner.start()
        try {
            val surface = live(earlier)
            val left = Files.createDirectories(copies.resolve(".generation-left/hooks"))
            Files.writeString(left.resolve("register.ts"), "")
            Files.setPosixFilePermissions(left, PosixFilePermissions.fromString("r-x------"))
            later.runner.start()
            try {
                assertEquals(JsonPrimitive(ORIGINAL), answer(surface))
                assertTrue(Files.exists(left), "nothing is deleted while a mod of the earlier daemon runs")
                earlier.runner.stop()
                later.eventually { true.takeIf { Files.notExists(left.parent) } }
                assertEquals(JsonPrimitive(ORIGINAL), answer(live(later)), "this daemon's own copy stays")
            } finally {
                later.runner.stop()
            }
        } finally {
            earlier.runner.stop()
        }
    }

    @Test
    fun `copies a killed daemon left are deleted while no mod is installed`() = runBlocking {
        val rig = RunnerTestRig(home)
        val left = Files.createDirectories(home.resolve("state/mods/generations/.generation-left"))
        val runs = Files.createDirectories(home.resolve("state/mods/run"))
        val ended = """{"pid":${ProcessHandle.current().pid()},"birth":"2020-01-01T00:00:00Z"}"""
        Files.writeString(runs.resolve("$READER.json"), ended)
        try {
            // Sessions are recovered only once a mod is installed, so this job never completes.
            rig.runner.start(recoveredSessions = Job())
            rig.eventually { Unit.takeIf { Files.notExists(left) } }
        } finally {
            rig.runner.stop()
        }
    }

    private fun move(folder: Path, name: String): Path {
        val global = Files.createDirectories(home.resolve(GLOBAL))
        Files.setPosixFilePermissions(global.parent, directoryMode)
        Files.setPosixFilePermissions(global, directoryMode)
        return Files.move(folder, global.resolve(name))
    }

    private suspend fun live(rig: RunnerTestRig, prior: ModSurface? = null): ModSurface =
        rig.eventually { rig.runner.surfaces().singleOrNull()?.takeUnless { it === prior } }

    private suspend fun assertWithdrawn(surface: ModSurface) {
        try {
            error("stale handle answered: ${answer(surface)}")
        } catch (refusal: ModRefusal) {
            assertEquals(ModRefusal.Kind.CONFLICT, refusal.kind)
        }
    }

    private suspend fun answer(surface: ModSurface, input: String = "") = surface.request(
        "command.run",
        buildJsonObject {
            put("command", "read")
            put("args", input)
        },
    ).jsonObject.getValue("text")

    private fun fixture(rig: RunnerTestRig, name: String): Path {
        val folder = rig.fixture(
            name,
            """
            import { existsSync, readFileSync } from "node:fs";
            const read = () => readFileSync("value.txt", "utf8");
            export function register(on) {
              on("command.run", { command: "read" }, async ($, e) => {
                if (e.args === "hold") {
                  $.log("holding command");
                  while (!existsSync(Bun.env.SPLICE_MOD_DATA + "/release")) await Bun.sleep(10);
                }
                return { text: read() };
              });
              on("mod.stop", $ => { $.log("retired " + read()); });
            }
            """.trimIndent(),
        )
        Files.writeString(folder.resolve(VALUE), ORIGINAL)
        Files.writeString(
            folder.resolve(".splice-mod/mod.json"),
            """{"name":"$name","version":"1.0.0","description":"Read an asset.",
                "capabilities":["watch-sessions","watch-turns","run-commands"],
                "commands":[{"name":"read","description":"Read."}]}""",
        )
        Files.walk(folder).use { tree ->
            tree.forEach { Files.setPosixFilePermissions(it, if (Files.isDirectory(it)) directoryMode else fileMode) }
        }
        return folder
    }
}
