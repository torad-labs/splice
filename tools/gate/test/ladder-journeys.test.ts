// The journey rows run when what they judge changes. A person who edits a platform owner, the launch shim, an
// account's sign-in or a fixture a journey stands on is told by pre-push which row to run; a row whose inputs miss
// one of those lets the edit through green. Each case below is a changed path against the real ladder.
import { describe, expect, test } from "bun:test";
import { existsSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { gradleModules, moduleOf, readLadder, readModuleGraph } from "../src/commands/hook.ts";
import { LADDER } from "../src/leg-inputs.ts";
import { withBuildDeps } from "../src/lib/project-deps.ts";
import { type Leg, prePushScope } from "../src/lib/prepush-scope.ts";
import { layout } from "../src/lib/repo.ts";
import { matchesAny } from "../src/lib/scope.ts";

const { repoRoot } = layout();
const legs = readLadder(repoRoot);
const found = gradleModules(repoRoot);
const graph = withBuildDeps(found, readModuleGraph(repoRoot), (module) => {
  const file = `${repoRoot}/${module.dir}/build.gradle.kts`;
  return existsSync(file) ? readFileSync(file, "utf8") : undefined;
});
const selects = (path: string, task: string): boolean =>
  prePushScope({ legs, modules: found.map((m) => m.path), moduleOf: (p) => moduleOf(found, p), changed: [path], graph })
    .decisions.find((decision) => decision.kind === "check" && decision.name === task)?.selected === true;

const ENV = "envE2eMatrix", FULL = "e2eFullMatrix", ACCOUNTS = "accountJourneys", OWNER = "launchOwnerPackagedProof", RENEWAL = "loginRenewalPackaged";

describe("a change to what a journey judges selects that journey", () => {
  test("the platform owners select the install and matrix rows, and the hub's gate the matrix that runs the hub", () => {
    for (const path of [
      "features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/PlatformJarName.kt",
      "features/lifecycle/src/main/kotlin/splice/lifecycle/seatd/SeatdPin.kt",
      "features/lifecycle/src/main/kotlin/splice/lifecycle/upgrade/UpgradeRelease.kt",
      "integrations/claude-code/src/main/kotlin/splice/client/desktop/DesktopAppConfig.kt",
      "features/setup/src/main/kotlin/splice/setup/capability/CapabilityLook.kt",
      "features/setup/src/main/kotlin/splice/setup/beside/SideBySideDesktop.kt",
      "features/desktop/src/main/kotlin/splice/desktop/mcp/McpDesktopSync.kt",
    ]) {
      expect(selects(path, ENV), `${path} ${ENV}`).toBe(true);
      expect(selects(path, FULL), `${path} ${FULL}`).toBe(true);
    }
    expect(selects("integrations/mcp/src/main/kotlin/splice/control/mcp/hub/McpHubGate.kt", FULL)).toBe(true);
  });

  test("the launch shim, its declaration and its recipe select the owner proof and the rows that install it", () => {
    for (const path of [
      "app/src/main/dist/bin/splice-launch",
      "app/src/main/kotlin/splice/app/cli/LaunchOwnerCommand.kt",
      "core/src/main/kotlin/splice/core/process/LaunchOwners.kt",
      "features/launch/src/main/kotlin/splice/launch/recipe/GatewayLaunch.kt",
      "integrations/claude-code/src/main/kotlin/splice/client/wrap/WrapStateStore.kt",
    ]) expect(selects(path, OWNER), `${path} ${OWNER}`).toBe(true);
    for (const path of ["app/src/main/dist/bin/splice-launch", "features/launch/src/main/kotlin/splice/launch/recipe/GatewayLaunch.kt"]) {
      expect(selects(path, ENV), `${path} ${ENV}`).toBe(true);
      expect(selects(path, FULL), `${path} ${FULL}`).toBe(true);
    }
  });

  test("every place a login passes through selects the account journeys, and where it is renewed the renewal turns", () => {
    for (const path of [
      "core/src/main/kotlin/splice/core/topology/AuthKind.kt",
      "features/accounts/src/main/kotlin/splice/accounts/Accounts.kt",
      "integrations/oauth/src/main/kotlin/splice/oauth/kimi/LoginKimi.kt",
      "integrations/providers/kimi/src/main/kotlin/splice/provider/kimi/KimiOAuth.kt",
      "features/auth/src/main/kotlin/splice/auth/ConsoleAccountsImpl.kt",
      "app/src/main/kotlin/splice/app/control/mount/AccountsMount.kt",
      "app/src/main/kotlin/splice/app/control/RosterAccountNames.kt",
      "app/src/main/kotlin/splice/app/control/gateway/GatewayProviderSnapshots.kt",
      "app/src/main/resources/console/deck-accounts.js",
    ]) expect(selects(path, ACCOUNTS), `${path} ${ACCOUNTS}`).toBe(true);
    for (const path of [
      "integrations/providers/kimi/src/main/kotlin/splice/provider/kimi/KimiAuthProvider.kt",
      "integrations/upstream/src/main/kotlin/splice/upstream/credentials/CredentialLock.kt",
      "features/auth/src/main/kotlin/splice/auth/AuthProbeLoop.kt",
      "features/desktop/src/main/kotlin/splice/desktop/catalog/DesktopLineup.kt",
    ]) {
      expect(existsSync(`${repoRoot}/${path}`), path).toBe(true);
      expect(selects(path, RENEWAL), `${path} ${RENEWAL}`).toBe(true);
    }
  });

  test("the registered sign-in kinds also select the gate tests that derive their cases from them", () => {
    expect(selects("core/src/main/kotlin/splice/core/topology/AuthKind.kt", "gateTests")).toBe(true);
  });

});

describe("every hermetic arm of the journeys is in a row that a change to it selects", () => {
  const arms = [
    "tools/e2e/test/conformance-ownership.test.ts", "tools/e2e/test/signin-report.test.ts",
    "tools/desktop-sandbox/test/daemon-ownership.test.ts", "tools/codemode-parity/interactive-gateway-ownership.test.ts",
    "tools/e2e/test/matrix-wire.test.ts", "tools/e2e/test/signin-isolation.test.ts", "tools/e2e/docker/upgrade_064.test.ts",
    "tools/e2e/test/pict-generator.test.ts", "tools/e2e/test/mod-client-e2e.test.ts", "tools/e2e/test/launch-owner.test.ts",
    "tools/e2e/test/login-renewal.test.ts", "tools/e2e/test/start-session.test.ts",
  ];
  test("the test is named by a row's command, and editing it selects that row", () => {
    for (const arm of arms) {
      expect(existsSync(`${repoRoot}/${arm}`), arm).toBe(true);
      const rows = legs.filter((leg) => leg.command.includes(arm));
      expect(rows.length, `${arm} is named by no ladder row`).toBeGreaterThan(0);
      for (const row of rows) expect(selects(arm, row.task), `${arm} ${row.task}`).toBe(true);
    }
  });
});

// On Dec 29, 2026 one pull request made an import and another added a test that reached it; each passed alone and main went
// red, because the row's list was kept by hand. An import now selects the row with nothing to list.
test("a file a row's tests import, at any depth, selects that row without being listed", () => {
  const listed = (JSON.parse(readFileSync(join(repoRoot, LADDER), "utf8")) as { legs: Leg[] }).legs;
  const imported = "tools/desktop-sandbox/lib/paths.ts";
  expect(matchesAny(listed.find((leg) => leg.task === FULL)!.inputs!, imported)).toBe(false);
  expect(selects(imported, FULL)).toBe(true);
  expect(selects("tools/gate/src/lib/repo.ts", ACCOUNTS)).toBe(true);
  expect(selects("tools/release/src/lib/shim.ts", OWNER)).toBe(true);
});
