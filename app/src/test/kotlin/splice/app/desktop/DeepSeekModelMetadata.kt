package splice.app.desktop

/** Example listing data only. A refreshed roster must not retain a description absent from the new response.
 *  Source: https://api-docs.deepseek.com/ */
internal object DeepSeekModelMetadata {
    internal const val DEEPSEEK_HOST: String = "api.deepseek.com"
    internal val descriptions: Map<String, String> = mapOf(
        "deepseek-flash" to "DeepSeek V4.1 Flash with visual input and thinking modes.",
        "deepseek-v4-pro" to "DeepSeek V4 Pro with thinking and non-thinking modes.",
    )
}
