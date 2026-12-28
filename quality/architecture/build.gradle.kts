import java.security.MessageDigest

plugins {
    id("splice.kotlin-common")
    id("splice.module-law")
}

dependencies {
    testImplementation(libs.konsist)
    testImplementation(testFixtures(project(":core")))
    // The Kotlin PSI the unpack law parses initializers with. Konsist already puts this compiler on the test runtime
    // classpath (2.4.21 at konsist 0.18.1, the catalog's Kotlin), so compile against it and add nothing to the runtime.
    testCompileOnly(libs.kotlin.compiler.embeddable)
    // The public-surface and constant laws read their ledgers from JSON resources.
    testImplementation(libs.kotlinx.serialization.json)
}

// P0 (restructure §6.1): THE PROJECT MAP — every module's Gradle path and the directory it actually
// occupies, read off GRADLE'S OWN PROJECT MODEL. The laws used to derive their subject from the
// shape of the root (its immediate child directories, and `root/<id>/build.gradle.kts`), which is
// true only while every module is a direct child of the root: a module under dialects/ or
// providers/ would stop being graded, silently and green. Both the tests' map and this task's
// inputs come from here, so the two cannot describe different trees. Sorted, so the value is a
// stable task input rather than a set's iteration order.
val repoRoot = rootProject.layout.projectDirectory
val moduleDirectories: Map<String, String> = rootProject.subprojects
    .associate { module ->
        module.path to module.projectDir.relativeTo(repoRoot.asFile).invariantSeparatorsPath
    }
    .toSortedMap()

// P0, from the review of fdc71fad: THE CENSUS. ProjectMap.unmappedProductionDirViolations sweeps the
// WHOLE root for src/main/kotlin trees no module claims, but the mapped inputs below name only the
// trees the map already knows — so a tree added under providers/x without touching
// settings.gradle.kts changed no declared input, an ordinary :quality-architecture:test stayed UP-TO-DATE,
// and the unclaimed tree passed in silence. The census is its own input: every production Kotlin
// file anywhere under the root, minus the directory names the sweep never enters. ONE list, written
// here and handed to the test JVM as a property, so the build cannot fingerprint a narrower tree
// than the sweep walks.
// `build-logic` is on this list for a different reason than the other four, and it is a DISPOSITION
// rather than a blind spot. It is a separate Gradle BUILD — settings.gradle.kts includes it, it is
// not a project — so no project map can claim it, and the sweep reported it by name the moment the
// first plain `.kt` landed there (splice/hygiene/CatalogMetadata.kt, restructure PR 6 §4.2). Its
// sources are compiled by that build and its tests run inside the gate of record:
// splice.gate-ladder.gradle.kts makes gateOfRecord depend on
// `gradle.includedBuild("build-logic").task(":test")`. So it is governed, just not by these laws.
// ReleaseReadinessLawTest's `build-logic-tested` rule is what keeps that sentence true — delete the
// dependency and the release-readiness law reds BY NAME — which is what makes this exclusion earned
// rather than an absence wearing a label.
val censusNotSwept: List<String> = listOf("build", ".git", ".gradle", "node_modules", "build-logic")

// THE `.git` RULE (PR 2 review), the Gradle half of ProjectMap.swept(). A directory BELOW the root
// carrying a `.git` entry — a FILE reading `gitdir: …` for a worktree, a DIRECTORY for a submodule
// or a vendored clone — is where another repository starts. Now that the Gradle root IS the
// repository root, the census below reaches the whole checkout, and the real one carries
// `.claude/worktrees/<name>/` with a complete core/src/main/kotlin inside it. Fingerprinting
// that tree would re-run these laws on another repository's edits; sweeping it made the law report
// `.claude/worktrees/v0.4.0/gateway/core` as unclaimed. The root itself is never tested — it carries
// `.git` too, and excluding it would empty the census. ProjectMap.kt is the twin: a tree one of them
// reads and the other does not is an UP-TO-DATE green over a sweep that never ran. The walk RECORDS
// a nested repository and never enters it — descending would read a whole second checkout at
// configuration time, on every invocation, to reach directories this list is about to exclude.
// Read as a ValueSource (splice.lawsuite.NestedRepositories): a plain File.listFiles here made every directory the walk opened a
// configuration-cache input, so any file added anywhere under the root discarded the cache and stored a new 65 MB report.
val nestedRepositories: List<String> = providers.of(splice.lawsuite.NestedRepositories::class.java) {
    parameters.root.set(repoRoot)
    parameters.notSwept.set(censusNotSwept)
}.get()

// PR 6 review (F3): WHICH PATHS ARE TRACKED is an input of these laws. `claude-dir-untracked`, `tracked-capture-artifacts`,
// `tracked-agents`, `settings-hook` and `hook-tracked` ask `git ls-files` which paths are tracked, and the conventional-type
// census asks the same question, so `git add` of a NEW path changes a verdict while every byte on disk stays where it was.
// The input is the digest of git's own NUL-delimited tracked-path list, never the raw `.git/index`: staging a content change
// to a path that was already tracked rewrites the index and leaves the list byte-identical, and must not rerun the suite.
val trackedPathsDigest = providers.exec {
    workingDir = repoRoot.asFile
    commandLine("git", "ls-files", "-z")
}.standardOutput.asBytes.map { bytes ->
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { byte -> "%02x".format(byte) }
}

// THE ROOTS A MOVED LAW MAY READ (DaemonStopOrderTest, NoBrowserOnTurnFailureTest): every module's production tree, plus
// build-logic's, which is a separate build and so in no module map. ONE list: it is fingerprinted below and handed to the test
// JVM as splice.declaredReadRoots, where declaredRead() throws on a read outside it, so an undeclared read is a failing test
// and never a green served from the cache.
val declaredReadRoots: List<String> = moduleDirectories.values.map { "$it/src/main" } + "build-logic/src/main/kotlin"

tasks.withType<Test>().configureEach {
    // MEASURED FROM A GC LOG, not picked (2026-10-10, after :quality-architecture:test died of heap twice for one
    // session while finishing for two others — load-dependent, and pre-push runs this suite too). At the 2g default
    // from splice.kotlin-common a Full GC pair reads 2045M->2043M(2048M) and the JVM then throws OutOfMemoryError:
    // the LIVE SET alone passes 2 GB, held by the laws that read the whole tracked tree into memory at once
    // (ConventionalTypeLawTest through ReadSet, and the two ratchet censuses). Runs at 3g and at 4g both complete
    // with ZERO Full GCs, so 3g already clears the live set; 4g is chosen as about twice it, which is the headroom
    // G1 wants plus room for the census to grow. Occupancy is not the input and tracks whatever heap it is given
    // (2910M peak at 3g, 3784M at 4g, both collected concurrently). Re-measure with -Xlog:gc* before changing it.
    maxHeapSize = "4g"
    jvmArgumentProviders.add(
        splice.testing.MachineLocalProperties(
            provider {
                mapOf("splice.root" to repoRoot.asFile.absolutePath)
            },
        ),
    )
    systemProperty("splice.declaredReadRoots", declaredReadRoots.joinToString(";"))
    inputs.files(declaredReadRoots.map { root -> repoRoot.dir(root).asFileTree.matching { include("**/*.kt") } })
        .withPropertyName("declaredReadRoots")
    // THE CHANNEL: `:path=directory` pairs, ';'-separated, parsed by ProjectMap.kt and nowhere
    // else, which fails BY NAME when it is absent or malformed. A system property is a declared
    // input of this task by construction, so adding, moving or removing a module re-runs the laws
    // instead of serving a stale UP-TO-DATE green.
    systemProperty(
        "splice.projectMap",
        moduleDirectories.entries.joinToString(";") { (path, dir) -> "$path=$dir" },
    )
    // The census channel: the same names the census input below excludes, so the sweep in the test
    // JVM and the fingerprint that decides whether that JVM runs at all read one list.
    systemProperty("splice.censusNotSwept", censusNotSwept.joinToString(";"))
    // Konsist scans the whole tree's sources at runtime — they are real inputs of this
    // task. Without declaring them, Gradle marks the task UP-TO-DATE after unrelated
    // module edits and the laws silently stop running (caught red-handed in P1-KONSIST's
    // first red/green attempt). P0: the trees are named through the map, so a NESTED module's
    // edit re-runs them too — `*/src/main/kotlin/**` only ever saw the root's direct children.
    // PR 6 review (F4): the tree named here is `src/main`, not `src/main/kotlin`, because seven laws
    // walk `<module>/src/main` — KotlinText.kotlinFiles's default — and grade every `.kt` they find
    // under it. A `.kt` parked beside the Kotlin root, under src/main/resources or src/main/java,
    // was graded and never fingerprinted. The class is empty today; a fingerprint narrower than the
    // walk is the shape that comes back UP-TO-DATE-green over a law that did not run.
    inputs.files(
        moduleDirectories.values.flatMap { dir ->
            listOf(
                repoRoot.dir("$dir/src/main").asFileTree.matching {
                    include(
                        "**/*.kt",
                        "**/*.kts",
                        "**/resources/**/*.json",
                        "**/resources/**/*.sh",
                        "**/resources/**/*.pl",
                    )
                },
                repoRoot.dir("$dir/src/linuxX64Main").asFileTree.matching { include("**/*.kt", "**/*.kts") },
            )
        },
    ).withPropertyName("scannedProductionSources")
    // The census: production Kotlin ANYWHERE under the root. A file that appears in a tree the
    // map does not claim changes this fingerprint, so the sweep that names that tree actually runs.
    // Resolve lazily to leaf files: registering the root FileTree also makes unrelated task
    // outputs under the repository look like census inputs to Gradle's dependency validation.
    // Keep the same sweep, including unmapped sources, without claiming its parent directory.
    inputs.files(
        providers.provider {
            repoRoot.asFileTree.matching {
                include("**/src/main/kotlin/**/*.kt")
                censusNotSwept.forEach { name -> exclude("**/$name/**") }
                nestedRepositories.forEach { dir -> exclude("$dir/**") }
            }.files
        },
    ).withPropertyName("productionSourceCensus")
    // Same lesson, second input set (HD-11): the module-dependency-direction law reads the BUILD
    // files, so those are inputs too. Without this the law's own red/green proof came back
    // UP-TO-DATE after a forbidden `project(":daemon-head")` was added — a green that never ran.
    // P0: each module's build file is named through the map, for the same reason the sources are.
    inputs.files(
        moduleDirectories.values.map { dir -> repoRoot.file("$dir/build.gradle.kts") },
        repoRoot.file("settings.gradle.kts"),
        // V4-91 (2026-09-17): the Konsist map now READS the module law out of the build, so an edit there
        // must re-run the laws too, or a stale allowance could come back UP-TO-DATE-green. The map is the
        // data file gradle/module-law.txt; the script beside it holds `nonLibrary` and `lawChecked`.
        repoRoot.file("gradle/module-law.txt"),
        repoRoot.dir("build-logic/src/main/kotlin").asFileTree.matching { include("**/*.kts") },
    ).withPropertyName("scannedModuleBuildFiles")
    // Restructure PR 6: the documentation laws (quirk keys, knob keys, env vars) grade the operator
    // surfaces against the source — the example config is an input for the same reason the
    // sources are, or a key documented late comes back UP-TO-DATE-red and a key retired late
    // UP-TO-DATE-green.
    inputs.files(
        repoRoot.file("app/src/main/resources/splice.example.toml"),
    ).withPropertyName("scannedDocumentationSurfaces")
    // Restructure PR 6: a law's own DECLARATION FILE — role-registry.toml's written dispositions —
    // is an input for the same reason the sources are. It arrives on the test classpath through
    // processTestResources, but naming it here is what makes the dependency legible beside the
    // other three: a disposition added late must not come back UP-TO-DATE-red, and one deleted
    // late must not come back UP-TO-DATE-green.
    inputs.files(layout.projectDirectory.dir("src/test/resources").asFileTree.matching { include("**/*.toml") })
        .withPropertyName("scannedLawDeclarations")
    // Restructure PR 6 §4.3: the V4-92 public-surface ratchet counts a sibling module's
    // testFixtures sources as a CONSUMER — a fixture is shipped, cross-module code — so a fixture
    // that starts or stops naming a library's type moves the measured surface. Without this input a
    // testFixtures edit leaves the task UP-TO-DATE and the ratchet grades a tree it never re-read.
    inputs.files(
        moduleDirectories.values.map { dir ->
            repoRoot.dir("$dir/src/testFixtures").asFileTree
        },
    ).withPropertyName("scannedTestFixtureSources")
    // V4-297: three laws walk TEST trees too: CompactionIsATurnLawTest every module's src/test
    // (CompactionIsATurnLawTest.kt:118), AutoCloseableClosedLawTest its src/test, and the request-byte
    // contract law a module's src/test/kotlin *ContractTest.kt beside src/test/resources/contract/*.json
    // (ArchitectureLawsTest.kt:325-330). None was an input, so a test-only edit left this task
    // UP-TO-DATE and those laws graded a tree they never re-read.
    inputs.files(
        // NoSwallowedExceptions reads both native roots, even on hosts that cannot build the hub.
        moduleDirectories.values.flatMap { dir ->
            listOf(repoRoot.dir("$dir/src/test").asFileTree, repoRoot.dir("$dir/src/linuxX64Test").asFileTree)
        } + listOf(repoRoot.dir("build-logic/src/test").asFileTree),
    ).withPropertyName("scannedTestSources")
    // The ratchets' recorded censuses, moved here from checks/config/ with their checkers. They are
    // the OTHER half of every one of those laws' verdicts: a baseline lowered by hand must re-run
    // the law that grades against it, or the win is recorded against a run that never happened.
    inputs.files(
        layout.projectDirectory.dir("src/test/resources").asFileTree.matching { include("**/*.json") },
    ).withPropertyName("recordedRatchetBaselines")
    // The constructor-width law re-reads its own PREMISE — that detekt's LongParameterList is still
    // the instrument this wall was written against — so the detekt config is an input too, or
    // deleting the rule would come back UP-TO-DATE-green on the one law that exists because of it.
    inputs.files(repoRoot.file("quality/detekt/detekt.yml")).withPropertyName("scannedPremiseConfig")
}

// THE LAWS THE WHOLE TREE DECIDES, a task of their own (2026-10-19, the pre-push gate speed-up). Three laws grade files no module owns:
// ConventionalTypeLawTest reads the contents of every tracked file, ReleaseReadinessLawTest grades the installer, the health files,
// the workflows, the packaging metadata and the fork record (and walks every source set of every module, lawFixtures and the
// native source sets included), and DiskWritesLawTest grades docs/wiki/disk-and-privacy.md. Their inputs are the whole tree, so declared on the one `test`
// task they made every edit to any tracked file, a gate script or a CI yaml included, rerun all of the laws (about 100 s) while
// the other laws, which read the module sources and the few files declared above, had nothing new to say. The three run here, over
// every tracked file; `test` runs the rest over the inputs it declares above and depends on this task, so `lawSuites`, `check`
// and `test` itself still run every law.
val treeLaws: List<String> = listOf(
    "splice.quality.ConventionalTypeLawTest",
    "splice.quality.ReleaseReadinessLawTest",
    "splice.quality.DiskWritesLawTest",
)

val treeLawTest = tasks.register<Test>("treeLawTest") {
    val lawNames = treeLaws.joinToString { it.substringAfterLast('.') }
    description = "The laws whose verdict any tracked file can change: $lawNames."
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter { treeLaws.forEach { includeTestsMatching(it) } }
    // PR 6 review (F3): the OPERATOR SURFACES. ReleaseReadinessLawTest grades the installer, the
    // health files, the workflows, the packaging metadata and the fork record; ConventionalTypeLawTest
    // grades the one list of conventional commit types. None of it is Kotlin and none of it was
    // fingerprinted, so `printf 'curl x || true\n' >> install.sh` left this task UP-TO-DATE and the law written to
    // catch exactly that never ran. The gate of record is immune (clean, --no-build-cache); every
    // incremental and local run was not — the same hole the example config's input closed above.
    // (Every tracked file is an input below, which these named surfaces are among; the names stay as the record of why.)
    inputs.files(
        repoRoot.file("install.sh"),
        repoRoot.file("README.md"),
        repoRoot.file("CHANGELOG.md"),
        repoRoot.dir("docs").asFileTree,
        repoRoot.file(".gitignore"),
        repoRoot.file("THIRD_PARTY_NOTICES.md"),
        repoRoot.file("package.json"),
        repoRoot.file("docs/PROVENANCE.md"),
        repoRoot.file(".dev/release/history-rewrite-runbook.md"),
        repoRoot.file("gradle/verification-metadata.xml"),
        repoRoot.file("gradle/wrapper/gradle-wrapper.properties"),
        repoRoot.file(".claude/settings.json"),
        repoRoot.file("tools/gate/src/lib/jdk.ts"),
        repoRoot.file("tools/gate/src/lib/hook.ts"),
        repoRoot.file("tools/gate/src/lib/conventional.ts"),
        repoRoot.file("build-logic/src/main/kotlin/splice.gate-ladder.gradle.kts"),
        repoRoot.dir(".github").asFileTree,
    ).withPropertyName("scannedOperatorSurfaces")
    inputs.property("trackedPaths", trackedPathsDigest)
}

tasks.named<Test>("test") {
    filter { treeLaws.forEach { excludeTestsMatching(it) } }
    dependsOn(treeLawTest)
}

// THE TREE LAWS' CONTENT INPUTS. ConventionalTypeLawTest reads the contents of every tracked file, and the path digest above only
// answers WHICH paths are tracked, so a content-only edit to a file it reads was served from up-to-date. The build fingerprints
// every tracked file as an input and hands the same list to the test JVM, where the law reads only through it (LawReadSet). No
// file is exempt: the law reads a binary lossily, like any other text. The same inputs cover what ReleaseReadinessLawTest walks
// that no group above names.
splice.lawsuite.ReadSet.declareFiles(
    project,
    treeLawTest,
    splice.lawsuite.ReadSet.trackedProvider(project),
    "conventional-candidates",
    "splice.conventionalCandidatesFile",
)
