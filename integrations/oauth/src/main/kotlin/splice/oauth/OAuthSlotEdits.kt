// The console's two edits of an added OAuth login (DELETE and PATCH /api/auth/{head}/accounts/{label}), apart from
// OAuthAccountFiles' discovery and login planning: both hold the credential's lock so a refresh already in flight
// lands first, and both move a slot's quota and display name with its credential.
package splice.oauth

import splice.core.topology.AuthKind
import splice.core.util.HandledFailures
import splice.upstream.credentials.CredentialLock
import splice.upstream.credentials.CredentialRefresh
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path

// why: a refresh gives up on a busy lock after a while and runs unlocked, because it checks its own work afterwards. An
// edit cannot: a peer's refresh that lands later writes the removed or renamed login back. So an edit waits until the
// peer is done; a refresh ends on its own network timeouts, and the lock of a process that died is already free.
private const val UNTIL_FREE_MS = Long.MAX_VALUE

/** The files of one added login. */
private class Slot(dir: Path, label: String) {
    val credential: Path = dir.resolve("$label$JSON_SUFFIX")
    val quota: Path = dir.resolve("$label-quota$JSON_SUFFIX")
    val name: Path = OAuthNames().file(dir, label)
}

internal class OAuthSlotEdits(
    private val validation: OAuthAccountValidation,
    private val writes: OAuthAccountWrites,
) {
    /** The credential and any retained quota and name of [label] under the pool [dir]. A retained quota alone is a
     *  listed, signed-out slot too. The primary is refused: it is not a labeled file under [dir]. True when
     *  something existed to remove. */
    suspend fun remove(dir: Path, label: String): Boolean {
        if (label == PRIMARY) refuse("the primary account cannot be removed; delete its credential file directly")
        // The label comes from a URL path: it names a file under the pool and nothing else, so it passes the one
        // label rule before it reaches the filesystem (a label such as ../../x once resolved outside the pool).
        validation.requireLabel(label)
        return removeSlot(dir.resolve("$label$JSON_SUFFIX"), dir, label)
    }

    /** A refresh that already read this login must land before sign-out, not recreate it afterwards.
     *  The primary has no labelled quota here. Unknown slots never create lock files. */
    suspend fun removeSlot(credential: Path, dir: Path, label: String): Boolean {
        val quota = if (label == PRIMARY) null else dir.resolve("$label-quota$JSON_SUFFIX")
        val owned = listOfNotNull(credential, quota)
        if (owned.none { Files.exists(it, LinkOption.NOFOLLOW_LINKS) }) return false
        return CredentialLock.withLock(credential, UNTIL_FREE_MS) {
            val removed = owned.map(Files::deleteIfExists).any { it }
            if (removed) Files.deleteIfExists(OAuthNames().file(dir, label))
            removed
        }
    }

    /** Renames the labeled account [label] under [dir], credential, retained quota and name together, re-embedding
     *  the new label: [OAuthAccountValidation.poolFile] requires the file's `splice_account_label` to match its own
     *  filename, so a rename that only moved the file would make discovery refuse that login on the very next boot.
     *  Reuses [OAuthAccountWrites.writeLabeled] for that re-embedding and its label-syntax check. */
    suspend fun relabel(kind: AuthKind.OAuth, dir: Path, label: String, newLabel: String): Path {
        if (label == PRIMARY) refuse("the primary account cannot be relabeled")
        // Both names come from a request and name files under the pool, so both pass the one label rule first.
        validation.requireLabel(label)
        validation.requireLabel(newLabel)
        val credential = dir.resolve("$label$JSON_SUFFIX")
        // Asked before the lock too: an unknown label never creates a lock file.
        requireLogin(credential, label)
        // Both labels are held: every refresh of this login holds its lock across its read, POST and write, so one in
        // flight writes its rotated tokens first and they move with the account; and another edit or sign-in onto the
        // new label lands before the look below or waits for this move.
        return holding(setOf(credential, dir.resolve("$newLabel$JSON_SUFFIX"))) {
            requireLogin(credential, label)
            requireFree(dir, label, newLabel)
            // Unreadable and unparseable both refuse below by the same name.
            val parsed = validation.jsonObjectOrNull(credential) ?: refuse("credential for '$label' is not valid JSON")
            val written = writes.writeLabeledRenewal(kind, dir, newLabel, parsed)
            if (label != newLabel) {
                try {
                    moveRest(Slot(dir, label), Slot(dir, newLabel), written.setAsideQuota)
                } catch (failure: FileAlreadyExistsException) {
                    // Somebody named the new label while its credential was landing, so the label is taken after all.
                    HandledFailures.record("oauth.slot_edits.label_taken", failure)
                    refuse("an OAuth account is already labeled '$newLabel'")
                }
            }
            written.file
        }
    }

    /** The rest of a rename whose new credential is written: the quota and name follow it, and the old credential goes
     *  last. A step that fails puts everything back, [setAside] included, so the login is whole under one label. */
    private fun moveRest(old: Slot, new: Slot, setAside: Path?) {
        val moved = mutableListOf<Pair<Path, Path>>()
        var whole = false
        try {
            for ((from, to) in listOf(old.quota to new.quota, old.name to new.name)) {
                if (Files.isRegularFile(from, LinkOption.NOFOLLOW_LINKS)) {
                    Files.move(from, to)
                    moved += from to to
                }
            }
            Files.delete(old.credential)
            whole = true
        } finally {
            if (!whole) {
                moved.forEach { (from, to) -> Files.move(to, from) }
                setAside?.let { Files.move(it, new.quota) }
                Files.delete(new.credential)
            }
        }
    }

    private fun requireLogin(credential: Path, label: String) {
        if (!Files.isRegularFile(credential, LinkOption.NOFOLLOW_LINKS)) {
            refuse("no OAuth account labeled '$label'")
        }
    }

    private fun requireFree(dir: Path, label: String, newLabel: String) {
        // An orphaned alias must neither be inherited nor stop a move after the credential has already moved.
        val targets = listOf(dir.resolve("$newLabel$JSON_SUFFIX"), OAuthNames().file(dir, newLabel))
        if (label != newLabel && targets.any { Files.exists(it, LinkOption.NOFOLLOW_LINKS) }) {
            refuse("an OAuth account is already labeled '$newLabel'")
        }
    }

    /** Runs [edit] holding the lock of every credential in [credentials], taken in one order by every edit so that two
     *  edits naming the same labels never wait for each other. */
    private suspend fun <T> holding(credentials: Set<Path>, edit: CredentialRefresh<T>): T =
        credentials.sorted().fold(edit) { inner, credential ->
            CredentialRefresh { CredentialLock.withLock(credential, UNTIL_FREE_MS, block = inner) }
        }.invoke()

    private fun refuse(reason: String): Nothing = throw OAuthAccountRefused(reason)
}
