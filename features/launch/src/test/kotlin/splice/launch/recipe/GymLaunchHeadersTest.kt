package splice.launch.recipe

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.core.util.EnvReader

class GymLaunchHeadersTest {
    @Test
    fun `a nested launch keeps user headers but no inherited local correlation`() {
        val given = "x-team: demo\nX-Splice-Gym-Future: sentinel\nx-splice-session-id: test\nX-Splice-Gym-Proof: secret"
        val env = LaunchAmbient(EnvReader { null }).customHeaders(null, emptyList(), given)
        assertEquals("x-team: demo", env["ANTHROPIC_CUSTOM_HEADERS"])
    }
}
