// NEW: the git-derived read set a law task fingerprints and its test reads, computed once.
// THE READ SET OF A LAW: the files a law test reads outside its module, computed ONCE, from git's own rule.
//
// Membership is `git ls-files --cached --others --exclude-standard` under the declared roots: a tracked file always counts, even
// inside an ignored directory, and a new untracked file counts unless .gitignore covers it. There is no hand-written exclusion
// list: a list kept beside the walk it describes is the drift this file exists to remove. The same list is fingerprinted as the
// inputs of the law task and handed to the test JVM as a file, and the test reads nothing outside it (LawReadSet, in core's
// testFixtures), so the fingerprint and the reader cannot disagree.
package splice.lawsuite

import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.file.RegularFileProperty
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.TaskProvider
import org.gradle.api.tasks.testing.Test
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import org.gradle.kotlin.dsl.of as valueSourceOf

object ReadSet {

    /** Repo-relative files git lists under each of [roots], sorted. Git's own `--deleted` answer is subtracted: a tracked file removed
     *  from the worktree and not yet committed is listed by git and is no input. Nothing else is filtered by the producer: every
     *  path that remains must be a regular file, and one that is not (a tracked dangling link, a vanished file git does not call
     *  deleted) throws by name. A root that contributes no file to the FINAL set fails by name: a missing, renamed or fully
     *  deleted root would otherwise shrink the set in silence. */
    fun git(repo: File, roots: List<String>): List<String> {
        val perRoot = roots.associateWith { root ->
            val present = listed(repo, root, "--cached", "--others", "--exclude-standard")
            present - listed(repo, root, "--deleted").toSet()
        }
        perRoot.forEach { (root, files) ->
            check(files.isNotEmpty()) { "the read-set root '$root' contributes no file to the set in $repo" }
        }
        val set = perRoot.values.flatten().sorted()
        set.zipWithNext().firstOrNull { (a, b) -> a == b }?.let { (name) ->
            error("the read set names '$name' twice: two roots overlap, or git listed it twice in $repo")
        }
        set.forEach { path ->
            check(repo.resolve(path).isFile) {
                "the read set lists '$path', which is not a file in $repo and which git does not call deleted"
            }
        }
        return set
    }

    /** [git] as a build value: asked again on every build, so the configuration cache holds it by its answer. */
    fun gitProvider(project: Project, roots: List<String>): Provider<List<String>> =
        project.providers.valueSourceOf(ReadSetListing::class) {
            parameters.repo.set(project.rootProject.layout.projectDirectory)
            parameters.roots.set(roots)
            parameters.tracked.set(false)
        }

    /** [tracked] as a build value (see [gitProvider]). */
    fun trackedProvider(project: Project): Provider<List<String>> =
        project.providers.valueSourceOf(ReadSetListing::class) {
            parameters.repo.set(project.rootProject.layout.projectDirectory)
            parameters.tracked.set(true)
        }

    /** The files a gate-ladder leg's input globs name, as git's own `:(glob)` pathspecs expand them: git's one listing of all of them, so a file two globs match is named once. A
     *  glob may match nothing, because a leg's inputs can name the kind of file the repository must not hold (noPython's glob for
     *  Python files, gateRules' for detekt baselines), and a new file of that kind then joins the set and re-runs the leg. The set must
     *  name a file: a row whose every glob went stale fails by name, as a law's root does. */
    fun matched(repo: File, globs: List<String>): List<String> {
        val specs = globs.map { ":(glob)$it" }
        val present = listed(repo, specs, "--cached", "--others", "--exclude-standard")
        val set = (present - listed(repo, specs, "--deleted").toSet()).sorted()
        check(set.isNotEmpty()) { "no file in $repo matches any of the leg's globs $globs" }
        set.forEach { path ->
            check(repo.resolve(path).isFile) {
                "the leg's set lists '$path', which is not a file in $repo and which git does not call deleted"
            }
        }
        return set
    }

    /** [matched] as a build value (see [gitProvider]). */
    fun matchedProvider(project: Project, globs: List<String>): Provider<List<String>> =
        project.providers.valueSourceOf(ReadSetListing::class) {
            parameters.repo.set(project.rootProject.layout.projectDirectory)
            parameters.roots.set(globs)
            parameters.tracked.set(false)
            parameters.union.set(true)
        }

    /** The list file's text: every path ended by a NUL, so a filename holding a newline survives. The reader (LawReadSet) refuses an
     *  empty name and a repeated one, and the writer refuses them too, naming the entry, so the two cannot disagree. */
    fun encode(set: List<String>): String {
        check(set.none { it.isEmpty() }) { "the read set holds an empty name" }
        set.groupingBy { it }.eachCount().entries.firstOrNull { it.value > 1 }?.let { (name) ->
            error("the read set names '$name' twice")
        }
        return set.joinToString("") { "$it\u0000" }
    }

    private fun listed(repo: File, root: String, vararg modes: String): List<String> =
        listed(repo, listOf(root), *modes)

    private fun listed(repo: File, roots: List<String>, vararg modes: String): List<String> {
        val command = listOf("git", "ls-files") + modes + listOf("-z", "--") + roots
        val process = ProcessBuilder(command).directory(repo).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val output = process.inputStream.readBytes()
        val exit = process.waitFor()
        val named = roots.joinToString(", ")
        check(exit == 0) { "git ls-files over '$named' exited $exit in $repo" }
        return names(output, named)
    }

    /** Git's -z output: NUL-ended names. A name that is not valid UTF-8 throws with its bytes in hex, never decodes lossily. */
    private fun names(output: ByteArray, root: String): List<String> {
        val names = mutableListOf<String>()
        var start = 0
        for (index in output.indices) {
            if (output[index] == 0.toByte()) {
                names += decodeStrictly(output.copyOfRange(start, index), root)
                start = index + 1
            }
        }
        check(start == output.size) { "git ls-files over '$root' ended mid-name" }
        return names
    }

    private fun decodeStrictly(name: ByteArray, root: String): String = try {
        StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(name))
            .toString()
    } catch (failure: CharacterCodingException) {
        throw IllegalStateException(
            "git listed a name under '$root' that is not UTF-8: ${name.joinToString(
                "",
            ) { "%02x".format(it) }} (${failure.message})",
            failure,
        )
    }

    /** Every file git TRACKS, repo-relative and sorted, minus git's own deleted answer, strict UTF-8; each must be a regular file.
     *  The set a law that reads "every tracked text file" starts from, before its rules filter it. */
    fun tracked(repo: File): List<String> {
        val set = (listed(repo, ".", "--cached") - listed(repo, ".", "--deleted").toSet()).sorted()
        check(set.isNotEmpty()) { "git tracks no file in $repo" }
        set.zipWithNext().firstOrNull { (a, b) -> a == b }?.let { (name) -> error("git listed '$name' twice in $repo") }
        set.forEach { path ->
            check(repo.resolve(path).isFile) {
                "the tracked set lists '$path', which is not a file in $repo and which git does not call deleted"
            }
        }
        return set
    }

    /** Declares [roots] as the read set of [lawTest] in [project]: fingerprints every file in it, writes the list to a file the
     *  test JVM reads, and names the repository root. */
    fun declare(project: Project, lawTest: TaskProvider<Test>, roots: List<String>) {
        declareFiles(
            project,
            lawTest,
            gitProvider(project, roots),
            "law-read-set",
            "splice.lawReadSetFile",
        )
    }

    /** Declares the exact files [set] as inputs of [task]: fingerprints each, writes them NUL-delimited to `build/<name>.txt`
     *  (a task of its own, a dependency of [task]) and hands that path to the test JVM as [property], beside `splice.root`. */
    fun declareFiles(
        project: Project,
        task: TaskProvider<Test>,
        set: Provider<List<String>>,
        name: String,
        property: String,
    ) {
        val listFile = declareInputs(project, task, set, name)
        task.configure {
            jvmArgumentProviders.add(
                splice.testing.MachineLocalProperties(
                    project.provider {
                        mapOf(
                            "splice.root" to project.rootProject.projectDir.absolutePath,
                            property to listFile.get().asFile.absolutePath,
                        )
                    },
                ),
            )
        }
    }

    /** What makes [set] the inputs of any [task]: fingerprints every file, and writes the list to `build/<name>.txt` through a task
     *  of its own that [task] depends on. Returns the list file. */
    fun declareInputs(
        project: Project,
        task: TaskProvider<out Task>,
        set: Provider<List<String>>,
        name: String,
    ): RegularFileProperty {
        val repo = project.rootProject.projectDir
        val listFile = project.objects.fileProperty().fileValue(
            project.layout.buildDirectory.file("$name.txt").get().asFile,
        )
        val write = project.tasks.register("write-$name") {
            inputs.property("readSet", set)
            outputs.file(listFile)
            doLast { listFile.get().asFile.apply { parentFile.mkdirs() }.writeText(encode(set.get())) }
        }
        task.configure {
            dependsOn(write)
            inputs.files(set.map { files -> files.map { repo.resolve(it) } }).withPropertyName("$name-files")
            inputs.file(listFile).withPropertyName("$name-list")
        }
        return listFile
    }
}
