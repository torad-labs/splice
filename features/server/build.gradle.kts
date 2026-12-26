// Server mode (docs/specs/server-mode.md): the listener that makes this machine a team's front door, the per-person
// keys it answers, and what each person may hold at once. app wires it; nothing else depends on this module.
plugins {
    id("splice.kotlin-common")
    id("splice.module-law")
}

dependencies {
    implementation(project(":core"))
    implementation(project(":features-models"))
    implementation(project(":integrations-storage"))
    implementation(project(":integrations-http"))
    // `splice server`, the operator's verbs, are calls on the daemon's control plane.
    implementation(project(":integrations-daemon-client"))
    // a kept-alive turn's silences are waited out on the runtime's Waiter seam (ServerMode's constructor names it).
    implementation(project(":integrations-upstream"))
    implementation(libs.ktor.server.core)
    implementation(libs.ktor.server.netty)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    // a telemetry relay (F8) stamps OTLP requests in protobuf field by field, with protobuf-java's own reader.
    implementation(libs.protobuf.java)
    // Exercise the same HTTP relay that app injects in production.
    testImplementation(project(":features-share"))
    testImplementation(project(":integrations-dialects-openai-chat"))
    testImplementation(testFixtures(project(":core")))
    testImplementation(variantOf(libs.netty.transport.native.epoll) { classifier("linux-x86_64") })
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.junit.platform.launcher)
}
