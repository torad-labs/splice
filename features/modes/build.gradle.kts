plugins {
    id("splice.kotlin-common")
    id("splice.module-law")
}

dependencies {
    api(project(":core"))
    api(project(":modes-api"))
    api(project(":integrations-storage"))
    implementation(project(":integrations-http"))
    api(project(":integrations-topology"))
    implementation(project(":integrations-upstream"))
    implementation(project(":integrations-claude-code"))
    implementation(project(":integrations-mcp"))
    api(project(":features-harness"))
    api(project(":features-launch"))
    api(project(":features-mods"))
    api(project(":features-server"))
    testImplementation(testFixtures(project(":core")))
    testImplementation(testFixtures(project(":features-harness")))
    testImplementation(testFixtures(project(":features-turns")))
    testImplementation(project(":integrations-dialects-anthropic"))
    testImplementation(libs.ktor.client.cio)
    testImplementation(libs.ktor.server.netty)
    implementation(libs.commons.compress)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    api(libs.ktor.server.core)
}
