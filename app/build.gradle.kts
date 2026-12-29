import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import com.github.jengelman.gradle.plugins.shadow.transformers.IncludeResourceTransformer
import groovy.json.JsonSlurper
import org.cyclonedx.model.Component
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.ResolvedComponentResult
import org.gradle.api.artifacts.result.ResolvedDependencyResult
import org.gradle.api.tasks.ClasspathNormalizer
import org.gradle.api.tasks.PathSensitivity
import org.gradle.language.jvm.tasks.ProcessResources
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import splice.release.IsolatePlatforms
import splice.release.PlatformJar
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.zip.ZipFile

// TRANSITIVE CVE FLOOR — Jackson (2026-10-05). cyclonedx-core-java 13.1.0 brings
// core/databind 2.22.1 onto this plugin classpath. GHSA-7hhh-6rmp-j9qf and
// GHSA-p6pp-m3f8-5c89 are fixed in 2.22.3; subproject dependencies cannot floor this classpath.
buildscript {
    dependencies {
        constraints {
            classpath("com.fasterxml.jackson.core:jackson-core:${libs.versions.jackson.get()}")
            classpath("com.fasterxml.jackson.core:jackson-databind:${libs.versions.jackson.get()}")
            // guava too (2026-11-02, GHSA-xxph-c9ww-hj94, high): cyclonedx-core-java brings guava 33.7.1-jre
            // onto this classpath, one patch short of the fix; splice.kotlin-common holds the modules' floor.
            classpath("com.google.guava:guava:${libs.versions.guava.get()}")
        }
    }
}

plugins {
    id("splice.kotlin-common")
    id("splice.law-suite")
    id("splice.module-law")
    application
    alias(libs.plugins.shadow)
    alias(libs.plugins.cyclonedx)
}

// :integrations-codemode's compiled runtime suite, rerun by codeModeReferenceTest against the legacy reference jar.
val codeModeRuntimeTests: Configuration = configurations.create("codeModeRuntimeTests") {
    isCanBeConsumed = false
    isCanBeResolved = true
}

// Production runs the bundled native Codex host; the legacy GraalJS worker is kept only for tests and the
// reference qualification jar. Excluding GraalJS from the production runtime classpath removes its Truffle and
// isolate artifacts from the shipped jar, the SBOM and the release license bundle together.
configurations.named("runtimeClasspath") {
    exclude(group = "org.graalvm.js")
    exclude(group = "org.graalvm.polyglot")
    exclude(group = "org.graalvm.truffle")
    exclude(group = "org.graalvm.regex")
    exclude(group = "org.graalvm.sdk")
    exclude(group = "org.graalvm.shadowed")
}

dependencies {
    implementation(project(":core"))
    implementation(project(":integrations-storage"))
    implementation(project(":integrations-claude-code"))
    implementation(project(":integrations-mcp"))
    implementation(project(":integrations-topology"))
    implementation(project(":integrations-codemode"))
    implementation(project(":integrations-codemode-bridge"))
    implementation(project(":integrations-observability"))
    implementation(project(":integrations-oauth"))
    implementation(project(":integrations-terminal"))
    implementation(project(":integrations-tmux"))
    implementation(project(":integrations-daemon-client"))
    implementation(project(":integrations-upstream"))
    implementation(project(":integrations-dialects-openai-responses"))
    implementation(project(":integrations-dialects-openai-chat"))
    implementation(project(":integrations-dialects-anthropic"))
    implementation(project(":integrations-providers-anthropic"))
    implementation(project(":integrations-providers-codex"))
    implementation(project(":integrations-providers-grok"))
    implementation(project(":integrations-providers-antigravity"))
    implementation(project(":integrations-providers-kimi"))
    implementation(project(":integrations-providers-muse"))
    implementation(project(":integrations-providers-openai"))
    implementation(project(":features-turns"))
    implementation(project(":features-harness"))
    implementation(project(":features-sessions"))
    implementation(project(":features-usage"))
    implementation(project(":features-models"))
    implementation(project(":features-accounts"))
    implementation(project(":features-lifecycle"))
    implementation(project(":features-diagnostics"))
    implementation(project(":features-launch"))
    implementation(project(":features-configuration"))
    implementation(project(":features-onboarding"))
    implementation(project(":features-share"))
    implementation(project(":features-server"))
    implementation(project(":features-mods"))
    implementation(project(":features-desktop"))
    implementation(project(":features-modes"))
    implementation(project(":features-auth"))
    implementation(project(":features-setup"))
    implementation(project(":integrations-http"))
    // The modes: the catalog that finds them, and every mode settings.gradle.kts found under modes/, by the same
    // listing, so a mode ships in the jar the moment its folder is there (modes/README.md).
    implementation(project(":modes-api"))
    rootProject.subprojects.map { it.path }.filter { it.startsWith(":modes-") && it != ":modes-api" }.sorted()
        .forEach { implementation(project(it)) }
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.jackson.core)
    implementation(libs.commons.compress)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.ktor.client.java)
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    // Ktor logs through slf4j-api. With no provider on the classpath SLF4J prints three warning lines to
    // stderr on first use, which is a user's terminal during every `splice add` sign-in. splice reports
    // its own failures through its own log (RouteFailure), so the provider is the no-op one.
    runtimeOnly(libs.slf4j.nop)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.client.cio)
    testImplementation(libs.ktor.client.mock)
    // The engine under every head's upstream client: a test plays an upstream's waits inside the head's own transport.
    testImplementation(libs.ktor.client.okhttp)
    // A loopback ChatGPT backend reads the codex head's turns as the real one does: their bodies are zstd.
    testImplementation(libs.zstd.jni)
    testImplementation(libs.ktor.server.test.host) {
        exclude(group = "io.ktor", module = "ktor-client-apache5")
    }
    testImplementation(testFixtures(project(":features-auth")))
    testImplementation(testFixtures(project(":features-desktop")))
    testImplementation(testFixtures(project(":features-mods")))
    testImplementation(testFixtures(project(":features-sessions")))
    testImplementation(testFixtures(project(":features-setup")))
    testImplementation(testFixtures(project(":features-usage")))
    testImplementation(testFixtures(project(":features-diagnostics")))
    testImplementation(testFixtures(project(":features-harness")))
    testImplementation(testFixtures(project(":features-turns")))
    // TestPorts: a port a test must know before anything binds it, reserved below the ephemeral range.
    testImplementation(testFixtures(project(":core")))
    testImplementation(testFixtures(project(":integrations-codemode")))
    testImplementation(testFixtures(project(":features-lifecycle")))
    testImplementation(testFixtures(project(":integrations-mcp")))
    testImplementation(testFixtures(project(":integrations-oauth")))
    testImplementation(testFixtures(project(":integrations-dialects-openai-responses")))
    testImplementation(testFixtures(project(":integrations-dialects-anthropic")))
    codeModeRuntimeTests(project(path = ":integrations-codemode", configuration = "packagedRuntimeTests"))
}

application {
    applicationName = "splice"
    mainClass.set("splice.app.MainKt")
}

tasks.named<ProcessResources>("processResources") {
    val versionValue = project.version.toString()
    inputs.property("pluginVersion", versionValue)
    from(rootProject.layout.projectDirectory.dir("mods/host")) {
        include("host.ts", "guardian.ts")
        into("splice/mods")
    }
    from(rootProject.layout.projectDirectory.dir("plugin")) {
        exclude(".claude-plugin/plugin.json")
        into("splice/plugin")
    }
    from(rootProject.layout.projectDirectory.file("plugin/.claude-plugin/plugin.json")) {
        into("splice/plugin/.claude-plugin")
        filter(
            mapOf("tokens" to mapOf("SPLICE_VERSION" to versionValue)),
            org.apache.tools.ant.filters.ReplaceTokens::class.java,
        )
    }
    from(rootProject.layout.projectDirectory.file("mods/contract/index.ts")) {
        into("splice/plugin/skills/splice-mods/references")
        rename("index.ts", "contract.ts")
    }
    val desktopPolicy = "features/desktop/src/main/resources/claude-code-desktop-policy/ccd-policy.json"
    from(rootProject.layout.projectDirectory.file(desktopPolicy)) {
        into("splice/plugin/skills/splice-desktop-policy/references")
    }
}

val identitySources = layout.buildDirectory.dir("generated/sources/application-identity")
val applicationIdentity = tasks.register<splice.release.ApplicationArtifactIdentity>(
    "generateApplicationArtifactIdentity",
) {
    classes.set(tasks.named<KotlinCompile>("compileKotlin").flatMap { it.destinationDirectory })
    resources.set(layout.dir(tasks.named<ProcessResources>("processResources").map { it.destinationDir }))
    runtimeArtifacts.from(configurations.runtimeClasspath)
    // Include the bridge and every handwritten Java input, excluding only the generated self-reference.
    javaSources.from(layout.projectDirectory.dir("src/main/java"))
    source.set(identitySources.map { it.file("splice/app/ApplicationArtifactFingerprint.java") })
}
// Only compileJava reads the generated stamp, as in :integrations-codemode. Kotlin precedes generation and needs only
// the checked-in bridge; as a main source directory the stamp was compileKotlin's input too, absent on its first run
// and present on the next, so the Gradle call after any fresh build recompiled this module.
tasks.named<JavaCompile>("compileJava") {
    dependsOn(applicationIdentity)
    source(identitySources)
}

// The example topology is a main RESOURCE (src/main/resources/splice.example.toml), so it is on
// :app:test's classpath and an input to the task by itself: touch it, the tests that read it re-run.
// (Before restructure PR 6 it lived at config/ and the tests walked up to it, which Gradle could
// not see — caught 2026-07-26 when editing only the example left :app:test UP-TO-DATE.)
tasks.test {
    systemProperty(
        "junit.jupiter.tempdir.deletion.strategy.default",
        "splice.head.HeadFileWriteCleanup",
    )
    jvmArgumentProviders.add(
        splice.testing.MachineLocalProperties(
            provider {
                mapOf("codeMode.testClasspath" to sourceSets.test.get().runtimeClasspath.asPath)
            },
        ),
    )

    // The arms that enter at a production call site (DR-97 login(), DR-99 runCli()) redirect
    // `user.home` to a @TempDir, but TopologyLoader.configPath() consults SPLICE_CONFIG and
    // XDG_CONFIG_HOME BEFORE user.home — so an ambient value in the runner's environment aims
    // the verb at the operator's own config and the arm fails on its own PREMISE assertion.
    // That is not hypothetical: green on a machine with neither set, red on CI with
    // XDG_CONFIG_HOME set, reproduced locally by exporting it (expected /tmp/junit-.../.config,
    // was ~/.config). Removed here rather than asserted around, because the hermetic JVM covers
    // the whole CLASS - every future arm that redirects user.home - not just the two that
    // happen to assert the premise today.
    environment = environment.filterKeys { it != "XDG_CONFIG_HOME" && it != "SPLICE_CONFIG" }

    // THE APP TESTS RUN IN FOUR JVMs AT ONCE, each with a home of its own. They write config and legacy Graal test worker
    // files under their home, so forks sharing one would race on those files. The wrapper java gives every JVM
    // a fresh `fork-<pid>` home under build/fork-homes, and the doFirst below clears the previous run's.
    maxParallelForks = 4
    // JUnit owns each temporary tree. On macOS the system temp path alone eats most of the Unix socket limit.
    if (providers.systemProperty("os.name").get().startsWith("Mac")) systemProperty("java.io.tmpdir", "/tmp")
    val forkHomes = layout.buildDirectory.dir("fork-homes").get().asFile
    val forkJava = rootProject.layout.projectDirectory.file("gradle/fork-home/bin/java").asFile
    executable = forkJava.absolutePath
    doFirst {
        forkHomes.deleteRecursively()
        forkHomes.mkdirs()
        environment("SPLICE_FORK_HOME_BASE", forkHomes.absolutePath)
    }
}

// THE PUBLIC-SOURCE LAW reads every tree a public repository ships, by name and as text (PublicSourceNamesNoHostToolTest.kt).
// The build computes the files in those roots once, by git's own rule (tracked, or untracked and not ignored), fingerprints
// exactly that list, and hands it to the test, which scans nothing else.
splice.lawsuite.ReadSet.declare(
    project,
    tasks.named<Test>("lawTest"),
    listOf(
        "app", "core", "features", "integrations", "modes", "quality/architecture", "quality/compiler-plugin",
        "build-logic", "quality/detekt", "gradle", "settings.gradle.kts", "build.gradle.kts", "gradle.properties",
        "gradlew", "gradlew.bat", "install.sh", ".gitignore",
    ),
)

val releaseVersionValue = project.version.toString()
val releaseGroupValue = rootProject.name
val repositoryRoot = rootProject.layout.projectDirectory
val rawBomDir = layout.buildDirectory.dir("reports/cyclonedx")
val complianceDir = layout.buildDirectory.dir("reports/compliance")
val rawBom = rawBomDir.map { it.file("bom.cdx.json") }
val bom = complianceDir.map { it.file("bom.cdx.json") }
val licenses = complianceDir.map { it.file("dependency-licenses.json") }
val thirdPartyLicenses = complianceDir.map { it.file("THIRD_PARTY_LICENSES.txt") }
val thirdPartyNoticesSource = repositoryRoot.file("THIRD_PARTY_NOTICES.md")
val seatdPinFile = repositoryRoot.file("tools/release/seatd.json")
val thirdPartyNotices = complianceDir.map { it.file("THIRD_PARTY_NOTICES.md") }
// Preserve each bundled dependency's own texts, including notices and shaded-library licenses.
val runtimeLegalArtifacts = configurations.runtimeClasspath.get().incoming.artifactView {
    componentFilter { it is ModuleComponentIdentifier }
}.artifacts
val legalResourceName = Regex("(?i)(?:.*[-_])?(LICENSE|NOTICE)(?:\\.(txt|md))?")
val runtimeLegalTexts = run {
    val artifacts = runtimeLegalArtifacts
    val legalName = legalResourceName
    providers.provider {
        artifacts.artifacts.filter { it.file.extension == "jar" }
            .sortedBy { it.id.displayName }.flatMap { artifact ->
                ZipFile(artifact.file).use { archive ->
                    archive.entries().asSequence().filter { entry ->
                        !entry.isDirectory && legalName.matches(entry.name.substringAfterLast('/'))
                    }.sortedBy { it.name }.map { entry ->
                        Triple(
                            artifact.id.componentIdentifier.displayName,
                            entry.name,
                            archive.getInputStream(entry).bufferedReader(Charsets.UTF_8).use { it.readText() },
                        )
                    }.toList()
                }
            }
    }
}
// protobuf's own LICENSE, from github.com/protocolbuffers/protobuf at tag v25.9, the release that ships protobuf-java
// 3.25.9. The jar carries no license file, so BSD-3-Clause's attribution reaches the bundle only from here.
val protobufLicense = repositoryRoot.file("tools/release/licenses/protobuf-LICENSE.txt")
val licenseFile = repositoryRoot.file("LICENSE")
// PR 6: PROVENANCE.md lives under docs/ — the repository root keeps only the files GitHub itself
// reads. Both consumers (the jar's META-INF copy below and stageRelease) read it from HERE.
val provenance = repositoryRoot.file("docs/PROVENANCE.md")
// PR 6: the launch shim ships from the application's dist layout, not from bin/ — one path, read by
// stageRelease here and by `bun tools/release accept`/`verify` through tools/release/src/lib/shim.ts.
val launchShim = layout.projectDirectory.file("src/main/dist/bin/splice-launch")
// #791: ShimHeadersTest sources the shim, so a change to it alone reruns the tests.
tasks.test {
    inputs.file(launchShim).withPathSensitivity(PathSensitivity.NONE).withPropertyName("launchShim")
    systemProperty("splice.launchShim", launchShim.asFile.absolutePath)
}
val installScript = repositoryRoot.file("install.sh")
val packageJson = repositoryRoot.file("package.json")
val bunLock = repositoryRoot.file("bun.lock")
val distDir = repositoryRoot.dir("dist")
// The set was written 2026-07-20 when every dependency was Apache-2.0/MIT/EPL; BSD was never
// considered rather than rejected. BSD 2-Clause is strictly MORE permissive than Apache-2.0, which
// is already allowed — no patent clause, no NOTICE obligation, no copyleft, OSI-approved — and the
// attribution it does require is already emitted by generateThirdPartyLicenses. Added 2026-08-11
// for com.github.luben:zstd-jni, the canonical JVM zstd binding (Kafka/Spark/Netty use it); the
// alternatives cannot compress (aircompressor is decompress-only) or shell out to it anyway.
// BSD-3-Clause added 2026-10-25 for com.google.protobuf:protobuf-java, which code mode's native gRPC transport needs
// (integrations/codemode/build.gradle.kts). It is BSD 2-Clause plus a no-endorsement clause, which splice never
// touches. Its jar carries no LICENSE, so generateThirdPartyLicenses bundles protobufLicense and
// verifyReleaseCompliance checks the bundle holds it whole.
val allowedReleaseLicenses = setOf(
    "Apache License, Version 2.0",
    "BSD 2-Clause License",
    "BSD-2-Clause",
    "BSD-3-Clause",
    "Apache Software License - Version 2.0",
    "Apache-2.0",
    "Eclipse Public License - Version 1.0",
    "EPL-1.0",
    "MIT",
    "MIT License",
    "The Apache Software License, Version 2.0",
)

tasks.cyclonedxDirectBom {
    includeConfigs = listOf("runtimeClasspath")
    projectType = Component.Type.APPLICATION
    componentName = "splice"
    componentVersion = project.version.toString()
    includeBomSerialNumber = false
    includeBuildEnvironment = false
    includeBuildSystem = false
    jsonOutput.set(rawBom)
    xmlOutput.unsetConvention()
}

val normalizeReleaseBom = tasks.register<splice.release.NormalizedBom>("normalizeReleaseBom") {
    dependsOn(tasks.cyclonedxDirectBom)
    source.set(rawBom)
    output.set(bom)
    releaseGroup.set(releaseGroupValue)
    releaseVersion.set(releaseVersionValue)
    licensePoms.from(
        splice.release.MavenPomLicenses.resolve(
            dependencies,
            configurations,
            configurations.runtimeClasspath.get().incoming.resolutionResult.allComponents.mapNotNull {
                it.id as? ModuleComponentIdentifier
            },
        ),
    )
    val platforms = IsolatePlatforms.shipped(
        allPlatforms = providers.gradleProperty("splice.allPlatforms").orNull?.toBooleanStrictOrNull(),
        hosted = providers.environmentVariable("CI").isPresent,
        os = providers.systemProperty("os.name").get(),
        arch = providers.systemProperty("os.arch").get(),
    )
    nativeManifests.from(
        platforms.map {
            repositoryRoot.file("integrations/codemode/native/$it/host.properties")
        },
    )
}

val normalizedBom = bom
val copyReleaseLicenses = tasks.register<splice.release.LicenseInventory>("copyReleaseLicenses") {
    dependsOn(normalizeReleaseBom)
    bom.set(normalizedBom)
    inventory.set(licenses)
    firstPartyGroup.set(releaseGroupValue)
}

val generateThirdPartyNotices = tasks.register("generateThirdPartyNotices") {
    val noticesSource = thirdPartyNoticesSource
    val seatdPin = seatdPinFile
    val notices = thirdPartyNotices
    val legalTexts = runtimeLegalTexts
    inputs.file(thirdPartyNoticesSource).withPathSensitivity(PathSensitivity.NONE)
    inputs.file(seatdPin).withPathSensitivity(PathSensitivity.NONE)
    inputs.files(runtimeLegalArtifacts.artifactFiles).withNormalizer(ClasspathNormalizer::class.java)
    outputs.file(thirdPartyNotices)
    outputs.cacheIf("a pure function of the notices source, the seatd pin and the runtime jars") { true }
    doLast {
        val output = notices.get().asFile
        output.parentFile.mkdirs()
        output.writeText(
            buildString {
                val seatdRepository = (JsonSlurper().parse(seatdPin.asFile) as Map<*, *>)["repository"]
                append(
                    noticesSource.asFile.readText().replace(
                        "](tools/release/seatd.json) (see the release pin's `repository` field)",
                        "]($seatdRepository)",
                    ),
                )
                legalTexts.get().filter { (_, name, _) -> "NOTICE" in name.uppercase() }
                    .forEach { (coordinate, name, text) ->
                        appendLine()
                        appendLine("## $coordinate / $name")
                        appendLine()
                        append(text)
                        appendLine()
                    }
            },
        )
    }
}

val generateThirdPartyLicenses = tasks.register("generateThirdPartyLicenses") {
    val protobuf = protobufLicense
    val bundle = thirdPartyLicenses
    val legalTexts = runtimeLegalTexts
    inputs.file(protobufLicense).withPathSensitivity(PathSensitivity.NONE)
    // The license texts come from the CycloneDX plugin, so its version keys the cache: read from the one catalog entry
    // the plugins block applies, never a second literal a bump could miss.
    inputs.property("cyclonedxLicenseTexts", libs.versions.cyclonedx.get())
    inputs.files(runtimeLegalArtifacts.artifactFiles).withNormalizer(ClasspathNormalizer::class.java)
    outputs.file(thirdPartyLicenses)
    outputs.cacheIf("a pure function of the license texts and the runtime jars") { true }
    doLast {
        val sections = linkedMapOf(
            "Apache-2.0" to "Apache License 2.0",
            "MIT" to "MIT License",
            "EPL-1.0" to "Eclipse Public License 1.0",
        )
        val text = buildString {
            appendLine("Third-party license texts bundled with splice")
            appendLine()
            appendLine("Generated from the SPDX license-text resources in cyclonedx-core-java.")
            sections.forEach { (spdxId, label) ->
                val resource = "/licenses/$spdxId.txt"
                val licenseText = Component::class.java.getResourceAsStream(resource)
                    ?.bufferedReader()
                    ?.use { it.readText() }
                    ?: error("CycloneDX SPDX resource missing: $resource")
                appendLine()
                appendLine("================================================================================")
                appendLine("$label ($spdxId)")
                appendLine("================================================================================")
                appendLine()
                append(licenseText.trimEnd())
                appendLine()
            }
            appendLine()
            appendLine("================================================================================")
            appendLine("com.google.protobuf:protobuf-java / LICENSE (BSD-3-Clause, protobuf v25.9)")
            appendLine("================================================================================")
            appendLine()
            appendLine(protobuf.asFile.readText().trimEnd())
            legalTexts.get().filter { (_, name, _) -> "LICENSE" in name.uppercase() }
                .forEach { (coordinate, name, text) ->
                    appendLine()
                    appendLine("================================================================================")
                    appendLine("$coordinate / $name")
                    appendLine("================================================================================")
                    appendLine()
                    append(text)
                    appendLine()
                }
        }
        val output = bundle.get().asFile
        output.parentFile.mkdirs()
        output.writeText(text)
    }
}

val verifyReleaseCompliance = tasks.register("verifyReleaseCompliance") {
    val bom = bom
    val licenses = licenses
    val thirdPartyLicenses = thirdPartyLicenses
    val thirdPartyNotices = thirdPartyNotices
    val legalTexts = runtimeLegalTexts
    val releaseVersion = releaseVersionValue
    val releaseGroup = releaseGroupValue
    val allowedReleaseLicenses = allowedReleaseLicenses
    val protobuf = protobufLicense
    val runtimeCoordinates = configurations.runtimeClasspath.get().incoming.resolutionResult.rootComponent.map { root ->
        val seen = LinkedHashSet<ResolvedComponentResult>()
        val pending = ArrayDeque(listOf(root))
        while (pending.isNotEmpty()) {
            val component = pending.removeFirst()
            if (!seen.add(component)) continue
            component.dependencies.filterIsInstance<ResolvedDependencyResult>().forEach { pending.addLast(it.selected) }
        }
        seen.mapNotNull { component -> component.moduleVersion?.let { "${it.group}:${it.name}:${it.version}" } }
            .filterNot { it.startsWith("$releaseGroup:") }
            .toSet()
    }
    dependsOn(normalizeReleaseBom, copyReleaseLicenses, generateThirdPartyLicenses, generateThirdPartyNotices)
    inputs.files(bom, licenses, thirdPartyLicenses, thirdPartyNotices)
    inputs.file(protobufLicense).withPathSensitivity(PathSensitivity.NONE)
    inputs.property("runtimeCoordinates", runtimeCoordinates)
    doLast {
        val bomJson = JsonSlurper().parse(bom.get().asFile) as Map<*, *>
        val metadata = bomJson["metadata"] as? Map<*, *> ?: emptyMap<Any, Any>()
        val rootComponent = metadata["component"] as? Map<*, *> ?: emptyMap<Any, Any>()
        check(rootComponent["name"] == "splice") { "release SBOM root component is not splice" }
        check(rootComponent["version"] == releaseVersion) {
            "release SBOM version ${rootComponent["version"]} does not match $releaseVersion"
        }
        val components = bomJson["components"] as? List<*> ?: emptyList<Any>()
        check(components.isNotEmpty()) { "release SBOM has no runtime components" }
        val unversionedFirstParty = components.filter { component ->
            val entry = component as? Map<*, *> ?: return@filter false
            entry["group"] == releaseGroup && entry["version"] == "unspecified"
        }
        check(unversionedFirstParty.isEmpty()) { "release SBOM has unversioned first-party components" }

        val licenseJson = JsonSlurper().parse(licenses.get().asFile) as Map<*, *>
        val dependencies = licenseJson["dependencies"] as? List<*> ?: emptyList<Any>()
        check(dependencies.isNotEmpty()) { "dependency-license inventory is empty" }
        val unresolved = dependencies.filter { dependency ->
            val entry = dependency as? Map<*, *> ?: return@filter true
            val declared = entry["moduleLicenses"] as? List<*> ?: emptyList<Any>()
            declared.isEmpty() || declared.any { license ->
                val name = (license as? Map<*, *>)?.get("moduleLicense")?.toString()?.trim().orEmpty()
                name.isEmpty() || name.equals("unknown", ignoreCase = true)
            }
        }
        check(unresolved.isEmpty()) { "dependencies with unresolved licenses: $unresolved" }
        val disallowed = dependencies.mapNotNull { dependency ->
            val entry = dependency as? Map<*, *> ?: return@mapNotNull dependency.toString()
            val declared = (entry["moduleLicenses"] as? List<*>).orEmpty().mapNotNull { license ->
                (license as? Map<*, *>)?.get("moduleLicense")?.toString()?.trim()
            }
            val rejected = declared.filterNot(allowedReleaseLicenses::contains)
            if (rejected.isEmpty()) {
                null
            } else {
                "${entry["moduleName"]}:${entry["moduleVersion"]} ($rejected)"
            }
        }
        check(disallowed.isEmpty()) {
            "runtime dependencies use licenses outside the release allowlist: $disallowed"
        }

        val licensedCoordinates = dependencies.map { dependency ->
            val entry = dependency as Map<*, *>
            "${entry["moduleName"]}:${entry["moduleVersion"]}"
        }.toSet()
        val missingLicenses = runtimeCoordinates.get() - licensedCoordinates
        check(missingLicenses.isEmpty()) { "runtime dependencies missing from license inventory: $missingLicenses" }

        val licenseTexts = thirdPartyLicenses.get().asFile.readText()
        listOf(
            "Apache License\nVersion 2.0",
            "MIT License",
            "Eclipse Public License - v 1.0",
        ).forEach { marker -> check(marker in licenseTexts) { "third-party license bundle missing $marker" } }
        // BSD-3-Clause's attribution is the whole text, notice and disclaimer included, so the bundle holds it whole.
        check(protobuf.asFile.readText().trimEnd() in licenseTexts) {
            "third-party license bundle missing com.google.protobuf:protobuf-java's BSD-3-Clause LICENSE"
        }
        val notices = thirdPartyNotices.get().asFile.readText()
        legalTexts.get().forEach { (coordinate, name, text) ->
            val bundle = if ("NOTICE" in name.uppercase()) notices else licenseTexts
            check(text.isNotBlank() && text in bundle) { "release legal bundle missing $coordinate / $name" }
        }
    }
}

// ── STAGING THE RELEASE BUNDLE (checks/release/stage.sh until PR 6) ──────────────────────────────
//
// DR-25: ONE asset list, and it is `releaseAssets` below. The task stages exactly these names and
// writes dist/sha256sums.txt over them IN THIS ORDER; `bun tools/release accept` reads the asset set
// back out of that manifest, and `bun tools/release verify` checks release.yml's `files:` list
// against the same staged manifest. Nothing carries a second hand copy — three hand-authored lists
// cross-checking each other is the shape DR-25 was opened against, and a list that checks itself
// cannot fail for what it omits (§24).
//
// Every rule and every message of stage.sh is kept, in its order: the lockfile agreement, the
// SemVer + tag/version equality gate (a real pushed tag wins over SPLICE_RELEASE_TAG through
// GITHUB_REF_TYPE — DR-19, so the promotion path is gated too), the fat jar's own `version` output,
// and the compliance reports' presence. The jar and the reports are declared INPUTS rather than
// probed by path, so `:app:stageRelease` builds what it stages; the "expected fat jar missing"
// refusal stays as the floor for a dist staged against a deleted artifact.
//
// ONE JAR PER PLATFORM BESIDE THE JAR OF ALL FOUR (Nov 12, 2026). splice.jar holds every platform's pinned native
// code-mode host; a platform's own jar, splice-<platform>.jar, is that jar with the other three platforms' hosts cut
// out (PlatformJar). install.sh and `splice upgrade` take their platform's jar when the release lists one and
// splice.jar when it does not, so a release before this one, and a platform no host exists for, install as they did.
// splice.jar stays: every install up to 0.4.0 upgrades by that name.
val platformJarAssets = IsolatePlatforms.every.associateWith { "splice-$it.jar" }
val releaseAssets = listOf("splice.jar") + platformJarAssets.values + listOf(
    "desktoppeers.jar", "splice-launch", "install.sh", "splice-mcp-holder", "splice-mcp-front",
    "LICENSE", "THIRD_PARTY_NOTICES.md", "THIRD_PARTY_LICENSES.txt", "PROVENANCE.md",
    "bom.cdx.json", "dependency-licenses.json",
)

/** SemVer with no build metadata, the exact grammar stage.sh's `[[ =~ ]]` spelled. */
val releaseTagPattern =
    Regex(
        "^v(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)" +
            "(-((0|[1-9][0-9]*)|([0-9A-Za-z-]*[A-Za-z-][0-9A-Za-z-]*))" +
            "(\\.((0|[1-9][0-9]*)|([0-9A-Za-z-]*[A-Za-z-][0-9A-Za-z-]*)))*)?$",
    )

val releaseJar = tasks.named<ShadowJar>("shadowJar").flatMap { it.archiveFile }
val platformJars = IsolatePlatforms.every.associateWith { platform ->
    val named = platform.split('-').joinToString("") { part -> part.replaceFirstChar(Char::uppercase) }
    tasks.register<PlatformJar>("platformJar$named") {
        group = "release"
        description = "Cuts $platform's jar from the fat jar of all four platforms."
        universal.set(releaseJar)
        this.platform.set(platform)
        jar.set(layout.buildDirectory.file("platform-jars/splice-$platform.jar"))
    }.flatMap { it.jar }
}
// A real pushed tag is the authority; SPLICE_RELEASE_TAG is how the promotion path threads the
// resolved version in (release.yml), and an empty value means "no tag gate", as in the script.
val releaseTag =
    providers.environmentVariable("GITHUB_REF_TYPE").orElse("").zip(
        providers.environmentVariable("GITHUB_REF_NAME").orElse(""),
    ) { refType, refName -> if (refType == "tag") refName else "" }
        .zip(providers.environmentVariable("SPLICE_RELEASE_TAG").orElse("")) { fromRef, fromEnv ->
            fromRef.ifEmpty { fromEnv }
        }
releaseTag.orNull?.takeIf { it.isNotEmpty() }?.let { tag ->
    check(releaseTagPattern.matches(tag)) {
        "release stage: tag must be valid SemVer without build metadata, got $tag"
    }
    check(tag == "v$releaseVersionValue") {
        "release stage: tag $tag does not match package version $releaseVersionValue"
    }
}
val stagingLauncher = javaToolchains.launcherFor(java.toolchain)

// The MCP hub's two native binaries (docs/specs/mcp-hub.md), linked by :integrations-mcp-hub for linuxX64 and published
// beside the jar; install.sh installs them on Linux x86_64 only, because the hub needs systemd --user.
val hubBinaries = repositoryRoot.dir("integrations/mcp-hub/build/bin/linuxX64")
val hubHolder = hubBinaries.file("holderReleaseExecutable/splice-mcp-holder.kexe")
val hubFront = hubBinaries.file("frontReleaseExecutable/splice-mcp-front.kexe")

tasks.register("stageRelease") {
    val releaseJar = releaseJar
    val peerMod = project(":features-desktop").layout.buildDirectory.file("libs/desktoppeers.jar")
    val bom = bom
    val licenses = licenses
    val distDir = providers.environmentVariable("SPLICE_RELEASE_DIST")
        .map { File(it) }.orElse(distDir.asFile)
    val seatdAssets = providers.environmentVariable("SPLICE_SEATD_ASSETS")
        .orElse(providers.environmentVariable("SPLICE_SEATD_PIPE_ASSETS"))
        .map { File(it) }
    val seatdPin = seatdPinFile
    val launchShim = launchShim
    val installScript = installScript
    val licenseFile = licenseFile
    val thirdPartyNotices = thirdPartyNotices
    val thirdPartyLicenses = thirdPartyLicenses
    val provenance = provenance
    val releaseAssets = releaseAssets
    val platformJarAssets = platformJarAssets
    val platformJars = platformJars
    val hubHolder = hubHolder
    val hubFront = hubFront
    group = "release"
    description =
        "Stages dist/: the published asset set and sha256sums.txt over it (checks/release/stage.sh until PR 6)."
    dependsOn(":features-desktop:desktopPeersJar")
    inputs.file(peerMod).withPropertyName("desktopPeersJar")
    inputs.file(releaseJar).withPropertyName("fatJar")
    inputs.files(platformJars.values).withPropertyName("platformJars")
    inputs.files(bom, licenses, thirdPartyLicenses).withPropertyName("complianceReports")
    inputs.files(licenseFile, thirdPartyNotices, provenance, launchShim, installScript)
        .withPropertyName("publishedRepositoryFiles")
    inputs.files(packageJson, bunLock).withPropertyName("versionAndLockfile")
    dependsOn(
        ":integrations-mcp-hub:linkHolderReleaseExecutableLinuxX64",
        ":integrations-mcp-hub:linkFrontReleaseExecutableLinuxX64",
    )
    inputs.files(hubHolder, hubFront).withPropertyName("mcpHubBinaries")
    inputs.dir(seatdAssets).optional().withPropertyName("seatdArchives")
    inputs.file(seatdPin).withPropertyName("seatdPin")
    inputs.property("releaseTag", releaseTag)
    outputs.dir(distDir)
    val version = releaseVersionValue
    val launcher = stagingLauncher
    val repositoryDir = repositoryRoot.asFile
    doLast {
        // bun.lock records no root version, so the package-lock version cross-check has no successor;
        // what a release needs is a lockfile that agrees with package.json, and --frozen-lockfile
        // refuses any drift.
        // stdout to /dev/null, stderr THROUGH: the script kept bun's own explanation of the drift
        // on the terminal, and the refusal below only says that there was some.
        val install = ProcessBuilder("bun", "install", "--frozen-lockfile")
            .directory(repositoryDir)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.INHERIT)
            .start()
        check(install.waitFor() == 0) {
            "release stage: bun.lock does not agree with package.json (bun install --frozen-lockfile refused)"
        }

        val jar = releaseJar.get().asFile
        check(jar.isFile) { "release stage: expected fat jar missing at $jar" }
        // A release carries every native code-mode host: an install on any of those hosts runs code mode from
        // this jar, and a jar built without them (the default for a developer's own build) cannot.
        val missingNativeHosts = ZipFile(jar).use { zip ->
            IsolatePlatforms.every.filter { platform ->
                val root = "splice/codemode/native/$platform"
                zip.getEntry("$root/host.properties") == null || zip.getEntry("$root/codex-code-mode-host.gz") == null
            }
        }
        check(missingNativeHosts.isEmpty()) {
            "release stage: the fat jar lacks a pinned native code-mode host for ${missingNativeHosts.joinToString()}"
        }
        val graalEntries = ZipFile(jar).use { zip ->
            zip.entries().asSequence().map { it.name }.filter { name ->
                name.startsWith("org/graalvm/") || name.startsWith("com/oracle/truffle/") ||
                    name.startsWith("META-INF/resources/engine/") ||
                    name == "META-INF/services/com.oracle.truffle.api.provider.InternalResourceProvider"
            }.toList()
        }
        check(graalEntries.isEmpty()) {
            "release stage: the fat jar carries legacy GraalJS runtime entries: ${graalEntries.take(5)}"
        }
        listOf(bom, licenses).forEach { report ->
            val file = report.get().asFile
            check(file.isFile) { "release stage: compliance report missing at $file" }
        }
        val javaBin = launcher.get().executablePath.asFile.absolutePath
        // The jar of all four and each platform's cut of it answer `version` alike: a cut that lost an entry the
        // launcher needs, or its manifest, fails here and not on someone's machine.
        val jars = mapOf("splice.jar" to jar) +
            platformJars.map { (platform, file) -> platformJarAssets.getValue(platform) to file.get().asFile }
        jars.forEach { (name, file) ->
            val versionProcess = ProcessBuilder(javaBin, "-jar", file.absolutePath, "version")
                .redirectErrorStream(true)
                .start()
            val jarOutput = versionProcess.inputStream.bufferedReader().use { it.readText() }.trim()
            val jarExit = versionProcess.waitFor()
            check(jarExit == 0) { "release stage: $name's version command exited $jarExit: '$jarOutput'" }
            check(jarOutput == "splice $version") {
                "release stage: package version $version does not match $name's '$jarOutput'"
            }
        }
        // A platform's jar holds its own native code-mode host and no other platform's.
        platformJars.forEach { (platform, file) ->
            val held = ZipFile(file.get().asFile).use { zip ->
                IsolatePlatforms.every.filter { other ->
                    zip.getEntry("splice/codemode/native/$other/host.properties") != null
                }
            }
            check(held == listOf(platform)) {
                val asset = platformJarAssets.getValue(platform)
                val found = held.joinToString().ifEmpty { "no platform" }
                "release stage: $asset holds $found, where it should hold $platform alone"
            }
        }

        val companions = checkNotNull(seatdAssets.orNull) {
            "release stage requires the verified runtime archives in SPLICE_SEATD_ASSETS"
        }.let { dir ->
            val pin = JsonSlurper().parse(seatdPin.asFile) as Map<*, *>
            val platforms = pin["platforms"] as Map<*, *>
            val names = platforms.values.map { (it as Map<*, *>)["asset"] as String }.toSortedSet()
            val files = dir.listFiles().orEmpty().associateBy { it.name }
            check(files.keys == names) {
                "release stage: seatd assets differ from the pin; missing ${names - files.keys}, " +
                    "unexpected ${files.keys - names}"
            }
            names.associateWith(files::getValue)
        }
        val dist = distDir.get()
        dist.deleteRecursively()
        dist.mkdirs()
        val archive = peerMod.get().asFile
        ZipFile(archive).use { zip ->
            check(zip.getEntry("desktoppeers/DesktopPeers.class") != null)
            check(zip.getEntry("META-INF/services/splice.modes.api.Mode") != null)
            check(zip.getEntry("splice-modes/desktoppeers/mode.toml") != null)
            check(zip.getEntry("cowork/main.ts") != null)
            check(zip.getEntry("checks/Checks.class") == null)
        }
        val sources = jars + mapOf(
            "desktoppeers.jar" to archive,
            "splice-launch" to launchShim.asFile,
            "install.sh" to installScript.asFile,
            "splice-mcp-holder" to hubHolder.asFile,
            "splice-mcp-front" to hubFront.asFile,
            "LICENSE" to licenseFile.asFile,
            "THIRD_PARTY_NOTICES.md" to thirdPartyNotices.get().asFile,
            "THIRD_PARTY_LICENSES.txt" to thirdPartyLicenses.get().asFile,
            "PROVENANCE.md" to provenance.asFile,
            "bom.cdx.json" to bom.get().asFile,
            "dependency-licenses.json" to licenses.get().asFile,
        ) + companions
        // `install -m 0755` for the four the operator executes, `install -m 0644` for the rest —
        // set outright rather than inherited from the source or from this process's umask.
        val executable = setOf("splice-launch", "install.sh", "splice-mcp-holder", "splice-mcp-front")
        val stagedAssets = releaseAssets + companions.keys
        check(sources.keys.toList() == stagedAssets) {
            "release stage: the staged sources do not spell the asset list — ${sources.keys} vs $stagedAssets"
        }
        val sums = stagedAssets.joinToString("") { asset ->
            val staged = dist.resolve(asset)
            Files.copy(sources.getValue(asset).toPath(), staged.toPath(), StandardCopyOption.REPLACE_EXISTING)
            Files.setPosixFilePermissions(
                staged.toPath(),
                PosixFilePermissions.fromString(if (asset in executable) "rwxr-xr-x" else "rw-r--r--"),
            )
            // read in pieces: the release jars do not belong in the build's heap whole
            val sha = MessageDigest.getInstance("SHA-256")
            staged.inputStream().use { input ->
                val piece = ByteArray(1 shl 20)
                generateSequence { input.read(piece).takeIf { it >= 0 } }.forEach { sha.update(piece, 0, it) }
            }
            val digest = sha.digest().joinToString("") { byte -> "%02x".format(byte) }
            "$digest  $asset\n"
        }
        dist.resolve("sha256sums.txt").writeText(sums)
        // QUIET, not LIFECYCLE: the rehearsal and the release workflow both run gradle with `-q`,
        // and stage.sh's closing line printed there too.
        logger.quiet("release stage: $dist")
    }
}

// A classpath test cannot catch lost resources or service registrations in the shipped fat JAR: the native
// code-mode host, the SLF4J provider whose absence prints warnings on a user's terminal, and the absence of the
// legacy GraalJS runtime from the production jar.
val codeModePackagedTest = tasks.register<Test>("codeModePackagedTest") {
    dependsOn(tasks.named("shadowJar"))
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    filter {
        includeTestsMatching("PackagedCodeModeTest")
        includeTestsMatching("Slf4jProviderTest")
    }
    val packagedJar = tasks.named<ShadowJar>("shadowJar").flatMap { it.archiveFile }
    inputs.file(packagedJar)
    doFirst {
        val artifact = packagedJar.get().asFile
        val digest = MessageDigest.getInstance("SHA-256").digest(artifact.readBytes())
            .joinToString("") { byte -> "%02x".format(byte) }
        logger.lifecycle("Code-mode packaged jar SHA-256: $digest")
        systemProperty("codeMode.testClasspath", artifact.absolutePath)
        systemProperty("codeMode.packagedJar", artifact.absolutePath)
    }
}

// The legacy GraalJS worker remains the reference implementation for qualification. Its full suite runs against the
// non-shipping reference jar assembled from :integrations-codemode's GraalJS runtime classpath.
val codeModeReferenceTest = tasks.register<Test>("codeModeReferenceTest") {
    dependsOn(":integrations-codemode:shadowJar")
    testClassesDirs = sourceSets.test.get().output.classesDirs + codeModeRuntimeTests
    classpath = sourceSets.test.get().runtimeClasspath + codeModeRuntimeTests
    filter {
        includeTestsMatching("CodeModeRuntimeTest")
        includeTestsMatching("CodeModeSharedHostTest")
        includeTestsMatching("CodeModeWorkerBootTest")
        includeTestsMatching("CodeModeBridgeRuntimeTest")
    }
    val referenceJar = project(":integrations-codemode").layout.buildDirectory
        .file("reference-worker/codemode-reference-worker.jar")
    inputs.file(referenceJar)
    doFirst {
        systemProperty("codeMode.testClasspath", referenceJar.get().asFile.absolutePath)
    }
}
tasks.named("check") { dependsOn(codeModePackagedTest, codeModeReferenceTest) }

tasks.withType<ShadowJar>().configureEach {
    // Never stored in Gradle's build cache. The jar is some 200 MB and a new one for every change to any module, and it
    // is put together again from the cached classes in seconds; stored, it was most of what the cache held on disk.
    outputs.doNotCacheIf("the fat jar is rebuilt from cached classes faster than it is worth keeping") { true }
    // The SLF4J provider and any other merged service registrations must survive the single-JAR build.
    mergeServiceFiles()
    filesMatching(listOf("META-INF/services/**", "META-INF/*.kotlin_module")) {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
    archiveFileName.set("app-all.jar")
    val licenseBytes = licenseFile.asFile
    dependsOn(verifyReleaseCompliance)
    // Copy order cannot select a dependency's license: discard every input at this path,
    // then emit splice's authoritative bytes once, after Shadow has processed the inputs.
    exclude("META-INF/LICENSE")
    transform<IncludeResourceTransformer> {
        file.set(licenseFile)
        resource.set("META-INF/LICENSE")
    }
    // Dependency notices may share this path. The generated sidecar also retains each full text.
    filesMatching("META-INF/NOTICE") { duplicatesStrategy = DuplicatesStrategy.INCLUDE }
    append("META-INF/NOTICE")
    // Each mode names its folder in this index (splice.mode), so the catalog finds a mode whose handler does not load.
    filesMatching("splice-modes/index") { duplicatesStrategy = DuplicatesStrategy.INCLUDE }
    append("splice-modes/index")
    doLast {
        ZipFile(archiveFile.get().asFile).use { archive ->
            val entries = archive.entries().asSequence().filter { it.name == "META-INF/LICENSE" }.toList()
            check(entries.size == 1) { "splice jar must carry exactly one META-INF/LICENSE" }
            val packaged = archive.getInputStream(entries.single()).use { it.readBytes() }
            check(packaged.contentEquals(licenseBytes.readBytes())) {
                "splice LICENSE differs from META-INF/LICENSE in the built jar"
            }
        }
    }
    from(thirdPartyNotices) { into("META-INF") }
    from(thirdPartyLicenses) { into("META-INF") }
    from(provenance) { into("META-INF") }
    from(bom) { into("META-INF") }
    from(licenses) { into("META-INF") }
}
