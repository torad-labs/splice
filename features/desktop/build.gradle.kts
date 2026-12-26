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

// Compile and exercise the standalone Project mail archive in CI, never on the daemon's classpath.
kotlin.sourceSets.named("test") {
    kotlin.srcDir("mods/desktoppeers/src")
    kotlin.srcDir("mods/desktoppeers/test")
}
