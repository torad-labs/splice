// NEW: V4-262 — every file splice writes has an entry in docs/wiki/disk-and-privacy.md's "What splice keeps on your disk"
//
// WHY THIS EXISTS. The site said splice saves no prompts or replies unless you turn that on, and the
// audit found six files holding content with nothing turned on. A section a reader can trust stays
// true only while nothing starts writing a file it does not list, and a new write is one line in any
// of 900 main source files. So the section is the disposition and this law is its ratchet.
//
// DENOMINATOR, FROM THE SOURCE (§24). Every Kotlin file under every module's src/main that the
// build's project map names (KotlinText.kotlinFiles), read on disk, so an untracked file counts. A
// file WRITES when its code, comments and strings blanked, calls a JDK or Kotlin primitive that
// creates, replaces, appends, copies, moves or links a file, opens a channel with any option but a
// bare READ, or redirects a process into a file; or when a string literal holds a shell redirect into
// a quoted, expanded path (`>> \"\$B\"`), which the shell the file spawns writes. In a HELPER's file a write to
// a path its caller names is not a site: its callers are, found by the helper's call pattern. Any other write
// in that file is a site like everyone else's.
//
// DISPOSITION. The section names each writing file by its file name (its module path when two writing
// files share a name). FAIL-CLOSED BOTH WAYS: UNLISTED, a writing file the section does not name, fails
// by path and line; STALE, a `.kt` name the section carries that writes nothing, fails too, so an entry
// cannot outlive its subject. A helper or a not-a-file call declared here that no longer matches is
// stale the same way.
//
// EVERY WRITE, NOT THE FIRST (V4-287). The section names files, so a second write in a file it already
// names passed: the scan kept each file's first write, and a not-a-file entry exempted every match of
// its call. [DiskWrites.Rules.sites] records each writing file's write calls and how many of each, as
// measured, and is a ratchet both ways: a new write call in a file (GROWN) or a new writing file
// (UNRECORDED) is red where it is, to be read against the file's row before the record is raised; a
// count above the measurement (SHRUNK) or a file that writes nothing (STALE SITES) is red until it is
// lowered. A not-a-file entry exempts the number of matches it declares, and one more is a write.
//
// NOT CAUGHT, and written down. A write through a third-party library handed a path, a shell redirect
// to an unquoted or literal path, reflection, and files written by a program splice only starts (the
// JVM's own crash files). The section's prose names the ones it knows.
package splice.quality

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

internal object DiskWrites {
    const val README: String = "docs/wiki/disk-and-privacy.md"
    const val HEADING: String = "## What splice keeps on your disk"

    /** A call whose effect is a file's bytes on disk: created, replaced, appended, copied, moved or linked. */
    private val PRIMITIVE = Regex(
        """\bFiles\s*\.\s*(?:write|writeString|newOutputStream|newBufferedWriter|copy|move|createFile|""" +
            """createTempFile|createSymbolicLink|createLink)\s*\(|""" +
            """\b(?:FileOutputStream|FileWriter|RandomAccessFile|PrintWriter)\s*\(|""" +
            """\.\s*(?:writeText|writeBytes|appendText|appendBytes|outputStream|bufferedWriter|printWriter)\s*\(|""" +
            """\bRedirect\s*\.\s*(?:to|appendTo)\s*\(""",
    )

    /** A channel writes unless its only option is READ, which is what it opens with when it is given none. */
    private val CHANNEL = Regex("""\b(?:FileChannel\s*\.\s*open|Files\s*\.\s*newByteChannel)\s*\(""")
    private val READ_OPTION = Regex("""\bREAD\b""")
    private val WRITE_OPTION = Regex("""\b(?:WRITE|APPEND|CREATE|CREATE_NEW|TRUNCATE_EXISTING|DELETE_ON_CLOSE)\b""")

    /** How far before a call its `fun` or `class` stands. */
    private const val DECLARATION_SPAN = 20
    private val COPIES = setOf("Files.copy(", "Files.move(")
    private val DECLARES = Regex("\\b(?:fun|class)\\s+$")
    private val ROOT = Regex("\\s*(?:this\\s*\\.\\s*)?([A-Za-z_]\\w*)\\s*(\\(?)")

    /** A shell redirect into a quoted, expanded path, as Kotlin spells it inside a string literal. */
    private val SHELL_REDIRECT = Regex("""(?<![0-9&])>>?\s*\\"\\\$""")

    private val KT_NAME = Regex("""[\w./-]*\b[A-Z]\w*\.kt\b""")
    private val SPACE = Regex("""\s+""")

    /** A file that writes whatever path its caller names, found at its callers by [call]. */
    data class Helper(val path: String, val call: Regex, val reason: String)

    /** A call the patterns match that writes no file, by the file it is in and the call's text. It
     *  exempts [matches] of them in that file, no more: one more of the same call is a write (V4-287). */
    data class NotAFile(val path: String, val call: String, val reason: String, val matches: Int = 1)

    /** [sites]: each writing file's write calls and how many of each, the V4-287 ratchet. */
    data class Rules(val helpers: List<Helper>, val notAFile: List<NotAFile>, val sites: Map<String, Map<String, Int>>)

    val SHIPPED: Rules = Rules(
        helpers = listOf(
            Helper(
                "integrations/storage/src/main/kotlin/splice/storage/io/SecureFile.kt",
                Regex("""\b(writeAtomic0600|writeAtomic|createNew0600)\s*\("""),
                "the owner-only writes: the atomic replace every credential and state file goes through, the same " +
                    "replace at a mode the caller names (Claude Code's settings file, which keeps its own), and the " +
                    "exclusive create of the first-run splice.toml",
            ),
            Helper(
                "integrations/storage/src/main/kotlin/splice/storage/io/JsonlSink.kt",
                Regex("""\bJsonlSink\s*\.\s*appendLine\s*\("""),
                "the locked JSONL append; it also keeps the file's `.lock` and one rolled `.1` beside it",
            ),
            Helper(
                "integrations/storage/src/main/kotlin/splice/storage/io/JsonlLocks.kt",
                Regex("""\bJsonlWhole\s*\.\s*(?:replace|mend)\s*\("""),
                "a JSONL file replaced whole, or mended after a write that was cut short, under the lock its appends " +
                    "hold (#525: two daemons keep records in one file while one retires); the lock is " +
                    "the same `.lock` JsonlSink keeps beside the file",
            ),
            Helper(
                "integrations/storage/src/main/kotlin/splice/storage/ActivityDays.kt",
                Regex("""\bActivityDays\s*\("""),
                "one JSONL file per UTC day in a store's directory, through JsonlSink",
            ),
        ),
        notAFile = listOf(
            NotAFile(
                "quality/compiler-plugin/src/main/kotlin/splice/firchecks/PublicSurfaceReport.kt",
                ".writeText(",
                "build time only: the compiler plugin writes one public-surface report per compiled source into the " +
                    "build's output directory; it never runs in the shipped daemon and writes nothing under splice's " +
                    "state",
            ),
            NotAFile(
                "integrations/mcp/src/main/kotlin/splice/control/mcp/hosted/HostedServerLifecycle.kt",
                ".bufferedWriter(",
                "a hosted MCP server's stdin: the process's output stream, not a file",
            ),
            NotAFile(
                "integrations/mcp/src/main/kotlin/splice/mcp/harness/NativeCodexMcpRpcSession.kt",
                ".bufferedWriter(",
                "the Codex app-server process stdin: Process.outputStream, not a file",
            ),
            NotAFile(
                "features/desktop/src/main/kotlin/splice/desktop/pipe/PipeLeg.kt",
                ".bufferedWriter(",
                "a Code tab session's program stdin (Claude Code or the translator): Process.outputStream, not a file",
            ),
            NotAFile(
                "integrations/mcp/src/main/kotlin/splice/control/mcp/McpContainment.kt",
                "Files.writeString(",
                "/proc/<pid>/oom_score_adj of a hosted MCP child: a kernel attribute that ends with the process",
            ),
            NotAFile(
                "integrations/codemode-bridge/src/main/kotlin/splice/codemode/bridge/stream/CodeModeRecoveryHistory.kt",
                ".appendText(",
                "Prefix.appendText(StringBuilder) joins in-memory recovery segments into a builder, never a file",
                matches = 2,
            ),
            NotAFile(
                "features/share/src/main/kotlin/splice/share/server/AnswerBody.kt",
                ".writeBytes(",
                "AnswerBody.whole() gathers an upstream answer's pieces into a ByteArrayOutputStream, never a file",
            ),
        ),
        sites = SHIPPED_SITES,
    )

    /** One writing file: its path from the root, the first line and call that make it one, and every
     *  write call it makes with the lines it makes it on. */
    data class Site(val path: String, val line: Int, val call: String, val calls: Map<String, List<Int>>) {
        val name: String get() = path.substringAfterLast('/')
    }

    data class Audit(val sites: List<Site>, val problems: List<String>)

    fun audit(files: List<File>, root: File, readme: String?, rules: Rules = SHIPPED): Audit {
        val scan = Scan(rules)
        val sites = files.mapNotNull { file ->
            scan.site(file.relativeTo(root).invariantSeparatorsPath, file.readText())
        }
        val problems = scan.stale()
        val section = readme?.let(::section)
        if (section == null) {
            problems += "NO SECTION: $README has no line \"$HEADING\"; every file splice writes is listed there"
        } else {
            problems += unlisted(sites, section) + stale(sites, section)
        }
        problems += ratchet(sites, rules.sites)
        return Audit(sites, problems)
    }

    /** V4-287: each writing file's write calls against [recorded], both ways. */
    private fun ratchet(sites: List<Site>, recorded: Map<String, Map<String, Int>>): List<String> {
        val stale = (recorded.keys - sites.map { it.path }.toSet()).sorted()
        return sites.flatMap { site -> recorded[site.path]?.let { measured(site, it) } ?: listOf(unrecorded(site)) } +
            stale.map { "STALE SITES: the ratchet records $it, which writes no file" }
    }

    private fun unrecorded(site: Site): String =
        "UNRECORDED: ${site.path} writes (${site.calls.keys.joinToString()}) and the ratchet records no write " +
            "there: read each against the file's row, then add ${entry(site)} to the sites"

    /** [site]'s write calls against [was], the counts the ratchet records for it. */
    private fun measured(site: Site, was: Map<String, Int>): List<String> {
        val grown = site.calls.filter { (call, lines) -> lines.size > (was[call] ?: 0) }.map { (call, lines) ->
            "GROWN: ${site.path} calls $call at line(s) ${lines.joinToString()} and the ratchet records " +
                "${was[call] ?: 0}: a new write in a file the section names; read it against the file's row, " +
                "then record ${entry(site)}"
        }
        val shrunk = was.filter { (call, count) -> (site.calls[call]?.size ?: 0) < count }.map { (call, count) ->
            "SHRUNK: ${site.path} calls $call ${site.calls[call]?.size ?: 0} time(s) and the ratchet records " +
                "$count: record ${entry(site)}, so no room is left for the next write"
        }
        return grown + shrunk
    }

    /** [site]'s ratchet entry as DiskWrites.SHIPPED's sites spell it. */
    private fun entry(site: Site): String = "\"${site.path}\" to mapOf(" +
        site.calls.entries.sortedBy { it.key }.joinToString { (call, lines) -> "\"$call\" to ${lines.size}" } + ")"

    /** The lines from [HEADING] up to the next `## ` heading, or null when the heading is missing. */
    fun section(readme: String): String? {
        val lines = readme.lines()
        val start = lines.indexOfFirst { it.trim() == HEADING }
        if (start < 0) return null
        val end = (start + 1 until lines.size).firstOrNull { lines[it].startsWith("## ") } ?: lines.size
        return lines.subList(start, end).joinToString("\n")
    }

    private fun unlisted(sites: List<Site>, section: String): List<String> {
        val named = KT_NAME.findAll(section).map { it.value }.toSet()
        val shared = sites.groupBy { it.name }.filterValues { it.size > 1 }.keys
        val listed = { site: Site ->
            named.any { it.endsWith(site.path) } || (site.name !in shared && site.name in named)
        }
        return sites.filterNot(listed).map { site ->
            val how = if (site.name in shared) "its module path (two writing files are ${site.name})" else site.name
            "UNLISTED: ${site.path}:${site.line} writes a file (${site.call}) and the section does not name $how"
        }
    }

    private fun stale(sites: List<Site>, section: String): List<String> =
        KT_NAME.findAll(section).map { it.value }.distinct().filter { name ->
            sites.none { site -> name == site.name || site.path.endsWith(name.trimStart('.', '/')) }
        }.map { "STALE: the section names $it, which writes no file in any module's src/main" }.toList()

    /** One pass over the files, remembering which declared helpers and exemptions were met. */
    private class Scan(private val rules: Rules) {
        private val helperFiles = mutableSetOf<Helper>()
        private val called = mutableSetOf<Helper>()

        /** How many matches each not-a-file entry met, the ones past its declared count included. */
        private val exempted = mutableMapOf<NotAFile, Int>()

        fun site(path: String, source: String): Site? {
            val helper = rules.helpers.firstOrNull { it.path == path }
            val code = KotlinText.blankCommentsAndStrings(source)
            val calls = helperCalls(code)
            val found = primitives(path, code) + channels(code) + calls.map { it.second } + shellRedirects(source)
            // A helper's own calls keep no helper from being stale: a caller has to be in another file.
            if (helper == null) called += calls.map { it.first } else helperFiles += helper
            val forwards = if (helper == null) null else Forwards(source)
            val hits = found.filterNot { forwards?.covers(it) == true }.sortedBy { it.first }
            val first = hits.firstOrNull() ?: return null
            val lines = hits.groupBy({ it.second }, { KotlinText.lineOf(source, it.first) })
            return Site(path, KotlinText.lineOf(source, first.first), first.second, lines)
        }

        fun stale(): MutableList<String> {
            val problems = mutableListOf<String>()
            rules.helpers.filter { it !in helperFiles }.forEach { problems += "STALE HELPER: ${it.path} is gone" }
            rules.helpers.filter { it !in called }.forEach { problems += "STALE HELPER: ${it.path} is called nowhere" }
            rules.notAFile.forEach { entry ->
                val met = exempted[entry] ?: 0
                if (met == 0) problems += "STALE NOT-A-FILE: ${entry.path} no longer calls ${entry.call}"
                if (met in 1 until entry.matches) {
                    problems += "STALE NOT-A-FILE: ${entry.path} calls ${entry.call} $met time(s) and the exemption " +
                        "covers ${entry.matches}: lower it to $met"
                }
            }
            return problems
        }

        private fun primitives(path: String, code: String): List<Pair<Int, String>> =
            PRIMITIVE.findAll(code).mapNotNull { match ->
                val call = match.value.replace(SPACE, "")
                val exempt = rules.notAFile.firstOrNull { it.path == path && it.call == call }
                val met = exempt?.let { exempted.merge(it, 1, Int::plus) } ?: 0
                if (exempt != null && met <= exempt.matches) null else match.range.first to call
            }.toList()

        private fun channels(code: String): List<Pair<Int, String>> = CHANNEL.findAll(code).mapNotNull { match ->
            val close = KotlinText.closeParen(code, match.range.last) ?: code.length
            val args = code.substring(match.range.last, close)
            val given = KotlinText.splitTopLevel(args.drop(1)).count { it.isNotBlank() }
            val readOnly = given == 1 || (READ_OPTION.containsMatchIn(args) && !WRITE_OPTION.containsMatchIn(args))
            if (readOnly) null else match.range.first to match.value.replace(SPACE, "")
        }.toList()

        private fun helperCalls(code: String): List<Pair<Helper, Pair<Int, String>>> = rules.helpers.flatMap { helper ->
            helper.call.findAll(code).map { helper to (it.range.first to it.value.replace(SPACE, "")) }.toList()
        }

        private fun shellRedirects(source: String): List<Pair<Int, String>> {
            val kinds = KotlinText.kinds(source)
            return SHELL_REDIRECT.findAll(source).filter { kinds[it.range.first] == KotlinText.STRING }
                .map { it.range.first to "a shell redirect" }.toList()
        }
    }

    /** Which writes of one helper file go where its caller says: to a parameter of the function or class around the
     *  write, or to a path built from one. */
    private class Forwards(source: String) {
        private val scopes = KotlinScopes(source)

        /** [hit]: a write's offset and its call. The helper's own declaration writes nothing. */
        fun covers(hit: Pair<Int, String>): Boolean {
            val (at, call) = hit
            val open = scopes.code.indexOf('(', at)
            if (DECLARES.containsMatchIn(scopes.code.substring(0, at).takeLast(DECLARATION_SPAN))) return true
            if (open < 0 || !call.endsWith('(')) return false
            if (call.startsWith('.')) return scopes.operandBefore(at)?.let { !it.call && named(it.name, it.at) } == true
            val target = scopes.arguments(open).getOrNull(if (call in COPIES) 1 else 0)
            return target != null && callerNamed(target)
        }

        /** Whether the path at [range] starts from a parameter, or is what a call makes of one. */
        private fun callerNamed(range: IntRange): Boolean {
            val root = ROOT.matchAt(scopes.code, range.first) ?: return false
            if (root.groupValues[2].isEmpty()) return named(root.groupValues[1], root.groups[1]!!.range.first)
            return scopes.arguments(root.range.last).any(::callerNamed)
        }

        private fun named(name: String, at: Int): Boolean {
            val binding = scopes.resolve(name, at) ?: return false
            return binding.parameter || binding.init?.let(::callerNamed) == true
        }
    }
}

/** V4-287: each writing file's write calls and how many of each, measured at 3de98a1f8 (2026-09-26, 61
 *  writing files) and edited by hand when a write is added or removed; the ratchet prints the entry. */
private val SHIPPED_SITES: Map<String, Map<String, Int>> = mapOf(
    "features/accounts/src/main/kotlin/splice/accounts/order/AccountOrderStore.kt" to mapOf("writeAtomic0600(" to 2),
    // Use now pins outlive the daemon (Nov 3, 2026): the pins file, and the one backup of the file it replaced.
    "features/accounts/src/main/kotlin/splice/accounts/order/AccountPinStore.kt" to mapOf("writeAtomic0600(" to 2),
    // The names a person gave logins, by ref (labels only, Oct 12): one atomic owner-only write per rename.
    "features/accounts/src/main/kotlin/splice/accounts/pool/AccountNameStore.kt" to mapOf("writeAtomic0600(" to 1),
    "features/accounts/src/main/kotlin/splice/accounts/keys/KeyLedger.kt" to
        mapOf("Files.move(" to 1, "writeAtomic0600(" to 1),
    // Oct 13: the second move rolls a daemon.log an older release wrote aside before the escaping writer's first line.
    "app/src/main/kotlin/splice/app/DaemonLogFile.kt" to mapOf(
        "Files.move(" to 2,
        "Files.newBufferedWriter(" to 1,
    ),
    "app/src/main/kotlin/splice/app/BootFailureReport.kt" to mapOf("Files.writeString(" to 1),
    // The manager's shipped home and owner-only write inventory, in the manager-home disk page row.
    "features/lifecycle/src/main/kotlin/splice/lifecycle/manager/ManagerHome.kt" to mapOf(
        "FileChannel.open(" to 1,
        "Files.createTempFile(" to 1,
        "Files.move(" to 1,
        "writeAtomic0600(" to 2,
    ),
    "app/src/main/kotlin/splice/app/daemon/DaemonLock.kt" to mapOf("FileChannel.open(" to 1),
    // The MCP hub front's environment file, in the mcp-front.env disk page row.
    "app/src/main/kotlin/splice/app/McpFrontEnv.kt" to mapOf("writeAtomic0600(" to 1),
    // The start archive a boot check records and lays beside its jar, in the splice.jsa disk page row.
    "app/src/main/kotlin/splice/app/cli/BootArchive.kt" to mapOf("Files.copy(" to 1, "Files.move(" to 1),
    // The install boot canary's sanitized scratch config, in the splice-canary disk page row.
    "app/src/main/kotlin/splice/app/cli/BootCanary.kt" to mapOf("writeAtomic0600(" to 1),
    "app/src/main/kotlin/splice/app/cli/CanaryRunner.kt" to mapOf("Redirect.to(" to 1),
    // Registration replacement and its content-addressed backup are owned by the extracted registration writer.
    "features/setup/src/main/kotlin/splice/setup/mcp/McpServiceRegistration.kt" to mapOf("writeAtomic0600(" to 2),
    "app/src/main/kotlin/splice/app/head/HeadTraceStores.kt" to mapOf("ActivityDays(" to 1),
    // The per-session fallback models, in the session-fallbacks.json disk page row.
    "app/src/main/kotlin/splice/app/retire/HeadBackup.kt" to mapOf(
        "Files.copy(" to 3,
        "Files.move(" to 2,
        "Files.createSymbolicLink(" to 2,
        "writeAtomic0600(" to 2,
    ),
    "app/src/main/kotlin/splice/app/head/SessionFallbackStore.kt" to mapOf("writeAtomic0600(" to 1),
    "integrations/mcp/src/main/kotlin/splice/mcp/harness/AgyMcpConfigWriter.kt" to mapOf("writeAtomic0600(" to 1),
    "integrations/mcp/src/main/kotlin/splice/mcp/harness/AgyMcpManagedState.kt" to mapOf("writeAtomic0600(" to 1),
    "integrations/mcp/src/main/kotlin/splice/mcp/harness/CodexMcpTomlWriter.kt" to mapOf("writeAtomic0600(" to 1),
    "integrations/mcp/src/main/kotlin/splice/mcp/harness/McpConfigBackup.kt" to mapOf("writeAtomic0600(" to 1),
    "integrations/mcp/src/main/kotlin/splice/mcp/harness/NativeCodexMcpFiles.kt" to mapOf("writeAtomic0600(" to 2),
    // Codex peer hooks installed or migrated by `splice setup` / `splice setup --update`, in the ~/.codex/hooks.json disk page row.
    "features/sessions/src/main/kotlin/splice/sessions/peercontrol/CodexPeerHooks.kt" to
        mapOf("writeAtomic0600(" to 2),
    // An added account's hold file, renamed once from the name an earlier splice gave it.
    "features/auth/src/main/kotlin/splice/auth/ProviderHoldMigration.kt" to mapOf("Files.move(" to 1),
    "features/auth/src/main/kotlin/splice/auth/claude/ClaudeAccountFolders.kt" to mapOf("writeAtomic0600(" to 4),
    "features/auth/src/main/kotlin/splice/auth/claude/ClaudeAccountMigration.kt" to mapOf(
        "Files.move(" to 1,
        "writeAtomic0600(" to 1,
    ),
    "features/auth/src/main/kotlin/splice/auth/claude/ClaudeCredentialProfiles.kt" to mapOf("writeAtomic0600(" to 1),
    "features/auth/src/main/kotlin/splice/auth/claude/UnconfirmedSpends.kt" to mapOf("writeAtomic0600(" to 1),
    "features/auth/src/main/kotlin/splice/auth/claude/ClaudeRemovedOwnLogins.kt" to mapOf("writeAtomic0600(" to 1),
    // A console Claude sign-in's BROWSER script, and the links it appends, in the splice-claude-signin disk page row.
    "features/auth/src/main/kotlin/splice/auth/claude/NativeClaudeAuth.kt" to
        mapOf("Files.writeString(" to 1, "a shell redirect" to 1),
    // The door's records (Desktop's and the terminal `claude`'s lane), and settings.json with an older splice's door
    // taken out of it: at the file's own mode, or owner-only where the filesystem keeps no modes.
    "integrations/storage/src/main/kotlin/splice/storage/io/FileStateRecords.kt" to mapOf("writeAtomic0600(" to 1),
    "features/desktop/src/main/kotlin/splice/desktop/setup/DesktopSettingsFile.kt" to
        mapOf("writeAtomic0600(" to 1, "writeAtomic(" to 1),
    "features/desktop/src/main/kotlin/splice/desktop/setup/LegacyBesideRepair.kt" to mapOf(".writeText(" to 1),
    "features/desktop/src/main/kotlin/splice/desktop/setup/DesktopLibraryFiles.kt" to
        mapOf("writeAtomic(" to 1, "writeAtomic0600(" to 1),
    // The Desktop policy values set in the console, in the desktop-policy-overrides.json disk page row.
    "features/desktop/src/main/kotlin/splice/desktop/setup/DesktopPolicyOverrides.kt" to mapOf("writeAtomic0600(" to 1),
    // Which program each Desktop session runs on, in the desktop-harnesses.json disk page row.
    "features/desktop/src/main/kotlin/splice/desktop/harness/DesktopHarnessFile.kt" to mapOf("writeAtomic0600(" to 1),
    "features/desktop/src/main/kotlin/splice/desktop/catalog/DesktopCodeWindows.kt" to mapOf("writeAtomic0600(" to 1),
    // The ChatGPT (Splice) profile's Codex configuration, in the chatgpt-splice disk page row.
    "features/desktop/src/main/kotlin/splice/desktop/chatgpt/ChatGptProfile.kt" to mapOf("writeAtomic0600(" to 1),
    "features/desktop/src/main/kotlin/splice/desktop/setup/DesktopPrograms.kt" to mapOf("writeAtomic(" to 4),
    "features/desktop/src/main/kotlin/splice/desktop/setup/ModAssets.kt" to mapOf("writeAtomic0600(" to 1),
    "features/desktop/src/main/kotlin/splice/desktop/steer/SteerJournal.kt" to mapOf("writeAtomic0600(" to 1),
    "features/desktop/src/main/kotlin/splice/desktop/steer/ProjectJournal.kt" to mapOf("writeAtomic0600(" to 2),
    "features/desktop/src/main/kotlin/splice/desktop/steer/ProjectHelpers.kt" to mapOf("writeAtomic0600(" to 1),
    // Explicit `splice desktop wrapper --install` / guided setup merge of managed settings (backup + atomic write / stage).
    "features/setup/src/main/kotlin/splice/setup/desktop/ManagedSettingsWrite.kt" to mapOf("writeAtomic(" to 1),
    "features/setup/src/main/kotlin/splice/setup/desktop/ManagedSettingsPriorStore.kt" to mapOf(
        "writeAtomic0600(" to 1,
    ),
    "features/desktop/src/main/kotlin/splice/desktop/setup/DesktopHooks.kt" to
        mapOf("writeAtomic(" to 1, "writeAtomic0600(" to 1),
    "features/sessions/src/main/kotlin/splice/sessions/command/peer/PeerHookExports.kt" to mapOf(
        "Files.newBufferedWriter(" to 1,
    ),
    // The names of the mcp modes the daemon gives Claude Desktop, in the desktop-own-mcp.json disk page row.
    "features/desktop/src/main/kotlin/splice/desktop/setup/DesktopOwnMcp.kt" to mapOf("writeAtomic0600(" to 1),
    // An extension or skill copied whole into Desktop's gateway profile: staged beside it, then moved into place.
    "features/desktop/src/main/kotlin/splice/desktop/setup/DesktopTreeCopy.kt" to
        mapOf("Files.copy(" to 1, "Files.createSymbolicLink(" to 1, "Files.move(" to 1),
    "features/desktop/src/main/kotlin/splice/desktop/setup/launcher/MacAppLock.kt" to mapOf("FileChannel.open(" to 1),
    "features/desktop/src/main/kotlin/splice/desktop/setup/launcher/MacAppRetirement.kt" to mapOf("Files.move(" to 2),
    "features/desktop/src/main/kotlin/splice/desktop/setup/launcher/MacAppStaging.kt" to mapOf(
        "Files.copy(" to 1,
        "Files.createLink(" to 1,
        "Files.createTempFile(" to 3,
        "Files.move(" to 2,
        "Files.writeString(" to 2,
    ),
    // The console launch page, 0600, documented in the console-open.html disk page row.
    "features/setup/src/main/kotlin/splice/setup/status/ConsoleCommand.kt" to mapOf("writeAtomic0600(" to 1),
    "integrations/storage/src/main/kotlin/splice/storage/config/ConfigService.kt" to mapOf("writeAtomic0600(" to 1),
    // Both retirement records: command-retirements.json and retired-heads.json.
    "integrations/storage/src/main/kotlin/splice/storage/retired/RetirementRecords.kt" to
        mapOf("writeAtomic0600(" to 1),
    "integrations/storage/src/main/kotlin/splice/storage/speed/SessionSpeeds.kt" to mapOf("writeAtomic0600(" to 1),
    // Opt-in user MCP server registry and its content-addressed backups, in the mcp-registry.json disk page row.
    "integrations/storage/src/main/kotlin/splice/storage/mcp/McpUserRegistry.kt" to mapOf("writeAtomic0600(" to 2),
    // The private MCP receipt row: two platform branches create the same lock, one atomic publication writes each entry.
    "integrations/storage/src/main/kotlin/splice/storage/mcp/McpToolResultFiles.kt" to mapOf(
        "FileChannel.open(" to 2,
        "writeAtomic0600(" to 1,
    ),
    // The MCP roots verdicts, digests only, documented in the mcp-roots-bound disk page row.
    "integrations/storage/src/main/kotlin/splice/storage/mcp/FileMcpRootsVerdicts.kt" to mapOf("writeAtomic0600(" to 1),
    // The hub's kept listings, holder records, generation-specific retirement evidence and durable drain pins,
    // documented in the mcp-listings, mcp-hub and mcp-hub/drain-pins disk page rows. Replacement outcomes make an
    // interrupted retirement retryable without replaying it; drain pins keep an exact generation from eviction.
    "integrations/mcp/src/main/kotlin/splice/control/mcp/hub/HubListings.kt" to mapOf("writeAtomic0600(" to 1),
    // Holder records and launcher gates belong to the file layer; generation exit receipts stay with their owner.
    "integrations/mcp/src/main/kotlin/splice/control/mcp/hub/records/HubRecordFiles.kt" to
        mapOf("writeAtomic0600(" to 2),
    "integrations/mcp/src/main/kotlin/splice/control/mcp/hub/records/HubHolderExitEvidence.kt" to
        mapOf("writeAtomic0600(" to 1),
    "integrations/mcp/src/main/kotlin/splice/control/mcp/hub/HubHolderRetirements.kt" to mapOf("writeAtomic0600(" to 1),
    "integrations/mcp/src/main/kotlin/splice/control/mcp/hub/HubDrainPins.kt" to mapOf("writeAtomic0600(" to 1),
    // Private handover envelopes, operator-approved link repairs and damaged settings backups.
    "features/desktop/src/main/kotlin/splice/desktop/acp/PeerTransfer.kt" to mapOf(
        "createNew0600(" to 1,
        "JsonlSink.appendLine(" to 1,
    ),
    "features/desktop/src/main/kotlin/splice/desktop/setup/DesktopOverrideRepair.kt" to mapOf(
        "createNew0600(" to 1,
    ),
    "integrations/claude-code/src/main/kotlin/splice/client/resume/LinkRepair.kt" to mapOf(
        "Files.move(" to 2,
        "Files.createSymbolicLink(" to 1,
    ),
    // Oct 13: canonical MCP publication replaces McpHubWiring's boot overwrite. One first-run create, then the
    // no-bootstrap fence, its copy carried from mcp-hub, the active key and its binding, in their disk page rows.
    "integrations/claude-code/src/main/kotlin/splice/client/mcp/McpAccessPublication.kt" to mapOf(
        "createNew0600(" to 1,
        "writeAtomic0600(" to 4,
    ),
    // Oct 13: selective regeneration backs up each matching file, then publishes only its revoked MCP headers.
    // Both writes are owner-only, in the header-backups and explicitly supplied JSON-file disk page rows.
    "integrations/claude-code/src/main/kotlin/splice/client/mcp/McpHeaderRegeneration.kt" to mapOf(
        "createNew0600(" to 1,
        "writeAtomic0600(" to 1,
    ),
    // The hub launch file and the V4-445 file, in the mcp-hub/launch-<pid> and wrapped-mcp disk page rows.
    "integrations/claude-code/src/main/kotlin/splice/client/mcp/McpHubLaunch.kt" to mapOf("writeAtomic0600(" to 1),
    "integrations/claude-code/src/main/kotlin/splice/client/mcp/HostedMcpOverlay.kt" to mapOf("writeAtomic0600(" to 1),
    // The file of the servers splice answers itself (the mcp modes), in the own-mcp disk page row.
    "integrations/claude-code/src/main/kotlin/splice/client/mcp/OwnMcpLaunch.kt" to mapOf("writeAtomic0600(" to 1),
    // The plugin flag check's throwaway plugin and its per-version verdicts, in their disk page rows.
    "integrations/claude-code/src/main/kotlin/splice/client/mcp/PluginFlagCheck.kt" to
        mapOf("Files.writeString(" to 3),
    "integrations/claude-code/src/main/kotlin/splice/client/mcp/PluginFlagVerdicts.kt" to
        mapOf("writeAtomic0600(" to 1),
    "integrations/storage/src/main/kotlin/splice/storage/config/KeyStore.kt" to mapOf(
        "FileChannel.open(" to 1,
        "writeAtomic0600(" to 1,
    ),
    // A key held in one state file: the management key and the desktop key, minted and replaced through one write,
    // in the mgmt-key and desktop-key disk page rows.
    "integrations/storage/src/main/kotlin/splice/storage/config/FileHeldKey.kt" to mapOf("writeAtomic0600(" to 1),
    // The digests of the keys a rotation retired, owner-only, in the retired-keys disk page row.
    "integrations/storage/src/main/kotlin/splice/storage/config/RetiredKeys.kt" to mapOf("writeAtomic0600(" to 1),
    // The metrics key a Prometheus job reads, in the metrics-key disk page row.
    "app/src/main/kotlin/splice/app/control/perf/MetricsKey.kt" to mapOf("writeAtomic0600(" to 1),
    // Dec 24, 2026: the stops of a plan limit splice acted on, in the session-wakes.jsonl disk page row.
    "app/src/main/kotlin/splice/app/control/wake/WakeLedger.kt" to mapOf("JsonlSink.appendLine(" to 1),
    "integrations/storage/src/main/kotlin/splice/storage/config/TurnKey.kt" to mapOf("writeAtomic0600(" to 1),
    "integrations/storage/src/main/kotlin/splice/storage/model/ClientWindows.kt" to mapOf("writeAtomic0600(" to 1),
    // Empty seatd mirror exclusion in each private, short-lived agy workspace.
    "integrations/providers/antigravity/src/main/kotlin/splice/provider/antigravity/AgyScratch.kt" to
        mapOf("Files.createFile(" to 1),
    // The timeout marker and the native Desktop Chat session record documented in disk-and-privacy.
    "integrations/providers/antigravity/src/main/kotlin/splice/provider/antigravity/AgyKeyring.kt" to
        mapOf("Files.move(" to 1),
    "integrations/providers/antigravity/src/main/kotlin/splice/provider/antigravity/door/DoorResume.kt" to
        mapOf("Files.move(" to 1, "writeAtomic0600(" to 1),
    // Stable owner lock files and private tool receipts under agy-chat-resume, documented in disk-and-privacy.
    "integrations/providers/antigravity/src/main/kotlin/splice/provider/antigravity/door/DoorOwner.kt" to
        mapOf("FileChannel.open(" to 1),
    "integrations/providers/antigravity/src/main/kotlin/splice/provider/antigravity/door/DoorReceiptRecovery.kt" to
        mapOf("writeAtomic0600(" to 1),
    "integrations/providers/antigravity/src/main/kotlin/splice/provider/antigravity/door/PausedOutput.kt" to
        mapOf("FileChannel.open(" to 2),
    "integrations/providers/antigravity/src/main/kotlin/splice/provider/antigravity/door/DoorToolJournal.kt" to
        mapOf("writeAtomic0600(" to 1),
    // Dec 26, 2026: links to the person's own agy folder, without its MCP servers' file, for Desktop's Gemini chats.
    "integrations/providers/antigravity/src/main/kotlin/splice/provider/antigravity/door/AgyChatFolder.kt" to
        mapOf("Files.createSymbolicLink(" to 1),
    // Dec 28, 2026: temporary PreInvocation hook config and one-session loopback bearer header in splice-agy-<id>/.agents.
    "integrations/providers/antigravity/src/main/kotlin/splice/provider/antigravity/door/DoorSystemHook.kt" to
        mapOf("writeAtomic0600(" to 2),
    // Nov 21, 2026: a Claude Desktop session on agy keeps a `claude`'s transcript and running record, in the
    // projects/<folder>/<session id>.jsonl and sessions/<pid>.json disk page rows.
    "integrations/providers/antigravity/src/main/kotlin/splice/provider/antigravity/ClaudeTranscript.kt" to
        mapOf("JsonlSink.appendLine(" to 2),
    "integrations/providers/antigravity/src/main/kotlin/splice/provider/antigravity/ClaudeSessionRecord.kt" to
        mapOf("writeAtomic0600(" to 1),
    // Nov 19, 2026: what a mode keeps per session (modes/README.md), owner-only, in the modes/<mode> disk page row.
    "features/modes/src/main/kotlin/splice/modeshost/FileModeStore.kt" to mapOf("writeAtomic0600(" to 1),
    "features/modes/src/main/kotlin/splice/modeshost/ModArtifacts.kt" to mapOf("writeAtomic0600(" to 1),
    // Remembers served trusted project folders and their last advertised Desktop MCP server names.
    "features/mods/src/main/kotlin/splice/mods/ModProjects.kt" to mapOf("writeAtomic0600(" to 1),
    "features/mods/src/main/kotlin/splice/mods/grant/ModGrants.kt" to mapOf("writeAtomic0600(" to 1),
    "features/mods/src/main/kotlin/splice/mods/install/InstalledMods.kt" to mapOf("writeAtomic0600(" to 2),
    "features/mods/src/main/kotlin/splice/mods/install/ModFiles.kt" to mapOf("Files.newOutputStream(" to 1),
    "features/mods/src/main/kotlin/splice/mods/install/ModHashes.kt" to mapOf("writeAtomic0600(" to 1),
    "features/mods/src/main/kotlin/splice/mods/install/ModStage.kt" to mapOf("Files.move(" to 1),
    "features/mods/src/main/kotlin/splice/mods/run/ModHostScript.kt" to mapOf("writeAtomic0600(" to 2),
    // Bundled Splice Claude Code plugin and standalone agent skills laid into default or custom skill directories.
    "features/launch/src/main/kotlin/splice/launch/plugin/SplicePlugin.kt" to mapOf("writeAtomic(" to 1),
    "features/mods/src/main/kotlin/splice/mods/run/ModRunFiles.kt" to mapOf("writeAtomic0600(" to 1),
    "features/mods/src/main/kotlin/splice/mods/run/ModStartLock.kt" to mapOf("FileChannel.open(" to 1),
    "features/mods/src/main/kotlin/splice/mods/run/ModLog.kt" to
        mapOf("Files.move(" to 1, "Files.write(" to 1, "createNew0600(" to 1),
    // The economics backfill's covered edge kept across restarts, documented in the perf backfill edge disk page row.
    "features/usage/src/main/kotlin/splice/usage/sources/EconomicsBackfill.kt" to mapOf("writeAtomic0600(" to 1),
    // The hourly view's judged hours kept across restarts, documented in the probe judgments disk page row.
    "features/usage/src/main/kotlin/splice/usage/sources/ProbeJudgments.kt" to mapOf("writeAtomic0600(" to 1),
    // Nov 12, 2026: which notices about a command's last login were already sent, owner-only, in the login-alerts
    // disk page row.
    "features/diagnostics/src/main/kotlin/splice/diagnostics/doctor/accounts/LoginAlerting.kt" to
        mapOf("writeAtomic0600(" to 1),
    // Nov 12, 2026: the price table as the project's main branch last served it, owner-only, in the
    // published-rates.tsv disk page row.
    "features/lifecycle/src/main/kotlin/splice/lifecycle/prices/PriceRefresh.kt" to mapOf("writeAtomic0600(" to 1),
    // The hourly view's settled repricing kept across restarts, documented in the reprice disk page row.
    "features/usage/src/main/kotlin/splice/usage/sources/RepriceKept.kt" to mapOf("writeAtomic0600(" to 1),
    // The warm-launch hint holds only the last observed PID, port and configuration digests.
    "features/lifecycle/src/main/kotlin/splice/lifecycle/start/WarmLaunch.kt" to mapOf("writeAtomic0600(" to 1),
    // The non-secret launcher declaration documented in the launch-owners disk page row.
    "integrations/storage/src/main/kotlin/splice/storage/process/LaunchOwners.kt" to mapOf("writeAtomic0600(" to 1),
    "features/mods/src/main/kotlin/splice/mods/sessions/ModLaunchFiles.kt" to mapOf("writeAtomic0600(" to 1),
    "features/mods/src/main/kotlin/splice/mods/sessions/ModSessionLedger.kt" to mapOf("writeAtomic0600(" to 1),
    "app/src/main/kotlin/splice/app/cli/ConfigFixSession.kt" to mapOf("writeAtomic0600(" to 1),
    // Failure-handling slice 4: the fix session clears a retired knob saved in config.json, after its backup, in the
    // config.json disk page row.
    "integrations/storage/src/main/kotlin/splice/storage/config/SavedSettings.kt" to mapOf("writeAtomic0600(" to 1),
    // upgrade-compat: the daemon's copy of a config.json before it clears a setting splice no longer reads, in the
    // config-backups disk page row.
    "integrations/topology/src/main/kotlin/splice/topology/TopologyBackup.kt" to mapOf("writeAtomic0600(" to 1),
    // The splice.toml save lock documented in the splice.toml disk page row.
    "integrations/storage/src/main/kotlin/splice/storage/io/TopologyFileAccess.kt" to mapOf("FileChannel.open(" to 1),
    "integrations/topology/src/main/kotlin/splice/topology/TopologyWriter.kt" to mapOf("writeAtomic0600(" to 2),
    "features/onboarding/src/main/kotlin/splice/onboarding/AddWrite.kt" to mapOf("writeAtomic0600(" to 1),
    "features/diagnostics/src/main/kotlin/splice/diagnostics/doctor/DoctorProbeWrite.kt" to mapOf(
        "Files.createTempFile(" to 1,
    ),
    "features/diagnostics/src/main/kotlin/splice/diagnostics/doctor/report/DoctorJsonReport.kt" to mapOf(
        "writeAtomic0600(" to 1,
    ),
    "features/diagnostics/src/main/kotlin/splice/diagnostics/doctor/report/DoctorReportFiles.kt" to mapOf(
        "Files.writeString(" to 1,
    ),
    // The Antigravity shim install.sh lays, laid again by `splice install --all` and an upgrade's aftercare (Nov 23).
    "features/launch/src/main/kotlin/splice/launch/install/GeminiShim.kt" to mapOf("writeAtomic(" to 1),
    "features/launch/src/main/kotlin/splice/launch/install/CommandLinks.kt" to mapOf("Files.move(" to 2),
    "features/launch/src/main/kotlin/splice/launch/install/InstallLinker.kt" to mapOf("Files.createSymbolicLink(" to 1),
    "features/launch/src/main/kotlin/splice/launch/install/OwnedLinkRemoval.kt" to mapOf(
        "Files.createLink(" to 1,
        "Files.createSymbolicLink(" to 1,
        "Files.move(" to 1,
    ),
    "features/launch/src/main/kotlin/splice/launch/recipe/DoorSettingsFiles.kt" to mapOf("writeAtomic0600(" to 3),
    "features/lifecycle/src/main/kotlin/splice/lifecycle/start/DaemonLaunch.kt" to mapOf("a shell redirect" to 2),
    "features/lifecycle/src/main/kotlin/splice/lifecycle/restart/DaemonSuccessor.kt" to mapOf(
        "Redirect.appendTo(" to 1,
        "createNew0600(" to 1,
    ),
    "features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/SystemdUpgradeLauncher.kt" to mapOf(
        "Redirect.appendTo(" to 1,
        "a shell redirect" to 3,
    ),
    "features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/ConfigChange.kt" to mapOf("writeAtomic0600(" to 2),
    "features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/ConfigForTarget.kt" to mapOf("writeAtomic0600(" to 1),
    "features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeActivation.kt" to mapOf("Files.copy(" to 1),
    "features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeCommand.kt" to mapOf("Files.move(" to 1),
    // The launcher's and the hub programs' one replace, by a temp sibling and a rename.
    "features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/LiveFile.kt" to mapOf(
        "Files.copy(" to 1,
        "Files.move(" to 1,
    ),
    // The report an upgrade keeps (upgrade-report.json in the state dir), replaced whole.
    "features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/report/UpgradeReports.kt" to
        mapOf("writeAtomic0600(" to 1),
    // Oct 13: the second write and move are RejectedReleases' whole-file replace of upgrade-rejected in the state dir.
    "features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeLayout.kt" to mapOf(
        "Files.copy(" to 3,
        "Files.createSymbolicLink(" to 1,
        "Files.move(" to 5,
        "Files.writeString(" to 2,
    ),
    "features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeLock.kt" to mapOf("FileChannel.open(" to 1),
    // The optional seatd bundle extracts verified files and symlinks in a private stage, publishes their directory at
    // once, and safely links ~/.local/bin/{seatd,seat} when free or Splice-owned.
    "features/lifecycle/src/main/kotlin/splice/lifecycle/seatd/SeatdArchive.kt" to mapOf(
        "Files.createSymbolicLink(" to 1,
        "Files.newOutputStream(" to 1,
    ),
    "features/lifecycle/src/main/kotlin/splice/lifecycle/seatd/SeatdExchange.kt" to mapOf("Files.copy(" to 1),
    "features/lifecycle/src/main/kotlin/splice/lifecycle/seatd/SeatdStage.kt" to mapOf(
        "Files.createFile(" to 1,
        "Files.createSymbolicLink(" to 1,
        "Files.move(" to 3,
        "Files.writeString(" to 1,
    ),
    // A release asset streamed into its `.part` sibling in the stage and renamed onto its own name once its sha256
    // matches (2026-11-10, replacing UpgradeRelease's whole-file write), in the releases/.staging disk page row.
    "features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeDownloadFiles.kt" to mapOf(
        "Files.move(" to 1,
        "Files.newOutputStream(" to 1,
    ),
    // Splice's own systemd user units, each staged in a temp file and moved into place, in the systemd/user disk page
    // row, and the record of the hub units earlier installs wrote, rewritten as they retire, in the
    // mcp-hub/units-written row.
    "features/lifecycle/src/main/kotlin/splice/lifecycle/units/SpliceUnits.kt" to mapOf(
        "Files.createTempFile(" to 1,
        "Files.move(" to 1,
        "Files.write(" to 1,
        "writeAtomic0600(" to 1,
    ),
    // A run's record, written beside its name and renamed in, so a reader never meets half of it.
    "features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeRuns.kt" to mapOf(
        "Files.move(" to 1,
        "Files.writeString(" to 1,
    ),
    "features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeWrapper.kt" to mapOf("Files.copy(" to 1),
    "features/models/src/main/kotlin/splice/models/discovery/RosterCache.kt" to mapOf("writeAtomic0600(" to 1),
    "features/sessions/src/main/kotlin/splice/sessions/activity/ActivityStores.kt" to mapOf("ActivityDays(" to 2),
    "features/sessions/src/main/kotlin/splice/sessions/teams/TeamStore.kt" to mapOf("writeAtomic0600(" to 2),
    "features/sessions/src/main/kotlin/splice/sessions/registry/RememberedPanes.kt" to mapOf("writeAtomic0600(" to 1),
    "features/sessions/src/main/kotlin/splice/sessions/registry/SeenSessions.kt" to mapOf("writeAtomic0600(" to 1),
    // The latest manager session, head and consent, in the manager.json disk page row.
    "features/sessions/src/main/kotlin/splice/sessions/manager/ManagerPointer.kt" to mapOf("writeAtomic0600(" to 1),
    // A peer helper's helper.json, helper.log and helper.lock (package B), in the disk page's state/peers row. The lock is
    // PeerHelper.kt's; helper.json went to HelperFiles.kt and helper.log to HelperLog.kt on Oct 27, 2026, unchanged.
    "features/sessions/src/main/kotlin/splice/sessions/peer/helper/HelperFiles.kt" to mapOf("writeAtomic0600(" to 1),
    // Oct 28, 2026: the one peer host's host.lock, host.json and start requests, in the peer-host disk page row.
    // A request is claimed by a move, and put back by a create that never replaces a newer one.
    "features/sessions/src/main/kotlin/splice/sessions/peerhost/PeerHostFiles.kt" to mapOf(
        "Files.move(" to 1,
        "createNew0600(" to 1,
        "writeAtomic0600(" to 2,
    ),
    "features/sessions/src/main/kotlin/splice/sessions/peerhost/PeerHostRun.kt" to mapOf("FileChannel.open(" to 1),
    "features/sessions/src/main/kotlin/splice/sessions/peer/helper/HelperLog.kt" to mapOf(
        "JsonlSink.appendLine(" to 1,
        "createNew0600(" to 1,
    ),
    "features/sessions/src/main/kotlin/splice/sessions/peer/helper/PeerHelper.kt" to mapOf("FileChannel.open(" to 1),
    // A peer helper's registry key file and record under ~/.claude/sessions, in the disk page's two rows for them.
    "features/sessions/src/main/kotlin/splice/sessions/peer/helper/PeerRegistryRecord.kt" to mapOf(
        "writeAtomic0600(" to 2,
    ),
    // A peer's journal, outbox log, cursors and acknowledged.json: every write package C makes is in this one file.
    "features/sessions/src/main/kotlin/splice/sessions/peer/journal/PeerJournalFiles.kt" to mapOf(
        "JsonlSink.appendLine(" to 1,
        "Files.move(" to 1,
        "createNew0600(" to 1,
        "writeAtomic0600(" to 1,
    ),
    "features/sessions/src/main/kotlin/splice/sessions/peer/store/PeerStore.kt" to mapOf("writeAtomic0600(" to 2),
    // One webhook's secret and bearer, and their copies at the documented names, in the disk page's webhook row.
    "features/sessions/src/main/kotlin/splice/sessions/peer/store/PeerWebhookFiles.kt" to mapOf(
        "writeAtomic0600(" to 1,
    ),
    // A purged peer's state folder, moved aside whole before it is deleted, in the disk page's state/peers rows.
    "features/sessions/src/main/kotlin/splice/sessions/peerhost/PeerMailbox.kt" to mapOf("Files.move(" to 1),
    // A peer's own send limit (Oct 27, 2026), in the disk page's limit.json row.
    "features/sessions/src/main/kotlin/splice/sessions/peer/store/PeerLimits.kt" to mapOf("writeAtomic0600(" to 1),
    // Server mode's keys and people (Nov 15, 2026), in the disk page's server/keys.json row.
    "integrations/storage/src/main/kotlin/splice/storage/io/FileStateFile.kt" to mapOf("writeAtomic0600(" to 1),
    // A laptop's key for each server it signed in to (Nov 16, 2026), in the disk page's server-logins row.
    "features/share/src/main/kotlin/splice/share/server/ServerLogins.kt" to mapOf("writeAtomic0600(" to 1),
    // The server usage journal and its empty cross-process writer lock, in the disk page's ledger.jsonl rows.
    "features/server/src/main/kotlin/splice/server/state/UsageJournal.kt" to mapOf("FileChannel.open(" to 2),
    // Cross-worker server-wide in-flight slot ledger, in the disk page's server/inflight-slots row.
    "features/server/src/main/kotlin/splice/server/load/SharedInflightSlots.kt" to mapOf(
        "Files.createFile(" to 2,
        "FileChannel.open(" to 2,
        "Files.newOutputStream(" to 1,
    ),
    // Confirmed external cost intervals, in the disk page's server/cost-meters.jsonl row.
    "features/server/src/main/kotlin/splice/server/ledger/MeterIntervals.kt" to mapOf("JsonlSink.appendLine(" to 1),
    // Server mode's admin audit log (Nov 22, 2026), in the disk page's server/audit.jsonl row.
    "features/server/src/main/kotlin/splice/server/audit/ServerAudit.kt" to mapOf("JsonlSink.appendLine(" to 1),
    // Server mode's atomic folder writes for hourly usage export and durable state snapshots.
    "features/server/src/main/kotlin/splice/server/storage/AtomicFolderWrite.kt" to mapOf("writeAtomic0600(" to 1),
    "features/server/src/main/kotlin/splice/server/backup/ServerBackupStore.kt" to mapOf("writeAtomic0600(" to 2),
    "features/turns/src/main/kotlin/splice/head/compact/Compact.kt" to mapOf("JsonlSink.appendLine(" to 1),
    "features/turns/src/main/kotlin/splice/head/compact/CompactionRecordings.kt" to mapOf("writeAtomic0600(" to 1),
    // A thread's capability record (Nov 17, 2026), in the disk page's `heads/<head>/capabilities/` row.
    "features/harness/src/main/kotlin/splice/harness/threads/ThreadRecords.kt" to mapOf("writeAtomic0600(" to 1),
    // A session's calls of a capability's tool (Nov 17, 2026), in the disk page's `capabilities/agent-calls/` row.
    "features/harness/src/main/kotlin/splice/harness/threads/AgentRecords.kt" to mapOf("writeAtomic0600(" to 1),
    // The history-window cut rewrites the straddling generation in place: a 0600 sibling, the kept rows copied into
    // it, then one atomic move over the original. Three calls, one rewrite.
    // Oct 10, 2026: the row-exact cut over a day store. createNew0600 makes the `.cut` sibling,
    // newBufferedWriter appends the lines that stay, and move puts it over the day in one step.
    "integrations/storage/src/main/kotlin/splice/storage/DayLinesKept.kt" to mapOf(
        "Files.move(" to 1,
        "Files.newBufferedWriter(" to 1,
        "createNew0600(" to 1,
    ),
    "features/turns/src/main/kotlin/splice/head/perf/HistoryPrune.kt" to mapOf(
        "createNew0600(" to 1,
        "Files.newBufferedWriter(" to 1,
        "Files.move(" to 1,
    ),
    "features/turns/src/main/kotlin/splice/head/perf/PerfStats.kt" to mapOf(
        "Files.copy(" to 1,
        "JsonlSink.appendLine(" to 1,
    ),
    "features/turns/src/main/kotlin/splice/head/perf/SessionTotals.kt" to mapOf("writeAtomic0600(" to 1),
    "features/turns/src/main/kotlin/splice/head/perf/TurnKeptRoutes.kt" to mapOf("writeAtomic0600(" to 1),
    // Body eviction persists its reason before removing packs; the day's trace metadata stays.
    "integrations/storage/src/main/kotlin/splice/storage/DayBodyBudget.kt" to mapOf(
        "writeAtomic0600(" to 1,
        "FileChannel.open(" to 1,
        "Files.move(" to 1,
    ),
    // A day file's second roll in one UTC day moves the old .1 to the next free number before JsonlSink replaces it.
    "integrations/storage/src/main/kotlin/splice/storage/DayGenerations.kt" to mapOf("Files.move(" to 1),
    // A store's empty-store marker, split from ActivityDays (12fc612ac), in the disk page row for the .deleted markers.
    "integrations/storage/src/main/kotlin/splice/storage/DayFiles.kt" to mapOf("writeAtomic0600(" to 1),
    // V4-457: stable directory and store locks exclude publication, eviction, purge and retention.
    "integrations/storage/src/main/kotlin/splice/storage/DayMutationLock.kt" to mapOf("FileChannel.open(" to 1),
    // V4-457: one content-addressed binary body pack accompanies both JSONL generations of a UTC trace day.
    "features/turns/src/main/kotlin/splice/head/trace/body/TraceBodyPack.kt" to mapOf("FileChannel.open(" to 1),
    // Nov 9, 2026: the move sets an unreadable hourly-spend file aside to `<file>.unreadable-<ms>` before the first
    // write replaces it, in the economics row.
    "features/turns/src/main/kotlin/splice/head/usage/EconomicsStore.kt" to mapOf("writeAtomic0600(" to 1),
    "features/turns/src/main/kotlin/splice/head/usage/UnreadableFileGuard.kt" to mapOf("Files.move(" to 1),
    "features/turns/src/main/kotlin/splice/head/usage/QuotaTracker.kt" to mapOf("writeAtomic0600(" to 1),
    // Nov 16, 2026: one line per change in a head's plan readings, in the `<head>-quota-history.jsonl` row.
    "features/turns/src/main/kotlin/splice/head/usage/QuotaHistory.kt" to mapOf("JsonlSink.appendLine(" to 1),
    "features/turns/src/main/kotlin/splice/head/usage/CredentialQuotaFiles.kt" to mapOf("writeAtomic0600(" to 1),
    "features/turns/src/main/kotlin/splice/head/usage/RateLimitFile.kt" to mapOf("writeAtomic0600(" to 1),
    "features/turns/src/main/kotlin/splice/head/usage/UsageRingFile.kt" to mapOf("writeAtomic0600(" to 1),
    "features/usage/src/main/kotlin/splice/usage/alerts/AlertStore.kt" to mapOf("writeAtomic0600(" to 2),
    "features/usage/src/main/kotlin/splice/usage/budgets/BudgetStore.kt" to mapOf("writeAtomic0600(" to 2),
    "integrations/claude-code/src/main/kotlin/splice/client/ClaudeConfigMaterializer.kt" to mapOf(
        "Files.createSymbolicLink(" to 1,
        "writeAtomic0600(" to 3,
    ),
    "integrations/claude-code/src/main/kotlin/splice/client/MaterializeFiles.kt" to mapOf(
        "Files.move(" to 1,
    ),
    "integrations/claude-code/src/main/kotlin/splice/client/ClaudeLoginFiles.kt" to mapOf(
        "Files.move(" to 1,
        "writeAtomic0600(" to 1,
    ),
    // splice's /login, the one file it lays in the person's Claude folder: created only where nothing is there, and
    // one of splice's own written again (door-default, decision 5).
    "integrations/claude-code/src/main/kotlin/splice/client/login/DoorLogin.kt" to mapOf(
        "createNew0600(" to 1,
        "writeAtomic0600(" to 1,
    ),
    "integrations/claude-code/src/main/kotlin/splice/client/login/HookScriptFiles.kt" to mapOf(
        "Files.createTempFile(" to 2,
        "Files.move(" to 1,
        "Files.writeString(" to 2,
    ),
    "integrations/claude-code/src/main/kotlin/splice/client/login/LoginOutcomeFile.kt" to mapOf(
        "Files.move(" to 1,
        "writeAtomic0600(" to 1,
    ),
    // Terminal launch profiles (issue #791): a profile's own Claude folder, rebuilt before each `--profile` launch: its
    // mark, settings files, CLAUDE.md, .claude.json and plugin records, and links into ~/.claude, never written there.
    "integrations/claude-code/src/main/kotlin/splice/client/profile/LaunchProfileBuild.kt" to
        mapOf("writeAtomic0600(" to 2),
    "integrations/claude-code/src/main/kotlin/splice/client/profile/ProfileFolder.kt" to mapOf("writeAtomic0600(" to 1),
    "integrations/claude-code/src/main/kotlin/splice/client/profile/ProfileGlobalConfig.kt" to
        mapOf("writeAtomic0600(" to 1),
    "integrations/claude-code/src/main/kotlin/splice/client/profile/ProfileLinks.kt" to
        mapOf("Files.createSymbolicLink(" to 2),
    "integrations/claude-code/src/main/kotlin/splice/client/profile/ProfilePluginCache.kt" to
        mapOf("Files.createSymbolicLink(" to 2, "Files.move(" to 3, "writeAtomic0600(" to 1),
    "integrations/claude-code/src/main/kotlin/splice/client/profile/ProfilePlugins.kt" to
        mapOf("writeAtomic0600(" to 1),
    "integrations/claude-code/src/main/kotlin/splice/client/resume/ResumeAcrossHeads.kt" to mapOf(
        "Files.copy(" to 3,
        "Files.move(" to 1,
    ),
    // A copy made whole in its stage: its subdir and transcript take their names, a held subdir is kept beside them,
    // and both are put back when the transcript cannot be placed.
    "integrations/claude-code/src/main/kotlin/splice/client/resume/StagedCopy.kt" to mapOf(
        "Files.move(" to 5,
    ),
    // The retagged copy of a resumed session, in the same disk page row as ResumeAcrossHeads.
    "integrations/claude-code/src/main/kotlin/splice/client/resume/SessionIdRetag.kt" to
        mapOf("Files.newOutputStream(" to 1),
    "integrations/claude-code/src/main/kotlin/splice/client/resume/SessionOwnership.kt" to mapOf(
        "Files.createTempFile(" to 1,
        "Files.move(" to 1,
        "Files.writeString(" to 1,
    ),
    "integrations/claude-code/src/main/kotlin/splice/client/resume/SessionRegistryLink.kt" to mapOf(
        "Files.createSymbolicLink(" to 1,
        "Files.move(" to 1,
    ),
    "integrations/claude-code/src/main/kotlin/splice/client/resume/ModelMoves.kt" to mapOf(
        "writeAtomic0600(" to 2,
    ),
    "integrations/claude-code/src/main/kotlin/splice/client/resume/MovingTrust.kt" to mapOf(
        "writeAtomic0600(" to 1,
    ),
    "integrations/claude-code/src/main/kotlin/splice/client/resume/originals/TranscriptOriginalCopy.kt" to mapOf(
        "FileChannel.open(" to 1,
    ),
    "integrations/claude-code/src/main/kotlin/splice/client/resume/originals/TranscriptOriginals.kt" to mapOf(
        "FileChannel.open(" to 1,
        "Files.createLink(" to 1,
        "createNew0600(" to 2,
        "writeAtomic0600(" to 1,
    ),
    "integrations/claude-code/src/main/kotlin/splice/client/resume/TranscriptModelRewrite.kt" to mapOf(
        "FileChannel.open(" to 1,
        "Files.createTempFile(" to 1,
        "Files.move(" to 1,
    ),
    "integrations/claude-code/src/main/kotlin/splice/client/speed/SpeedSkills.kt" to mapOf(
        "writeAtomic0600(" to 1,
    ),
    // The re-linked entries, and the stage-and-swap (HeadRealDir) of the commands and skills dirs.
    "integrations/claude-code/src/main/kotlin/splice/client/wrap/GlobalEntryLinks.kt" to mapOf(
        "Files.createSymbolicLink(" to 2,
        "Files.move(" to 4,
    ),
    "integrations/claude-code/src/main/kotlin/splice/client/wrap/HeadCommandsDir.kt" to mapOf(
        "writeAtomic0600(" to 1,
    ),
    "integrations/claude-code/src/main/kotlin/splice/client/wrap/ProjectsLink.kt" to mapOf(
        "Files.createLink(" to 1,
        "Files.createSymbolicLink(" to 1,
        "Files.move(" to 1,
    ),
    "integrations/claude-code/src/main/kotlin/splice/client/wrap/WrappedHead.kt" to mapOf(
        "Files.createSymbolicLink(" to 1,
        "Files.copy(" to 1,
        "Files.move(" to 2,
    ),
    "integrations/claude-code/src/main/kotlin/splice/client/wrap/WrapStateStore.kt" to mapOf(
        "writeAtomic0600(" to 2,
    ),
    "integrations/dialects/openai-responses/src/main/kotlin/splice/dialect/responses/" +
        "reasoning/ReasoningCacheFiles.kt" to mapOf(
            "JsonlSink.appendLine(" to 1,
            "createNew0600(" to 1,
            "JsonlWhole.replace(" to 1,
            "JsonlWhole.mend(" to 1,
        ),
    "integrations/oauth/src/main/kotlin/splice/oauth/LoginIo.kt" to mapOf("writeAtomic0600(" to 1),
    // A rename moves an added login's usage and name files beside its credential, or puts them back.
    "integrations/oauth/src/main/kotlin/splice/oauth/OAuthSlotEdits.kt" to mapOf("Files.move(" to 3),
    "integrations/oauth/src/main/kotlin/splice/oauth/OAuthAccountWrites.kt" to mapOf(
        "Files.move(" to 1,
        "writeAtomic0600(" to 1,
    ),
    // OAuth slot aliases: one owner-only save, in the .name disk row.
    "integrations/oauth/src/main/kotlin/splice/oauth/OAuthPrimaryAccount.kt" to mapOf("writeAtomic0600(" to 1),
    "integrations/oauth/src/main/kotlin/splice/oauth/OAuthLoginReservation.kt" to mapOf("FileChannel.open(" to 1),
    // One file per finished script the client ran: the output the model was given, so later requests repeat it exactly.
    "integrations/codemode-bridge/src/main/kotlin/splice/codemode/bridge/clientscripts/ClientScriptOutputs.kt" to
        mapOf("writeAtomic0600(" to 1),
    // #525 (2026-11-12): the empty hold file a retiring daemon keeps an OS lock on beside each conversation it
    // still answers.
    "integrations/codemode-bridge/src/main/kotlin/splice/codemode/bridge/state/handover/CodeModeHoldFiles.kt" to
        mapOf("FileChannel.open(" to 1),
    // #525 (2026-11-13): the list a retiring daemon leaves of the conversations it lets go, in the let-go.json
    // disk page row.
    "integrations/codemode-bridge/src/main/kotlin/splice/codemode/bridge/state/letgo/CodeModeLetGoFile.kt" to
        mapOf("writeAtomic0600(" to 1),
    // The same per-conversation file now has an atomic checkpoint plus forced cell-delta appends.
    // A torn tail is compacted to its last committed state before another append.
    "integrations/codemode-bridge/src/main/kotlin/splice/codemode/bridge/state/CodeModeStateJournal.kt" to mapOf(
        "FileChannel.open(" to 1,
        "Files.createTempFile(" to 1,
        "Files.move(" to 1,
        "Files.newOutputStream(" to 1,
        "writeAtomic0600(" to 1,
        "JsonlSink.appendLine(" to 1,
    ),
    // Native model authority: owner-only initial journal, forced delta append and uncommitted-tail truncation.
    "integrations/codemode-bridge/src/main/kotlin/splice/codemode/bridge/history/durable/CodeModeHistoryJournal.kt" to
        mapOf(
            "FileChannel.open(" to 1,
            "JsonlSink.appendLine(" to 1,
            "writeAtomic0600(" to 1,
        ),
    // Nov 9, 2026: the checkpoint rewrites a journal near its 256 MiB bound as its newest posts in a `.checkpoint`
    // staging file and moves that over the journal. In the history row.
    "integrations/codemode-bridge/src/main/kotlin/splice/codemode/bridge/history/durable/CodeModeHistoryStorage.kt" to
        mapOf("Files.move(" to 1),
    // The forced migration journal replaces its final history path before the legacy snapshot is removed. Moved out
    // of CodeModeHistoryStorage.kt on Nov 10, 2026 (concentration), the same move; in the history row.
    "integrations/codemode-bridge/src/main/kotlin/splice/codemode/bridge/history/durable/CodeModeHistoryMigration.kt" to
        mapOf("Files.move(" to 1),
    // The checksum-verified executable is extracted into a private temporary directory and removed at runtime close.
    "integrations/codemode/src/main/kotlin/splice/codemode/nativehost/NativeHostArtifact.kt" to
        mapOf("Files.newOutputStream(" to 1),
    "integrations/providers/muse/src/main/kotlin/splice/provider/muse/MuseMintPersistence.kt" to mapOf(
        "writeAtomic0600(" to 1,
    ),
    // Muse's gateway route moves (Oct 26): one atomic owner-only write of the whole map per move.
    "integrations/providers/muse/src/main/kotlin/splice/provider/muse/MuseRouteStore.kt" to mapOf(
        "writeAtomic0600(" to 1,
    ),
    "integrations/topology/src/main/kotlin/splice/topology/TopologyLoader.kt" to mapOf("createNew0600(" to 1),
    "integrations/upstream/src/main/kotlin/splice/upstream/credentials/CredentialLock.kt" to mapOf(
        "FileChannel.open(" to 1,
    ),
    // Nov 9, 2026: every renewed credential file (codex, grok, kimi and the Claude accounts splice adds) is written here
    // once, owner-only and atomic; a write that fails is held in memory, never on disk, in the credential rows.
    "integrations/upstream/src/main/kotlin/splice/upstream/credentials/RetainedCredentialWrite.kt" to
        mapOf("writeAtomic0600(" to 1),
    "integrations/upstream/src/main/kotlin/splice/upstream/retry/ProviderHoldStore.kt" to mapOf(
        "writeAtomic0600(" to 1,
    ),
    // Nov 12, 2026 (#518): when a head's trace stopped saving, a time and a fixed reason, owner-only and atomic, in
    // the trace directory beside the head's day files, so a restart still shows when saving first stopped.
    "features/turns/src/main/kotlin/splice/head/trace/body/TraceStopFile.kt" to mapOf(
        "writeAtomic0600(" to 1,
    ),
    // Nov 12, 2026: the hold a refusal put on one login, owner-only and atomic, beside that login's provider-hold file,
    // so a restart does not send a refused login to its provider again before the hold ends.
    "integrations/upstream/src/main/kotlin/splice/upstream/retry/LoginHoldStore.kt" to mapOf(
        "writeAtomic0600(" to 1,
    ),
    // Nov 12, 2026 (#523): the request row of an answer a restarting daemon finished after the next one started, one
    // owner-only file per row beside the request log, removed once the running daemon has counted it.
    "features/turns/src/main/kotlin/splice/head/perf/RetiredRows.kt" to mapOf(
        "writeAtomic0600(" to 1,
    ),
    // The numeric performance ledger, request evidence and explicit objective settings are in their
    // dedicated StatePaths-owned files/directories; profile artifacts are separately opt-in.
    "features/usage/src/main/kotlin/splice/usage/observability/PerfConfigHistory.kt" to
        mapOf("writeAtomic0600(" to 1),
    "features/usage/src/main/kotlin/splice/usage/sources/observability/cursor/PerfCursorFiles.kt" to mapOf(
        "FileChannel.open(" to 2,
        "writeAtomic0600(" to 1,
    ),
    "features/usage/src/main/kotlin/splice/usage/sources/observability/PerfEvidenceSeen.kt" to
        mapOf("FileChannel.open(" to 1),
    "features/usage/src/main/kotlin/splice/usage/sources/observability/PerfHistoryFiles.kt" to mapOf(
        "FileChannel.open(" to 1,
        "writeAtomic0600(" to 2,
    ),
    "features/usage/src/main/kotlin/splice/usage/sources/observability/PerfHistoryWriter.kt" to mapOf(
        "FileChannel.open(" to 1,
        "writeAtomic0600(" to 1,
    ),
    "features/turns/src/main/kotlin/splice/head/perf/RequestEvidenceCoverage.kt" to mapOf(
        "FileChannel.open(" to 1,
        "writeAtomic0600(" to 1,
    ),
    "features/turns/src/main/kotlin/splice/head/perf/RequestEvidenceFiles.kt" to
        mapOf("JsonlSink.appendLine(" to 1),
    "features/turns/src/main/kotlin/splice/head/perf/RequestEvidenceRetentionWriter.kt" to
        mapOf("writeAtomic0600(" to 1),
    "features/turns/src/main/kotlin/splice/head/perf/RequestEvidencePrefixes.kt" to
        mapOf("FileChannel.open(" to 1),
    "features/usage/src/main/kotlin/splice/usage/perf/objectives/AlertJournal.kt" to
        mapOf("writeAtomic0600(" to 1),
    "features/usage/src/main/kotlin/splice/usage/perf/objectives/PerfObjectiveStore.kt" to
        mapOf("writeAtomic0600(" to 1),
    "integrations/observability/src/main/kotlin/splice/observability/profile/ProfileArtifacts.kt" to mapOf(
        "FileChannel.open(" to 1,
        "Files.move(" to 1,
        "createNew0600(" to 2,
        "writeAtomic0600(" to 1,
    ),
    "integrations/observability/src/main/kotlin/splice/observability/profile/ProfileCopy.kt" to
        mapOf("Files.newOutputStream(" to 1),
)

class DiskWritesLawTest {
    private val map = ProjectMap.fromSystemProperties()

    private fun live(): DiskWrites.Audit {
        val readme = File(map.root, DiskWrites.README).takeIf { it.isFile }?.readText()
        return DiskWrites.audit(KotlinText.kotlinFiles(map), map.root, readme)
    }

    @Test
    fun `every file splice writes has an entry in the disk page's disk section - V4-262`() {
        val audit = live()
        assertTrue(audit.sites.size > 40) {
            "the walk found ${audit.sites.size} writing file(s): the census is broken, and a law that reads no " +
                "writes passes vacuously"
        }
        assertTrue(audit.problems.isEmpty()) {
            audit.problems.joinToString("\n  - ", prefix = "DISK WRITES (V4-262) violated:\n  - ") +
                "\n\nEvery writing file, as the census read them:\n" +
                audit.sites.joinToString("\n") { "  ${it.path}:${it.line}  ${it.call}" }
        }
    }

    /** One module whose sources each arm replaces, audited with [rules] and the disk page text the arm hands in. */
    private class Tree(
        val root: File,
        val rules: DiskWrites.Rules = DiskWrites.Rules(emptyList(), emptyList(), STORED),
    ) {
        private val synthetic = ProjectMap.parse(root, ":core=core", setOf("build"))

        fun write(vararg sources: Pair<String, String>) {
            val dir = File(root, "core/src/main/kotlin/splice/core")
            dir.mkdirs()
            dir.listFiles().orEmpty().forEach { it.delete() }
            sources.forEach { (name, text) -> File(dir, name).writeText(text) }
        }

        fun audit(readme: String?): List<String> =
            DiskWrites.audit(KotlinText.kotlinFiles(synthetic), root, readme, rules).problems
    }

    @Test
    fun `the law can actually fail - unlisted, stale and no section - V4-262`(@TempDir root: File) {
        with(Tree(root)) {
            write("Store.kt" to STORE, "Quiet.kt" to QUIET)
            val green = audit(readmeNaming("Store.kt"))
            assertEquals(emptyList<String>(), green, "a listed writer and a quiet file: GREEN")
            write("Store.kt" to STORE, "Quiet.kt" to QUIET, "Mutant.kt" to MUTANT)
            assertHit(audit(readmeNaming("Store.kt")), "UNLISTED", "Mutant.kt:4", "Files.write(") {
                "an added Files.write with no entry must be RED BY NAME and line"
            }
            write("Store.kt" to STORE)
            assertHit(audit(readmeNaming("Store.kt", "Gone.kt")), "STALE", "Gone.kt") {
                "a name that writes nothing is STALE"
            }
            assertHit(audit("# splice\n"), "NO SECTION") { "a disk page without the section is RED" }
            assertHit(audit(null), "NO SECTION") { "no disk page at all is RED" }
        }
    }

    @Test
    fun `the law reads writes, not words, and follows a helper to its callers - V4-262`(@TempDir root: File) {
        with(Tree(root)) {
            write("Quiet.kt" to QUIET)
            assertHit(audit(readmeNaming("Quiet.kt")), "STALE", "Quiet.kt") {
                "a READ channel, one opened with no option, a comment and a string naming Files.write are no write"
            }
            write("Channel.kt" to CHANNEL_WITH_OPTIONS)
            assertHit(audit(readmeNaming()), "UNLISTED", "Channel.kt", "FileChannel.open(") {
                "options this law cannot read may write"
            }
            write("Shell.kt" to SHELL)
            assertHit(audit(readmeNaming()), "UNLISTED", "Shell.kt", "shell redirect") {
                "a shell append into a quoted path writes"
            }
        }
        val call = Regex("""\bwriteAtomic0600\s*\(""")
        val secure = DiskWrites.Helper("core/src/main/kotlin/splice/core/SecureFile.kt", call, "")
        val stdin = DiskWrites.NotAFile("core/src/main/kotlin/splice/core/Pipe.kt", ".bufferedWriter(", "")
        val helped = mapOf("$CORE/Stored.kt" to mapOf("writeAtomic0600(" to 1))
        with(Tree(root, DiskWrites.Rules(listOf(secure), listOf(stdin), helped))) {
            write("SecureFile.kt" to STORE, "Stored.kt" to HELPED, "Pipe.kt" to PIPE)
            assertEquals(emptyList<String>(), audit(readmeNaming("Stored.kt")), "the helper's caller is the site")
            // Only what goes where the caller says is forwarded: a path the helper's file picks itself is its own
            // write.
            write("SecureFile.kt" to STORE + STAGED + FIXED_WRITE, "Stored.kt" to HELPED, "Pipe.kt" to PIPE)
            val fixed = audit(readmeNaming("Stored.kt"))
            assertHit(fixed, "UNLISTED", "SecureFile.kt:15", "Files.writeString(") {
                "a fixed path beside the forwards"
            }
            assertHit(fixed, "UNRECORDED", "SecureFile.kt", "\"Files.writeString(\" to 1") { "and only that one" }
            write("SecureFile.kt" to STORE, "Pipe.kt" to QUIET)
            val stale = audit(readmeNaming())
            assertHit(stale, "STALE HELPER", "called nowhere") { "a helper no file calls is STALE" }
            assertHit(stale, "STALE NOT-A-FILE", "Pipe.kt") { "an exemption that matches nothing is STALE" }
        }
    }

    @Test
    fun `two in memory recovery joins are not files and a third append still is`(@TempDir root: File) {
        val path =
            "integrations/codemode-bridge/src/main/kotlin/splice/codemode/bridge/stream/CodeModeRecoveryHistory.kt"
        val source = File(root, path)
        source.parentFile.mkdirs()
        source.writeText(
            """
            class Prefix {
                fun appendText(builder: StringBuilder) { builder.append("synthetic") }
            }
            fun join() {
                Prefix().appendText(StringBuilder())
                Prefix().appendText(StringBuilder())
            }
            """.trimIndent(),
        )
        val rules = DiskWrites.Rules(emptyList(), DiskWrites.SHIPPED.notAFile.filter { it.path == path }, emptyMap())
        val readme = readmeNaming()
        assertEquals(emptyList<String>(), DiskWrites.audit(listOf(source), root, readme, rules).problems)
        source.appendText("\nfun stored(file: java.io.File) = file.appendText(\"synthetic\")\n")
        val grown = DiskWrites.audit(listOf(source), root, readme, rules).problems
        assertHit(grown, "UNLISTED", "CodeModeRecoveryHistory.kt", ".appendText(") {
            "the disposition covers only the two measured in-memory joins, never a third real file append"
        }
        assertHit(grown, "UNRECORDED", "CodeModeRecoveryHistory.kt") { "the real append still needs its own site" }
        assertEquals(2, grown.size, "exactly the real append is unlisted and unrecorded")
    }

    @Test
    fun `a new write in a file the section names is red where it is, both ways - V4-287`(@TempDir root: File) {
        with(Tree(root)) {
            write("Store.kt" to STORE)
            assertEquals(emptyList<String>(), audit(readmeNaming("Store.kt")), "the recorded write: GREEN")
            write("Store.kt" to STORE + SECOND_WRITE)
            assertHit(audit(readmeNaming("Store.kt")), "GROWN", "Store.kt", "Files.writeString(", "line(s) 4, 6") {
                "a second write in a file the section names must be RED where it is"
            }
            write("Store.kt" to STORE, "Later.kt" to MUTANT)
            assertHit(audit(readmeNaming("Store.kt", "Later.kt")), "UNRECORDED", "Later.kt", "Files.write") {
                "a new writing file must be recorded, even once the section names it"
            }
            write("Quiet.kt" to QUIET)
            assertHit(audit(readmeNaming()), "STALE SITES", "Store.kt") { "a record for a file that writes nothing" }
        }
        val stdin = DiskWrites.NotAFile("$CORE/Pipe.kt", ".bufferedWriter(", "")
        val padded = mapOf("$CORE/Store.kt" to mapOf("Files.writeString(" to 2))
        with(Tree(root, DiskWrites.Rules(emptyList(), listOf(stdin), padded))) {
            write("Store.kt" to STORE, "Pipe.kt" to PIPE + FILE_WRITER)
            val problems = audit(readmeNaming("Store.kt"))
            assertHit(problems, "SHRUNK", "Store.kt", "1 time(s)", "records 2") { "a count above the measurement" }
            assertHit(problems, "UNLISTED", "Pipe.kt", ".bufferedWriter(") {
                "a not-a-file entry exempts the one match it declares, and the next is a write"
            }
        }
    }

    private companion object {
        const val CORE = "core/src/main/kotlin/splice/core"

        /** The synthetic tree's one recorded write: Store.kt's Files.writeString. */
        val STORED = mapOf("$CORE/Store.kt" to mapOf("Files.writeString(" to 1))

        /** One more write, appended to a source: a new site in a file that already writes. */
        const val SECOND_WRITE = "\n\nfun splicedExtraWrite(p: java.nio.file.Path) = " +
            "java.nio.file.Files.writeString(p, \"x\")\n"

        /** A second `.bufferedWriter(` in Pipe.kt, and this one opens a file. */
        const val FILE_WRITER = "\nfun log(f: java.io.File) = f.bufferedWriter().use { it.write(\"x\") }\n"

        fun readmeNaming(vararg names: String): String =
            "# splice\n\n${DiskWrites.HEADING}\n\n| File | Written by |\n| --- | --- |\n" +
                names.joinToString("") { "| state/x | `$it` |\n" } + "\n## License\n\nnot `Later.kt`\n"

        val STORE = """
            package splice.core
            import java.nio.file.Files
            import java.nio.file.Path
            fun keep(p: Path) = Files.writeString(p, "x")
        """.trimIndent()

        val MUTANT = """
            package splice.core
            import java.nio.file.Files
            import java.nio.file.Path
            fun dump(p: Path, b: ByteArray) = Files.write(p, b)
        """.trimIndent()

        val QUIET = """
            package splice.core
            import java.nio.channels.FileChannel
            import java.nio.file.Path
            import java.nio.file.StandardOpenOption
            // Files.write(p, b) in a comment writes nothing
            val said = "Files.writeString(p, x) in a string writes nothing, nor does a -> ${'$'}b"
            fun read(p: Path) = FileChannel.open(p, StandardOpenOption.READ).use { it.size() }
            fun size(p: Path) = FileChannel.open(p).use { it.size() }
        """.trimIndent()

        val CHANNEL_WITH_OPTIONS = """
            package splice.core
            import java.nio.channels.FileChannel
            import java.nio.file.OpenOption
            import java.nio.file.Path
            fun open(p: Path, options: Set<OpenOption>) = FileChannel.open(p, options)
        """.trimIndent()

        /** Forwards of a helper: a staged sibling of the caller's path, moved over it. */
        const val STAGED = "\n\nclass Staged(private val dir: java.nio.file.Path) {\n" +
            "    fun put(name: String) {\n        val staged = beside(dir.resolve(name))\n" +
            "        Files.write(staged, ByteArray(0))\n        Files.move(staged, dir)\n    }\n}\n"

        /** A write of the helper file's own, to a path no caller named. */
        const val FIXED_WRITE = "\nval fixed = Path.of(\"/var/lib/fixed\")\n" +
            "fun note(p: Path) = Files.writeString(fixed, \"x\")\n"

        val SHELL = """
            package splice.core
            const val RUN = "exec >> \"\${'$'}d/run.log\" 2>&1 < /dev/null"
        """.trimIndent()

        val HELPED = """
            package splice.core
            import java.nio.file.Path
            fun save(p: Path) = SecureFile.writeAtomic0600(p, "k")
        """.trimIndent()

        val PIPE = """
            package splice.core
            fun feed(p: Process) = p.outputStream.bufferedWriter().use { it.write("x") }
        """.trimIndent()
    }
}
