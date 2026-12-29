// Request and outcome types for PeerStore, separated by concern (ConcentrationLawTest).
package splice.sessions.peer.store

import splice.sessions.peer.codex.NativeProcess
import java.nio.file.Path

/** What a register asks for. [cwd] is absolute; [sendTo] is `["*"]` or names and session ids. */
public data class PeerRequest(
    val name: String,
    val cwd: String,
    val sendTo: List<String>,
    val owner: NativeProcess? = null,
    val nativeInbox: Boolean = false,
    val harness: String? = null,
    val label: PeerLabel = PeerLabel(),
)

/** Why a register was refused: a request that can never succeed, or a name that is reserved or taken (400 and 409). */
public enum class PeerRefusal { INVALID, TAKEN }

/** What a register did to the peer it answers: made it, brought the one there up to date, or found it as asked. */
public enum class RegisterOutcome { CREATED, UPDATED, SAME }

/** The answer to a register: the peer and its key file, or why not. */
public sealed class PeerRegistration {
    public data class Registered(
        val config: PeerConfig,
        val keyFile: Path,
        val outcome: RegisterOutcome = RegisterOutcome.CREATED,
    ) : PeerRegistration()

    public data class Refused(val why: PeerRefusal, val reason: String) : PeerRegistration()
}

/** One change to a peer's own files, made while the store changes nothing else ([PeerStore.changing]). */
internal fun interface PeerFileChange {
    fun make()
}

/** The webhook files a set wrote; never their contents. */
public data class WebhookFiles(val secretFile: Path, val bearer: Boolean)
