package splice.provider.antigravity.skills

import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.LogSink
import java.io.IOException
import java.io.UncheckedIOException
import java.nio.file.Files
import java.nio.file.Path

/** A folder of skills or commands. A null [project] means the person declared this root themselves. */
internal data class SkillRoot(val path: Path, val disabled: Set<String> = emptySet(), val project: Path? = null) {
    /** Personal links are indexed where installed. Project links are indexed only when both real paths stay
     *  inside the project. A typed skill may also use the person's own skill paths, but neither its document
     *  nor its base directory may lead anywhere else. Commands have no base directory or index entry. */
    fun place(entry: Path, folder: Path?, file: Path, own: OwnSkillPaths? = null): SkillPlace {
        if (project == null) {
            val installed = folder?.let { path.resolve(entry.fileName).resolve(SKILL_DOC) }
            return SkillPlace(file, folder, path, installed)
        }
        val outside = listOfNotNull(file, folder).filterNot { it.startsWith(project) }
        val index = file.takeIf { folder != null && outside.isEmpty() }
        return SkillPlace(file, folder, path, index, outside.firstOrNull { own?.allows(it) != true })
    }
}

internal class SkillScanner(private val log: LogSink) {
    private val frontmatter = SkillFrontmatter()
    private val reportedLargeRoots = mutableSetOf<Path>()

    fun skills(roots: List<SkillRoot>, ownRoots: List<SkillRoot> = emptyList()): Sequence<LocalSkillItem> {
        val resolved = resolve(roots)
        if (resolved.isEmpty()) return emptySequence()
        val own = ownPaths(ownRoots)
        resolved.filter { (root, _) -> root.project == null }.forEach { (_, dir) -> own.addDir(dir) }
        return sequence {
            for ((root, dir) in resolved) {
                for (child in children(dir)) {
                    val item = skill(child, root, own) ?: continue
                    if (root.project == null) {
                        own.record(item)
                    }
                    yield(item)
                }
            }
        }
    }

    private fun resolve(roots: List<SkillRoot>): List<Pair<SkillRoot, Path>> {
        val resolved = roots.mapNotNull { root -> SkillPaths.directory(root.path)?.let { root to it } }
        // A project linking to the person's commands folder must not claim it before we reach their own root.
        val personal = resolved.filter { it.first.project == null }.mapTo(HashSet()) { it.second }
        return resolved.filterNot { (root, dir) -> root.project != null && dir in personal }
            .distinctBy { (_, dir) -> dir }
    }

    private fun ownPaths(ownRoots: List<SkillRoot>): OwnSkillPaths {
        val own = OwnSkillPaths()
        for ((root, dir) in resolve(ownRoots)) {
            if (root.project != null) continue
            own.addDir(dir)
            for (child in children(dir)) {
                val item = skill(child, root, own) ?: continue
                own.record(item)
            }
        }
        return own
    }

    fun commands(roots: List<SkillRoot>): Sequence<LocalSkillItem> =
        resolve(roots).asSequence().flatMap { (root, dir) ->
            children(dir).asSequence().mapNotNull { command(it, root) }
        }

    private fun skill(child: Path, root: SkillRoot, own: OwnSkillPaths): LocalSkillItem? {
        val name = SkillName.valid(child.fileName.toString())?.takeUnless(root.disabled::contains) ?: return null
        val folder = SkillPaths.directory(child) ?: return null
        return SkillPaths.file(folder.resolve(SKILL_DOC))?.let { file ->
            item(name, root.place(child, folder, file, own))?.takeUnless { it.name in root.disabled }
        }
    }

    private fun command(child: Path, root: SkillRoot): LocalSkillItem? {
        val leaf = child.fileName.toString().takeIf { it.endsWith(COMMAND_EXT) } ?: return null
        val name = SkillName.valid(leaf.removeSuffix(COMMAND_EXT)) ?: return null
        return SkillPaths.file(child)?.let { item(name, root.place(child, null, it)) }
    }

    private fun item(name: String, place: SkillPlace): LocalSkillItem? =
        if (place.outside == null) {
            frontmatter.readItem(place, name)
        } else {
            LocalSkillItem(name, "", "", "", place, SkillUse(byUser = true, byModel = false))
        }

    private fun children(dir: Path): List<Path> = try {
        val entries = Files.list(dir).use { stream -> stream.limit(MAX_ENTRIES_PER_ROOT.toLong() + 1).toList() }
        if (entries.size > MAX_ENTRIES_PER_ROOT && reportedLargeRoots.add(dir)) {
            val root = LogSafe.str(dir.toString())
            log("[antigravity] skill discovery capped at $MAX_ENTRIES_PER_ROOT entries for $root\n")
        }
        entries.take(MAX_ENTRIES_PER_ROOT).sorted()
    } catch (failure: IOException) {
        HandledFailures.record("antigravity.skill_scanner.list_dir", failure)
        missingChildren(dir)
    } catch (failure: UncheckedIOException) {
        HandledFailures.record("antigravity.skill_scanner.list_dir", failure)
        missingChildren(dir)
    }

    private fun missingChildren(dir: Path): List<Path> {
        log("[antigravity] could not list ${dir.fileName}\n")
        return emptyList()
    }
}

/** The person's own declared skill roots and the real folder (and real file) of each skill found in one, never
 *  widened to the parent of a link's target. */
internal class OwnSkillPaths {
    private val dirs = LinkedHashSet<Path>()
    private val files = LinkedHashSet<Path>()

    fun addDir(dir: Path) {
        dirs.add(dir)
    }

    fun record(item: LocalSkillItem) {
        item.folder?.let(::addDir)
        files.add(item.file)
    }

    fun allows(path: Path): Boolean = path in files || dirs.any(path::startsWith)
}

internal object SkillName {
    fun valid(text: String): String? = text.takeIf { NAME_PATTERN.matches(it) }
}

private const val SKILL_DOC = "SKILL.md"
private const val COMMAND_EXT = ".md"

// why: a crowded directory must not monopolize the Desktop initialization handshake.
private const val MAX_ENTRIES_PER_ROOT = 1_000
private val NAME_PATTERN = Regex("[A-Za-z0-9][A-Za-z0-9._:-]{0,127}")
