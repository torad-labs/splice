plugins {
    id("splice.kotlin-common")
    id("splice.module-law")
    `java-test-fixtures`
}

dependencies {
    api(project(":core"))
    api(project(":integrations-claude-code"))
    api(project(":integrations-http"))
    api(libs.kotlinx.serialization.json)
    api(libs.kotlinx.coroutines.core)
    testImplementation(libs.ktor.server.test.host) {
        exclude(group = "io.ktor", module = "ktor-client-apache5")
    }
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.withType<Test>().configureEach {
    val contractFile = rootProject.file("integrations/mcp-hub/contract/mcp-hub-contract.json")
    inputs.file(contractFile)
    environment("SPLICE_MCP_HUB_CONTRACT", contractFile.absolutePath)
}
