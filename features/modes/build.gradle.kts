plugins {
    id("splice.kotlin-common")
    id("splice.module-law")
}

dependencies {
    api(project(":core"))
    api(project(":modes-api"))
    api(project(":integrations-storage"))
    api(project(":integrations-http"))
    api(project(":integrations-topology"))
    api(project(":integrations-upstream"))
    implementation(project(":integrations-claude-code"))
    implementation(project(":integrations-mcp"))
    api(project(":features-desktop"))
    api(project(":features-harness"))
    api(project(":features-launch"))
    api(project(":features-mods"))
    api(project(":features-server"))
    testImplementation(testFixtures(project(":core")))
    implementation(libs.commons.compress)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    api(libs.ktor.server.core)
}
