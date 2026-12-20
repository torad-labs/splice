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
    implementation(libs.sqlite.jdbc)
    testImplementation(testFixtures(project(":integrations-dialects-openai-responses")))
    implementation(libs.ktor.client.core)
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(libs.ktor.client.cio)
    testImplementation(libs.ktor.client.mock)
    testImplementation(testFixtures(project(":integrations-oauth")))
    testImplementation(libs.kotlinx.coroutines.test)
}

// The journal's streaming test loads a journal larger than a child JVM's whole heap; the child runs
// from this module's own test runtime classpath, as :integrations-codemode's worker tests do.
tasks.test {
    jvmArgumentProviders.add(
        splice.testing.MachineLocalProperties(
            provider {
                mapOf("codex.testClasspath" to sourceSets.test.get().runtimeClasspath.asPath)
            },
        ),
    )
}
