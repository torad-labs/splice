// NEW: the sanitized splice.toml a candidate jar boots against in the isolated install canary. The real topology's
// provider dialect, models, windows, local-runtime flags, discovery filters and per-head overrides ride along so
// boot runs the same window and assembly checks; credentials, header secrets, prompts, telemetry, served-window probes,
// mods, shares, server listeners, harnesses and daemon side effects do not.
package splice.core.topology

private const val PLACEHOLDER_COMMAND = "true"
private const val SCHEME_SEPARATOR = "://"
private val DROPPED_KNOBS = setOf("controlPort", "port", "grokPort")

/** A topology safe to write into a scratch directory for a boot canary: no credential, header secret or side-effect
 *  section survives, every listener moves to a free scratch port, and startup work is switched off. */
public class CanaryTopology(private val topology: Topology) {
    /** This topology with [controlPort] and each head's [headPorts] substituted, and everything unsafe or outbound
     *  dropped. A head [headPorts] leaves out fails here, since its own port is the live daemon's. */
    public fun sanitized(controlPort: Int, headPorts: Map<String, Int>): Topology = Topology(
        daemon = DaemonConfig(controlPort = controlPort, refreshPrices = false, antigravity = false),
        defaults = knobMap(topology.defaults),
        providers = topology.providers.mapValues { (_, provider) -> providerConfig(provider) },
        heads = topology.heads.mapValues { (key, head) -> headConfig(head, headPorts.getValue(key)) },
    )

    private fun providerConfig(provider: ProviderConfig): ProviderConfig = provider.copy(
        baseUrl = url(provider.baseUrl),
        auth = authConfig(provider.auth),
        extraHeaders = emptyMap(),
        caFile = null,
        modelsUrl = provider.modelsUrl?.let(::url),
        upstreams = provider.upstreams.map { it.copy(url = url(it.url), healthPath = it.healthPath?.let(::url)) },
        overrides = knobMap(provider.overrides),
        servedWindow = null,
        systemPrompt = null,
        systemPromptFile = null,
        systemPromptMode = null,
        systemPromptStrip = null,
        systemPromptStripFile = null,
    )

    /** The auth kind stays, so dialect/auth compatibility is still checked; only a command kind keeps a placeholder
     *  command (`true`) so boot never runs the person's credential command and still finds a valid shape. File, env
     *  name, credential command and login command are never copied. */
    private fun authConfig(auth: AuthConfig): AuthConfig = AuthConfig(
        kind = auth.kind,
        credentialCommand = PLACEHOLDER_COMMAND.takeIf { auth.isCommand },
    )

    private fun headConfig(head: HeadConfig, port: Int): HeadConfig = head.copy(
        port = port,
        claude = ClaudeWrapperConfig(),
        overrides = knobMap(head.overrides),
        systemPrompt = null,
        systemPromptFile = null,
        systemPromptMode = null,
        systemPromptStrip = null,
        systemPromptStripFile = null,
    )

    /** Scrub secrets from knob maps: operator telemetry headers/endpoints and listener ports are dropped (the scratch
     *  config states its own ports), legacy provider base URLs lose userinfo, query and fragment. */
    private fun knobMap(values: Map<String, String>): Map<String, String> = values.mapNotNull { (key, value) ->
        when {
            key.startsWith("telemetry", ignoreCase = true) -> null
            key in DROPPED_KNOBS -> null
            key == "chatgptApiBase" || key == "xaiApiBase" -> key to url(value)
            else -> key to value
        }
    }.toMap()

    /** URLs and paths without userinfo, query or fragment, any of which can carry a password or token. */
    private fun url(raw: String): String {
        // The query and fragment go first: either may hold an `@` or a `/`, which would read as the authority's.
        val address = raw.substringBefore('?').substringBefore('#')
        if (SCHEME_SEPARATOR !in address) return address
        val host = address.indexOf(SCHEME_SEPARATOR) + SCHEME_SEPARATOR.length
        val path = address.indexOf('/', host).let { if (it < 0) address.length else it }
        return address.substring(0, host) + address.substring(host, path).substringAfterLast('@') +
            address.substring(path)
    }
}
