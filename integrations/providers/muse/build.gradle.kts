plugins {
    id("splice.kotlin-common")
    id("splice.module-law")
}

dependencies {
    implementation(project(":core"))
    implementation(project(":integrations-storage"))
    implementation(project(":integrations-upstream"))
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(testFixtures(project(":integrations-upstream")))
}
