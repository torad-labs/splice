plugins {
    id("splice.kotlin-common")
    id("splice.module-law")
    `java-test-fixtures`
}

// Fixtures exercise this module's internals without publishing those types to application code.
kotlin.target.compilations.named("testFixtures") {
    associateWith(kotlin.target.compilations.getByName("main"))
}

dependencies {
    api(project(":core"))
    implementation(project(":modes-api"))
    api(project(":integrations-storage"))
    api(project(":integrations-http"))
    implementation(project(":integrations-topology"))
    implementation(project(":integrations-upstream"))
    implementation(project(":integrations-claude-code"))
    implementation(project(":integrations-daemon-client"))
    implementation(project(":integrations-mcp"))
    implementation(project(":integrations-providers-antigravity"))
    api(project(":features-accounts"))
    api(project(":features-diagnostics"))
    api(project(":features-launch"))
    implementation(project(":features-lifecycle"))
    api(project(":features-models"))
    api(project(":features-mods"))
    api(project(":features-server"))
    api(project(":features-sessions"))
    api(project(":features-share"))
    api(project(":features-turns"))
    api(project(":features-usage"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.ktor.client.core)
    api(libs.ktor.server.core)
}

// Publish the opt-in mod separately. No service registration or mod classes on the daemon's classpath.
val desktopPeers = sourceSets.create("desktopPeers") {
    resources.srcDir("mods/desktoppeers/resources")
}
kotlin.sourceSets.named("desktopPeers") { kotlin.srcDir("mods/desktoppeers/src") }
kotlin.target.compilations.named("desktopPeers") {
    associateWith(kotlin.target.compilations.getByName("main"))
}
tasks.register<Jar>("desktopPeersJar") {
    archiveFileName.set("desktoppeers.jar")
    from(desktopPeers.output)
    // Carried, never run by the daemon: whoever holds the pinned key unpacks and starts it (tools/cowork/README.md).
    from(rootProject.layout.projectDirectory.dir("tools/cowork")) {
        include("*.js", "main.ts", "seat.ts", "key-hold.ts", "link.sh", "keyboard-lender@torad.ai/*")
        into("cowork")
    }
}
tasks.processTestResources {
    from(rootProject.layout.projectDirectory.dir("tools/cowork")) {
        include("phone.test.ts", "seat.test.ts", "test/desktop.js")
        into("cowork")
    }
}
val desktopPeersJar = tasks.named<Jar>("desktopPeersJar")
tasks.named<Test>("test") {
    val archive = desktopPeersJar.flatMap { it.archiveFile }
    inputs.file(archive).withPropertyName("desktopPeersJar")
    inputs.file("mods/desktoppeers/build.sh").withPropertyName("desktopPeersBuild")
    jvmArgumentProviders.add { listOf("-Dsplice.desktopPeersJar=" + archive.get().asFile) }
}

// Test the same sources without exposing the archive's service descriptor to other Desktop tests.
kotlin.sourceSets.named("test") {
    kotlin.srcDir("mods/desktoppeers/src")
    kotlin.srcDir("mods/desktoppeers/test")
}
