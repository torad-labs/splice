// NEW: V4-218 — the one home every splice path resolves `~` against. Every path used to read the JVM's
// user.home, which is the passwd entry's home and ignores the environment: a run under another HOME (a
// sandbox, CI, a second profile) read and wrote the real home's config, credentials and state. Found
// 2026-09-25 building the isolated film stack, where `splice add codex` under HOME=/tmp/film-home would
// have resolved its ~/ paths into the operator's real home. HOME is what the user's shell names, so it
// wins; user.home stays the answer where HOME is unset or blank. The launch shim passes the same answer
// to the JVMs it starts (-Duser.home), and kt-user-home-single-resolver keeps every other read out.
package splice.core.config

import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import java.nio.file.InvalidPathException
import java.nio.file.Path
import java.nio.file.Paths

public object UserHome {

    /** Set only inside [within]: the home a test gives the whole process. */
    @PublishedApi
    @Volatile
    internal var redirected: Path? = null

    /** The home: [env]'s HOME unless it is unset or blank, then the JVM's user.home. A caller that
     *  already reads its environment through an [EnvReader] passes it, so one environment decides both
     *  HOME and the variables read beside it (XDG_CONFIG_HOME, SPLICE_STATE_DIR). */
    public fun dir(env: EnvReader = EnvReader(System::getenv)): Path = redirected ?: processDir(env)

    /** The home the process runs under, which [within] does not move: for what lives as long as the process. A home a
     *  test lends the process for one block is deleted when that test ends, and takes with it anything kept there. */
    public fun processDir(env: EnvReader = EnvReader(System::getenv)): Path =
        Paths.get(of(env, System.getProperty(USER_HOME_PROPERTY)))

    /** The vanilla Claude Code config dir's name under the home: the client's own state, which no head writes
     *  (V4-115). Every reader of `~/.claude` names it through this, so the one spelling lives in one place. */
    public const val CLAUDE_DIR: String = ".claude"

    /** `~/.claude` against [dir]: the vanilla client's config dir, its sessions registry and its transcripts. */
    public fun claudeDir(env: EnvReader = EnvReader(System::getenv)): Path = dir(env).resolve(CLAUDE_DIR)

    /** The Codex client's own folder name under the home. */
    public const val CODEX_DIR: String = ".codex"

    /** `CODEX_HOME` as the person set it; a blank variable names no home. */
    public fun codexConfigured(env: EnvReader): String? = env("CODEX_HOME")?.takeIf(String::isNotBlank)

    /** `~/.codex` against [home]: where Codex lives when `CODEX_HOME` names nothing. */
    public fun codexDefault(home: Path): Path = home.resolve(CODEX_DIR)

    /** The Codex home every reader addresses (hooks, peer attachment, MCP): `CODEX_HOME` when set, else `~/.codex`. */
    public fun codexDir(env: EnvReader, home: Path = dir(env)): Path =
        codexConfigured(env)?.let { declared(it, home) } ?: codexDefault(home)

    /** The shell's HOME when it names a directory; null means a pasted `$HOME` path cannot work. */
    public fun environmentHome(env: EnvReader): String? = env(HOME)?.takeIf(String::isNotBlank)

    /** The rule with both sources passed in: HOME when it names something, else [userHome]. */
    public fun of(env: EnvReader, userHome: String): String = environmentHome(env) ?: userHome

    /** Whether [entry] names a place from the root: an absolute path, or one from the home as `~` or `~/...`. */
    public fun rooted(entry: String): Boolean =
        entry.trim().let { it.startsWith("/") || it == "~" || it.startsWith("~/") }

    /** `~/rest` against [dir]; any other path as written. */
    public fun expand(raw: String, env: EnvReader = EnvReader(System::getenv)): String =
        if (raw.startsWith("~/")) dir(env).toString() + raw.substring(1) else raw

    /** A folder splice.toml names ([raw]): a bare `~` or a leading `~/` read as [home], anything else as written; null
     *  for text no path can spell. `[daemon] state_dir` reads this way, and so does the launch profiles' root in it. */
    public fun declared(raw: String, home: Path): Path? = try {
        when {
            raw == "~" -> home
            // A second slash would make the rest absolute, and an absolute path resolves to itself.
            raw.startsWith("~/") -> home.resolve(raw.removePrefix("~").trimStart('/'))
            else -> Paths.get(raw)
        }
    } catch (failure: InvalidPathException) {
        HandledFailures.record("user_home.declared_path", failure)
        null
    }

    /** The test seam: [block] runs with [home] as the home of every resolution in this process, then the
     *  environment answers again. Process-wide on purpose: a CLI verb builds its paths deep inside, on
     *  whatever thread, where no injected value reaches, which is how the user.home property this
     *  replaces reached them. Tests may no longer move user.home: HOME would outrank it. */
    public inline fun <T> within(home: Path, block: () -> T): T {
        val previous = redirected
        redirected = home
        try {
            return block()
        } finally {
            redirected = previous
        }
    }

    private const val HOME = "HOME"
    private const val USER_HOME_PROPERTY = "user.home"
}
