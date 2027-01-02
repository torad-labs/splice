// A key an operator issued, as it arrives on stdin (docs/specs/server-mode.md, F7): checked against the server it is
// for before any of it is kept. `splice login <server> --key-stdin` and `splice join` take a key through here.
package splice.share.server

import splice.core.server.ProfileKey
import splice.core.server.RemoteAnswer

internal class IssuedKey(private val profiles: ServerProfiles) {
    /** Whose [key] is, as [origin]'s profile answers it; or why it is no key that server accepts. */
    suspend fun holder(origin: String, key: String): RemoteAnswer<ProfileKey> {
        if (key.isEmpty()) {
            return RemoteAnswer.Refused("no key arrived on stdin; pipe in the one the server's operator issued")
        }
        if (key.any { it !in '!'..'~' }) {
            return RemoteAnswer.Refused("what arrived on stdin is no key: it has a character no key holds")
        }
        return when (val read = profiles.read(origin, key)) {
            is RemoteAnswer.Refused -> RemoteAnswer.Refused("${read.why}; nothing of the key was kept")
            is RemoteAnswer.Had -> RemoteAnswer.Had(read.value.key)
        }
    }
}
