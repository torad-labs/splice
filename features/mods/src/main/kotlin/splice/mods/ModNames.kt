// NEW: the naming rules of a mod's words (the mods v2 contract): a mod's name is a mode's, since it names the mod's MCP
// server; a tool's is a mode tool's; a page's and a command's are short kebab words.
package splice.mods

public object ModNames {
    public const val MOD_RULE: String = "[a-z][a-z0-9]*, at most 40 characters"
    public const val MOD_TOOL_NAME_RULE: String = "[a-z][a-z0-9_]* with no __"
    public const val WORD_RULE: String = "1 to 40 characters of a-z, 0-9 and -"

    private val modName = Regex("[a-z][a-z0-9]{0,39}")
    private val listedName = Regex("[a-z][a-z0-9]*(-[a-z0-9_-]+)?")
    private val toolName = Regex("[a-z][a-z0-9_]*")
    private val word = Regex("[a-z0-9-]{1,40}")
    private val legacyProjectName = Regex("[a-z][a-z0-9_]*-[0-9a-f]{8}")

    public fun isModName(name: String): Boolean = modName.matches(name)

    /** A name the catalog can list a mod under: its own, or for a project's mod one the folder's name may follow. */
    public fun isListedName(name: String): Boolean = listedName.matches(name)

    public fun isToolName(name: String): Boolean = toolName.matches(name) && "__" !in name

    public fun isWord(name: String): Boolean = word.matches(name)

    /** A project package name from before clean names: `<name>-<8 hex SHA-256 tag>`; migrated away on sync. */
    public fun isLegacyProjectName(name: String): Boolean = legacyProjectName.matches(name)

    /** The clean package name a legacy project tag stood for, or null when [name] carries no legacy tag. */
    public fun migratedProjectName(name: String): String? =
        if (legacyProjectName.matches(name)) name.substringBeforeLast('-') else null

    public fun offered(mod: String, tool: String): String = "mcp__${mod}__$tool"

    /** What a mod may say it does (the contract's Capability). */
    public val capabilities: Set<String> = setOf(
        "watch-sessions", "change-launch", "watch-turns", "change-requests", "answer-tools", "add-rows", "draw-ui",
        "run-commands", "serve-http", "read-bodies", "splice-tools", "use-secrets",
    )
}
