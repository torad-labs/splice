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
    testFixturesImplementation(project(":integrations-claude-code"))
    testFixturesImplementation(project(":features-desktop"))
    testFixturesImplementation(project(":features-sessions"))
    testFixturesImplementation(testFixtures(project(":features-desktop")))
    testFixturesImplementation(project(":integrations-daemon-client"))
    testFixturesImplementation(project(":integrations-mcp"))
    testFixturesImplementation(project(":integrations-oauth"))
    api(project(":core"))
    api(project(":features-auth"))
    api(project(":features-lifecycle"))
    api(project(":features-onboarding"))
    implementation(project(":integrations-oauth"))
    implementation(project(":modes-api"))
    implementation(project(":integrations-claude-code"))
    api(project(":integrations-storage"))
    implementation(project(":integrations-daemon-client"))
    implementation(project(":integrations-http"))
    implementation(project(":integrations-mcp"))
    implementation(project(":integrations-providers-antigravity"))
    implementation(project(":integrations-terminal"))
    implementation(project(":integrations-topology"))
    implementation(project(":integrations-upstream"))
    implementation(project(":features-accounts"))
    implementation(project(":features-desktop"))
    implementation(project(":features-diagnostics"))
    implementation(project(":features-launch"))
    implementation(project(":features-sessions"))
    implementation(project(":features-share"))
    implementation(project(":features-usage"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.kotlinx.coroutines.core)
    testImplementation(testFixtures(project(":core")))
    testImplementation(testFixtures(project(":features-auth")))
    testImplementation(testFixtures(project(":features-desktop")))
    testImplementation(testFixtures(project(":features-lifecycle")))
    testImplementation(testFixtures(project(":features-usage")))
    testImplementation(testFixtures(project(":integrations-mcp")))
    testImplementation(testFixtures(project(":integrations-oauth")))
    testImplementation(project(":integrations-providers-codex"))
    // Setup lists the modes the build carries.
    testRuntimeOnly(project(":modes-ccdsession"))
    testRuntimeOnly(project(":modes-tableapp"))
    testRuntimeOnly(project(":modes-visual"))
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.test {
    // Leave space for the control socket under Codex home on macOS, whose /tmp is a link the peer journal refuses.
    if (providers.systemProperty("os.name").get().startsWith("Mac")) systemProperty("java.io.tmpdir", "/private/tmp")
}
