// NEW: v0.4.0 FEATURES.md §7 — the resolver for custom compaction text: global, per-model and per-project rows,
// chosen per request so a model switch selects the new rule at once, and rebuilt when splice.toml's [compaction]
// table changes, so an edit (the console's or by hand) serves the next compaction without a restart.
package splice.storage.compaction

import splice.core.compaction.CompactionConfig
import splice.core.compaction.CompactionScope
import splice.core.compaction.EffectiveCompactionInstructions
import splice.core.config.UserHome
import splice.core.util.Cancellables
import splice.core.util.DaemonLog
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.storage.io.PathProbe
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.FileTime

/** Reads one instructions file named by `file =` in the config. */
public fun interface CompactionFileRead {
    public operator fun invoke(path: Path): String
}

public class CompactionInstructions(
    config: CompactionConfig = CompactionConfig(),
    private val configDir: Path = UserHome.dir().resolve(".config/splice"),
    private val readFile: CompactionFileRead = CompactionFileRead { Files.readString(it) },
    private val log: LogSink = LogSink(DaemonLog::write),
) {
    private data class Rule(
        val text: String?,
        val scope: CompactionScope,
        val source: String,
        /** The `file =` behind [text], re-read when it changes; null for inline text. */
        val file: Path? = null,
        /** Its `file =` could not be read when the table was built. */
        val unreadable: Boolean = false,
        /** The model a model or project-model rule is for; null on a rule for every model. */
        val model: String? = null,
    )

    private data class FileText(val modified: FileTime?, val text: String?)

    private data class ProjectRule(
        val path: Path,
        val model: String?,
        val rule: Rule,
    )

    /** One [compaction] table's rules, replaced whole by [reload]. */
    private data class Table(
        val config: CompactionConfig,
        val global: Rule?,
        val models: Map<String, Rule>,
        val projects: List<ProjectRule>,
    )

    private val files = HashMap<Path, FileText>()

    @Volatile
    private var table: Table = tableOf(config)
    private val global: Rule? get() = table.global
    private val models: Map<String, Rule> get() = table.models
    private val projects: List<ProjectRule> get() = table.projects

    /** splice.toml's [compaction] table as it now reads: its rules replace the ones in force when it changed, so the
     *  next compaction resolves against it (§7: the console edits the same table, Oct 12). A table that breaks a rule
     *  ([tableOf]'s checks) throws IllegalArgumentException and leaves the rules in force. */
    public fun reload(config: CompactionConfig) {
        if (config == table.config) return
        table = tableOf(config)
    }

    private fun tableOf(config: CompactionConfig): Table {
        require(config.model.all { it.model.isNotBlank() }) { "compaction model must not be blank" }
        require(config.model.map { it.model }.distinct().size == config.model.size) {
            "compaction model entries must be unique"
        }
        val normalizedProjects = config.project.map { entry ->
            require(entry.path.isNotBlank()) { "compaction project path must not be blank" }
            val model = entry.model
            require(model == null || model.isNotBlank()) { "compaction project model must not be blank" }
            // Resolved like file=: `~/` is the home directory and a relative path is under the
            // topology's directory, so a tilde no longer throws out of the daemon's constructor.
            resolvePath(entry.path)
        }
        val projectKeys = config.project.indices.map { index ->
            normalizedProjects[index] to config.project[index].model
        }
        require(projectKeys.distinct().size == projectKeys.size) {
            "compaction project entries must be unique by path and model"
        }

        val global = ruleFor(config.instructions, config.file, CompactionScope.GLOBAL, "global")
        val models = config.model.mapNotNull { entry ->
            ruleFor(
                entry.instructions,
                entry.file,
                CompactionScope.MODEL,
                "model:${entry.model}",
            )?.let { entry.model to it.copy(model = entry.model) }
        }.toMap()
        val projects = config.project.mapIndexedNotNull { index, entry ->
            val scope = if (entry.model == null) CompactionScope.PROJECT else CompactionScope.PROJECT_MODEL
            val source = if (entry.model == null) {
                "project:${normalizedProjects[index]}"
            } else {
                "project:${normalizedProjects[index]} model:${entry.model}"
            }
            ruleFor(entry.instructions, entry.file, scope, source)?.let { rule ->
                ProjectRule(normalizedProjects[index], entry.model, rule.copy(model = entry.model))
            }
        }
        return Table(config, global, models, projects)
    }

    /** project/model > project > model > global. Within either project tier, the longest matching
     *  absolute path wins. An unknown project has no project tier and falls to the model rule, then global;
     *  empty text remains an opt-out. */
    public fun resolve(model: String, project: Path?): EffectiveCompactionInstructions {
        val normalized = project?.normalize()?.takeIf { it.isAbsolute }?.let(::realPath)
        val selected = normalized?.let { path -> projectRule(path, model) ?: projectRule(path, null) }
            ?: models[model]
            ?: global
        return selected?.let(::effective)
            ?: EffectiveCompactionInstructions(null, CompactionScope.CLIENT, CompactionScope.CLIENT.wire)
    }

    /** Every CONFIGURED rule, in the precedence order [resolve] applies — project-model, project,
     *  model, global — each carrying its LIVE text.
     *
     *  IT EXISTS SO NOBODY ELSE ENUMERATES THIS TABLE. The console needs to show an operator which
     *  compaction instructions are in play, and the tempting way to serve that is for the route to
     *  walk the config itself — which would be a second implementation of a lookup that already has
     *  one owner, and the two would drift the first time precedence changed. So the enumeration sits
     *  here, over the same [global] / [models] / [projects] fields [resolve] reads and through the
     *  same [currentText], and the pin in v4136 asserts the two cannot disagree: every resolve
     *  outcome must appear here, by scope and by source.
     *
     *  Precedence ORDER, not precedence RESOLUTION: this returns all configured rules including ones
     *  a longer project path would shadow, because the operator question is "what is configured",
     *  and [resolve] remains the only thing that answers "what applies to this turn". */
    public fun rules(): List<EffectiveCompactionInstructions> = buildList {
        // project-model before project: the two project tiers differ only by whether the entry also
        // named a model, and [resolve] prefers the model-bearing one.
        addAll(projects.filter { it.model != null }.map { it.rule })
        addAll(projects.filter { it.model == null }.map { it.rule })
        addAll(models.values)
        global?.let(::add)
    }.map(::effective)

    /** The configured rules a compaction in [project] can resolve to, in [resolve]'s precedence:
     *  exactly the distinct outcomes of [resolve] over every model for that project, no more.
     *
     *  The project page's answer to "which instructions apply here" (FEATURES.md 4.14), and the same
     *  one-owner rule as [rules]: the page must not rebuild precedence out of [rules]' flat list,
     *  because shadowing is the whole question. So, in [resolve]'s own terms —
     *   - per model, the longest project-model rule over [project];
     *   - the longest model-less project rule, which, when it exists, SHADOWS every model rule and
     *     the global one for this project (resolve stops at it for any model);
     *   - otherwise each model rule no project-model rule already took for its model, then global.
     *  A [project] that is not absolute is the unknown project: [resolve] gives it no project tier, so every model
     *  rule and then global.
     *  Empty means no rule applies anywhere in it: the client's own instructions stand. */
    public fun rulesFor(project: Path): List<EffectiveCompactionInstructions> {
        val path = project.normalize().takeIf { it.isAbsolute }?.let(::realPath)
            ?: return (models.values + listOfNotNull(global)).map(::effective)
        val projectModels = projects.mapNotNull { it.model }.distinct()
            .mapNotNull { model -> projectRule(path, model)?.let { model to it } }
        val projectWide = projectRule(path, null)
        val taken = projectModels.map { it.first }.toSet()
        val below = if (projectWide != null) {
            listOf(projectWide)
        } else {
            models.filterKeys { it !in taken }.values + listOfNotNull(global)
        }
        return (projectModels.map { it.second } + below).map(::effective)
    }

    /** Each rule whose `file =` could not be read when the table was built, by its source
     *  (`model:x file:/p unreadable`). Boot refuses on them with every other finding (fail-closed law), where a
     *  running daemon only disables the rule. */
    public fun unreadable(): List<String> =
        (projects.map { it.rule } + models.values + listOfNotNull(global)).filter { it.unreadable }.map { it.source }

    private fun effective(rule: Rule): EffectiveCompactionInstructions =
        EffectiveCompactionInstructions(currentText(rule), rule.scope, rule.source, rule.model)

    /** A file rule's text as of now: re-read when the file's modification time moved since the last
     *  read (one stat per compaction), so an edit is live without a restart and a file that becomes
     *  unreadable disables the rule the way it would have at boot (review 2026-09-14). */
    private fun currentText(rule: Rule): String? {
        val file = rule.file ?: return rule.text
        // An unreadable mtime only misses the cache; the read below logs its own failure.
        val modified = PathProbe.modified(file)
        val readable = Files.isReadable(file)
        val cached = synchronized(files) { files[file] }
        val cachedText = cached?.takeIf { it.modified == modified }?.text
        if (cachedText != null && readable) return cachedText

        val text = Cancellables.runCatchingCancellable { readFile(file) }
            .onFailure { failure ->
                log(
                    "[compaction] $file unreadable (${SafeFailureText.render(failure)}); " +
                        "custom instructions disabled for ${rule.source}\n",
                )
            }
            .getOrNull()
        synchronized(files) { files[file] = FileText(modified, text) }
        return text
    }

    /** The physical path when it exists (Claude Code records `getcwd`, which resolves symlinks), else
     *  the path as given. */
    private fun realPath(path: Path): Path =
        PathProbe.resolved(path) ?: path

    private fun projectRule(project: Path, model: String?): Rule? = projects.asSequence()
        .filter { it.model == model && project.startsWith(it.path) }
        .maxByOrNull { it.path.nameCount }
        ?.rule

    private fun ruleFor(
        instructions: String?,
        file: String?,
        scope: CompactionScope,
        source: String,
    ): Rule? {
        require(instructions == null || file == null) { "$source cannot set both instructions and file" }
        if (instructions != null) return Rule(instructions, scope, source)
        if (file == null) return null

        val path = resolvePath(file)
        return Cancellables.runCatchingCancellable { readFile(path) }
            .fold(
                onSuccess = { text ->
                    // The file was just read; a null mtime only forces a re-read next time.
                    val modified = PathProbe.modified(path)
                    synchronized(files) { files[path] = FileText(modified, text) }
                    Rule(text, scope, "$source file:$path", path)
                },
                onFailure = { failure ->
                    log(
                        "[compaction] $path unreadable (${SafeFailureText.render(failure)}); " +
                            "custom instructions disabled for $source\n",
                    )
                    Rule(null, scope, "$source file:$path unreadable", unreadable = true)
                },
            )
    }

    private fun resolvePath(raw: String): Path {
        val path = Paths.get(UserHome.expand(raw))
        return realPath(if (path.isAbsolute) path.normalize() else configDir.resolve(path).normalize())
    }
}
