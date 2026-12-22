package splice.launch.recipe

import java.nio.file.Path

/** The Claude Code mod that runs a GPT script's tool calls inside the session: its folder under splice's [state], and
 *  the words that load it into a terminal session. Each is one word, so it can stand in front of a subcommand. */
public class ScriptModWords(state: Path) {
    public val folder: Path = state.resolve("splice-scripts").toAbsolutePath()

    /** Leave to start a script, whose own calls still meet the session's permissions, and the mod itself. */
    public val words: List<String> = listOf("--allowedTools=mcp__splice-scripts__run", "--plugin-dir=$folder")
}
