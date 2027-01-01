// Each generated row exercises an installed gateway against loopback fixtures.
// Portable runs redirect host policy and ports; only private Linux tests native defaults.
import { afterAll, beforeAll, describe, expect, test } from "bun:test";
import {
  chmodSync,
  copyFileSync,
  linkSync,
  existsSync,
  lstatSync,
  mkdirSync,
  mkdtempSync,
  readdirSync,
  readFileSync,
  readlinkSync,
  rmSync,
  statSync,
  writeFileSync,
} from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { isErrno, recordHandledError } from "../../gate/src/lib/handled-error.ts";
import { installOwnedNohup } from "../fixtures/owned-nohup.ts";
import { journey, ownsJourney, unavailable } from "../src/matrix/journey-results.ts";
import {
  assertCiIsolationPrerequisites,
  createBwrapCellLayout,
  detectLinuxCapabilities,
  linuxNamespaceRequired,
  matrixJava,
  runInBwrapCell,
} from "../src/matrix/cell-runner.ts";
import type { InCellMockManifest } from "../src/matrix/in-cell-mocks.ts";
import {
  generateSpliceConventionMatrix,
  isValidSpliceConventionRow,
  SPLICE_CONVENTION_AXES,
  type SpliceConventionRow,
  verifyPairwiseCoverage,
} from "../src/matrix/pict-generator.ts";
import {
  buildMatrixSharedBundle,
  type CellSeedContext,
  type MatrixSharedBundle,
  type ResolvedCellExpectations,
  installSpliceFilesIntoHome,
  seedCellTools,
  seedMatrixCellState,
  seedSeatdOnPath,
  writeCellTopologyToml,
} from "../src/matrix/seeders.ts";
import { allocateFreePort, sanitizedHostEnv } from "./env-e2e-harness.ts";
import { doctorReport, liveOverrides } from "./host-transitions.ts";

const transitions = join(import.meta.dir, "host-transitions.ts");
function needsDoctor(row: SpliceConventionRow): boolean {
  return row.surface === "doctor_status_and_uninstall" || row.systemPolicy !== "clean_bundled_seatd" ||
    row.footprint === "dual_root_empty_new";
}

const MATRIX_ROWS = generateSpliceConventionMatrix();

let scratchRoot = "";
let bundle!: MatrixSharedBundle;
const caps = detectLinuxCapabilities();
const useBwrap = caps.canUnshareNet;

function rowLabel(index: number, row: SpliceConventionRow): string {
  return (
    `host.${index} ` +
    `${row.footprint} × ${row.configLayout} × ${row.shellEnv} × ${row.systemPolicy} × ${row.surface}`
  );
}

/** Builds the shell scenario executed inside each isolated cell (identically in bwrap or portable cell). */
function buildCellScenarioScript(params: {
  readonly row: SpliceConventionRow;
  readonly ctx: CellSeedContext;
  readonly expected: ResolvedCellExpectations;
  readonly isBwrap: boolean;
  readonly mockManifestGuestPath: string;
  readonly mockReadyGuestPath: string;
}): string {
  const { row, ctx, expected, isBwrap, mockManifestGuestPath, mockReadyGuestPath } = params;
  const bun = process.execPath;
  const shareGuest = `${ctx.guestHome}/.local/share/splice`;
  const binGuest = `${ctx.guestHome}/.local/bin`;
  const spliceCmd = `${binGuest}/splice`;
  const claudeSpliceCmd = `${binGuest}/claude-splice`;

  // Build caller shell overrides ONLY for what `configLayout` or `shellEnv` explicitly models!
  const envExports: string[] = [
    'export E2E_MATRIX_KEY="matrix-test-api-key"',
  ];

  // Synthetic seatd pin property ONLY when downloading the local rehearsal seatd archive (never for external_seatd_on_path).
  if (isBwrap && row.systemPolicy !== "external_seatd_on_path") {
    envExports.push('export JAVA_TOOL_OPTIONS="-Djdk.console=java.base -Dsplice.seatdPinFile=/tmp/.shared-bundle/seatd/seatd-pin.json"');
  }

  if (!isBwrap) {
    // Portable fallback (macOS / non-bwrap local host): isolate host /etc, /Applications, and ports.
    const pinProp =
      row.systemPolicy !== "external_seatd_on_path"
        ? ` -Dsplice.seatdPinFile=${ctx.bundle.seatdPinFile}`
        : "";
    envExports.push(
      `export JAVA_TOOL_OPTIONS="-Djdk.console=java.base -Duser.home=${ctx.guestHome}${pinProp} -Dsplice.managedSettingsDir=${ctx.hostEtcClaudeCode} -Dsplice.desktopManagedFile=${join(ctx.hostEtcClaudeDesktop, "managed-settings.json")}"`,
      `export SPLICE_MAC_APPLICATIONS_DIR="${dirname(dirname(dirname(ctx.hostDesktopBinDir)))}"`,
      `export SPLICE_LINUX_SYSTEM_ROOT="${join(dirname(ctx.hostHome), "empty-sysroot")}"`,
      'export SPLICE_SUPERVISOR_UNIT="splice-matrix-portable-absent.service"',
    );
  }

  if (row.configLayout === "custom_xdg") {
    envExports.push(
      `export XDG_CONFIG_HOME="${ctx.guestHome}/.xdg-cfg"`,
      `export XDG_DATA_HOME="${ctx.guestHome}/.xdg-data"`,
    );
  }

  if (row.shellEnv === "minimal_path_linked_java") {
    // Shadow any system /usr/bin/java with a failing macOS-style stub so ONLY $SHARE_DIR/java can run!
    envExports.push(
      `cat > "${ctx.guestTools}/java" <<'EOF_NOJAVA'`,
      "#!/bin/sh",
      'echo "The operation couldn’t be completed. Unable to locate a Java Runtime." >&2',
      "exit 1",
      "EOF_NOJAVA",
      `chmod 0755 "${ctx.guestTools}/java"`,
      `export PATH="${binGuest}:${ctx.guestTools}:/usr/bin:/bin:/usr/sbin:/sbin"`,
    );
  }

  // Helper snippet to boot the daemon cleanly and wait for /health on `expected.expectedControlPort`.
  const bootDaemonBlock = `
DAEMON_PID=""
start_cell_daemon() {
  "${spliceCmd}" daemon >"${ctx.guestOut}/daemon.out" 2>"${ctx.guestOut}/daemon.err" &
  DAEMON_PID=$!
  if ! "${bun}" "${transitions}" ready "${expected.expectedControlPort}" "$DAEMON_PID"; then
    if ! kill -0 "$DAEMON_PID" 2>/dev/null; then
      local exit_code=0
      wait "$DAEMON_PID" || exit_code=$?
      DAEMON_PID=""
      echo "daemon exited before readiness (status $exit_code)" >&2
    fi
    # Tell a missing JDK library from a gateway readiness failure without dumping daemon logs.
    if grep -Fq 'libjli.so' "${ctx.guestOut}/daemon.err"; then echo "Java launcher could not load libjli.so" >&2; fi
    return 1
  fi
}

stop_cell_daemon() {
  if [ -n "$DAEMON_PID" ]; then
    # Only this shell's running job. A prior stop or a recycled PID owns nothing here.
    jobs -pr >"${ctx.guestOut}/jobs"
    if grep -Fxq "$DAEMON_PID" "${ctx.guestOut}/jobs"; then
      kill -TERM "$DAEMON_PID"
    fi
    wait "$DAEMON_PID" || [ "$?" = 143 ]
    DAEMON_PID=""
  fi
}
`;

  const policyChecks: string[] = [];
  if (row.shellEnv === "leaked_foreign_port") {
    policyChecks.push(`"${bun}" "${transitions}" foreign ${expected.expectedControlPort}`);
  }
  if (row.systemPolicy === "external_seatd_on_path") {
    policyChecks.push(`test ! -d "${shareGuest}/seatd"`);
  } else if (row.systemPolicy === "code_mdm_org_policy") {
    // Doctor evaluates the wrapper only for an active Desktop profile.
    policyChecks.push(`
"${spliceCmd}" desktop wrapper --install >"${ctx.guestOut}/wrapper-install.txt" 2>&1
test -s "${ctx.guestOut}/sudo.log"
cp "${ctx.guestEtcClaudeCode}/managed-settings.json" "${ctx.guestOut}/merged-policy.json"
MGMT_KEY="$(tr -d '\\r\\n' < "${expected.expectedStateDirGuest}/mgmt-key")"
curl -fsS -X POST -H "Authorization: Bearer $MGMT_KEY" -H "Content-Type: application/json" \\
  --data '{}' "http://127.0.0.1:${expected.expectedControlPort}/api/desktop/on" >/dev/null
test -x "${expected.expectedStateDirGuest}/desktop-launch"
mv "${expected.expectedStateDirGuest}/desktop-launch" "${ctx.guestOut}/saved-launch"`);
  }
  if (needsDoctor(row)) {
    policyChecks.push(`
"${spliceCmd}" doctor --json --out "${ctx.guestOut}/doctor-report.json" </dev/null >"${ctx.guestOut}/doctor-json.out" 2>"${ctx.guestOut}/doctor-json.err"
test -s "${ctx.guestOut}/doctor-report.json"`);
  }
  if (row.systemPolicy === "code_mdm_org_policy") {
    policyChecks.push(`mv "${ctx.guestOut}/saved-launch" "${expected.expectedStateDirGuest}/desktop-launch"`);
  }

  // Leaked parent-shell env checks (`leaked_same_state_dir` / `leaked_foreign_port`).
  const shellPollutionSetup =
    row.shellEnv === "leaked_same_state_dir"
      ? `export SPLICE_STATE_DIR="${expected.expectedStateDirGuest}"`
      : "";

  // Surface-specific execution script:
  let surfaceScript = "";
  if (row.surface === "piped_install_and_door_turn") {
    surfaceScript = `
${shellPollutionSetup}
cat "$INSTALLER_PATH" | SPLICE_RELEASE_BASE_URL="$LATEST_URL" bash >"${ctx.guestOut}/install.txt" 2>&1
test ! -f "${ctx.guestOut}/gh.log" || { echo "offline R2 install unexpectedly invoked gh" >&2; exit 1; }
test -L "${claudeSpliceCmd}" || { echo "missing claude-splice symlink" >&2; exit 1; }

# Write live mock URLs into expected config file (with ZERO SPLICE_CONFIG env var!).
rewrite_topology
${!isBwrap ? "unset SPLICE_CONTROL_PORT" : ""}

# The first turn must start the gateway, not inherit a daemon started by the test.
if curl -s -m 1 "http://127.0.0.1:${expected.expectedControlPort}/health" >/dev/null; then
  echo "expected a cold listener" >&2; exit 1
fi
SPLICE_WIRE_CLAUDE_CAPTURE="${ctx.guestOut}/wire-capture.json" \\
  "${claudeSpliceCmd}" -p "Hello from matrix piped install" >"${ctx.guestOut}/turn.out" 2>"${ctx.guestOut}/turn.err"
${policyChecks.join("\n")}
`;
  } else if (row.surface === "desktop_on_launch_and_off") {
    surfaceScript = `
rewrite_topology
start_cell_daemon
${shellPollutionSetup}

${policyChecks.join("\n")}

MGMT_KEY="$(tr -d '\\r\\n' < "${expected.expectedStateDirGuest}/mgmt-key")"

if [ "${row.systemPolicy}" = "desktop_mdm_locked" ]; then
  status=$(curl -sS -o "${ctx.guestOut}/desktop-mdm-resp.json" -w '%{http_code}' \\
    -X POST -H "Authorization: Bearer $MGMT_KEY" -H "Content-Type: application/json" \\
    --data '{}' "http://127.0.0.1:${expected.expectedControlPort}/api/desktop/on")
  test "$status" = 409
else
  curl -fsS -X POST -H "Authorization: Bearer $MGMT_KEY" -H "Content-Type: application/json" \\
    --data '{}' \\
    "http://127.0.0.1:${expected.expectedControlPort}/api/desktop/on" >"${ctx.guestOut}/desktop-on.json"
  "${spliceCmd}" desktop credential </dev/null >"${ctx.guestOut}/desktop-cred.json"
  test -s "${expected.expectedStateDirGuest}/desktop-key" || { echo "desktop-key not minted" >&2; exit 1; }
  DESKTOP_KEY="$(tr -d '\\r\\n' < "${expected.expectedStateDirGuest}/desktop-key")"

  # Real app-mode HTTP SSE turn on /door with x-splice-desktop: app header!
  curl -fsS -X POST "http://127.0.0.1:${expected.expectedControlPort}/door/v1/messages" \\
    -H "Authorization: Bearer $DESKTOP_KEY" \\
    -H "x-splice-desktop: app" \\
    -H "anthropic-version: 2023-06-01" \\
    -H "Content-Type: application/json" \\
    --data '{"model":"claude-mockchat--mock-chat","max_tokens":64,"stream":false,"messages":[{"role":"user","content":"desktop app turn"}]}' \\
    >"${ctx.guestOut}/desktop-turn.json"

  # Regression #1001: Desktop Code-tab door launch with its OWN CLAUDE_CONFIG_DIR must preserve that config folder!
  CUSTOM_CODE_TAB_DIR="${ctx.guestHome}/.claude-code-tab-isolated"
  mkdir -p "$CUSTOM_CODE_TAB_DIR"
  CLAUDE_CONFIG_DIR="$CUSTOM_CODE_TAB_DIR" SPLICE_WIRE_CLAUDE_CAPTURE="${ctx.guestOut}/code-tab-capture.json" \\
    "${claudeSpliceCmd}" -p "code tab isolated turn" >"${ctx.guestOut}/code-tab.out" 2>"${ctx.guestOut}/code-tab.err"

  "${spliceCmd}" desktop off </dev/null >"${ctx.guestOut}/desktop-off.txt" 2>&1
fi

stop_cell_daemon
`;
  } else if (row.surface === "typescript_mod_and_ui_contract") {
    surfaceScript = `
rewrite_topology
start_cell_daemon
${shellPollutionSetup}
${policyChecks.join("\n")}

MGMT_KEY="$(tr -d '\\r\\n' < "${expected.expectedStateDirGuest}/mgmt-key")"

# Install the shipped TypeScript example Mod (reviews: watch-sessions + add-rows + draw-ui MCP Apps #1021).
cp -R "${ctx.bundle.repoRoot}/mods" "${ctx.guestHome}/mods-tree"
"${spliceCmd}" mod install "${ctx.guestHome}/mods-tree/example" >"${ctx.guestOut}/mod-install.txt" 2>&1

# Wait for Bun mod host to reach running state in GET /api/mods.
for _ in $(seq 1 80); do
  curl -fsS -H "Authorization: Bearer $MGMT_KEY" "http://127.0.0.1:${expected.expectedControlPort}/api/mods" >"${ctx.guestOut}/mods.json"
  if "${bun}" -e 'const j = JSON.parse(await Bun.file(process.argv[1]).text()); const m = (j.mods ?? []).find((x)=>x.name==="reviews"); process.exit(m && m.state==="running" ? 0 : 1);' "${ctx.guestOut}/mods.json"; then
    break
  fi
  sleep 0.1
done

"${bun}" -e 'const j = JSON.parse(await Bun.file(process.argv[1]).text()); const m = (j.mods ?? []).find((x)=>x.name==="reviews"); if (!m || m.state !== "running") { console.error("mod not running:", JSON.stringify(j)); process.exit(1); }' "${ctx.guestOut}/mods.json"

# Launch a real labeled session so SessionStart hook registers an open review in the Mod's SQLite store!
SPLICE_LABEL_REVIEW="Matrix E2E Review" SPLICE_WIRE_CLAUDE_CAPTURE="${ctx.guestOut}/wire-capture.json" \\
  "${claudeSpliceCmd}" -p "turn with active mod" >"${ctx.guestOut}/mod-turn.out" 2>"${ctx.guestOut}/mod-turn.err"

# Poll command & MCP Apps ui.render (#1021) until the async session.start event lands in the Mod store.
for _ in $(seq 1 50); do
  curl -fsS -X POST -H "Authorization: Bearer $MGMT_KEY" -H "Content-Type: application/json" \\
    --data '{"surface":"desktop","slot":{"kind":"view","uri":"ui://reviews/board"},"width":720,"theme":"light"}' \\
    "http://127.0.0.1:${expected.expectedControlPort}/api/mods/reviews/render" >"${ctx.guestOut}/mod-render.json"
  if grep -Fq "Matrix E2E Review" "${ctx.guestOut}/mod-render.json"; then
    break
  fi
  sleep 0.1
done

grep -Fq "1 open review" "${ctx.guestOut}/mod-render.json" || {
  echo "MCP Apps ui.render (#1021) missing '1 open review':" >&2
  cat "${ctx.guestOut}/mod-render.json" >&2
  exit 1
}
grep -Fq "Matrix E2E Review" "${ctx.guestOut}/mod-render.json" || {
  echo "MCP Apps ui.render (#1021) missing 'Matrix E2E Review':" >&2
  cat "${ctx.guestOut}/mod-render.json" >&2
  exit 1
}

# Verify SPLICE_MODS_OFF=1 opt-out completes a turn with identical answer while opening no review of its own.
SPLICE_MODS_OFF=1 SPLICE_LABEL_REVIEW="Suppressed Review" \\
  "${claudeSpliceCmd}" -p "turn with mods off" >"${ctx.guestOut}/mod-off.out" 2>"${ctx.guestOut}/mod-off.err"
grep -Fq "Hello from the matrix mock. END" "${ctx.guestOut}/mod-off.out"
cmp "${ctx.guestOut}/mod-turn.out" "${ctx.guestOut}/mod-off.out"

# A session after it opens a review again. Once that one is on the board, the suppressed one had its time to land.
SPLICE_LABEL_REVIEW="Later Review" \\
  "${claudeSpliceCmd}" -p "turn after mods off" >"${ctx.guestOut}/mod-later.out" 2>"${ctx.guestOut}/mod-later.err"
for _ in $(seq 1 50); do
  curl -fsS -X POST -H "Authorization: Bearer $MGMT_KEY" -H "Content-Type: application/json" \\
    --data '{"surface":"desktop","slot":{"kind":"view","uri":"ui://reviews/board"},"width":720,"theme":"dark"}' \\
    "http://127.0.0.1:${expected.expectedControlPort}/api/mods/reviews/render" >"${ctx.guestOut}/mod-render-after-off.json"
  if grep -Fq "Later Review" "${ctx.guestOut}/mod-render-after-off.json"; then
    break
  fi
  sleep 0.1
done
for shown in "Later Review" "Matrix E2E Review" "2 open reviews"; do
  grep -Fq "$shown" "${ctx.guestOut}/mod-render-after-off.json" || {
    echo "the board after the opted-out session misses '$shown':" >&2
    cat "${ctx.guestOut}/mod-render-after-off.json" >&2
    exit 1
  }
done
if grep -Fq "Suppressed Review" "${ctx.guestOut}/mod-render-after-off.json"; then
  echo "SPLICE_MODS_OFF=1 failed to suppress session.start for reviews mod!" >&2
  exit 1
fi

"${spliceCmd}" mod remove reviews >"${ctx.guestOut}/mod-remove.txt" 2>&1
stop_cell_daemon
`;
  } else {
    // `doctor_status_and_uninstall`
    surfaceScript = `
rewrite_topology
start_cell_daemon
${shellPollutionSetup}

${policyChecks.join("\n")}

"${spliceCmd}" status </dev/null >"${ctx.guestOut}/status.txt" 2>&1
grep -Fq "daemon running on ${expected.expectedControlPort}" "${ctx.guestOut}/status.txt"

stop_cell_daemon
"${spliceCmd}" uninstall --all </dev/null >"${ctx.guestOut}/uninstall.txt" 2>&1
`;
  }

  return [
    "#!/usr/bin/env bash",
    "set -euo pipefail",
    "umask 022",
    ...envExports,
    bootDaemonBlock,
    "cleanup_all() {",
    `  jobs -pr >"${ctx.guestOut}/jobs"`,
    `  if grep -Fxq "$MOCK_PID" "${ctx.guestOut}/jobs"; then kill -TERM "$MOCK_PID"; fi`,
    '  wait "$MOCK_PID" 2>/dev/null || true',
    "  stop_cell_daemon",
    "}",
    `"${bun}" "${ctx.bundle.inCellMocksScript}" "${mockManifestGuestPath}" &`,
    "MOCK_PID=$!",
    "trap cleanup_all EXIT",
    "trap 'exit 1' INT TERM HUP",
    "",
    `for _ in $(seq 1 80); do [ -s "${mockReadyGuestPath}" ] && break; sleep 0.05; done`,
    `[ -s "${mockReadyGuestPath}" ] || { echo "in-cell mocks did not start" >&2; exit 1; }`,
    `LATEST_URL="$("${bun}" -e 'console.log(JSON.parse(await Bun.file(process.argv[1]).text()).latestUrl)' "${mockReadyGuestPath}")"`,
    `CHAT_URL="$("${bun}" -e 'console.log(JSON.parse(await Bun.file(process.argv[1]).text()).chatBaseUrl)' "${mockReadyGuestPath}")"`,
    `RESP_URL="$("${bun}" -e 'console.log(JSON.parse(await Bun.file(process.argv[1]).text()).responsesBaseUrl)' "${mockReadyGuestPath}")"`,
    `INSTALLER_PATH="${isBwrap ? "/tmp/.shared-bundle/install.sh" : ctx.bundle.installerPath}"`,
    "",
    "rewrite_topology() {",
    `  mkdir -p "$(dirname "${expected.expectedConfigFileGuest}")"`,
    `  sed -e "s|__CHAT_URL__|$CHAT_URL|g" -e "s|__RESP_URL__|$RESP_URL|g" "${ctx.guestOut}/topology.template.toml" > "${expected.expectedConfigFileGuest}"`,
    `  chmod 0600 "${expected.expectedConfigFileGuest}"`,
    "}",
    "",
    `mkdir -p "${ctx.guestHome}/work"`,
    `cd "${ctx.guestHome}/work"`,
    surfaceScript,
  ].join("\n");
}

function linuxContext(cell: ReturnType<typeof createBwrapCellLayout>): CellSeedContext {
  return { ...cell, bundle, guestEtcClaudeCode: "/etc/claude-code", hostDesktopBinDir: cell.hostOptClaude };
}

async function executeConventionCell(row: SpliceConventionRow): Promise<void> {
  if (useBwrap) {
    const cell = createBwrapCellLayout("splice-conv-bwrap-");
    try {
      const ctx = linuxContext(cell);

      const expected = seedMatrixCellState(ctx, row);
      const templateToml = writeCellTopologyToml(expected.expectedConfigFileHost, row, {
        controlPort: expected.expectedControlPort,
        headPort: expected.expectedHeadPort,
        codexPort: expected.expectedHeadPort + 1,
        chatBaseUrl: "__CHAT_URL__",
        responsesBaseUrl: "__RESP_URL__",
      });
      writeFileSync(join(cell.hostOut, "topology.template.toml"),
        templateToml.replace("[daemon]", "[daemon]\nrefresh_prices = false"), { mode: 0o600 });
      if (row.surface === "piped_install_and_door_turn" && row.footprint !== "v064_multi_head") {
        // Fresh piped install starts without a pre-existing splice.toml.
        rmSync(expected.expectedConfigFileHost, { force: true });
      }

      const guestSeatdAssets: Record<string, { readonly path: string; readonly sha256: string }> = {};
      for (const [asset, info] of Object.entries(bundle.seatdAssets)) {
        guestSeatdAssets[asset] = {
          path: `/tmp/.shared-bundle/seatd-upstream/${asset}`,
          sha256: info.sha256,
        };
      }

      const manifest: InCellMockManifest = {
        jarPath: "/tmp/.shared-bundle/splice.jar",
        shimFile: "/tmp/.shared-bundle/splice-launch",
        installerPath: "/tmp/.shared-bundle/install.sh",
        gatewayVersion: bundle.gatewayVersion,
        previousVersion: bundle.previousVersion,
        seatdAssets: guestSeatdAssets,
        holdDir: `${cell.guestOut}/holds`,
        readyFile: `${cell.guestOut}/mocks-ready.json`,
        requestsFile: `${cell.guestOut}/mocks-requests.log`,
      };
      writeFileSync(join(cell.hostOut, "mocks-manifest.json"), JSON.stringify(manifest, null, 2) + "\n");

      const script = buildCellScenarioScript({
        row,
        ctx,
        expected,
        isBwrap: true,
        mockManifestGuestPath: `${cell.guestOut}/mocks-manifest.json`,
        mockReadyGuestPath: `${cell.guestOut}/mocks-ready.json`,
      });

      const res = await runInBwrapCell({
        cell,
        repoRoot: bundle.repoRoot,
        script,
        roBinds: [
          { src: join(scratchRoot, "shared-ro"), dest: "/tmp/.shared-bundle" },
          { src: bundle.seatdArchiveDir, dest: "/tmp/.shared-bundle/seatd-upstream" },
        ],
        timeoutMs: 120_000,
      });

      if (res.code !== 0) {
        throw new Error(`bwrap cell exited ${res.code} (${res.durationMs}ms)\n${res.stderr}`);
      }

      assertPostCellInvariants(row, ctx, expected);
    } finally {
      cell.cleanup();
    }
    return;
  }

  // Portable execution path (redirected policy and ephemeral ports).
  const hostRoot = mkdtempSync(join(tmpdir(), "splice-conv-portable-"));
  try {
    const hostHome = join(hostRoot, "home");
    const hostEtcClaudeCode = join(hostRoot, "etc-claude-code");
    const hostEtcClaudeDesktop = join(hostRoot, "etc-claude-desktop");
    const macAppsRoot = join(hostRoot, "Applications");
    const hostDesktopBinDir =
      process.platform === "darwin"
        ? join(macAppsRoot, "Claude.app", "Contents", "MacOS")
        : join(hostRoot, "empty-sysroot", "opt", "Claude");
    const hostTools = join(hostRoot, "tools");
    const hostOut = join(hostRoot, "out");

    for (const dir of [hostHome, hostEtcClaudeCode, hostEtcClaudeDesktop, hostDesktopBinDir, hostTools, hostOut]) {
      mkdirSync(dir, { recursive: true });
    }

    const ctx: CellSeedContext = {
      bundle,
      hostHome,
      guestHome: hostHome,
      hostEtcClaudeCode,
      guestEtcClaudeCode: hostEtcClaudeCode,
      hostEtcClaudeDesktop,
      hostDesktopBinDir,
      hostTools,
      guestTools: hostTools,
      hostOut,
      guestOut: hostOut,
    };

    // Keep even an installer probe away from the host's default listener.
    const fallbackControlPort = await allocateFreePort();
    const fallbackHeadPort = await allocateFreePort();

    const expected = seedMatrixCellState(ctx, row, {
      fallbackControlPort,
      fallbackHeadPort,
    });
    const templateToml = writeCellTopologyToml(
      expected.expectedConfigFileHost,
      row,
      {
        controlPort: expected.expectedControlPort,
        headPort: expected.expectedHeadPort,
        codexPort: await allocateFreePort(),
        chatBaseUrl: "__CHAT_URL__",
        responsesBaseUrl: "__RESP_URL__",
      },
      true,
    );
    writeFileSync(join(hostOut, "topology.template.toml"),
        templateToml.replace("[daemon]", "[daemon]\nrefresh_prices = false"), { mode: 0o600 });
    if (row.surface === "piped_install_and_door_turn" && row.footprint !== "v064_multi_head") {
      rmSync(expected.expectedConfigFileHost, { force: true });
    }

    const manifest: InCellMockManifest = {
      jarPath: bundle.jarPath,
      shimFile: bundle.shimFile,
      installerPath: bundle.installerPath,
      gatewayVersion: bundle.gatewayVersion,
      previousVersion: bundle.previousVersion,
      seatdAssets: bundle.seatdAssets,
      holdDir: join(hostOut, "holds"),
      readyFile: join(hostOut, "mocks-ready.json"),
      requestsFile: join(hostOut, "mocks-requests.log"),
    };
    writeFileSync(join(hostOut, "mocks-manifest.json"), JSON.stringify(manifest, null, 2) + "\n");

    const script = buildCellScenarioScript({
      row,
      ctx,
      expected,
      isBwrap: false,
      mockManifestGuestPath: join(hostOut, "mocks-manifest.json"),
      mockReadyGuestPath: join(hostOut, "mocks-ready.json"),
    });
    const scriptPath = join(hostOut, "portable-entry.sh");
    writeFileSync(scriptPath, script, { mode: 0o755 });

    const javaDir = dirname(matrixJava());
    const bunDir = dirname(process.execPath);
    const cleanEnv: Record<string, string> = {
      ...sanitizedHostEnv(),
      HOME: hostHome,
      TMPDIR: hostRoot,
      NO_PROXY: "127.0.0.1,localhost",
      SPLICE_JVM_OPTS: "-Xms64m -Xmx192m -XX:TieredStopAtLevel=1 -Dsplice.noSystemBrowser=1",
      SPLICE_CLI_JVM_OPTS: "-Xms32m -Xmx128m -XX:TieredStopAtLevel=1",
      SPLICE_BUN: process.execPath,
      PATH: `${join(hostHome, ".local/bin")}:${hostTools}:${bunDir}:${javaDir}:/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin`,
    };
    if (row.surface === "piped_install_and_door_turn" && row.footprint !== "v064_multi_head") {
      cleanEnv.SPLICE_CONTROL_PORT = String(expected.expectedControlPort);
    }
    const stopDetached = installOwnedNohup(hostTools);

    try {
      const proc = Bun.spawn(["/bin/bash", scriptPath], {
        cwd: hostHome, env: cleanEnv, stdout: "ignore", stderr: "pipe", stdin: "ignore",
      });
      const [stderr, code] = await Promise.all([new Response(proc.stderr).text(), proc.exited]);
      if (code !== 0) throw new Error(`portable cell exited ${code}\n${stderr}`);
    } finally {
      await stopDetached();
    }

    assertPostCellInvariants(row, ctx, expected);
  } finally {
    for (const dir of [join(hostRoot, "etc-claude-code"), join(hostRoot, "etc-claude-desktop")]) {
      try {
        if (existsSync(dir)) chmodSync(dir, 0o755);
      } catch (err) {
        if (!isErrno(err, "ENOENT")) {
          recordHandledError("e2e.convention-matrix.restore-chmod", err);
        }
      }
    }
    rmSync(hostRoot, { recursive: true, force: true });
  }
}

function assertPostCellInvariants(
  row: SpliceConventionRow,
  ctx: CellSeedContext,
  expected: ResolvedCellExpectations,
): void {
  // 1. User's personal Claude Code files & external symlinked project skill (#866) NEVER mutated!
  expect(readFileSync(join(ctx.hostHome, ".claude", "settings.json"), "utf8")).toBe(
    expected.baseline.settingsBefore,
  );
  expect(readFileSync(join(ctx.hostHome, ".claude.json"), "utf8")).toBe(
    expected.baseline.claudeJsonBefore,
  );
  expect(readFileSync(join(ctx.hostHome, ".claude", "skills", "user-own-skill", "SKILL.md"), "utf8")).toBe(
    expected.baseline.personalSkillBefore,
  );
  expect(
    readFileSync(join(ctx.hostHome, "shared-company-skills", "compliance-check", "SKILL.md"), "utf8"),
  ).toBe(expected.baseline.externalSkillBefore);
  expect(readlinkSync(join(ctx.hostHome, "work", ".claude", "skills", "compliance-check"))).toBe(
    join(ctx.guestHome, "shared-company-skills", "compliance-check"),
  );

  if (needsDoctor(row)) {
    const report = join(ctx.hostOut, "doctor-report.json");
    expect(statSync(report).mode & 0o777).toBe(0o600);
    const finding = doctorReport(report, 0, expected.expectedControlPort);
    if (row.systemPolicy === "external_seatd_on_path") {
      finding("tools/seatd", "ok", /installed outside splice/);
    } else if (row.systemPolicy === "code_mdm_org_policy") {
      finding("tools/managed settings", "warn", /is not laid yet/);
    } else if (row.systemPolicy === "desktop_mdm_locked") {
      finding("configuration/desktop", "ok", /managed configuration/);
    }
    if (row.footprint === "dual_root_empty_new") {
      finding("daemon/state layout", "warn", /pre-0\.4 root .*was passed over/);
    }
  }

  if (row.surface !== "doctor_status_and_uninstall") {
    const mgmtKeyFile = join(expected.expectedStateDirHost, "mgmt-key");
    expect(existsSync(mgmtKeyFile), `missing mgmt-key at ${mgmtKeyFile}`).toBe(true);
    if (row.footprint === "legacy_claude_codex" || row.footprint === "dual_root_empty_new") {
      expect(readFileSync(mgmtKeyFile, "utf8").trim() === "legacy-adopted-mgmt-key-0123456789abcdef").toBe(true);
      // Empty ~/.splice/state must NOT have minted a competing mgmt-key!
      expect(existsSync(join(ctx.hostHome, ".splice", "state", "mgmt-key"))).toBe(false);
    } else if (row.footprint === "v064_multi_head") {
      expect(readFileSync(mgmtKeyFile, "utf8").trim() === "v064-preserved-mgmt-key-0123456789abcdef").toBe(true);
    }
  }

  // 3. Managed policy (/etc/claude-code/managed-settings.json) merge + backup invariants.
  if (row.systemPolicy === "code_mdm_org_policy") {
    const managedFile = join(ctx.hostEtcClaudeCode, "managed-settings.json");
    expect(existsSync(managedFile)).toBe(true);
    expect(statSync(managedFile).mode & 0o777).toBe(0o644);
    const parsed = JSON.parse(readFileSync(managedFile, "utf8")) as Record<string, unknown>;
    expect(parsed.orgPolicyKey).toBe("corp-retain-me");
    const merged = JSON.parse(readFileSync(join(ctx.hostOut, "merged-policy.json"), "utf8"));
    expect(merged.parentSettingsBehavior).toBe("merge");
    expect(merged.processWrapper).toBe(`${expected.expectedStateDirGuest}/desktop-launch`);
    // Non-interactive uninstall cannot elevate to revert the read-only organization policy.
    expect(parsed.parentSettingsBehavior).toBe("merge");
    expect(parsed.processWrapper).toBe(`${expected.expectedStateDirGuest}/desktop-launch`);
    const backups = readdirSync(ctx.hostEtcClaudeCode).filter((n) =>
      n.startsWith("managed-settings.json.splice-backup-"),
    );
    // One of them is the organization's own policy as it stood before the merge, byte for byte.
    const seededPolicy = JSON.stringify({ orgPolicyKey: "corp-retain-me", parentSettingsBehavior: "first-wins" }, null, 2) + "\n";
    expect(backups.map((name) => readFileSync(join(ctx.hostEtcClaudeCode, name), "utf8"))).toContain(seededPolicy);
  }

  // 4. Surface-specific receipts.
  if (row.surface === "piped_install_and_door_turn") {
    const capture = JSON.parse(readFileSync(join(ctx.hostOut, "wire-capture.json"), "utf8")) as {
      status: number;
      sseEvents: number;
      replyText: string;
      env: Record<string, string | null>;
      overlay: Record<string, unknown> | null;
    };
    expect(capture.status).toBe(200);
    expect(capture.sseEvents).toBeGreaterThan(0);
    expect(capture.replyText).toContain("Hello from the matrix mock. END");
    expect(capture.env.ANTHROPIC_BASE_URL).toBe(
      `http://127.0.0.1:${expected.expectedControlPort}/door`,
    );
    expect(capture.env.CLAUDE_CODE_ENABLE_GATEWAY_MODEL_DISCOVERY).toBe("1");
    expect(capture.overlay?.permissions).toBeUndefined();
    expect(capture.overlay?.mcpServers).toBeUndefined();
  } else if (row.surface === "desktop_on_launch_and_off") {
    const xdgCfgRel = row.configLayout === "custom_xdg" ? ".xdg-cfg" : ".config";
    const primaryMeta =
      process.platform === "darwin"
        ? join(ctx.hostHome, "Library", "Application Support", "Claude-3p", "configLibrary", "_meta.json")
        : join(ctx.hostHome, xdgCfgRel, "Claude-3p", "configLibrary", "_meta.json");

    if (expected.baseline.primaryDesktopMetaBefore !== null) {
      expect(readFileSync(primaryMeta, "utf8")).toBe(expected.baseline.primaryDesktopMetaBefore);
    } else {
      expect(existsSync(primaryMeta)).toBe(false);
    }

    if (row.systemPolicy === "desktop_mdm_locked") {
      const refusal = JSON.parse(readFileSync(join(ctx.hostOut, "desktop-mdm-resp.json"), "utf8"));
      expect(refusal.error).toContain("a managed configuration decides");
      expect(refusal.error).toContain("nothing was changed");
    } else {
      const desktopTurn = JSON.parse(readFileSync(join(ctx.hostOut, "desktop-turn.json"), "utf8")) as {
        content?: Array<{ text?: string }>;
      };
      expect(desktopTurn.content?.[0]?.text ?? "").toContain("Hello from the matrix mock. END");

      // Regression #1001: isolated CLAUDE_CONFIG_DIR preserved through door launch!
      const codeTabCapture = JSON.parse(readFileSync(join(ctx.hostOut, "code-tab-capture.json"), "utf8")) as {
        status: number;
        transcriptFile: string;
        env: Record<string, string | null>;
      };
      expect(codeTabCapture.status).toBe(200);
      expect(codeTabCapture.env.CLAUDE_CONFIG_DIR).toBe(
        `${ctx.guestHome}/.claude-code-tab-isolated`,
      );
      expect(codeTabCapture.transcriptFile.startsWith(`${ctx.guestHome}/.claude-code-tab-isolated/`)).toBe(
        true,
      );
    }
  } else if (row.surface === "typescript_mod_and_ui_contract") {
    const rendered = JSON.parse(readFileSync(join(ctx.hostOut, "mod-render.json"), "utf8")) as {
      title?: string;
      html?: string;
    };
    expect(rendered.title).toBe("Review queue");
    expect(rendered.html ?? "").toContain("1 open review");
    expect(rendered.html ?? "").toContain("Matrix E2E Review");
    expect(rendered.html ?? "").toContain("ui/initialize");
  } else if (row.surface === "doctor_status_and_uninstall") {
    let spliceBinStillThere = false;
    try {
      lstatSync(join(ctx.hostHome, ".local", "bin", "splice"));
      spliceBinStillThere = true;
    } catch (err) {
      if (!isErrno(err, "ENOENT")) throw err;
      spliceBinStillThere = false;
    }
    expect(spliceBinStillThere).toBe(false);
    expect(existsSync(join(ctx.hostHome, ".claude", "skills", "splice"))).toBe(false);
  }
}

beforeAll(() => {
  if (linuxNamespaceRequired() && !useBwrap) {
    for (const idx of MATRIX_ROWS.keys()) if (ownsJourney("host." + idx)) unavailable("host." + idx, "linux-private", "Private Linux network required");
  }
  assertCiIsolationPrerequisites(false);

  verifyPairwiseCoverage(SPLICE_CONVENTION_AXES, MATRIX_ROWS, isValidSpliceConventionRow);

  scratchRoot = mkdtempSync(join(tmpdir(), "splice-convention-matrix-"));
  bundle = buildMatrixSharedBundle(scratchRoot);

  if (!useBwrap) return;
  // Stage the read-only artifacts once for all private guests.
  const sharedRo = join(scratchRoot, "shared-ro");
  mkdirSync(join(sharedRo, "seatd"), { recursive: true });
  mkdirSync(join(sharedRo, "seatd-upstream"), { recursive: true });
  writeFileSync(join(sharedRo, "seatd", "seatd-pin.json"), readFileSync(bundle.seatdPinFile));
  // The bundle is already staged on this volume.
  linkSync(bundle.jarPath, join(sharedRo, "splice.jar"));
  copyFileSync(bundle.shimFile, join(sharedRo, "splice-launch"));
  chmodSync(join(sharedRo, "splice-launch"), 0o755);
  copyFileSync(bundle.installerPath, join(sharedRo, "install.sh"));
});

afterAll(() => {
  if (scratchRoot) rmSync(scratchRoot, { recursive: true, force: true });
});

if (ownsJourney("H2a") && process.platform === "linux" && !useBwrap) unavailable("H2a", "linux-private", "Requires private :3096");

test.skipIf(!useBwrap || !ownsJourney("H2a"))("H2a. XDG state, saved port, aliases and commented daemon header", () =>
  journey("H2a", "linux-private", async () => {
    const cell = createBwrapCellLayout("splice-combined-");
    try {
      const ctx = linuxContext(cell);
      seedCellTools(ctx);
      installSpliceFilesIntoHome(ctx);
      seedSeatdOnPath(ctx);
      const result = await runInBwrapCell({
        cell, repoRoot: bundle.repoRoot, script: `exec "${process.execPath}" "${transitions}" H2a`,
      });
      expect(result.code, result.stderr).toBe(0);
    } finally {
      cell.cleanup();
    }
  }), 180_000);

test.skipIf(!ownsJourney("H3a"))("H3a. Live request limits, route override, restart and failed save", () =>
  journey("H3a", "packaged", () => liveOverrides(bundle)), 120_000);

describe.skipIf(!ownsJourney("host.0"))("5-axis pairwise convention and drift matrix", () => {
  // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
  test("executes all 2-way covering cells with bounded concurrency and zero cross-cell interference", async () => {
    console.log(
      `convention-matrix: running ${MATRIX_ROWS.length} pairwise cells ` +
        `(platform=${process.platform}, isolation=${useBwrap ? "linux-private" : "portable"})`,
    );

    // Bound concurrent JVMs and offline mirrors.
    const concurrency = 4;
    let nextIdx = 0;
    const failures: string[] = [];

    const worker = async () => {
      for (;;) {
        const idx = nextIdx;
        nextIdx += 1;
        if (idx >= MATRIX_ROWS.length) return;
        const row = MATRIX_ROWS[idx]!;
        const label = rowLabel(idx, row);
        const t0 = performance.now();
        try {
          await journey("host." + idx, useBwrap ? "linux-private" : "portable",
            () => executeConventionCell(row), JSON.stringify(row));
          const ms = Math.round(performance.now() - t0);
          console.log(`  PASS ${label} (${ms} ms)`);
        } catch (err) {
          const msg = err instanceof Error ? err.message : String(err);
          console.error(`  FAIL ${label}:\n${msg}`);
          failures.push(`${label}\n${msg}`);
        }
      }
    };

    await Promise.all(Array.from({ length: concurrency }, () => worker()));

    if (failures.length > 0) {
      throw new Error(
        `${failures.length}/${MATRIX_ROWS.length} convention matrix cell(s) failed:\n\n` +
          failures.join("\n\n---\n\n"),
      );
    }
  }, 300_000);
});
