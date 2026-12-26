// NEW (Dec 17, 2026): the block a provider put on a head's one login, for a head that holds no pool.
//
// A pooled login keeps the block its provider put on it until its owner acts (AccountCredentialEligibility), and the
// accounts report reads it there. A head with no pool had nowhere to keep it: on Dec 17, 2026 xAI refused a single-key
// head's turn with its plan having no access, the person read the right sentence, and `splice accounts` still listed
// the login open beside that refusal. This keeps the same block for that one login, in the login-hold file its head's
// store keeps beside the provider's word (ProviderHoldStore.loginHold), so a restart still reads it.
package splice.upstream.retry

import splice.core.failure.AccountBlock
import splice.core.util.WallClock

/** The block on a head's own login until its owner acts: set when its provider refuses a turn with one, ended by the
 *  next turn served on it. [kept] is where it survives a restart; none keeps it in memory only. */
public class OwnLoginBlock(private val kept: LoginHoldStore?, private val wall: WallClock) {
    @Volatile
    private var held: SavedLoginHold? = kept?.load()?.takeIf { it.block != null }

    /** The credential its provider refused (a 401 that no renewal cured), by its key; a new credential, a key set
     *  again or a renewed token, is not refused. Kept in memory: a restart reads the credential again and asks. */
    @Volatile
    private var refusedKey: String? = null

    /** Serializes a change with the write that keeps it, so the file never ends on an older change than memory. */
    private val ioLock = Any()

    /** The block on the login whose credential names [account] now. A block put on another account's credential does
     *  not hold this one: like a pooled login's, only a served turn or another account's credential ends it. A login
     *  whose credential names no account (an API key) stays blocked until a turn is served on it. */
    public fun block(account: String?): AccountBlock? =
        held?.takeIf { it.account == null || it.account == account }?.block

    /** The provider refused the login whose credential names [account] until its owner acts. */
    public fun refused(block: AccountBlock, account: String?) {
        val hold = SavedLoginHold(wall(), 1, block, account)
        synchronized(ioLock) {
            held = hold
            kept?.save(hold)
        }
    }

    /** The provider refused the credential whose key is [credentialKey]: it read the login as no longer valid. */
    public fun rejected(credentialKey: String?) {
        refusedKey = credentialKey ?: UNKEYED
    }

    /** Whether the credential whose key is [credentialKey] now is the one its provider refused. */
    public fun refused(credentialKey: String?): Boolean = refusedKey?.let { it == (credentialKey ?: UNKEYED) } == true

    /** A turn was served on the login: whatever its provider said before no longer holds it. */
    public fun served() {
        refusedKey = null
        if (held == null) return
        synchronized(ioLock) {
            if (held != null) {
                held = null
                kept?.save(null)
            }
        }
    }
}

/** The key a refusal is kept under for a credential that reports none, so the same unkeyed credential still matches. */
private const val UNKEYED = ""
