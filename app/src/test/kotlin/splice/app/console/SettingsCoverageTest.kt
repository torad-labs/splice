package splice.app.console

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.configuration.knobs.ConfigRoutes
import splice.http.JsonBody
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import java.nio.file.Path

class SettingsCoverageTest {
    @Test
    fun `the browser exercises exactly the settings the daemon applies live`(@TempDir dir: Path) {
        val config = ConfigService(StatePaths(baseOverride = dir), envReader = { null })
        val reply = Json.parseToJsonElement(ConfigRoutes(config, JsonBody()).configJson()).jsonObject
        val knobs = reply.getValue("knobs").jsonObject
        val live = knobs.filterValues { it.jsonObject.getValue("disposition").jsonPrimitive.content == "live" }
        val fixture = checkNotNull(javaClass.getResource("/settings-live.json")).readText()
        assertEquals(live.keys, Json.parseToJsonElement(fixture).jsonObject.keys)
    }
}
