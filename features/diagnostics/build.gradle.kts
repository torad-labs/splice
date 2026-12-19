plugins {
    id("splice.kotlin-common")
    id("splice.law-suite")
    id("splice.module-law")
}

dependencies {
    api(project(":core"))
    implementation(project(":integrations-storage"))
    api(project(":integrations-http"))
    api(libs.ktor.server.core)
    // `splice wire` reads the head through the daemon client (WireFetch names its ControlReply) and the
    // head's port from splice.toml.
    api(project(":integrations-daemon-client"))
    implementation(project(":integrations-topology"))
    // `splice doctor` reads every surface it diagnoses. API: its public surface names accounts'
    // HeadAccountPoolView (the pool read status renders) and upstream's LocalHttp (the local-runtime
    // transport app hands in).
    api(project(":features-accounts"))
    api(project(":integrations-upstream"))
    // The Claude head's wrap state, and the launch shim install wrote.
    implementation(project(":integrations-claude-code"))
    implementation(project(":features-launch"))
    implementation(libs.kotlinx.serialization.json)
    // TestPorts: a port a test must know before anything binds it, reserved below the ephemeral range.
    testImplementation(testFixtures(project(":core")))
}

// THE LAW HERE (StateDirAgreementTest) reads three trees outside this module as text: the shipped dist, tools and .dev. The
// build computes the files in them once, by git's own rule (tracked, or untracked and not ignored), fingerprints exactly that
// list, and hands it to the test, which reads nothing else. The three files it pins by path all sit inside those roots.
splice.lawsuite.ReadSet.declare(project, tasks.named<Test>("lawTest"), listOf("app/src/main/dist", "tools", ".dev"))
