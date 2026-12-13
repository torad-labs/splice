package splice.app.console

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.config.Knob

/** The console owns placement and ordering. Defaults come from GET /api/config, not a second catalog. */
class SettingsCoverageTest {
    @Test
    fun `every knob the daemon takes live has a place on the Settings page`() {
        val model = checkNotNull(javaClass.getResource("/console/deck-settings-model.js")).readText()
        val settings = checkNotNull(Regex("""const SETTINGS = \[([^]]+)]""").find(model)) {
            "deck-settings-model.js has no settings inventory"
        }
        val placed = Regex("""'([a-zA-Z0-9]+)'""").findAll(settings.groupValues[1]).map { it.groupValues[1] }.toSet()
        val undrawn = Knob.entries.filter { !it.restartRequired && it.key !in placed }.map { it.key }
        assertEquals(emptyList<String>(), undrawn, "live knobs with no place on Settings")
    }
}
