package splice.app.desktop

/** Example listing data only. A refreshed roster must not retain a description absent from the new response.
 *  Source: https://www.kimi.com/code/docs/en/kimi-code/models.html */
internal object KimiModelMetadata {
    internal const val KIMI_HOST: String = "api.kimi.com"
    internal val descriptions: Map<String, String> = mapOf(
        "k3.1-pro" to "Kimi's flagship for coding and long-running agent work.",
        "k3.1-pro-highspeed" to "K3.1 Pro with faster output and about twice the quota usage.",
        "k3" to "Kimi K3 for large codebases and long-document tasks.",
        "k3-256k" to "Kimi K3 with a 256K context window.",
        "kimi-for-coding" to "K2.8 Preview for code completion and routine development.",
        "kimi-for-coding-highspeed" to "High-speed K2.7 Code for coding tasks.",
    )
}
