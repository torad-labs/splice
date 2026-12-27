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
    implementation(project(":integrations-claude-code"))
    implementation(project(":integrations-storage"))
    implementation(project(":integrations-topology"))
    implementation(project(":integrations-upstream"))
    api(project(":integrations-http"))
    api(libs.kotlinx.serialization.json)
    api(libs.kotlinx.coroutines.core)
    testImplementation(libs.ktor.server.test.host) {
        exclude(group = "io.ktor", module = "ktor-client-apache5")
    }
    testImplementation(libs.kotlinx.coroutines.test)
    testFixturesImplementation(project(":integrations-storage"))
}

tasks.withType<Test>().configureEach {
    val contractFile = rootProject.file("integrations/mcp-hub/contract/mcp-hub-contract.json")
    // Compared by its bytes: the default compares the absolute path too, and no other checkout's result would serve.
    inputs.file(contractFile).withPathSensitivity(PathSensitivity.NONE)
    environment("SPLICE_MCP_HUB_CONTRACT", contractFile.absolutePath)
}
