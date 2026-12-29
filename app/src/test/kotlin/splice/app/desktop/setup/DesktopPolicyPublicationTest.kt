// The console's Desktop policy given to a Claude Desktop whose configuration is on the door: what a publication says
// when that configuration can't be written, that a value put back to its default is tried again until it is, that the
// revision Desktop is waited for is one its configuration carries, and that Settings reads the value the configuration
// holds rather than the one splice would give it.
package splice.app.desktop.setup

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.ReadOnlyFolder
import splice.app.desktop.DaemonDesktop
import splice.app.models.PoolCatalogRosters
import splice.app.provider.ModelRosters
import splice.app.provider.ServingProviders
import splice.auth.EndpointModels
import splice.client.desktop.DesktopAppConfig
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.desktop.record.DesktopRecords
import splice.desktop.setup.DesktopAppLibrary
import splice.desktop.setup.DesktopPolicyOverrides
import splice.desktop.setup.DesktopPolicySettings
import splice.storage.config.StatePaths
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

internal class DesktopPolicyPublicationTest {
    @Test
    fun `a change the configuration can't take is refused with its library, and a reset is given once it can`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val desktop = PolicyDesktop(tmp).also { it.open() }
        desktop.overrides.write(JsonObject(mapOf(TIMEOUT to JsonPrimitive(600))))
        assertEquals(1, desktop.daemon.publishPolicy(emptySet()))
        assertEquals("600", desktop.applied(TIMEOUT))

        desktop.overrides.write(JsonObject(emptyMap()))
        desktop.readOnly {
            val refused = assertThrows(IOException::class.java) {
                runBlocking { desktop.daemon.publishPolicy(setOf(TIMEOUT)) }
            }
            assertTrue(desktop.library.toString() in refused.message.orEmpty(), refused.message)
            assertEquals(1, desktop.daemon.publishAgain().size, "the publish route has the library to name too")
        }
        assertEquals("600", desktop.applied(TIMEOUT))
        assertEquals("600", desktop.shown(TIMEOUT), "Settings says what Desktop still holds")

        assertEquals(emptyList<String>(), desktop.daemon.publishAgain())
        assertEquals("1800", desktop.applied(TIMEOUT), "the default, given at the next publication")
    }

    @Test
    fun `a refused change is waited for only once the configuration carries it`(@TempDir tmp: Path) = runBlocking {
        val desktop = PolicyDesktop(tmp).also { it.open() }
        val timeout = mapOf(TIMEOUT to JsonPrimitive(600))
        val both = JsonObject(timeout + (EFFORT to JsonPrimitive("low")))
        desktop.overrides.write(JsonObject(timeout))
        assertEquals(1, desktop.daemon.publishPolicy(emptySet()))
        val first = desktop.carriedRevision()
        assertEquals(first, desktop.recordedRevision())

        desktop.overrides.write(both)
        desktop.refusedChange()
        assertEquals(first, desktop.recordedRevision(), "no configuration carries another")
        desktop.overrides.write(JsonObject(timeout))
        assertEquals(0, desktop.daemon.publishPolicy(setOf(EFFORT)), "put back before it was ever given")
        assertEquals(first, desktop.recordedRevision())
        assertEquals(first, desktop.carriedRevision())

        desktop.overrides.write(both)
        desktop.refusedChange()
        assertEquals(emptyList<String>(), desktop.daemon.publishAgain())
        assertEquals("low", desktop.applied(EFFORT))
        assertNotEquals(first, desktop.recordedRevision(), "given now, so Desktop has yet to read it")
        assertEquals(desktop.carriedRevision(), desktop.recordedRevision())
    }

    @Test
    fun `Settings reads the value the applied configuration holds after a layer under it changed`(
        @TempDir tmp: Path,
    ) = runBlocking {
        val desktop = PolicyDesktop(tmp).also { it.open() }
        assertEquals("high", desktop.applied(EFFORT))

        desktop.claudeCodeEffort("low")
        assertEquals("low", desktop.shown(EFFORT, "default"))
        assertEquals("high", desktop.shown(EFFORT), "a configuration is filled, never overruled")

        desktop.overrides.write(JsonObject(mapOf(EFFORT to JsonPrimitive("low"))))
        assertEquals(1, desktop.daemon.publishPolicy(emptySet()))
        assertEquals("low", desktop.shown(EFFORT))
    }
}

/** A daemon's Desktop part with one Claude Desktop applying a configuration on its door, on a home whose Claude Code
 *  runs at high effort. */
private class PolicyDesktop(tmp: Path) {
    private val home = Files.createDirectories(tmp.resolve("home"))
    private val vars = mapOf("HOME" to home.toString(), "XDG_CONFIG_HOME" to tmp.resolve("config").toString())
    private val env = EnvReader { vars[it] }
    private val paths = StatePaths(baseOverride = tmp.resolve("state"), envReader = env, homeDir = home)
    private val app = DesktopAppConfig(env, osName = "Linux")
    private val configFile = app.file(CONFIG_ID)
    val library: Path = app.library
    val overrides = DesktopPolicyOverrides(paths.desktopPolicyOverridesFile)
    val daemon = DaemonDesktop(
        Topology(),
        paths,
        log = {},
        library = DesktopAppLibrary(app, managedPaths = emptyList(), overrides = overrides),
    )

    suspend fun open() {
        claudeCodeEffort("high")
        Files.createDirectories(library)
        Files.writeString(app.meta, """{"appliedId":"$CONFIG_ID","entries":[{"id":"$CONFIG_ID","name":"splice"}]}""")
        Files.writeString(configFile, """{"inferenceProvider":"gateway","inferenceGatewayBaseUrl":"$DOOR"}""")
        daemon.open(
            providers = ServingProviders { emptyList() },
            desktopOnly = ServingProviders { emptyList() },
            controlPort = CONTROL_PORT,
            rosters = ModelRosters(paths, LogSink {}, EndpointModels(env)),
            poolRosters = PoolCatalogRosters(emptyMap()) { null },
        )
    }

    fun claudeCodeEffort(level: String) {
        val settings = Files.createDirectories(home.resolve(".claude")).resolve("settings.json")
        Files.writeString(settings, """{"effortLevel":"$level"}""")
    }

    /** [block] while nothing can be written in Desktop's library, which can still be read. */
    suspend fun readOnly(block: suspend () -> Unit) {
        Files.setPosixFilePermissions(library, PosixFilePermissions.fromString("r-xr-xr-x"))
        try {
            ReadOnlyFolder.assumeRefuses(library)
            block()
        } finally {
            Files.setPosixFilePermissions(library, PosixFilePermissions.fromString("rwxr-xr-x"))
        }
    }

    /** The console's values published while the library can't be written. */
    suspend fun refusedChange() = readOnly {
        assertThrows(IOException::class.java) { runBlocking { daemon.publishPolicy(emptySet()) } }
    }

    /** The revision every request of a Desktop that loads the configuration carries. */
    fun carriedRevision(): String =
        Json.parseToJsonElement(Files.readString(configFile)).jsonObject
            .getValue("inferenceCustomHeaders").jsonObject
            .getValue("x-splice-desktop-config").jsonPrimitive.content

    /** The revision splice waits for a request to carry. */
    fun recordedRevision(): String? = DesktopRecords(paths.desktopFile) {}.get().configRevision

    /** The value Desktop's configuration holds for [key]. */
    fun applied(key: String): String =
        Json.parseToJsonElement(Files.readString(configFile)).jsonObject.getValue(key).jsonPrimitive.content

    /** What Settings shows as [key]'s [field]. */
    fun shown(key: String, field: String = "effective"): String =
        DesktopPolicySettings().snapshot(daemon.policyLayers, overrides.read(), restartRequired = false)
            .getValue("groups").jsonArray
            .flatMap { it.jsonObject.getValue("keys").jsonArray }
            .single { it.jsonObject.getValue("key").jsonPrimitive.content == key }
            .jsonObject.getValue(field).jsonPrimitive.content
}

private const val TIMEOUT = "mcpToolTimeoutSec"
private const val EFFORT = "defaultModelEffort"
private const val CONFIG_ID = "3f2504e0-4f89-41d3-9a0c-0305e82c3301"
private const val CONTROL_PORT = 3096
private const val DOOR = "http://127.0.0.1:$CONTROL_PORT/door"
