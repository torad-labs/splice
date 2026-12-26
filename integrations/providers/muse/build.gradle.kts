plugins {
    id("splice.kotlin-common")
    id("splice.module-law")
}

dependencies {
    implementation(project(":core"))
    implementation(project(":integrations-storage"))
    implementation(project(":integrations-upstream"))
    implementation(project(":integrations-oauth"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(testFixtures(project(":integrations-upstream")))
    testImplementation(libs.ktor.client.mock)
    testImplementation(testFixtures(project(":integrations-oauth")))
}
