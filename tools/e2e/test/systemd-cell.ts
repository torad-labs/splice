import { randomUUID } from "node:crypto";
import { copyFileSync, existsSync, linkSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { layout } from "../../gate/src/lib/repo.ts";
import { createBwrapCellLayout, runInBwrapCell } from "../src/matrix/cell-runner.ts";
import type { InCellMockManifest } from "../src/matrix/in-cell-mocks.ts";
import { journeyAssets } from "../src/matrix/journey-results.ts";
import { buildMatrixSharedBundle, seedCellTools } from "../src/matrix/seeders.ts";
import { jarFingerprint } from "./recut-rehearsal.ts";
import { distinctRelease, previousRelease, type Release } from "./systemd-releases.ts";

const shared = "/tmp/.shared-bundle";
type Hub = { front: string; holder: string };
export function hubPair(): Hub | undefined {
  const context = journeyAssets();
  if (context) return context.front && context.holder ? { front: context.front, holder: context.holder } : undefined;
  const { repoRoot, buildRoot } = layout();
  const native = join(buildRoot, "integrations/mcp-hub/build/bin/linuxX64");
  const shipped = join(repoRoot, "tools/release/mcp-hub");
  return [
    {
      front: join(native, "frontReleaseExecutable/splice-mcp-front.kexe"),
      holder: join(native, "holderReleaseExecutable/splice-mcp-holder.kexe"),
    },
    { front: join(shipped, "splice-mcp-front"), holder: join(shipped, "splice-mcp-holder") },
  ].find(({ front, holder }) => existsSync(front) && existsSync(holder));
}

export interface CellOptions {
  sockets?: boolean;
  legacy?: boolean;
  antigravity?: boolean;
  previous?: "stable" | "recut";
  distinct?: boolean;
  hub?: Hub | undefined;
}

export class SupervisorCells {
  private readonly root = mkdtempSync(join(tmpdir(), "splice-systemd-"));
  private readonly dir = join(this.root, "shared-ro");
  private readonly bundle = buildMatrixSharedBundle(this.root);
  private readonly fingerprint: Promise<string>;
  private distinct?: Promise<Release>;

  constructor() {
    const { jarPath, shimFile, installerPath } = this.bundle;
    mkdirSync(join(this.dir, "seatd-upstream"), { recursive: true });
    copyFileSync(this.bundle.seatdPinFile, join(this.dir, "seatd-pin.json"));
    linkSync(jarPath, join(this.dir, "splice.jar"));
    copyFileSync(shimFile, join(this.dir, "splice-launch"));
    copyFileSync(installerPath, join(this.dir, "install.sh"));
    this.fingerprint = jarFingerprint(jarPath);
  }

  cleanup() {
    rmSync(this.root, { recursive: true, force: true });
  }

  async run(script: string, options: CellOptions) {
    const bundle = this.bundle;
    const fingerprint = await this.fingerprint;
    const candidate = options.distinct
      ? await (this.distinct ??= distinctRelease(bundle, this.root, this.dir)) : undefined;
    const previous = options.previous ? await previousRelease(options.previous, bundle, this.dir) : undefined;
    if (previous?.fingerprint === fingerprint || candidate?.fingerprint === fingerprint) {
      throw new Error("The two releases have indistinguishable serving builds");
    }
    if (options.hub) {
      copyFileSync(options.hub.front, join(this.dir, "splice-mcp-front"));
      copyFileSync(options.hub.holder, join(this.dir, "splice-mcp-holder"));
    }

    const cell = createBwrapCellLayout("splice-sd-cell-");
    try {
      seedCellTools({
        ...cell, bundle, hostDesktopBinDir: cell.hostOptClaude, guestEtcClaudeCode: "/etc/claude-code",
      });
      const out = cell.guestOut;
      const manifest: InCellMockManifest = {
        jarPath: shared + "/splice.jar",
        shimFile: shared + "/splice-launch",
        installerPath: shared + "/install.sh",
        gatewayVersion: bundle.gatewayVersion,
        // A separate CDN alias, never the reported version of the same-version recut.
        previousVersion: options.previous === "recut" ? "0.0.0-recut" : previous?.version ?? bundle.previousVersion,
        ...(previous && { previousJarPath: shared + "/previous.jar", previousShimFile: shared + "/previous-launch" }),
        ...(candidate && {
          candidateVersion: candidate.version, candidateJarPath: shared + "/candidate.jar",
          candidateShimFile: shared + "/candidate-launch",
        }),
        seatdAssets: Object.fromEntries(Object.entries(bundle.seatdAssets).map(([asset, info]) =>
          [asset, { path: shared + "/seatd-upstream/" + asset, sha256: info.sha256 }])),
        holdTimeoutMs: 25_000,
        holdDir: out + "/holds",
        readyFile: out + "/mocks-ready.json",
        requestsFile: out + "/mocks-requests.log",
      };
      writeFileSync(join(cell.hostOut, "manifest.json"), JSON.stringify(manifest));
      const res = await runInBwrapCell({
        cell, repoRoot: bundle.repoRoot, withSystemdUser: true,
        roBinds: [
          { src: this.dir, dest: shared },
          { src: bundle.seatdArchiveDir, dest: shared + "/seatd-upstream" },
        ],
        env: {
          OUT: out, SHARED: shared, WIRE: cell.guestTools + "/claude", MOCK: bundle.inCellMocksScript,
          REHEARSAL: join(import.meta.dir, "recut-rehearsal.ts"),
          GEMINI_DRIVER: join(import.meta.dir, "gemini-handover-driver.ts"),
          GEMINI_ACP: join(import.meta.dir, "gemini-handover-acp.ts"),
          A: bundle.gatewayVersion, FP_A: fingerprint,
          B: candidate?.version ?? "", FP_B: candidate?.fingerprint ?? "",
          PREV: previous?.version ?? "", FP_PREV: previous?.fingerprint ?? "",
          PREV_INSTALLER: shared + (options.previous === "stable" ? "/previous-install.sh" : "/install.sh"),
          LEGACY: options.legacy ? "yes" : "no", INHERITED: options.sockets === false ? "no" : "yes",
          ANTIGRAVITY: options.antigravity ? "yes" : "no",
          SID: randomUUID(), OTHER: randomUUID(), FRESH: randomUUID(),
          NONCE: randomUUID(), OTHER_NONCE: randomUUID(),
        },
        script: prelude + script,
        // Ends a cell that hangs. A slow runner has needed four times the usual minute and a half.
        timeoutMs: 900_000,
      });
      if (res.code !== 0) {
        const managerLog = join(cell.hostOut, "systemd-user.err");
        const message = existsSync(managerLog) ? readFileSync(managerLog, "utf8").slice(-1000) : "";
        throw new Error(`systemd cell exited ${res.code}: ${res.stderr.slice(-1500)}\n${message}`);
      }
    } finally {
      cell.cleanup();
    }
  }
}

// Only the private manager sees these units. No supervisor/unit, path or port override at boot.
const prelude = String.raw`#!/bin/bash
set -Eeuo pipefail
umask 022
trap 'echo "supervisor assertion failed at guest line $LINENO" >&2' ERR
fail() { echo "$*" >&2; exit 1; }
await_file() {
  for _ in $(seq 1 500); do test ! -f "$1" || return 0; sleep .05; done
  fail "not observed: $1"
}
gone() {
  for _ in $(seq 1 200); do test -e "/proc/$1" || return 0; sleep .05; done
  fail "daemon $1 did not exit"
}
export JAVA_TOOL_OPTIONS="-Djdk.console=java.base -Dsplice.seatdPinFile=$SHARED/seatd-pin.json"
"$SPLICE_BUN" "$MOCK" "$OUT/manifest.json" &
mock=$!
cleanup() {
  touch "$OUT/continue"
  systemctl --user stop splice.service splice-control.socket 'splice-head-*.socket' splice-mcp-front.service splice-mcp-front.socket 2>/dev/null || true
  kill -TERM "$mock" 2>/dev/null || true
  wait "$mock" 2>/dev/null || true
}
trap cleanup EXIT
await_file "$OUT/mocks-ready.json"
read -r LATEST_URL PREV_URL BROKEN_URL CHAT_URL RESP_URL B_URL < <("$SPLICE_BUN" -e '
  const m = JSON.parse(await Bun.file(process.argv[1]).text());
  console.log(m.latestUrl, m.previousUrl, m.brokenUrl, m.chatBaseUrl, m.responsesBaseUrl, m.candidateUrl ?? "")
' "$OUT/mocks-ready.json")
HOLDS="$OUT/holds"
export SPLICE_E2E_HOLD_DIR="$HOLDS"
STATE="$HOME/.splice/state"
SHARE="$HOME/.local/share/splice"
RELEASES="$SHARE/releases"
UNITS="$HOME/.local/share/systemd/user"
DROPIN="$HOME/.config/systemd/user/splice.service.d"
SOCKETS="splice-control.socket splice-head-mockchat.socket splice-head-claudex.socket"
MODEL=claude-mockchat--mock-chat
HELLO="Chunk-1 Hello from the matrix mock. END"
mkdir -p "$HOME/work" "$DROPIN" "$HOME/.config/splice"
cd "$HOME/work"
if test "$LEGACY" = yes; then
  STATE="$HOME/.claude-codex/state"
  mkdir -p "$STATE"
  (umask 077; cat /proc/sys/kernel/random/uuid >"$STATE/mgmt-key")
fi

install_release() {
  local installer="$SHARED/install.sh"
  if test "$#" = 2; then installer=$2; fi
  cat "$installer" | SPLICE_RELEASE_BASE_URL="$1" bash >"$OUT/install.log" 2>&1
}
upgrade_b() {
  SPLICE_RELEASE_BASE_URL="$B_URL" splice upgrade --to "v$B" --now </dev/null >"$OUT/upgrade.log" 2>&1
}

# Identify the actual LISTEN row for each endpoint, not an arbitrary open descriptor. The JVM
# may use an IPv4-mapped IPv6 socket when it binds itself.
listener() {
  local port
  port=$(printf '%04X' "$1")
  awk -v p="$port" -v port="$1" '
    $4=="0A" && $2 ~ (":" p "$") {print $10; n++}
    END {if (n!=1) {printf "expected one listener on :%d, found %d\n", port, n > "/dev/stderr"; exit 1}}
  ' /proc/net/tcp /proc/net/tcp6
}
# $1 pid, $2 port, $3 the listener's inode. Connections close while this scans, so the reader must walk past a
# descriptor that is gone. find does; the readlink of uutils (Ubuntu 26.04) stops at the first such argument of a glob.
owns() {
  local held
  held=$(find "/proc/$1/fd" -lname "socket:\[$3\]" 2>/dev/null || true)
  test -n "$held" || fail "$(ls -l "/proc/$1/fd" 2>&1)"$'\n'"pid $1 does not hold :$2 (inode $3)"
}
serving() {
  systemctl --user is-active --quiet splice.service
  MAIN=$(systemctl --user show -p MainPID --value splice.service)
  PID=$("$SPLICE_BUN" -e '
    const { servingDaemon } = await import(process.env.REHEARSAL);
    const [state, version, fingerprint] = process.argv.slice(1);
    const d = await servingDaemon(3096, state);
    const deadline = Date.now() + 15000;
    // The answer and its body, each time within what is left of the one deadline.
    const health = async () => (await fetch("http://127.0.0.1:3096/health",
      { signal: AbortSignal.timeout(Math.max(1, deadline - Date.now())) })).json();
    let h = await health();
    while (!h.ok && h.pid === d.pid && Date.now() < deadline) {
      await Bun.sleep(100);
      h = await health();
    }
    if (d.pid <= 0 || d.pid !== h.pid || !h.ok || d.version !== version || d.fingerprint !== fingerprint)
      throw new Error("Unexpected serving generation: " + JSON.stringify(d));
    if (h.heads !== 2 || h.readyHeads !== 2)
      throw new Error("Expected both configured heads, got " + Number(h.readyHeads) + "/" + Number(h.heads));
    console.log(d.pid);
  ' "$STATE" "$1" "$2")
  if test "$INHERITED" = yes; then
    test "$(awk '/^PPid:/ {print $2}' "/proc/$PID/status")" = "$MAIN"
    for unit in $SOCKETS; do systemctl --user is-active --quiet "$unit"; done
  else
    test "$MAIN" = "$PID"
    for unit in $SOCKETS; do
      if systemctl --user is-active --quiet "$unit"; then fail "$unit unexpectedly active"; fi
    done
  fi
  LISTENERS=""
  for port in 3096 3104 3105; do
    ino=$(listener "$port")
    owns "$PID" "$port" "$ino"
    if test "$INHERITED" = yes; then owns "$MAIN" "$port" "$ino"; fi
    LISTENERS="$LISTENERS $ino"
  done
  if test "$LEGACY" = yes; then test ! -e "$HOME/.splice/state/mgmt-key"; fi
}

boot() {
  local agy_line=""
  if test "$ANTIGRAVITY" = yes; then
    agy_line="antigravity = true"
    mkdir -p "$HOME/.local/bin" "$STATE"
    cat >"$HOME/.local/bin/agy" <<AGY_EOF
#!/bin/sh
exec "$SPLICE_BUN" "$GEMINI_ACP" "\$@"
AGY_EOF
    chmod 755 "$HOME/.local/bin/agy"
    DESKTOP_KEY=$(cat /proc/sys/kernel/random/uuid)
    export DESKTOP_KEY STATE
    (umask 077; printf '{"on":true}' >"$STATE/desktop.json"; printf '%s' "$DESKTOP_KEY" >"$STATE/desktop-key")
    systemctl --user import-environment PATH
  fi
  cat >"$HOME/.config/splice/splice.toml" <<EOF
[daemon]
auto_update = false
$agy_line

[providers.mockchat]
dialect = "openai-chat"
base_url = "$CHAT_URL"
auth = { kind = "api-key", env = "E2E_MATRIX_KEY" }
[[providers.mockchat.models]]
id = "mock-chat"
label = "Supervised Mock Chat"
context_window = 128000

[providers.codex]
dialect = "openai-responses"
base_url = "$RESP_URL"
auth = { kind = "api-key", env = "E2E_MATRIX_KEY" }
[[providers.codex.models]]
id = "gpt-5-codex"
context_window = 272000

[heads.mockchat]
provider = "mockchat"
port = 3104
discovery_prefix = "claude-mockchat--"
pinned_model = "mock-chat"

[heads.claudex]
provider = "codex"
port = 3105
discovery_prefix = "claude-codex--"
pinned_model = "gpt-5-codex"
EOF
  chmod 600 "$HOME/.config/splice/splice.toml"
  install_release "$1" "$PREV_INSTALLER"
  cat /proc/sys/kernel/random/uuid | splice key set E2E_MATRIX_KEY --stdin >"$OUT/key.log" 2>&1
  splice restart </dev/null >"$OUT/cold.log" 2>&1
  if test "$INHERITED" = yes; then
    splice restart </dev/null >"$OUT/sockets.log" 2>&1
  fi
  serving "$2" "$3"
}

# The real wire client streams stdout and exits successfully only after one valid terminal and EOF.
chat() { claude-splice --model "$MODEL" "$@"; }
reply() {
  local actual
  actual=$(sed 's/[[:space:]]*$//' "$1")
  test "$actual" = "$2" || fail "unexpected or repeated reply in $1"
}
turn() {
  local expected=$1
  shift
  chat "$@" >"$OUT/turn.out" 2>"$OUT/turn.err"
  reply "$OUT/turn.out" "$expected"
}
remember() {
  cp "$STATE/mgmt-key" "$HOME/original-key"
  turn "Remembered. END" --session-id "$SID" -p "SCENARIO:remember:$NONCE"
}
recall() {
  cmp -s "$STATE/mgmt-key" "$HOME/original-key"
  turn "Recall:$NONCE. END" --resume "$SID" -p "SCENARIO:recall"
}
`;
