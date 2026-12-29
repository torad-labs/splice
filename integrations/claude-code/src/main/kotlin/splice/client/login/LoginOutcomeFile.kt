// NEW: (login UX, 2026-08-01) the in-session login receipt: how a sign-in run in a terminal (`<head> login`) ended,
// told to that head's session.
//
// A browser page cannot confirm every sign-in. kimi is an RFC 8628 device flow: the browser stays on the provider's own
// page and there is no redirect target for splice to render, so the confirmation is said in the client.
//
// SHAPE. The terminal sign-in writes one short line; the head's /login hook (LoginScript) takes it at the next prompt
// that is no /login. (`/login` itself signs nobody in: it opens the accounts page.) Deliberately NOT a socket or a
// daemon call: the login may run before the daemon is up and outlive the session, and a file survives both. Stale
// receipts self-expire so a login from an hour ago cannot confirm today's prompt.
package splice.client.login

import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

public object LoginOutcomeFile {

    /** Older than this and the receipt is ignored: a login the user has since forgotten about must
     *  not surface as a confirmation for an unrelated prompt. `internal` (DR-103): the generated
     *  /login hook is the PRODUCTION consumer of the receipt and enforces the same window in bash
     *  (find -mmin +N) — one definition, or the two readers drift. */
    internal const val FRESH_WINDOW_MINUTES: Long = 10
    private const val FRESH_WINDOW_MS: Long = FRESH_WINDOW_MINUTES * 60 * 1000

    /** DR-179: the receipt path, and it has to be INJECTIVE.
     *
     *  The old sanitizer replaced every character outside A-Za-z0-9_- with a literal underscore, so
     *  head `a.b` and head `a_b` both resolved to login-outcome-a_b.txt. Two heads then shared one
     *  receipt: whichever signed in last, the OTHER head's next prompt consumed the line and
     *  announced its result — including announcing a success for a login that head never ran, and
     *  deleting it so the head that did run learned nothing. The existing arm covered the
     *  ../../etc/passwd escape, which the old sanitizer did stop; collision it could not see,
     *  because a collapse is exactly what that sanitizer was written to do.
     *
     *  Escaping instead of collapsing: `_` becomes `_5f` and every other disallowed byte becomes
     *  `_<2-hex>` over its UTF-8 bytes. That is injective by construction — the escape marker is
     *  itself escaped, so no two distinct keys can produce one name — while staying inside
     *  [A-Za-z0-9_-], so the traversal guarantee the old arm pins is unchanged: no separator and no
     *  dot survives, and `..` cannot be spelled. */
    public fun pathFor(stateDir: Path, head: String): Path =
        stateDir.resolve("login-outcome-${escapeHeadKey(head)}.txt")

    private fun escapeHeadKey(head: String): String = buildString {
        head.toByteArray(Charsets.UTF_8).forEach { byte ->
            val ch = byte.toInt().toChar()
            val safe = ch in 'A'..'Z' || ch in 'a'..'z' || ch in '0'..'9' || ch == '-'
            if (safe) append(ch) else append('_').append("%02x".format(byte))
        }
    }

    /** Record the outcome. Best-effort by construction: a login that SUCCEEDED must never be
     *  reported as failed because its receipt could not be written. */
    public fun write(stateDir: Path, head: String, message: String) {
        val receipt = Cancellables.runCatchingCancellable {
            val path = pathFor(stateDir, head)
            // IO-007: temp-file + ATOMIC_MOVE (SecureFile, the codebase's one atomic-write
            // primitive) instead of TRUNCATE_EXISTING — two simultaneous receipts for one head no
            // longer race to truncate each other mid-write; the last write to land wins cleanly.
            SecureFile.writeAtomic0600(path, message.replace('\n', ' ').trim() + "\n")
        }
        HandledFailures.recordResult(receipt, "login_outcome_file.write_receipt")
    }

    /** Read and CONSUME a fresh receipt, or null. Consuming is the point: a confirmation is shown
     *  once, not on every prompt for the rest of the session. It is claimed by renaming it, as the hook claims it, so
     *  of two readers one tells it, and a receipt written meanwhile is kept for the next. */
    public fun consume(stateDir: Path, head: String, nowMs: Long = System.currentTimeMillis()): String? =
        // A receipt is a one-shot confirmation; an unreadable one is simply not shown.
        try {
            readAndRemove(pathFor(stateDir, head), nowMs)
        } catch (failure: IOException) {
            HandledFailures.record("login_outcome_file.consume_receipt", failure)
            null
        }

    private fun readAndRemove(path: Path, nowMs: Long): String? {
        if (!Files.isRegularFile(path)) return null
        val claimed = path.resolveSibling("${path.fileName}.claimed-${UUID.randomUUID()}")
        Files.move(path, claimed, StandardCopyOption.ATOMIC_MOVE)
        try {
            val age = nowMs - Files.getLastModifiedTime(claimed).toMillis()
            return Files.readString(claimed).trim().takeIf { it.isNotEmpty() && age in 0..FRESH_WINDOW_MS }
        } finally {
            Files.deleteIfExists(claimed) // consumed either way — a stale receipt must not linger
        }
    }
}
