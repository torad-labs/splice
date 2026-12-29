// The login Claude Code itself signed in, as the row tests see it; every value is synthetic.
package splice.accounts.claude

internal fun signedInNativeClaude() = ClaudeLoginPlaceView(
    ClaudeLoginPlaceId.NATIVE,
    "claude-splice",
    ClaudeLoginCredential("/synthetic/native/.credentials.json", true),
    ClaudeLoginIdentity(ClaudeAccountIdentity("native-account", "native@synthetic.test")),
    null,
    ClaudeLoginStanding(null, null),
)
