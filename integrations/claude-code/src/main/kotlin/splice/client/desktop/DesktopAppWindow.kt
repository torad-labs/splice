// Desktop app-mode window resolution: honors explicit `[desktop]` config in splice.toml, explicit `[1m]` /
// `context-1m-` opt-in, and the model's advertised `/v1/models` window as a non-discounting upper bound.
// Never assumes a hardcoded 200k or model-name 1M window when `[desktop]` is absent.
package splice.client.desktop

import splice.core.model.CLAUDE_CODE_ONE_MILLION
import splice.core.model.ClientWindow
import splice.core.topology.desktop.DesktopConfig

public class DesktopAppWindow(private val desktop: DesktopConfig = DesktopConfig()) {
    /** Whether a request carrying [header] (its [APP_MODE_HEADER]) is one of Claude Desktop's in app mode. */
    public fun app(header: String?): Boolean = header?.trim().equals(APP_MODE, ignoreCase = true)

    /** The Code tab's stated divisor or advertised bound; null when no file/request/catalog window applies. */
    public fun of(
        header: String?,
        beta: String?,
        model: String,
        publishedWindow: Long = 0,
        runtimeWindow: Long? = null,
    ): ClientWindow? {
        if (!app(header)) return null
        val million = model.endsWith("[1m]", ignoreCase = true) ||
            beta.orEmpty().split(',').any { it.trim().startsWith(MILLION_WINDOW_BETA) }
        if (million) return ClientWindow.Stated(desktop.codeWindow1m ?: CLAUDE_CODE_ONE_MILLION)
        val advertised = maxOf(discoverable(publishedWindow), discoverable(runtimeWindow ?: 0))
        val configured = desktop.codeWindow
        return if (configured != null) {
            configuredWindow(configured, publishedWindow, advertised)
        } else {
            advertised.takeIf { it > 0 }?.let(ClientWindow::Bound)
        }
    }

    private fun configuredWindow(configured: Long, publishedWindow: Long, advertised: Long): ClientWindow {
        val millionBar = desktop.millionVariantBar
        return if (maxOf(publishedWindow, advertised) >= millionBar) {
            ClientWindow.Bound(maxOf(advertised, millionBar))
        } else {
            ClientWindow.Stated(configured)
        }
    }

    private fun discoverable(window: Long): Long = window.takeIf { it <= MAX_DISCOVERY_WINDOW } ?: 0
}

/** The request header Claude Code names its betas in. */
public const val ANTHROPIC_BETA_HEADER: String = "anthropic-beta"

// The beta Claude Code asks for the 1M variant with.
private const val MILLION_WINDOW_BETA = "context-1m-"

// Claude Code ignores larger runtime window declarations in its discovery reader.
private const val MAX_DISCOVERY_WINDOW = 10_000_000L
