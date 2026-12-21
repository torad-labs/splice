package splice.app.provider

import splice.auth.OAuthLoginChoice
import splice.auth.OAuthLoginSpecs
import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthKind
import splice.oauth.codex.LoginCodex
import splice.oauth.grok.LoginGrok
import splice.oauth.kimi.LoginKimi
import splice.oauth.muse.LoginMuse
import java.nio.file.Path

/** Provider selection is identical for terminal, setup, and Console sign-ins. */
internal class ProviderLoginSpecs : OAuthLoginSpecs {
    override fun spec(
        kind: AuthKind.OAuth,
        head: String,
        file: Path,
        label: String?,
        output: TerminalOutput,
    ): OAuthLoginChoice = when (kind) {
        AuthKind.ChatgptOAuth -> OAuthLoginChoice.Browser(LoginCodex().spec(head, file, label))
        AuthKind.GrokOAuth -> OAuthLoginChoice.Browser(LoginGrok().spec(head, file, label))
        AuthKind.KimiOAuth -> OAuthLoginChoice.Device(LoginKimi().spec(head, file, label))
        AuthKind.MuseOAuth -> OAuthLoginChoice.Device(LoginMuse(output).spec(head, file, label))
    }
}
