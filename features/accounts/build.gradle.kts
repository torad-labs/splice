plugins {
    id("splice.kotlin-common")
    id("splice.module-law")
}

dependencies {
    api(project(":core"))
    implementation(project(":integrations-storage"))
    implementation(project(":integrations-http"))
    // `splice accounts` and the launch check read live availability from the running daemon.
    implementation(project(":integrations-daemon-client"))
    api(libs.ktor.server.core)
    implementation(libs.kotlinx.serialization.json)
    testImplementation(libs.kotlinx.coroutines.core)
    // V4-423: SwitchRoute takes an ApplicationCall, so the refusal is proven through the route itself.
    testImplementation(libs.ktor.server.test.host) {
        exclude(group = "io.ktor", module = "ktor-client-apache5")
    }
}
