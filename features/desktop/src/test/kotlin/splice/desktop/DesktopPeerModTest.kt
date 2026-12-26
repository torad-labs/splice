package splice.desktop

import checks.Checks
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS

@EnabledOnOs(OS.LINUX)
internal class DesktopPeerModTest {
    @Test
    fun `project mail binds to a live selected chat and isolates inbox acknowledgements`() {
        Checks.fixtures(emptyArray())
    }
}
