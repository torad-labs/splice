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

dependencies {
    // The harness consumes production modules but nothing depends on it; adding them from the list keeps the
    // gate's dependency graph from treating a harness as a dependent.
    probeFriendProjects.forEach { compileOnly(project(it)) }
    compileOnly(libs.kotlinx.coroutines.core)
    compileOnly(libs.kotlinx.serialization.json)
    compileOnly(libs.ktor.client.core)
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
