// NEW (discipline L4): wire the :quality-compiler-plugin compiler plugin into EVERY Kotlin module's compile, so an
// unconsumed @MustConsume value is a COMPILE ERROR tree-wide (not only where the plugin jar is named
// by hand). This is the ONLY place that can reference :quality-compiler-plugin as a sibling: build-logic is a
// SEPARATE included build and cannot see root subprojects, so splice.kotlin-common cannot do it.
//
// The jar goes on each compile's own pluginClasspath, not through the kotlinCompilerPluginClasspath configuration: that
// expects a PUBLISHED SubpluginArtifact coordinate, the wrong fit for an unpublished sibling. It is never spelled as an
// -Xplugin=<absolute path> argument: Gradle keys a compile on its arguments as text, so every checkout and every Rig folder
// had cache entries of its own, and compiled all modules again for a tree another folder had already built (2026-12-26).
import groovy.json.JsonSlurper
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

// TRANSITIVE CVE FLOOR — freemarker (2026-09-25, GHSA-27j2-h3m2-8237, critical). kover, applied below,
// puts freemarker 2.3.32 on THIS script's classpath through its coverage reporter, so the floor is a
// constraint on this classpath, where the plugin resolves. Drop it once kover's chain carries 2.3.35+.
buildscript {
    dependencies {
        constraints {
            classpath("org.freemarker:freemarker:${libs.versions.freemarker.get()}") {
                because("GHSA-27j2-h3m2-8237; kover 0.9.9's coverage-report pins freemarker 2.3.32")
            }
        }
    }
}

plugins {
    // apply false: put the Kotlin Gradle plugin on THIS build script's classpath (so KotlinCompile is
    // typeable here) without applying it to the root project itself.
    alias(libs.plugins.kotlin.jvm) apply false
    // Coverage visibility: org.jetbrains.kotlinx.kover is applied at the root so the aggregated
    // :koverXmlReport task merges reports from every Kotlin module (kover { merge { allProjects() } }).
    alias(libs.plugins.kover)
    // The gate ladder (gateOfRecord and one Exec task per row of tools/gate/config/ladder.json) —
    // build-logic/src/main/kotlin/splice.gate-ladder.gradle.kts, entered through `bun tools/gate run`.
    id("splice.gate-ladder")
    // V4-68, the wall that compares DECLARED @Test/@ParameterizedTest/@TestFactory methods against
    // the JUnit XML that says what RAN — build-logic/src/main/kotlin/splice.test-discovery.gradle.kts,
    // which registers verifyTestDiscovery and attaches it to gateOfRecord. It replaces the two
    // `bun checks/config/tests-are-discovered.ts` rows the ladder carried until now.
    id("splice.test-discovery")
}

// The plugin jar's path is derived from :quality-compiler-plugin' build layout (default archive name
// `fir-checks.jar`), resolved lazily — referencing the sibling's `jar` task at root-configuration
// time fails because :quality-compiler-plugin is not evaluated yet. Ordering is guaranteed by the string
// task-dependency `:quality-compiler-plugin:jar` below.
val firChecksPluginJar =
    project(":quality-compiler-plugin").layout.buildDirectory
        .file("libs/fir-checks.jar")
val releaseVersion = (JsonSlurper().parse(file("package.json")) as Map<*, *>)["version"].toString()

allprojects {
    version = releaseVersion
}

subprojects {
    // :quality-compiler-plugin must NOT compile against its own not-yet-built jar (self-application deadlock).
    if (path == ":quality-compiler-plugin") return@subprojects
    plugins.withId("org.jetbrains.kotlin.jvm") {
        tasks.withType<KotlinCompile>().configureEach {
            dependsOn(":quality-compiler-plugin:jar")
            pluginClasspath.from(firChecksPluginJar)
            // dependsOn above only orders execution. The jar is a file input of its own beside pluginClasspath, compared
            // by its raw bytes with no classpath normalization: the compiler loads and runs the whole jar, so any byte
            // that differs is a different checker, and editing fir-checks recompiles every consumer. By its bytes alone
            // (NONE): the default compares the absolute path too, which again gives every folder a key of its own.
            inputs.files(firChecksPluginJar)
                .withPropertyName("firChecksPluginJar")
                .withPathSensitivity(PathSensitivity.NONE)
        }
    }
}

// Kover is applied versionless to every Kotlin JVM module from the root. Each module still resolves
// the version through the catalog alias in the root plugins{} block, and the root `kover { merge }`
// configuration aggregates all subproject reports into one XML at :koverXmlReport.
//
// COVERAGE ON REQUEST. Kover's agent instruments every class a test JVM loads, and nothing in the gate reads coverage: no
// verification rule is set, and the only reader is the coverage workflow's :koverXmlReport. So a test JVM carries the agent
// only when a kover task was asked for by name. Measured on four modules' test tasks, Oct 9: 42.1 s with the agent, 36.5 s
// without it.
val coverageRequested = gradle.startParameter.taskNames.any { it.substringAfterLast(':').startsWith("kover") }
// The collector validates all candidate-bound shards before supplying this manifest.
val externalCoverage = providers.environmentVariable("KOVER_EXTERNAL_BINARY_REPORTS").orNull
subprojects {
    plugins.withId("org.jetbrains.kotlin.jvm") {
        apply(plugin = "org.jetbrains.kotlinx.kover")
        extensions.configure<kotlinx.kover.gradle.plugin.dsl.KoverProjectExtension> {
            // Kover removes Test dependencies when instrumentation is disabled; source/class inputs remain.
            currentProject { instrumentation { disabledForAll.set(!coverageRequested || externalCoverage != null) } }
        }
    }
}

// TRANSITIVE CVE FLOOR (2026-07-27). netty rides in under ktor-server-netty and is declared
// nowhere — which is exactly why Dependabot could not fix its alerts: every security-update job
// died with `security_update_dependency_not_found`, having no declaration to edit, so no PR was
// ever opened and the alerts simply sat there. A constraint is the narrowest fix that both raises
// the resolved version and gives Dependabot a line to bump next time.
//
// A constraint is a FLOOR, not a force: a future ktor shipping a newer netty still wins normally
// rather than being dragged backwards. Constraints apply only to configurations that already
// resolve these modules, so nothing new is pulled onto any classpath.
//
// The jackson alerts are deliberately NOT handled here — jackson 2.20.1 is on the PLUGIN
// classpath via detekt's jackson-dataformat-xml, which subproject constraints cannot reach
// (proved: constraining it added zero verification-metadata entries). Build-time only, never
// shipped; it needs a plugin-classpath constraint or a detekt bump instead.
subprojects {
    plugins.withId("org.jetbrains.kotlin.jvm") {
        dependencies {
            constraints {
                listOf(
                    "io.netty:netty-codec",
                    "io.netty:netty-codec-base",
                    "io.netty:netty-codec-http",
                    "io.netty:netty-codec-http2",
                    "io.netty:netty-codec-compression",
                ).forEach {
                    add("implementation", "$it:${libs.versions.netty.get()}")
                    // Ingress exports Netty types, so its API must carry the existing security floor.
                    if (path == ":integrations-http") add("api", "$it:${libs.versions.netty.get()}")
                }
            }
        }
    }
}

kover {
    merge {
        allProjects()
    }
    if (externalCoverage != null) {
        reports.total.additionalBinaryReports.addAll(
            file(externalCoverage).readLines().filter { it.isNotBlank() }.map { file(it) },
        )
    }
}
