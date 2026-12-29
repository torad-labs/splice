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
    api(project(":integrations-storage"))
    implementation(project(":integrations-http"))
    implementation(project(":integrations-topology"))
    api(project(":integrations-upstream"))
    implementation(project(":integrations-claude-code"))
    implementation(project(":integrations-oauth"))
    api(project(":features-accounts"))
    api(project(":features-launch"))
    api(project(":features-models"))
    api(project(":features-onboarding"))
    api(project(":features-turns"))
    api(project(":features-usage"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.ktor.client.core)
    api(libs.ktor.server.core)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.ktor.server.test.host) {
        exclude(group = "io.ktor", module = "ktor-client-apache5")
    }
}
