// Filesystem and concurrency runtime split out of :core (config/state files, locks, JSONL and secure writes).
plugins {
    id("splice.kotlin-common")
    id("splice.module-law")
}

dependencies {
    api(project(":core"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(testFixtures(project(":core")))
}

// The installer and the explanatory link read the same pin the release tool reads.
tasks.processResources {
    from(rootProject.layout.projectDirectory.file("tools/release/seatd.json"))
}
