package splice.codemode.bridge.state.kept

/** The conversations a turn or a running cell needs at the moment it is asked, which no trim may take. */
internal fun interface CodeModeActiveConversations {
    operator fun invoke(): Set<String>
}
