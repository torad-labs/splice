plugins {
    id("splice.kotlin-common")
    id("splice.module-law")
}

dependencies {
    // API, not implementation: the public surface names core's Topology, EnvReader and TerminalOutput.
    api(project(":core"))
    testImplementation(testFixtures(project(":core")))
    // the command package answers in JSON objects: every control-plane verb reads the daemon's reply as one.
    api(libs.kotlinx.serialization.json)
    implementation(project(":integrations-storage"))
    // DaemonSettings resolves the control port from splice.toml the way the daemon does.
    implementation(project(":integrations-topology"))
}
