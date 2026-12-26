// NEW: one launch may ask its caller for a native binary or how to handle unreadable settings.
package splice.launch.recipe

import splice.client.BrokenSettings
import splice.client.SettingsQuestion
import splice.client.wrap.CallerPath
import splice.client.wrap.ClaudeToRun
import splice.client.wrap.WrapResult
import splice.client.wrap.WrapStateRead
import splice.client.wrap.WrappedHead
import splice.launch.LaunchOutcome
import splice.storage.io.PathProbe

public data class LaunchChoices(val field: String, val options: List<LaunchOption>)

public data class LaunchOption(val value: String, val label: String, val edit: Boolean = false)

public data class LaunchAnswers(
    val path: String? = null,
    val terminal: Boolean = false,
    val settings: String? = null,
    val program: String? = null,
) {
    internal fun broken(): BrokenSettings? = when (settings) {
        "last" -> BrokenSettings.LAST
        "none" -> BrokenSettings.NONE
        else -> if (terminal) null else BrokenSettings.LAST
    }

    internal fun settingsChoice(question: SettingsQuestion): LaunchOutcome.Refused {
        val options = buildList {
            if (question.hasLast) add(LaunchOption("last", "Use the last good settings, without later changes"))
            add(LaunchOption(question.file.toString(), "Open the file to fix it, then start", edit = true))
            add(
                LaunchOption(
                    "none",
                    "Start without shared permissions and hooks, including for open sessions of this command",
                ),
            )
        }
        val missing = if (question.hasLast) "" else " There is no last good copy for this command."
        return LaunchOutcome.Refused(
            "${question.reason}; permissions and hooks cannot be read.$missing " +
                "Fix it or set SPLICE_CLAUDE_SETTINGS=none to start without them.",
            LaunchChoices("claudeSettings", options),
        )
    }

    internal fun choose(read: WrapStateRead, default: String): Program {
        if (settings != null && settings !in listOf("last", "none")) {
            return Program.Failed(LaunchOutcome.Refused("Set SPLICE_CLAUDE_SETTINGS to last or none"))
        }
        val selected = program?.let { apply(read, it) }
        if (selected != null) return Program.Failed(LaunchOutcome.Refused(selected))
        return when (val chosen = read.claude(path?.let(::CallerPath))) {
            ClaudeToRun.ThroughPath -> Program.Ready(default)
            is ClaudeToRun.Wrapped -> Program.Ready(chosen.path, chosen.said)
            is ClaudeToRun.Lost -> lost(chosen)
        }
    }

    private fun apply(read: WrapStateRead, raw: String): String? {
        val file = PathProbe.spelled(raw) ?: return "Invalid path to Claude Code"
        val wrap = read as? WrappedHead ?: return "Run splice claude use <path> to select Claude Code"
        return (wrap.use(file) as? WrapResult.Refused)?.reason
    }

    private fun lost(lost: ClaudeToRun.Lost): Program {
        val first = lost.found.firstOrNull()
            ?: return Program.Failed(LaunchOutcome.Refused("${lost.reason}. No Claude Code install was found"))
        if (!terminal) {
            return Program.Ready(first.toString(), "${lost.reason}. Using $first. Found: ${lost.found.joinToString()}")
        }
        val options = lost.found.map { LaunchOption(it.toString(), it.toString()) }
        return Program.Failed(LaunchOutcome.Refused(lost.reason, LaunchChoices("claude", options)))
    }
}

internal sealed class Program {
    data class Ready(val file: String, val notice: String? = null) : Program()
    data class Failed(val refusal: LaunchOutcome.Refused) : Program()
}
