plugins {
    id("splice.kotlin-common")
    id("splice.law-suite")
    id("splice.module-law")
    `java-test-fixtures`
}

dependencies {
    // API: the upgrade, restart and cold-start verbs' public surface names core's TerminalOutput,
    // EnvReader and RunningJar.
    api(project(":core"))
    api(libs.ktor.server.core)
    // The upgrade verb asks the local daemon for its in-flight turns and version, and resolves the
    // control port and supervisor unit the daemon itself resolves.
    implementation(project(":integrations-daemon-client"))
    // Where install put the jar and the launch shim: launch's InstallLayout, the one both installers
    // agree on, so an upgrade repoints the files `splice install` wrote.
    implementation(project(":features-launch"))
    // `splice restart` reads the topology for the control port and the head ports its stop must see freed.
    implementation(project(":integrations-topology"))
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.commons.compress)
    testFixturesImplementation(libs.commons.compress)
    // TestPorts: a port a test must know before anything binds it, reserved below the ephemeral range.
    testImplementation(testFixtures(project(":core")))
    testImplementation(libs.ktor.server.test.host) {
        exclude(group = "io.ktor", module = "ktor-client-apache5")
    }
    testImplementation(libs.kotlinx.coroutines.core)
}

// The release rehearsal supplies an accepted bundle. Read through a Gradle provider so a
// configuration-cache hit cannot replay the path to an earlier, already removed bundle.
tasks.test {
    providers.environmentVariable("SPLICE_SEATD_REHEARSAL_DIST").orNull?.let { dist ->
        systemProperty("splice.seatdRehearsalDist", dist)
    }
}

// THE LAW HERE (the shim selector law in SupervisedStartTest.kt) reads the launch script the dist ships, and walks up to
// install.sh to find the repository. Both are inputs of lawTest, so an edit to either re-runs the law.
tasks.named<Test>("lawTest") {
    val repository = rootProject.layout.projectDirectory
    inputs.files(repository.file("app/src/main/dist/bin/splice-launch"), repository.file("install.sh"))
        .withPropertyName("shippedLaunchScript")
}
