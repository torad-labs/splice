plugins {
    id("splice.kotlin-common")
    id("splice.module-law")
}

dependencies {
    api(project(":core"))
    api(project(":integrations-terminal"))
    implementation(project(":integrations-storage"))
    api(project(":integrations-claude-code"))
    api(project(":integrations-http"))
    api(libs.ktor.server.core)
    // `splice install` reads splice.toml's heads for the wrappers it links; nothing public names it.
    implementation(project(":integrations-topology"))
    // `splice plugin` leaves the exit codes every control-plane verb leaves.
    implementation(project(":integrations-daemon-client"))
    implementation(libs.kotlinx.serialization.json)
    testImplementation(testFixtures(project(":core")))
    testImplementation(libs.ktor.server.netty)
    testImplementation(libs.ktor.client.cio)
    testImplementation(libs.kotlinx.coroutines.test)
}
