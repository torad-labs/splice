plugins {
    id("splice.kotlin-common")
    id("splice.module-law")
}

dependencies {
    api(project(":core"))
    api(project(":integrations-upstream"))
    implementation(project(":integrations-http"))
    implementation(project(":integrations-storage"))
    api(libs.ktor.server.core)
    implementation(libs.kotlinx.serialization.json)
}
