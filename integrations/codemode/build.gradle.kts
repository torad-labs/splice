import com.github.jengelman.gradle.plugins.shadow.tasks.ShadowJar
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import splice.release.IsolatePlatforms

plugins {
    id("splice.kotlin-common")
    id("splice.module-law")
    `java-test-fixtures`
    alias(libs.plugins.shadow)
}

val nativeHostResources = tasks.register<splice.release.NativeCodeModeHost>("stageNativeCodeModeHost") {
    artifacts.set(layout.projectDirectory.dir("native"))
    platforms.set(
        IsolatePlatforms.shipped(
            allPlatforms = providers.gradleProperty("splice.allPlatforms").orNull?.toBooleanStrictOrNull(),
            hosted = providers.environmentVariable("CI").isPresent,
            os = providers.systemProperty("os.name").get(),
            arch = providers.systemProperty("os.arch").get(),
        ),
    )
    destination.set(layout.buildDirectory.dir("generated/resources/native-code-mode-host"))
}
sourceSets.main { resources.srcDir(nativeHostResources.flatMap { it.destination }) }

dependencies {
    implementation(project(":core"))
    implementation(project(":integrations-storage"))
    implementation(project(":integrations-observability"))
    // JvmCodeModeRuntime implements the upstream-owned CodeModeRuntime port, so the port is API.
    api(project(":integrations-upstream"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    // The official host serves one HTTP/2 connection over stdio. Protobuf presence preserves
    // omitted inputs separately from explicit null; the older framed transport cannot.
    implementation(libs.grpc.netty.shaded)
    implementation(libs.protobuf.java)
    // grpc-api 1.85.1 pins a guava with an open advisory; splice.kotlin-common floors it for every module.
    implementation(libs.opentelemetry.api)
    api(libs.opentelemetry.sdk.trace)
    // The legacy GraalJS worker is the reference implementation for tests and parity qualification; production
    // (:app) excludes these GraalJS artifacts from its runtime classpath and ships only the pinned native host.
    implementation(libs.graaljs.polyglot)
    // The legacy worker runs on the machine building it, so only that platform's isolate library is needed. The
    // release jar never carries GraalJS at all; -Psplice.allPlatforms controls only the native hosts (NativeCodeModeHost).
    val hostPlatform = IsolatePlatforms.host(
        os = providers.systemProperty("os.name").get(),
        arch = providers.systemProperty("os.arch").get(),
    )
    runtimeOnly("org.graalvm.js:js-isolate-$hostPlatform-community:${libs.versions.graaljs.get()}")
    implementation(libs.graaljs.community)
    // Statement boundaries and binding scopes come from the exact parser used by the worker.
    implementation("org.graalvm.js:js-language:${libs.versions.graaljs.get()}")
    testImplementation(libs.kotlinx.coroutines.test)
    testFixturesImplementation(libs.kotlinx.coroutines.core)
    testFixturesImplementation(platform(libs.junit.bom))
    testFixturesImplementation(libs.junit.jupiter)
}

// The stamp is Java deliberately: it is compiled AFTER the Kotlin bytes it identifies, avoiding a
// self-referential fingerprint. Kotlin sees the checked-in Java bridge's stable method signatures.
val identitySources = layout.buildDirectory.dir("generated/sources/worker-identity")
val workerIdentity = tasks.register<splice.release.WorkerArtifactIdentity>("generateWorkerArtifactIdentity") {
    classes.set(tasks.named<KotlinCompile>("compileKotlin").flatMap { it.destinationDirectory })
    source.set(identitySources.map { it.file("splice/codemode/WorkerArchiveFingerprint.java") })
}
// Only compileJava reads the generated stamp. As a main source directory it was also compileKotlin's input, absent on
// that task's first run and present on the next, so the Gradle call after any fresh build recompiled this module and
// :app above it (about 70 s of every macOS CI run until Dec 17, 2026). Kotlin needs only the checked-in bridge.
tasks.named<JavaCompile>("compileJava") {
    dependsOn(workerIdentity)
    source(identitySources)
}

// The worker is a child JVM started from a classpath string; the tests hand it this module's own
// runtime classpath. :app's codeModePackagedTest hands the same property the shipped fat jar.
tasks.test {
    jvmArgumentProviders.add(
        splice.testing.MachineLocalProperties(
            provider {
                mapOf("codeMode.testClasspath" to sourceSets.test.get().runtimeClasspath.asPath)
            },
        ),
    )
}

// THE PARITY CLIENT. tools/codemode-parity runs these wrappers as the client it races against the reference client, and
// every call they make runs this module's classes. They are neither production code nor tests, so they live in a source
// set of their own, compiled against main with its internal declarations visible and never run by a Test task. The tool
// compiles the same files against the fat jar with -Xfriend-paths; `check` compiles them here, so a change to a class
// they call fails the module's own check and not the next parity run.
val parityClient = sourceSets.create("parityClient")
// Association is what test has with main: main's classes and compile classpath, and its internal declarations.
kotlin.target.compilations.named("parityClient") {
    associateWith(kotlin.target.compilations.getByName("main"))
}
tasks.named("check") { dependsOn(parityClient.classesTaskName) }
// detekt reads the source sets splice.kotlin-common lists for every module. This one is this module's alone.
detekt { source.from("src/parityClient/kotlin") }

// The compiled runtime suite, for :app's codeModePackagedTest to rerun with the shipped fat jar as the
// worker classpath: a language, global or service registration that shading adds or loses shows only
// there. Before LAYOUT-01 the suite lived in :app and that task ran it directly.
val packagedRuntimeTests: Configuration = configurations.create("packagedRuntimeTests") {
    isCanBeConsumed = true
    isCanBeResolved = false
}
artifacts {
    add(packagedRuntimeTests.name, tasks.named<KotlinCompile>("compileTestKotlin").flatMap { it.destinationDirectory })
}

// The legacy GraalJS worker archive used only by qualification tests; never staged into a release.
tasks.named<ShadowJar>("shadowJar") {
    archiveFileName.set("codemode-reference-worker.jar")
    destinationDirectory.set(layout.buildDirectory.dir("reference-worker"))
    mergeServiceFiles()
    filesMatching(listOf("META-INF/services/**", "META-INF/*.kotlin_module")) {
        duplicatesStrategy = DuplicatesStrategy.INCLUDE
    }
    // The reference worker executes JavaScript, not the native host; leave the pinned host payload to :app.
    exclude("splice/codemode/native/**")
    exclude("META-INF/licenses/codex-code-mode-host/**")
    // Graal's community selectors are POM-only; keep their transitive runtime JARs, not ZIP inputs.
    dependencies {
        exclude(dependency("org.graalvm.js:js-community:.*"))
        exclude(dependency("org.graalvm.js:js:.*"))
        exclude(dependency("org.graalvm.polyglot:js-community:.*"))
    }
}
