import org.gradle.api.tasks.bundling.Jar
import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("splice.kotlin-common")
    id("splice.module-law")
}

// The probe runner is a separate executable jar laid beside the candidate fat jar. It reaches internal
// bridge and app seams through friend paths, never through production packaging.
val probeFriendProjects = listOf(
    ":app",
    ":core",
    ":integrations-storage",
    ":integrations-upstream",
    ":integrations-codemode",
    ":integrations-codemode-bridge",
    ":integrations-observability",
    ":integrations-providers-codex",
    ":integrations-dialects-openai-responses",
    ":integrations-http",
    ":integrations-daemon-client",
    ":features-turns",
    ":features-diagnostics",
    ":features-configuration",
    ":features-models",
    ":features-usage",
)
// The probe harness consumes production modules but nothing depends on it; its compile classpath is
// assembled from this list so the gate's dependency graph does not treat a harness as a dependent.
val probeCompileOnly = listOf(
    ":app",
    ":core",
    ":integrations-storage",
    ":integrations-upstream",
    ":integrations-codemode",
    ":integrations-codemode-bridge",
    ":integrations-observability",
    ":integrations-providers-codex",
    ":integrations-dialects-openai-responses",
    ":integrations-http",
    ":integrations-daemon-client",
    ":features-turns",
    ":features-diagnostics",
    ":features-configuration",
    ":features-models",
    ":features-usage",
)

dependencies {
    probeCompileOnly.forEach { compileOnly(project(it)) }
    compileOnly(libs.kotlinx.coroutines.core)
    compileOnly(libs.kotlinx.serialization.json)
    compileOnly(libs.ktor.client.core)
    compileOnly(libs.ktor.client.java)
    compileOnly(libs.sqlite.jdbc)
}

tasks.named<KotlinCompile>("compileKotlin") {
    dependsOn(probeFriendProjects.map { "$it:jar" })
}

gradle.projectsEvaluated {
    val friendJars = probeFriendProjects.map { path ->
        project(path).tasks.named<Jar>("jar").get().archiveFile.get().asFile.absolutePath
    }
    tasks.named<KotlinCompile>("compileKotlin").configure {
        compilerOptions.freeCompilerArgs.add("-Xfriend-paths=" + friendJars.joinToString(","))
    }
}

tasks.jar {
    archiveFileName.set("codemode-probes.jar")
}
