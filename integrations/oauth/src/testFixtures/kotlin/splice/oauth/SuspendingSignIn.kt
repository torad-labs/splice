package splice.oauth

import splice.core.terminal.TerminalOutput
import java.nio.file.Path

/** [SignInPersistence.persist] in the caller's own coroutine: started undispatched, it runs up to the credential's lock
 *  and is still active only because another holder has it. */
suspend fun SignInPersistence.persistSuspending(path: Path, authJson: String, account: OAuthLoginAccount?): Boolean =
    LoginIo(TerminalOutput {}).persistIfSignedIn(path, authJson, account)
