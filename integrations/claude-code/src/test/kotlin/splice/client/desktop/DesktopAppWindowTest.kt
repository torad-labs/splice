// Desktop app-mode window resolution (DesktopAppWindow): no hardcoded 200k or model-name 1M assumptions when
// `[desktop]` is absent; explicit `[desktop]` values, `[1m]`/`context-1m-` opt-in, and larger advertised runtime
// windows are honored cleanly.
package splice.client.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import splice.core.model.ClientWindow
import splice.core.topology.desktop.DesktopConfig

class DesktopAppWindowTest {
    private val app = "app"

    @Test
    fun `an unconfigured app-mode request makes no hardcoded 200k assumption and honors explicit 1m opt-in`() {
        val windows = DesktopAppWindow()
        val million = ClientWindow.Stated(1_000_000)
        assertNull(windows.of(app, null, "gateway-row"))
        assertEquals(ClientWindow.Bound(294_912), windows.of(app, null, "gateway-row", publishedWindow = 294_912))
        assertEquals(million, windows.of(app, "context-1m-2025-08-07", "claude-opus-5-5"))
        assertEquals(million, windows.of(app, null, "gpt-6-sol[1m]"))
        assertEquals(
            ClientWindow.Bound(2_000_000),
            windows.of(app, null, "gateway-row", publishedWindow = 1_000_000, runtimeWindow = 2_000_000),
        )
    }

    @Test
    fun `a configured pair is the window an app-mode request holds`() {
        val windows = DesktopAppWindow(DesktopConfig(codeWindow = 320_000, codeWindow1m = 640_000))
        val million = ClientWindow.Stated(640_000)
        val beta = "claude-code-20250219,context-1m-2025-08-07"
        assertEquals(ClientWindow.Stated(320_000), windows.of(app, "claude-code-20250219", "gateway-row"))
        assertEquals(million, windows.of(app, beta, "claude-opus-5-5"))
        assertEquals(million, windows.of(app, null, "gpt-6-sol[1M]"))
    }

    @Test
    fun `no hardcoded model-name 1m regex overrides an explicit desktop config`() {
        val windows = DesktopAppWindow(DesktopConfig(codeWindow = 320_000, codeWindow1m = 640_000))
        assertEquals(ClientWindow.Stated(320_000), windows.of(app, null, "claude-fable-5-2", publishedWindow = 200_000))
        assertEquals(ClientWindow.Stated(320_000), windows.of(app, null, "claude-haiku-4-5", publishedWindow = 200_000))
        assertEquals(ClientWindow.Bound(640_000), windows.of(app, null, "gateway-row", publishedWindow = 640_000))
    }

    @Test
    fun `a request that is not app mode's holds no window of Desktop's`() {
        val windows = DesktopAppWindow(DesktopConfig(codeWindow = 320_000, codeWindow1m = 640_000))
        assertNull(windows.of(null, "context-1m-2025-08-07", "gpt-6-sol[1m]"))
        assertNull(windows.of("terminal", null, "claude-opus-5-5"))
    }
}
