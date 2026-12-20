plugins {
    id("splice.kotlin-common")
    id("splice.module-law")
}

dependencies {
    api(project(":core"))
    // AddModelsVerb takes the prompt toolkit's two prompts; app builds them on its own terminal.
    api(project(":integrations-terminal"))
    api(project(":integrations-http"))
    api(libs.ktor.server.core)
    // `splice add`: the topology loader, the stored-credential reader, the control port, and the
    // credential presence setup, status and doctor also read.
    implementation(project(":integrations-storage"))
    implementation(project(":integrations-topology"))
    implementation(project(":integrations-oauth"))
    implementation(project(":integrations-daemon-client"))
    implementation(project(":features-accounts"))
    implementation(libs.kotlinx.serialization.json)
    // Credential shapes are provider-owned and discovered by ServiceLoader (StoredCredential); the
    // verb's tests run the real chatgpt/grok/kimi/muse readers on the test classpath.
    testImplementation(project(":integrations-providers-codex"))
    testImplementation(project(":integrations-providers-grok"))
    testImplementation(project(":integrations-providers-kimi"))
    testImplementation(project(":integrations-providers-muse"))
}
