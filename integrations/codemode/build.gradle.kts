import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import splice.release.IsolatePlatforms

plugins {
    id("splice.kotlin-common")
    id("splice.module-law")
    `java-test-fixtures`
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

// The JVM qualification client and worker are fixtures, never a dependency of the native gateway.
kotlin.target.compilations.named("testFixtures") {
    associateWith(kotlin.target.compilations.getByName("main"))
}
kotlin.target.compilations.named("test") {
    associateWith(kotlin.target.compilations.getByName("testFixtures"))
}

val referenceEngine = configurations.create("referenceEngine") {
    isCanBeResolved = false
    isCanBeConsumed = false
}
configurations.testFixturesImplementation { extendsFrom(referenceEngine) }
configurations.testImplementation { extendsFrom(referenceEngine) }

dependencies {
    implementation(project(":core"))
    implementation(project(":integrations-storage"))
    implementation(project(":integrations-observability"))
    // NativeCodeModeRuntime implements the upstream-owned CodeModeRuntime port, so the port is API.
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
    // Qualification runs locally; -Psplice.allPlatforms controls only the native hosts.
    referenceEngine(libs.graaljs.polyglot)
    val hostPlatform = IsolatePlatforms.host(
        os = providers.systemProperty("os.name").get(),
        arch = providers.systemProperty("os.arch").get(),
    )
    referenceEngine("org.graalvm.js:js-isolate-$hostPlatform-community:${libs.versions.graaljs.get()}")
    referenceEngine(libs.graaljs.community)
    // Statement boundaries and binding scopes come from the exact parser used by the worker.
    referenceEngine("org.graalvm.js:js-language:${libs.versions.graaljs.get()}")
    testImplementation(libs.kotlinx.coroutines.test)
    testFixturesImplementation(project(":integrations-storage"))
    testFixturesImplementation(libs.kotlinx.coroutines.core)
    testFixturesImplementation(platform(libs.junit.bom))
    testFixturesImplementation(libs.junit.jupiter)
}

// The stamp is Java deliberately: it is compiled AFTER the Kotlin bytes it identifies, avoiding a
// self-referential fingerprint. Kotlin sees the checked-in Java bridge's stable method signatures.
// Keep the generated source off its Kotlin inputs. It protects the reference worker's archive.
val referenceStampSources = layout.buildDirectory.dir("generated/sources/ReferenceArchiveFingerprint")
val referenceStamp = tasks.register<splice.release.WorkerArtifactIdentity>("generateReferenceArchiveFingerprint") {
    classes.set(tasks.named<KotlinCompile>("compileTestFixturesKotlin").flatMap { it.destinationDirectory })
    className.set("ReferenceArchiveFingerprint")
    source.set(referenceStampSources.map { it.file("splice/codemode/ReferenceArchiveFingerprint.java") })
}
tasks.named<JavaCompile>("compileTestFixturesJava") {
    dependsOn(referenceStamp)
    source(referenceStampSources)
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
