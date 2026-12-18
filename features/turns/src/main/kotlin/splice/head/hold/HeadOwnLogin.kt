// NEW (Dec 17, 2026): what a turn ending on a head's own login says about that login, for a head with no pool.
package splice.head.hold

import splice.core.auth.AuthProvider
import splice.core.failure.AccountBlock
import splice.core.failure.LoginOwner
import splice.upstream.retry.OwnLoginBlock

/** The one login a head with no pool sends its turns on ([auth]), and the block its provider put on it ([blocks]). A
 *  pooled turn tells its account instead (AccountSelection). */
internal class HeadOwnLogin(private val auth: AuthProvider, private val blocks: OwnLoginBlock) {
    /** The provider refused the login until its owner acts. A login the client sends is the client's, and the head
     *  holds nothing for it: the next client may send another. */
    fun refused(block: AccountBlock) {
        if (auth.owner == LoginOwner.SPLICE) blocks.refused(block, auth.observedAccountRef())
    }

    /** The provider refused the login's credential (a 401 no renewal cured). Only splice's own login is kept. */
    fun rejected() {
        if (auth.owner == LoginOwner.SPLICE) blocks.rejected(auth.observedCredentialKey())
    }

    /** A turn on the login was served: its provider takes it again, and the block ends. */
    fun served() {
        blocks.served()
    }
}
