// NEW: (split from DoctorCommand.kt, which sits at detekt's 14-function file budget) the doctor
// AUTH section — per-head credential presence, the honest severity rule, and the split-brain check
// that catches a key exported after the daemon booted. PHASED so the I/O and the verdict are
// separable: authChecks composes, probeHeads + headAuthOf do every read (env, keystore, topology),
// credentialVerdict + credentialLabel are pure, and splitBrainChecks is the daemon-side comparison.
package splice.diagnostics.doctor

import splice.accounts.status.CredentialPresence
import splice.core.auth.CredentialVerdict
import splice.core.head.ProviderAnswer
import splice.core.terminal.TerminalOutput
import splice.core.topology.AuthKind
import splice.core.topology.AuthKindRegistry
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.topology.TopologyLoader

/** What a person runs to use a provider no head runs. */
private const val GATEWAY_LAUNCH = "splice launch claude"

/** The doctor auth section as a constructed collaborator (Kotlin style law, 2026-08-15: main
 *  sources carry no top-level functions). Every member keeps the old function's name so the diff at
 *  each call site is a receiver insertion. */
internal class DoctorAuth(output: TerminalOutput) {

    // Credential presence is the accounts feature's fact, the same answer status, setup and add read
    // through the CLI's CliSignIn; an unreadable credential file's line goes to [output].
    private val presence = CredentialPresence(output)
    private val verdict = DoctorAuthVerdict()
    private val splitBrain = SplitBrainChecks()

    internal fun authChecks(
        topo: DoctorTopology,
        envReader: EnvReader,
        snapshot: DaemonSnapshot,
        reads: DaemonReads,
        lastRefusals: Map<String, ProviderAnswer> = emptyMap(),
    ): List<DoctorCheck> {
        val topology = (topo as? DoctorTopology.Parsed)?.topology
            ?: return listOf(DoctorCheck("auth", CheckStatus.INFO, "skipped (no readable topology)"))
        val daemon = splitBrain.read(snapshot, envReader, reads)
        val heads = probeHeads(topology, envReader).map { head ->
            val seen = seenBy(head, daemon)
            seen.copy(observed = seen.observed.copy(lastRefusal = lastRefusals[head.key]))
        }
        if (heads.isEmpty()) return listOf(DoctorCheck("auth", CheckStatus.INFO, "no providers configured"))
        // Severity is honest to "can I use splice at all": with zero authed heads a missing credential
        // is THE blocker (FAIL); once any head works, the others are ignorable (WARN).
        val missingStatus = if (heads.none { it.present }) CheckStatus.FAIL else CheckStatus.WARN
        val checks = verdict.credentialVerdict(heads, missingStatus)
        return checks + splitBrain.checks(heads, daemon) + sharedFileChecks(topology)
    }

    /** V4-220 item 6b: a self-managed head's credential is the caller's, so only the running daemon —
     *  which sees upstream answer every forwarded turn — knows whether it works; its verdict decides
     *  presence, and a login upstream rejected is missing, not client-native. */
    private fun seenBy(head: DoctorHeadAuth, daemon: DaemonAuthSeen): DoctorHeadAuth {
        val verdict = (daemon as? DaemonAuthSeen.Seen)?.heads?.get(head.key)?.verdict
        if (head.scheme != DoctorAuthScheme.CLIENT || verdict == null) return head
        return head.copy(
            present = verdict !is CredentialVerdict.Rejected,
            observed = head.observed.copy(daemonVerdict = verdict),
        )
    }

    /** 2026-09-05: a head whose auth.file is the vendor app's own credential file shares one
     *  refresh-token family with that app, and a refresh by either side signs the other out (the
     *  AuthKind header). Splice's own file is the default now; a config written against the old
     *  example still names the app's, works until the next rotation, and is told so here. WARN, never
     *  FAIL: the head serves. */
    private fun sharedFileChecks(topology: Topology): List<DoctorCheck> {
        val ofHeads = topology.heads.mapNotNull { (key, head) ->
            topology.providers[head.provider]?.let { provider -> sharedFileCheck(key, head.provider, provider) }
        }
        return ofHeads + headless(topology).mapNotNull { (key, provider) -> sharedFileCheck(key, key, provider) }
    }

    /** The providers no head runs, which the gateway serves all the same. */
    private fun headless(topology: Topology): Map<String, ProviderConfig> =
        topology.providers.filterKeys { key -> topology.heads.values.none { it.provider == key } }

    private fun sharedFileCheck(key: String, providerKey: String, provider: ProviderConfig): DoctorCheck? {
        val kind = AuthKindRegistry.from(provider.auth.kind) as? AuthKind.OAuth
        val file = provider.auth.file
        if (kind == null || file == null) return null
        if (TopologyLoader.expandHome(file) != TopologyLoader.expandHome(kind.nativeAppFile)) return null
        return DoctorCheck(
            "auth",
            CheckStatus.WARN,
            "$key signs in with the ${kind.nativeApp}'s own credential file ($file), so " +
                "a token refresh by either side signs the other out",
            fix = "remove `file` from [providers.$providerKey] auth in splice.toml, then: splice login $key",
        )
    }

    /** PHASE 1, all I/O: every configured head's credential state, read through StatusCommand, and each provider no
     *  head runs, which the gateway serves on the door all the same (gateway-no-heads), under its own key.
     *  Heads whose provider does not resolve are dropped here exactly as they always were — the
     *  configuration section is what reports a dangling provider reference, not this one. */
    private fun probeHeads(topology: Topology, envReader: EnvReader): List<DoctorHeadAuth> {
        val ofHeads = topology.heads.mapNotNull { (key, head) ->
            val provider = topology.providers[head.provider] ?: return@mapNotNull null
            headAuthOf(key, head.claude.command ?: key, provider, envReader)
        }
        return ofHeads +
            headless(topology).map { (key, provider) -> headAuthOf(key, GATEWAY_LAUNCH, provider, envReader) }
    }

    // api-key heads read the EFFECTIVE env var (explicit auth.env OR the derived <KEY>_API_KEY default
    // the daemon wires) so a derived-default head always gets a `splice key set` fix, never the OAuth dead-end;
    // OAuth heads keep a null env var so they read as "signed in"/"login" and skip the split-brain probe.
    private fun headAuthOf(
        key: String,
        launch: String,
        provider: ProviderConfig,
        envReader: EnvReader,
    ): DoctorHeadAuth {
        // A client-auth head keeps a NULL env var like an OAuth head: it has no api key, and the
        // derived default would be nonsense — `effectiveApiKeyEnv("claude-splice", …)` is
        // "CLAUDE-MAX_API_KEY", a name `export` cannot even accept, offered as the fix for a head
        // that works.
        val scheme = when {
            provider.auth.isCommand -> DoctorAuthScheme.COMMAND
            AuthKindRegistry.isOAuth(provider.auth.kind) -> DoctorAuthScheme.OAUTH
            AuthKindRegistry.from(provider.auth.kind) == AuthKind.Client -> DoctorAuthScheme.CLIENT
            else -> DoctorAuthScheme.API_KEY
        }
        return DoctorHeadAuth(
            key,
            launch,
            if (scheme == DoctorAuthScheme.API_KEY) provider.auth.effectiveApiKeyEnv(key) else provider.auth.env,
            scheme,
            scheme == DoctorAuthScheme.CLIENT || presence.configured(key, provider, envReader),
        )
    }
}
