plugins {
    id("splice.kotlin-common")
    id("splice.module-law")
    `java-test-fixtures`
}

dependencies {
    // API, not implementation: the public surface names these modules' types — core's RefreshAttempt
    // and AuthKind, upstream's Waiter, each provider's token shape, and ktor's HttpClient.
    api(project(":core"))
    implementation(project(":integrations-storage"))
    api(project(":integrations-upstream"))
    api(libs.ktor.client.core)
    implementation(project(":integrations-http"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    testFixturesImplementation(testFixtures(project(":core")))
    testFixturesImplementation(project(":integrations-storage"))
    testImplementation(libs.kotlinx.coroutines.test)
    // TestPorts: a port a test must know before anything binds it, reserved below the ephemeral range.
    testImplementation(testFixtures(project(":core")))
    testImplementation(libs.ktor.client.cio)
    testImplementation(libs.ktor.client.mock)
}
