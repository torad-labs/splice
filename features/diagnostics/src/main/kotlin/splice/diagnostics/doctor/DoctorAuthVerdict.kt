// NEW: the doctor AUTH section's pure verdict — probed heads plus the honest severity
// become rows. Split from DoctorAuth.kt so that I/O collaborator is not billed for a
// field-to-row fold (concentration HIGH, 2026-08-19). Reads no environment, no
// filesystem and no daemon.
package splice.diagnostics.doctor

import splice.core.auth.CredentialVerdict
import splice.diagnostics.doctor.accounts.AccountHealthChecks
import java.time.Instant

internal class DoctorAuthVerdict {

    internal fun credentialVerdict(heads: List<DoctorHeadAuth>, missingStatus: CheckStatus): List<DoctorCheck> {
        return heads.map { auth ->
            when {
                auth.present && auth.observed.lastRefusal != null ->
                    AccountHealthChecks.refusal(auth.key, auth.observed.lastRefusal)
                auth.scheme == DoctorAuthScheme.COMMAND -> if (auth.present) {
                    DoctorCheck(auth.key, CheckStatus.INFO, "credential command configured")
                } else {
                    DoctorCheck(auth.key, missingStatus, "no credential command configured")
                }
                auth.present -> DoctorCheck(auth.key, CheckStatus.OK, credentialLabel(auth))
                // V4-220 item 6b: the caller's own login, rejected upstream; only the client can sign in again.
                auth.scheme == DoctorAuthScheme.CLIENT -> DoctorCheck(
                    auth.key,
                    missingStatus,
                    "upstream rejected the forwarded Claude login${at(auth.observed.daemonVerdict)}",
                    "run ${auth.launch}, then /login inside it",
                    notes = DoctorCheckNotes(cause = CheckCause.LOGIN_REJECTED),
                )
                // Only genuine OAuth sign-ins have a `splice login` flow to offer; api-key heads (env var known)
                // must never be sent to that dead end, so the guard is isOAuth, not envVar == null. The splice verb
                // takes a head's key and a provider's alike; `<key> login` is a command only where a head links one.
                auth.scheme == DoctorAuthScheme.OAUTH -> DoctorCheck(
                    auth.key,
                    missingStatus,
                    "not signed in",
                    "splice login ${auth.key}",
                    fixKind = FixKind.COMMAND,
                    notes = DoctorCheckNotes(cause = CheckCause.NOT_SIGNED_IN),
                )
                // V4-220: `splice key set` stores the key where the head reads it on its next request, prompts
                // for the value masked and keeps it out of shell history; `export VAR=…` was a placeholder the
                // report masked to `<redacted>`, so the console's Fix column could not paste it.
                else -> DoctorCheck(
                    auth.key,
                    missingStatus,
                    "${auth.envVar} is not set",
                    "splice key set ${auth.envVar}",
                    fixKind = FixKind.COMMAND,
                    notes = DoctorCheckNotes(cause = CheckCause.KEY_NOT_SET),
                )
            }
        }
    }

    // The client-auth line reports what the head DECLARES, not what the daemon wired: doctor reads
    // the topology TOML and cannot see the providers. "splice holds no credential for this head"
    // was a claim about the running daemon that this process has no way to check — true whenever
    // declaration and wiring agree (anthropic-passthrough, the one arm that builds a
    // ClientAuthProvider), false on a dialect whose dispatch has no client arm and therefore keeps
    // an api-key provider plus the mgmt-key door. Naming the declaration is the honest form.
    // V4-220 item 6b: with the daemon read, the line says what upstream last answered instead.
    private fun credentialLabel(auth: DoctorHeadAuth): String = when {
        auth.scheme == DoctorAuthScheme.CLIENT -> when (val verdict = auth.observed.daemonVerdict) {
            is CredentialVerdict.Accepted -> "client-native: upstream accepted a login for this head${at(verdict)}"
            CredentialVerdict.Unverified ->
                "client-native: no successful turn answered on this head since the daemon started, " +
                    "so the login is unverified"
            null,
            CredentialVerdict.Held,
            is CredentialVerdict.Rejected,
            -> "client-native: declared auth.kind = client, so there is no key to set"
        }
        auth.envVar != null -> "${auth.envVar} is set"
        else -> "signed in"
    }

    private fun at(verdict: CredentialVerdict?): String =
        verdict?.atEpochMs?.let { " at ${Instant.ofEpochMilli(it)}" }.orEmpty()
}
