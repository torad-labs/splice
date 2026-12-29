// The Gradle root is the REPOSITORY root (restructure plan §6.2 PR 2) and every module lives at the
// directory its id derives from (`:daemon-head` -> daemon/head; restructure plan §1.3, PR 3). Each
// include()d project still names its directory explicitly below — that map is what the laws grade
// through (quality/architecture/build.gradle.kts reads Gradle's own project model), and the
// id-derivation law in ModuleLawsTest fails the build when an id and its directory disagree.
// Module graph is LAW — see gradle/module-law.txt and build-logic/src/main/kotlin/splice.module-law.gradle.kts.
pluginManagement {
    includeBuild("build-logic")
    repositories {
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
    }
}

rootProject.name = "splice"

include(
    ":core",
    ":integrations-claude-code",
    ":integrations-mcp",
    ":integrations-mcp-hub",
    ":integrations-http",
    ":integrations-topology",
    ":integrations-storage",
    ":integrations-codemode",
    ":integrations-codemode-bridge",
    ":integrations-codemode-probes",
    ":integrations-observability",
    ":integrations-oauth",
    ":integrations-terminal",
    ":integrations-tmux",
    ":integrations-daemon-client",
    ":integrations-upstream",
    ":integrations-dialects-anthropic",
    ":integrations-dialects-openai-responses",
    ":integrations-dialects-openai-chat",
    ":integrations-providers-openai-structured-output",
    ":integrations-providers-anthropic",
    ":integrations-providers-codex",
    ":integrations-providers-grok",
    ":integrations-providers-antigravity",
    ":integrations-providers-kimi",
    ":integrations-providers-muse",
    ":integrations-providers-openai",
    ":features-turns",
    ":features-harness",
    ":features-sessions",
    ":features-models",
    ":features-accounts",
    ":features-usage",
    ":features-lifecycle",
    ":features-diagnostics",
    ":features-launch",
    ":features-configuration",
    ":features-onboarding",
    ":features-share",
    ":features-server",
    ":features-mods",
    ":features-desktop",
    ":features-modes",
    ":features-auth",
    ":features-setup",
    ":app",
    ":quality-architecture",
    ":quality-compiler-plugin",
    ":modes-api",
)

project(":core").projectDir = file("core")
// Reusable client and MCP adapters retain their own compile and visibility boundaries.
project(":integrations-claude-code").projectDir = file("integrations/claude-code")
project(":integrations-mcp").projectDir = file("integrations/mcp")
// The MCP hub's native holder and front (Kotlin/Native, linuxX64): two binaries beside splice.jar, no JVM code.
project(":integrations-mcp-hub").projectDir = file("integrations/mcp-hub")
project(":integrations-http").projectDir = file("integrations/http")
project(":integrations-topology").projectDir = file("integrations/topology")
// the filesystem and process-state runtime: config/state files, locks, JSONL sinks, secure writes.
project(":integrations-storage").projectDir = file("integrations/storage")
project(":integrations-codemode").projectDir = file("integrations/codemode")
// the Code Mode execution/interaction boundary, extracted from the Codex provider behind a narrow SPI.
project(":integrations-codemode-bridge").projectDir = file("integrations/codemode-bridge")
// the candidate-bound probe/parity runner: an executable harness beside the production fat jar, never inside it.
project(":integrations-codemode-probes").projectDir = file("integrations/codemode-probes")
project(":integrations-observability").projectDir = file("integrations/observability")
project(":integrations-oauth").projectDir = file("integrations/oauth")
project(":integrations-terminal").projectDir = file("integrations/terminal")
// The console's session terminal on tmux (TMUX.md): one module, so replacing tmux is one deletion.
project(":integrations-tmux").projectDir = file("integrations/tmux")
project(":integrations-daemon-client").projectDir = file("integrations/daemon-client")
project(":integrations-upstream").projectDir = file("integrations/upstream")
project(":integrations-dialects-anthropic").projectDir = file("integrations/dialects/anthropic")
project(":integrations-dialects-openai-responses").projectDir = file("integrations/dialects/openai-responses")
project(":integrations-dialects-openai-chat").projectDir = file("integrations/dialects/openai-chat")
project(":integrations-providers-openai-structured-output").projectDir =
    file("integrations/providers/openai-structured-output")
// Anthropic's own answers to a Claude subscription login, beside the Messages dialect every Anthropic head speaks.
project(":integrations-providers-anthropic").projectDir = file("integrations/providers/anthropic")
project(":integrations-providers-codex").projectDir = file("integrations/providers/codex")
project(":integrations-providers-grok").projectDir = file("integrations/providers/grok")
project(":integrations-providers-antigravity").projectDir = file("integrations/providers/antigravity")
project(":integrations-providers-kimi").projectDir = file("integrations/providers/kimi")
project(":integrations-providers-muse").projectDir = file("integrations/providers/muse")
project(":integrations-providers-openai").projectDir = file("integrations/providers/openai")
project(":features-turns").projectDir = file("features/turns")
project(":features-harness").projectDir = file("features/harness")
project(":features-sessions").projectDir = file("features/sessions")
project(":features-models").projectDir = file("features/models")
project(":features-accounts").projectDir = file("features/accounts")
project(":features-usage").projectDir = file("features/usage")
project(":features-lifecycle").projectDir = file("features/lifecycle")
project(":features-diagnostics").projectDir = file("features/diagnostics")
project(":features-launch").projectDir = file("features/launch")
project(":features-configuration").projectDir = file("features/configuration")
project(":features-onboarding").projectDir = file("features/onboarding")
project(":features-share").projectDir = file("features/share")
project(":features-server").projectDir = file("features/server")
project(":features-mods").projectDir = file("features/mods")
project(":features-desktop").projectDir = file("features/desktop")
project(":features-modes").projectDir = file("features/modes")
project(":features-auth").projectDir = file("features/auth")
project(":features-setup").projectDir = file("features/setup")
project(":app").projectDir = file("app")
project(":quality-architecture").projectDir = file("quality/architecture")
project(":quality-compiler-plugin").projectDir = file("quality/compiler-plugin")
// The modes (modes/README.md): the contract and catalog every mode builds on, and every folder under modes/ that
// holds a mode.toml, found by listing the folder. A mode is never listed here by hand: dropping its folder in is
// adding it.
project(":modes-api").projectDir = file("modes/api")
checkNotNull(file("modes").listFiles()) { "the modes folder ${file("modes")} cannot be listed, so no mode was found" }
    .filter { it.resolve("mode.toml").isFile }
    .sortedBy { it.name }
    .forEach { folder ->
        include(":modes-${folder.name}")
        project(":modes-${folder.name}").projectDir = folder
    }
