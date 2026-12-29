// `release accept` installs a bundle from a file, over every download channel and over a working install, then checks
// that broken bundles are refused. Its verdict decides what is published, so every check of that rehearsal has to be
// able to fail, and none may leave its sandboxes (each holds a release jar) in the temporary folder.
//
// The bundle's installer and launcher are stand-ins: they do what install.sh does as far as the rehearsal can see it.
// The bundle that behaves is accepted; each other one differs in the one line its test names.
import { afterAll, describe, expect, test } from "bun:test";
import { chmodSync, copyFileSync, mkdirSync, mkdtempSync, readFileSync, readdirSync, rmSync, writeFileSync } from "node:fs";
import { createHash } from "node:crypto";
import { tmpdir } from "node:os";
import { basename, dirname, join } from "node:path";
import { platformJar } from "../src/lib/sandbox.ts";
import { seatdFixture } from "./seatd-fixture.ts";

const REPO = join(import.meta.dir, "..", "..", "..");
const MINUTE = 60_000;
const workspaces: string[] = [];
afterAll(() => {
  for (const dir of workspaces) rmSync(dir, { recursive: true, force: true });
});
function workspace(name: string): string {
  const dir = mkdtempSync(join(tmpdir(), `accept-rehearsal-${name}-`));
  workspaces.push(dir);
  return dir;
}

const NO_HOST = "This splice artifact has no pinned native code-mode host for this machine; build with -Psplice.allPlatforms=true";
const OWN_JAR = platformJar();
const OTHER_JAR = "splice-elsewhere-cpu.jar";

const INSTALLER = `#!/usr/bin/env bash
set -euo pipefail
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
base=\${SPLICE_RELEASE_BASE_URL:-https://splice.torad.ai/download/\${SPLICE_VERSION:-latest}}
fetch() {
  curl -fsS -o "$2" "$base/$1" || { echo "splice: $base/$1 is not there to download" >&2; exit 1; }
}
sha() { { sha256sum "$1" 2>/dev/null || shasum -a 256 "$1"; } | cut -d' ' -f1; }
verify() {
  [ "$(awk -v n="$1" '$2 == n { print $1 }' "$work/sums")" = "$(sha "$2")" ] ||
    { echo "splice: sha256 verification FAILED for $1" >&2; exit 1; }
}
if [ -n "\${SPLICE_JAR:-}" ]; then
  cp "$SPLICE_JAR" "$work/jar"
  cp "$(dirname "$SPLICE_JAR")/splice-launch" "$work/launcher"
else
  fetch sha256sums.txt "$work/sums"
  jar=splice.jar
  if grep -q "  ${OWN_JAR ?? "none"}$" "$work/sums"; then jar=${OWN_JAR ?? "none"}; fi
  fetch "$jar" "$work/jar"
  verify "$jar" "$work/jar"
  fetch splice-launch "$work/launcher"
  verify splice-launch "$work/launcher"
fi
config=\${SPLICE_CONFIG:-$HOME/.config/splice/splice.toml}
mkdir -p "$(dirname "$config")"
touch "$config"
if grep -q elsewhere "$work/jar"; then
  if grep -q chatgpt-oauth "$config"; then
    printf '%s\\n' "splice: ${NO_HOST}" "splice: nothing was installed" >&2
    exit 1
  fi
  echo "splice: note: ${NO_HOST}"
fi
live=$SPLICE_SHARE_DIR
for file in splice.jar splice-launch; do [ ! -f "$live/$file" ] || cp "$live/$file" "$work/previous-$file"; done
cp "$work/jar" "$live/splice.jar"
cp "$work/launcher" "$live/splice-launch"
chmod +x "$live/splice-launch"
if ! java -jar "$live/splice.jar" install; then
  for file in splice.jar splice-launch; do [ ! -f "$work/previous-$file" ] || cp "$work/previous-$file" "$live/$file"; done
  echo "splice: command installation failed; previous installation restored" >&2
  exit 1
fi
[ -x "$SPLICE_BIN_DIR/splice" ] || { echo "splice: the installed command is missing or dangling" >&2; exit 1; }
mkdir -p "$live/seatd"
printf '#!/bin/sh\\necho SEATD_VERSION\\n' | tee "$live/seatd/seatd" >"$live/seatd/seatd-pipe"
chmod +x "$live/seatd/seatd" "$live/seatd/seatd-pipe"
ln -sf "$live/seatd/seatd" "$SPLICE_BIN_DIR/seatd"
echo "splice: installed 9.9.9"
`;

const LAUNCHER = `#!/bin/sh
SPLICE_GATEWAY_VERSION="9.9.9"
SPLICE_SHIM_VERSION="shim-5"
[ -z "\${SPLICE_STATE_DIR-}\${CLAUDEX_STATE_DIR-}" ] || { echo "splice: running on another install's state"; exit 1; }
case "$1" in
  version) echo "splice 9.9.9"; exit 0 ;;
  doctor) echo "✗ code mode: ${NO_HOST}"; exit 1 ;;
esac
`;

const JAVA = `#!/bin/sh
case "$*" in
  *" version") echo "splice 9.9.9"; exit 0 ;;
  *" install") ln -sf "$SPLICE_SHARE_DIR/splice-launch" "$SPLICE_BIN_DIR/splice" ;;
esac
`;

const DOCUMENTS: Record<string, string> = {
  LICENSE: "license\n",
  "THIRD_PARTY_NOTICES.md": "notices\n",
  "THIRD_PARTY_LICENSES.txt": "license texts\n",
  "PROVENANCE.md": "# Provenance\n",
  "bom.cdx.json": JSON.stringify({ bomFormat: "CycloneDX", specVersion: "1.6", serialNumber: "urn:uuid:synthetic", components: [{}] }),
  "dependency-licenses.json": JSON.stringify({ dependencies: [{ moduleName: "x" }] }),
};

/** An uncompressed jar of the documents, which accept compares with the ones beside it. */
function jarOfDocuments(): Buffer {
  const local: Buffer[] = [];
  const central: Buffer[] = [];
  let offset = 0;
  for (const [document, text] of Object.entries(DOCUMENTS)) {
    const name = Buffer.from(`META-INF/${document}`);
    const body = Buffer.from(text);
    const header = Buffer.alloc(30);
    header.writeUInt32LE(0x04034b50, 0);
    header.writeUInt16LE(name.length, 26);
    local.push(header, name, body);
    const entry = Buffer.alloc(46);
    entry.writeUInt32LE(0x02014b50, 0);
    entry.writeUInt32LE(body.length, 20);
    entry.writeUInt32LE(body.length, 24);
    entry.writeUInt16LE(name.length, 28);
    entry.writeUInt32LE(offset, 42);
    central.push(entry, name);
    offset += header.length + name.length + body.length;
  }
  const directory = Buffer.concat(central);
  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50, 0);
  end.writeUInt16LE(central.length / 2, 8);
  end.writeUInt16LE(central.length / 2, 10);
  end.writeUInt32LE(directory.length, 12);
  end.writeUInt32LE(offset, 16);
  return Buffer.concat([...local, directory, end]);
}

interface Change {
  /** which stand-in differs, the line it has, and the line it gets */
  readonly in: "installer" | "launcher" | "java";
  readonly from: string;
  readonly to: string;
}

/** One acceptance of a bundle whose stand-ins differ by [change]: its verdict, and the sandboxes it left behind. */
async function accept(change?: Change, options: { env?: Record<string, string>; relative?: boolean } = {}) {
  const root = workspace("root");
  const { pin, upstream } = seatdFixture(REPO, root);
  mkdirSync(join(root, "tools/release"), { recursive: true });
  writeFileSync(join(root, "tools/release/seatd.json"), JSON.stringify(pin));
  const standIn = (which: Change["in"], text: string): string => {
    if (change?.in !== which) return text;
    if (text.split(change.from).length !== 2) throw new Error(`the ${which} stand-in must hold ${change.from} once`);
    return text.replace(change.from, () => change.to);
  };

  const dist = join(root, "dist");
  mkdirSync(dist);
  const files: Record<string, string | Buffer> = {
    ...DOCUMENTS,
    "splice.jar": jarOfDocuments(),
    "splice-launch": standIn("launcher", LAUNCHER),
    "install.sh": standIn("installer", INSTALLER).replace("SEATD_VERSION", pin.version),
    ...(OWN_JAR === null ? {} : { [OWN_JAR]: "a jar for this machine\n", [OTHER_JAR]: "a jar for a machine elsewhere\n" }),
  };
  for (const [name, body] of Object.entries(files)) writeFileSync(join(dist, name), body);
  for (const { asset } of Object.values(pin.platforms)) copyFileSync(join(upstream, asset), join(dist, asset));
  const sha = (name: string) => createHash("sha256").update(readFileSync(join(dist, name))).digest("hex");
  writeFileSync(join(dist, "sha256sums.txt"), readdirSync(dist).map((name) => `${sha(name)}  ${name}\n`).join(""));

  const bin = join(root, "bin");
  mkdirSync(bin);
  writeFileSync(join(bin, "java"), standIn("java", JAVA));
  chmodSync(join(bin, "java"), 0o755);
  const temporary = join(root, "tmp");
  mkdirSync(temporary);
  const script =
    `import { accept } from ${JSON.stringify(join(REPO, "tools/release/src/commands/accept.ts"))};\n` +
    `process.exit(await accept([${JSON.stringify(options.relative ? basename(dist) : dist)}], ${JSON.stringify(root)}));`;
  const proc = Bun.spawn([process.execPath, "--eval", script], {
    cwd: dirname(dist),
    env: { ...process.env, SPLICE_EXPECTED_VERSION: "", SPLICE_RELEASE_EVIDENCE: "", TMPDIR: temporary, PATH: `${bin}:${process.env.PATH}`, ...options.env },
    stdout: "pipe",
    stderr: "pipe",
  });
  const [stdout, stderr, code] = await Promise.all([proc.stdout.text(), proc.stderr.text(), proc.exited]);
  return { code, output: `${stdout}${stderr}`, left: readdirSync(temporary).filter((name) => name.startsWith("release-accept-")) };
}

describe("release accept rehearses the install of a bundle", () => {
  test.concurrent("a bundle that installs, and refuses what it must, is accepted from a relative folder too", async () => {
    for (const relative of [false, true]) {
      const run = await accept(undefined, { relative });
      expect(run.output).toContain("release accept: OK (splice 9.9.9)");
      expect(run.code).toBe(0);
      expect(run.left).toEqual([]);
    }
  }, MINUTE);

  test.concurrent("what the caller exports for its own splice reaches neither the installer nor the installed command", async () => {
    for (const name of ["SPLICE_JAR", "SPLICE_CONFIG", "SPLICE_STATE_DIR", "CLAUDEX_STATE_DIR"]) {
      const run = await accept(undefined, { env: { [name]: "/proc/no/such/folder" } });
      expect(run.output, name).toContain("release accept: OK (splice 9.9.9)");
      expect(run.code, name).toBe(0);
    }
  }, MINUTE);

  const faults: Record<string, { change: Change; said: string; needsPlatformJar?: true }> = {
    "a jar that names its version and then fails": {
      change: { in: "java", from: 'echo "splice 9.9.9"; exit 0', to: 'echo "splice 9.9.9"; echo "no class Main" >&2; exit 1' },
      said: "no class Main",
    },
    "an installed command that names its version and then fails": {
      change: { in: "launcher", from: 'echo "splice 9.9.9"; exit 0', to: 'echo "splice 9.9.9"; exit 1' },
      said: "the installed splice version exited 1",
    },
    "an install that leaves its command dangling": {
      change: { in: "installer", from: 'echo "splice: installed 9.9.9"', to: 'ln -sfn /missing "$SPLICE_BIN_DIR/splice"' },
      said: "installed splice command is missing or dangling",
    },
    "a download that fails": {
      change: { in: "installer", from: "\nsha() {", to: '\ncase $base in https:*) echo "splice: no route"; exit 1 ;; esac\nsha() {' },
      said: "splice: no route",
    },
    "SPLICE_RELEASE_BASE_URL ignored for the public site": {
      change: { in: "installer", from: "\nfetch() {", to: "\ncase $base in https://example.invalid/*) base=https://splice.torad.ai/download/latest ;; esac\nfetch() {" },
      said: "remote install did not use the exact URLs under SPLICE_RELEASE_BASE_URL",
    },
    "a default install from another channel": {
      change: { in: "installer", from: "${SPLICE_VERSION:-latest}", to: "${SPLICE_VERSION:-newest}" },
      said: "default install did not use the exact stable latest URLs",
    },
    "a pinned install that takes the latest": {
      change: { in: "installer", from: "${SPLICE_VERSION:-latest}", to: "latest" },
      said: "v9.9.9 install did not use the exact version-pinned URLs",
    },
    "another machine's jar installed over a config it cannot serve": {
      change: { in: "installer", from: "grep -q chatgpt-oauth", to: "grep -q no-such-kind" },
      said: "was installed over a splice.toml with code mode on",
      needsPlatformJar: true,
    },
    "a doctor that does not name the code mode row": {
      change: { in: "launcher", from: "✗ code mode", to: "✓ code mode" },
      said: 'splice doctor did not say "✗ code mode"',
      needsPlatformJar: true,
    },
    "a doctor that names the failed row and succeeds": {
      change: { in: "launcher", from: `${NO_HOST}"; exit 1`, to: `${NO_HOST}"; exit 0` },
      said: "splice doctor failed its code mode row and exited 0",
      needsPlatformJar: true,
    },
    "a corrupt bundle refused only because a tool is missing": {
      change: { in: "installer", from: "splice: sha256 verification FAILED for $1", to: "splice: perl is missing" },
      said: "checksum mismatch failed for another reason",
    },
    "a bundle without a launcher refused only because a tool is missing": {
      change: { in: "installer", from: "splice: $base/$1 is not there to download", to: "splice: perl is missing" },
      said: "missing launcher failed for another reason",
    },
    "a failed install that does not say it restored the previous one": {
      change: { in: "installer", from: "; previous installation restored", to: "" },
      said: "post-commit install failure did not reach its rollback",
    },
  };
  for (const [name, { change, said, needsPlatformJar }] of Object.entries(faults)) {
    test.skipIf(needsPlatformJar === true && OWN_JAR === null).concurrent(`${name} is refused, and no sandbox is left`, async () => {
      const run = await accept(change);
      expect(run.output).toContain(said);
      expect(run.code).toBe(1);
      expect(run.left).toEqual([]);
    }, MINUTE);
  }
});
