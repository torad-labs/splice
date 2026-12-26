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
    testFixturesImplementation(libs.kotlinx.coroutines.core)
    testFixturesImplementation(libs.kotlinx.serialization.json)
    api(project(":core"))
    api(project(":integrations-storage"))
    implementation(project(":integrations-http"))
    // `splice mod` is a call on the daemon's control plane.
    implementation(project(":integrations-daemon-client"))
    implementation(project(":integrations-topology"))
    api(project(":integrations-upstream"))
    implementation(project(":integrations-claude-code"))
    implementation(project(":integrations-oauth"))
    api(project(":features-launch"))
    api(project(":features-sessions"))
    api(project(":features-turns"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.commons.compress)
    implementation(libs.ktor.client.core)
    implementation(libs.ktor.server.core)
}
