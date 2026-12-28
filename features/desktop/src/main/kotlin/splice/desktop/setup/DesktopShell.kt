package splice.desktop.setup

/** File paths are shell words in both scripts and hook commands, never shell source. */
internal object DesktopShell {
    public fun word(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    public fun assignments(variables: Map<String, String>): String =
        variables.entries.joinToString("") { (name, value) -> "$name=${word(value)}\n" }

    public fun script(
        body: String,
        shell: String,
        variables: Map<String, String>,
        before: String = "",
    ): String = buildString {
        appendLine("#!$shell")
        appendLine("set +x")
        append(assignments(variables))
        append(before)
        append(checkNotNull(Thread.currentThread().contextClassLoader.getResource(body)).readText())
    }
}
