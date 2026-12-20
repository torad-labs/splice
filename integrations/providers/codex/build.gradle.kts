plugins {
    id("splice.kotlin-common")
    id("splice.module-law")
}

dependencies {
    implementation(project(":core"))
    implementation(project(":integrations-storage"))
    implementation(project(":integrations-upstream"))
    implementation(project(":integrations-oauth"))
    implementation(project(":integrations-dialects-openai-responses"))
    implementation(project(":integrations-providers-openai-structured-output"))
    implementation(project(":integrations-codemode-bridge"))
    testImplementation(testFixtures(project(":integrations-dialects-openai-responses")))
    implementation(libs.ktor.client.core)
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.ktor.client.cio)
    testImplementation(libs.ktor.client.mock)
    testImplementation(testFixtures(project(":integrations-oauth")))
    testImplementation(libs.kotlinx.coroutines.test)
}
