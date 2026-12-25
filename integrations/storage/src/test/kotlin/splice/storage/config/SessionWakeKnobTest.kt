package splice.storage.config

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

class SessionWakeKnobTest {
    @Test
    fun `an install only lists the sessions it would wake until the setting says otherwise`(@TempDir dir: Path) {
        val paths = StatePaths(baseOverride = dir.resolve("state"))
        val service = ConfigService(paths, envReader = { null })
        assertEquals("list", service.getConfig().sessionWake)

        val written = service.patch(mapOf("sessionWake" to "on"))
        assertFalse("sessionWake" in written.restartRequired, "every wake reads the setting live")
        assertEquals("on", service.getConfig().sessionWake)

        service.patch(mapOf("sessionWake" to "sometimes"))
        assertEquals("on", service.getConfig().sessionWake, "an unknown word changes nothing")
        assertEquals("on", ConfigService(paths, envReader = { null }).getConfig().sessionWake)
    }
}
