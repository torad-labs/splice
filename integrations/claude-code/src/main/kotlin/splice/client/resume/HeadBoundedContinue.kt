// NEW: V4-183 (2026-09-20) — a bare `-c` / `--continue` is bounded to the head. Under the shared
// transcript tree Claude Code's --continue resumes the newest transcript in the cwd's directory
// whoever wrote it, and appends this head's turns into that file (SessionOwnership's header has the
// measurement). Here the flag is resolved BEFORE the client sees it: the newest session THIS head
// owns in the launch cwd becomes an explicit `--resume <id>`, which the shared tree then serves
// like any named resume. No session of this head there means a NEW session, said in one sentence —
// never the newest foreign one. A launch that names a session (`-r <id>`) or has no `-c` is
// untouched, and so is one from a shim too old to send its cwd: that shim is named as the fix.
package splice.client.resume

import splice.client.ClaudeArgv
import splice.client.PlacedOption
import java.nio.file.Path

private const val RESUME_LONG = "--resume"
private val CONTINUES = setOf("-c", "--continue")
private val RESUMES = setOf("-r", RESUME_LONG)

public data class ContinueResolution(val args: List<String>, val warning: String?)

/**
 * [ownTree] is the head's own config tree, where [SessionOwnership] keeps the sessions this head
 * wrote — the one thing the resolution reads, so :daemon-control's launch spec stays on its side of
 * the module law (`:client -> :core` only).
 */
public class HeadBoundedContinue {
    public fun resolve(ownTree: Path, args: List<String>, cwd: String?): ContinueResolution {
        val options = ClaudeArgv.placed(args)
        return when {
            // with a resume beside it, `-c` is the client's own conflict
            options.none { it.name in CONTINUES } || options.any { it.name in RESUMES } ->
                ContinueResolution(args, null)
            cwd.isNullOrBlank() -> ContinueResolution(
                args,
                "this launch shim sent no cwd, so -c is not bounded to this head's own sessions; " +
                    "run `splice install` to refresh app/src/main/dist/bin/splice-launch",
            )
            else -> bounded(ownTree, args, options, cwd)
        }
    }

    private fun bounded(
        ownTree: Path,
        args: List<String>,
        options: List<PlacedOption>,
        cwd: String,
    ): ContinueResolution {
        val owned = SessionOwnership(ownTree)
        val newest = owned.newestFor(cwd)
            ?: return ContinueResolution(
                resumingInPlace(args, options, emptyList()),
                if (owned.newestEmptyFor(cwd) != null) {
                    "this head's transcript is empty in $cwd, so a new session starts " +
                        "(choose another session by name with -r <id>)"
                } else {
                    "no session of this head in $cwd to continue, so a new one starts " +
                        "(join another head's session by name with -r <id>)"
                },
            )
        return ContinueResolution(resumingInPlace(args, options, listOf(RESUME_LONG, newest.id)), null)
    }

    /** [args] with every continue option among its [options] taken out, and [resume] where the first one was, so it
     *  stays an option before any `--`. The other letters of a cluster (`-cp`) stay. */
    private fun resumingInPlace(args: List<String>, options: List<PlacedOption>, resume: List<String>): List<String> {
        val continues = options.filter { it.name in CONTINUES }.map { it.index }
        return args.flatMapIndexed { index, word ->
            if (index !in continues) return@flatMapIndexed listOf(word)
            val others = options.filter { it.index == index && it.name !in CONTINUES }
                .joinToString("") { it.name.drop(1) + it.attached.orEmpty() }
            resume.takeIf { index == continues.first() }.orEmpty() + listOf("-$others").filter { others.isNotEmpty() }
        }
    }

    /** The session id a launch asked to resume BY NAME, or null. Every spelling the client accepts for a named
     *  resume is admitted: `-r <id>`, `--resume <id>`, `-r=<id>`, `--resume=<id>`, and the glued short form `-r<id>`.
     *  A bare `-r` with a following flag is the PICKER, not a name, and resolves to null so nothing here can widen
     *  it. */
    public fun requestedSessionId(args: List<String>): String? = namedResume(args)?.let(::sessionOf)

    /** [args] with the session id its named resume carries replaced by [id], in the spelling it was given: what the
     *  client is handed when the resume goes on as a copy (ResumeAcrossHeads). With no [id], or with [args] naming no
     *  session, [args] are as given. */
    public fun resumingAs(args: List<String>, id: String?): List<String> {
        val resume = namedResume(args)
        if (id == null || resume == null) return args
        val replaced = args.toMutableList()
        if (resume.attached == null) {
            replaced[resume.index + 1] = id
        } else {
            replaced[resume.index] = args[resume.index].removeSuffix(sessionOf(resume)) + id
        }
        return replaced
    }

    /** The resume option among [args] when it names a session: a `-r` that is another option's value, or after `--`, is
     *  prompt text. */
    private fun namedResume(args: List<String>): PlacedOption? =
        ClaudeArgv.placed(args).firstOrNull { it.name in RESUMES }
            ?.takeIf { sessionOf(it).isNotEmpty() && !sessionOf(it).startsWith("-") }

    /** The session a resume option names, past the `=` of `-r=<id>`; empty for the picker's bare `-r`. */
    private fun sessionOf(resume: PlacedOption): String = resume.value.orEmpty().removePrefix("=")
}
