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
    testFixturesImplementation(platform(libs.junit.bom))
    testFixturesImplementation(libs.junit.jupiter)
    testFixturesImplementation(project(":integrations-storage"))
    testFixturesImplementation(libs.kotlinx.serialization.json)
    testFixturesImplementation(libs.kotlinx.coroutines.core)
    testFixturesImplementation(libs.ktor.server.test.host) {
        exclude(group = "io.ktor", module = "ktor-client-apache5")
    }
    api(project(":core"))
    implementation(project(":integrations-storage"))
    api(project(":integrations-observability"))
    api(project(":integrations-http"))
    api(project(":features-accounts"))
    api(project(":features-turns"))
    implementation(project(":integrations-daemon-client"))
    // the quota poller's loop ticks on the runtime's Ticker seam (QuotaPoller's public constructor names it).
    api(project(":integrations-upstream"))
    api(libs.ktor.client.core)
    testImplementation(testFixtures(project(":core")))
    testImplementation(libs.ktor.client.java)
    // `splice perf` lists splice.toml's heads, read-only, never materialized.
    implementation(project(":integrations-topology"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.jackson.core)
    implementation(libs.opentelemetry.sdk.trace)
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.server.test.host) {
        exclude(group = "io.ktor", module = "ktor-client-apache5")
    }
}
