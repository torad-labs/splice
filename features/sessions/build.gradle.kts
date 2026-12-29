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
    testFixturesImplementation(project(":integrations-storage"))
    testFixturesImplementation(libs.kotlinx.serialization.json)
    api(project(":core"))
    implementation(project(":integrations-daemon-client"))
    implementation(project(":integrations-mcp"))
    implementation(project(":integrations-storage"))
    implementation(project(":integrations-upstream"))
    implementation(project(":features-launch"))
    // `splice launch` and `splice session` name the providers with quota left.
    implementation(project(":features-accounts"))
    implementation(project(":features-share"))
    api(project(":integrations-http"))
    // `splice sessions` reads splice.toml's head ports to name each session's head; never materializes it.
    implementation(project(":integrations-topology"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.jackson.core)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.ktor.client.core)
    api(libs.ktor.server.core)
    testImplementation(testFixtures(project(":core")))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.server.test.host) {
        exclude(group = "io.ktor", module = "ktor-client-apache5")
    }
}

// Leave space for the control socket under Codex home on macOS, whose /tmp is a link the peer journal refuses.
tasks.test {
    if (providers.systemProperty("os.name").get().startsWith("Mac")) systemProperty("java.io.tmpdir", "/private/tmp")
}
