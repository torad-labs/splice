export interface CoverageShard {
  readonly id: number;
  readonly reports: readonly string[];
}

/**
 * Kover is applied only to the Kotlin/JVM projects. The native hub is intentionally
 * excluded: it has linuxX64Test rather than a Gradle Test task and the existing
 * aggregated Kover run does not instrument it.
 */
export const JVM_COVERAGE_MODULES = [
  "core",
  "integrations-claude-code",
  "integrations-mcp",
  "integrations-http",
  "integrations-topology",
  "integrations-codemode",
  "integrations-codemode-bridge",
  "integrations-codemode-probes",
  "integrations-oauth",
  "integrations-observability",
  "integrations-storage",
  "integrations-terminal",
  "integrations-tmux",
  "integrations-daemon-client",
  "integrations-upstream",
  "integrations-dialects-anthropic",
  "integrations-dialects-openai-responses",
  "integrations-dialects-openai-chat",
  "integrations-providers-openai-structured-output",
  "integrations-providers-anthropic",
  "integrations-providers-codex",
  "integrations-providers-grok",
  "integrations-providers-antigravity",
  "integrations-providers-kimi",
  "integrations-providers-muse",
  "integrations-providers-openai",
  "features-turns",
  "features-harness",
  "features-sessions",
  "features-models",
  "features-accounts",
  "features-usage",
  "features-lifecycle",
  "features-diagnostics",
  "features-launch",
  "features-configuration",
  "features-onboarding",
  "features-share",
  "features-server",
  "features-mods",
  "features-desktop",
  "features-modes",
  "features-auth",
  "features-setup",
  "app",
  "quality-architecture",
  "quality-compiler-plugin",
  "modes-api",
] as const;

const NATIVE_ONLY_MODULES = ["integrations-mcp-hub"] as const;

const SHARD_MODULES = [
  ["app"],
  [
    "features-turns",
    "features-harness",
    "core",
    "integrations-oauth",
    "integrations-dialects-openai-responses",
    "features-lifecycle",
    "features-usage",
    "features-diagnostics",
  ],
  ["quality-architecture", "integrations-claude-code", "integrations-storage"],
  [
    "integrations-mcp",
    "integrations-http",
    "integrations-topology",
    "integrations-observability",
    "integrations-codemode",
    "integrations-codemode-bridge",
    "integrations-codemode-probes",
    "integrations-terminal",
    "integrations-tmux",
    "integrations-daemon-client",
    "integrations-upstream",
    "integrations-dialects-anthropic",
    "integrations-dialects-openai-chat",
    "integrations-providers-openai-structured-output",
    "integrations-providers-anthropic",
    "integrations-providers-codex",
    "integrations-providers-grok",
    "integrations-providers-antigravity",
    "integrations-providers-kimi",
    "integrations-providers-muse",
    "integrations-providers-openai",
    "features-sessions",
    "features-models",
    "features-accounts",
    "features-launch",
    "features-configuration",
    "features-onboarding",
    "features-share",
    "features-server",
    "features-mods",
    "features-desktop",
    "features-modes",
    "features-auth",
    "features-setup",
    "quality-compiler-plugin",
    "modes-api",
  ],
] as const;

/** The shard every mode settings.gradle.kts finds under modes/ joins (modes/README.md): the one of small modules. */
const MODE_SHARD = 3;

function binaryReportTask(module: string): string {
  return ":" + module + ":koverBinaryReport";
}

export const COVERAGE_REPORT_TASKS = JVM_COVERAGE_MODULES.map(binaryReportTask);

function modulesIncludedBy(settingsSource: string): readonly string[] {
  const includes = Array.from(settingsSource.matchAll(/^include\(\s*([\s\S]*?)\s*\)/gm), (match) => match[1]!);
  if (includes.length === 0) throw new Error("coverage ownership cannot read settings include()");

  return includes.flatMap((include) => Array.from(include.matchAll(/"(:[^"]+)"/g), (match) => match[1]!.slice(1)));
}

function assertShardOwnership(): void {
  const owners = SHARD_MODULES.flat();
  const duplicate = owners.find((module, index) => owners.indexOf(module) !== index);
  if (duplicate) throw new Error("coverage ownership duplicates " + duplicate);

  const missing = JVM_COVERAGE_MODULES.filter((module) => !owners.includes(module));
  if (missing.length > 0) throw new Error("coverage ownership missing " + missing.join(", "));

  const unexpected = owners.filter((module) => !JVM_COVERAGE_MODULES.includes(module as never));
  if (unexpected.length > 0) throw new Error("coverage ownership has undeclared modules " + unexpected.join(", "));
}

function assertSettingsOwnership(settingsSource: string): void {
  const included = modulesIncludedBy(settingsSource);
  const missing = JVM_COVERAGE_MODULES.filter((module) => !included.includes(module));
  if (missing.length > 0) throw new Error("coverage ownership missing " + missing.join(", "));

  const known = new Set<string>([...JVM_COVERAGE_MODULES, ...NATIVE_ONLY_MODULES]);
  const undecided = included.filter((module) => !known.has(module));
  if (undecided.length > 0) throw new Error("no coverage ownership for " + undecided.join(", "));
}

/**
 * The four shards. [modes] are the mode modules settings.gradle.kts includes by listing modes/ (`modes-<folder>`, as
 * lib/modes.ts reads them), which no include() names: each joins the shard of small modules, so a new mode is covered
 * the moment its folder exists, with no line added for it here.
 */
export function coveragePlan(settingsSource: string, modes: readonly string[] = []): readonly CoverageShard[] {
  assertShardOwnership();
  assertSettingsOwnership(settingsSource);

  return SHARD_MODULES.map((modules, id) => ({
    id,
    reports: [...modules, ...(id === MODE_SHARD ? modes : [])].map(binaryReportTask),
  }));
}

/**
 * Kover's project binary report includes every Test task configured in that project.
 * Keeping a project together therefore preserves its law, isolated-thread, and
 * packaged test task configuration without class filters or report collisions.
 */
export function coverageReportForTestTask(testTask: string): string {
  const module = testTask.match(/^:(.+):[^:]+$/)?.[1];
  if (!module || (!JVM_COVERAGE_MODULES.includes(module as never) && !module.startsWith("modes-"))) {
    throw new Error("no JVM Kover coverage report owns " + testTask);
  }
  return binaryReportTask(module);
}

export function gradleArgumentsForShard(shard: number, settingsSource: string, modes: readonly string[] = []): readonly string[] {
  const selected = coveragePlan(settingsSource, modes)[shard];
  if (!selected) throw new Error("coverage shard must be 0 through 3 (got " + shard + ")");

  return ["--no-build-cache", "--console=plain", "--continue", ...selected.reports];
}
