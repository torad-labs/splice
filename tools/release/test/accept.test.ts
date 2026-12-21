// `release accept`'s bundle legs, each proven able to fail (checks/release/accept.sh:8-43 and its
// inline verifier's head until PR 6). The bundle here is SYNTHETIC — a real one needs a 71 MB fat jar
// and a full install rehearsal, which `release verify` runs; what is proven here is that every leg
// reds on its own mutant and that the legs before it were green when it did.
//
// `java` is faked on PATH the way tools/gate's slot tests fake gradlew: the jar's self-reported
// version is an input to these legs, not the thing under test.
import { afterAll, describe, expect, test } from "bun:test";
import { chmodSync, copyFileSync, mkdirSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createHash } from "node:crypto";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { layout } from "../../gate/src/lib/repo.ts";
import { seatdFixture } from "./seatd-fixture.ts";
import { stagedJourneyJar } from "../src/commands/accept.ts";
import { hash } from "../../gate/src/ci/files.ts";

const { repoRoot } = layout();
const CLI = join(repoRoot, "tools", "release", "index.ts");
const workspaces: string[] = [];
afterAll(() => {
  for (const dir of workspaces) rmSync(dir, { recursive: true, force: true });
});

const JAR_VERSION = "9.9.9";
const ASSETS = [
  "splice.jar", "splice-launch", "install.sh",
  "LICENSE", "THIRD_PARTY_NOTICES.md", "THIRD_PARTY_LICENSES.txt", "PROVENANCE.md",
  "bom.cdx.json", "dependency-licenses.json",
] as const;

/** A staged bundle in the shape the task writes, with `changes` applied before the sums are taken. */
function bundle(changes: Record<string, string> = {}, extra: Record<string, string> = {}): string {
  const dir = mkdtempSync(join(tmpdir(), "release-accept-"));
  workspaces.push(dir);
  const content: Record<string, string> = {
    "splice.jar": "not really a jar\n",
    "splice-launch": `#!/bin/sh\nSPLICE_GATEWAY_VERSION="${JAR_VERSION}"\nSPLICE_SHIM_VERSION="shim-5"\n`,
    "install.sh": "#!/usr/bin/env bash\ntrue\n",
    LICENSE: "license\n",
    "THIRD_PARTY_NOTICES.md": "notices\n",
    "THIRD_PARTY_LICENSES.txt": "license texts\n",
    "PROVENANCE.md": "# Provenance\n\nhow this was built\n",
    "bom.cdx.json": "{}\n",
    "dependency-licenses.json": '{"dependencies":[{"moduleName":"x"}]}\n',
    ...changes,
  };
  let sums = "";
  for (const asset of ASSETS) {
    writeFileSync(join(dir, asset), content[asset]!);
    sums += `${createHash("sha256").update(content[asset]!).digest("hex")}  ${asset}\n`;
  }
  writeFileSync(join(dir, "sha256sums.txt"), sums);
  for (const [name, body] of Object.entries(extra)) writeFileSync(join(dir, name), body);
  return dir;
}

test("staged journeys use the actual platform package, never the universal jar or a different build", () => {
  const dir = bundle({}, { "splice-linux-amd64.jar": "platform", "splice-darwin-aarch64.jar": "mac" });
  const linux = join(dir, "splice-linux-amd64.jar");
  const assets = {
    "splice.jar": hash(readFileSync(join(dir, "splice.jar"))),
    "splice-linux-amd64.jar": hash("platform"),
    "splice-darwin-aarch64.jar": hash("mac"),
  };
  expect(stagedJourneyJar(dir, assets, "linux")).toBe(linux);
  expect(stagedJourneyJar(dir, assets, "darwin")).toBe(join(dir, "splice-darwin-aarch64.jar"));
  expect(() => stagedJourneyJar(dir, { "splice.jar": assets["splice.jar"] }, "linux")).toThrow();
  writeFileSync(linux, "other");
  expect(() => stagedJourneyJar(dir, assets, "linux")).toThrow();
});

/** `java -jar <jar> version` answering for a bundle that has no real jar in it. */
function fakeJava(version = JAR_VERSION): string {
  const dir = mkdtempSync(join(tmpdir(), "release-accept-java-"));
  workspaces.push(dir);
  writeFileSync(join(dir, "java"), `#!${process.execPath}\nconsole.log("splice ${version}");\n`);
  chmodSync(join(dir, "java"), 0o755);
  return dir;
}

function accept(dist: string, options: { javaDir?: string; argv?: readonly string[]; root?: string } = {}) {
  const javaDir = options.javaDir ?? fakeJava();
  const command = options.root === undefined ? [CLI, "accept", ...(options.argv ?? [dist])] : [
    "--eval", `import { accept } from ${JSON.stringify(join(repoRoot, "tools/release/src/commands/accept.ts"))}; process.exit(await accept(${JSON.stringify([dist])}, ${JSON.stringify(options.root)}));`,
  ];
  const proc = Bun.spawnSync([process.execPath, ...command], {
    cwd: repoRoot,
    env: { ...Bun.env, PATH: `${javaDir}:${Bun.env.PATH ?? ""}`, SPLICE_EXPECTED_VERSION: "" },
    stdout: "pipe",
    stderr: "pipe",
  });
  return { code: proc.exitCode, output: `${proc.stdout.toString()}${proc.stderr.toString()}` };
}

/** Stored ZIP records keep the packaged-jar tests independent of java/jar and of any real build. */
function packagedBundle(dist: string, packagedLicense?: string): void {
  const entries = ["LICENSE", "THIRD_PARTY_NOTICES.md", "THIRD_PARTY_LICENSES.txt", "PROVENANCE.md", "bom.cdx.json", "dependency-licenses.json"]
    .map((name) => ({
      name: "META-INF/" + name,
      body: name === "LICENSE" && packagedLicense !== undefined
        ? Buffer.from(packagedLicense)
        : readFileSync(join(dist, name)),
    }));
  const local: Buffer[] = [];
  const central: Buffer[] = [];
  let offset = 0;
  for (const entry of entries) {
    const name = Buffer.from(entry.name);
    const header = Buffer.alloc(30);
    header.writeUInt32LE(0x04034b50, 0);
    header.writeUInt16LE(20, 4);
    header.writeUInt32LE(entry.body.length, 18);
    header.writeUInt32LE(entry.body.length, 22);
    header.writeUInt16LE(name.length, 26);
    local.push(header, name, entry.body);
    const record = Buffer.alloc(46);
    record.writeUInt32LE(0x02014b50, 0);
    record.writeUInt16LE(20, 6);
    record.writeUInt32LE(entry.body.length, 20);
    record.writeUInt32LE(entry.body.length, 24);
    record.writeUInt16LE(name.length, 28);
    record.writeUInt32LE(offset, 42);
    central.push(record, name);
    offset += header.length + name.length + entry.body.length;
  }
  const directory = Buffer.concat(central);
  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50, 0);
  end.writeUInt16LE(entries.length, 8);
  end.writeUInt16LE(entries.length, 10);
  end.writeUInt32LE(directory.length, 12);
  end.writeUInt32LE(offset, 16);
  writeFileSync(join(dist, "splice.jar"), Buffer.concat([...local, directory, end]));
  writeFileSync(join(dist, "sha256sums.txt"), ASSETS.map((asset) =>
    createHash("sha256").update(readFileSync(join(dist, asset))).digest("hex") + "  " + asset + "\n").join(""));
}

function jarFixture(withRuntime = true) {
  const root = mkdtempSync(join(tmpdir(), "release-jar-"));
  workspaces.push(root);
  const dist = bundle({ "bom.cdx.json": JSON.stringify({
    bomFormat: "CycloneDX", specVersion: "1.6", serialNumber: "urn:uuid:synthetic", components: [{}],
  }) });
  packagedBundle(dist);
  const { pin, upstream } = seatdFixture(repoRoot, root);
  mkdirSync(join(root, "tools/release"), { recursive: true });
  writeFileSync(join(root, "tools/release/seatd.json"), JSON.stringify(pin));
  if (withRuntime) {
    const sums = join(dist, "sha256sums.txt");
    for (const { asset, sha256 } of Object.values(pin.platforms)) {
      copyFileSync(join(upstream, asset), join(dist, asset));
      writeFileSync(sums, sha256 + "  " + asset + "\n", { flag: "a" });
    }
  }
  return { root, dist };
}

describe("release accept", () => {
  test("accept requires the runtime even without a command-line flag", () => {
    const fixture = jarFixture(false);
    const run = accept(fixture.dist, { root: fixture.root });
    expect(run.code).toBe(1);
    expect(run.output).toContain("required release asset missing");
  });

  test("a jar whose sidecars match its own entries reaches installation", () => {
    const fixture = jarFixture();
    const run = accept(fixture.dist, { root: fixture.root });
    expect(run.code).toBe(1); // The synthetic installer deliberately installs no command.
    expect(run.output).toContain("installed splice command is missing or dangling");
  });

  test("a dependency license winning the jar resource fails even with matching checksums", () => {
    const fixture = jarFixture(false);
    packagedBundle(fixture.dist, "synthetic dependency Apache license\n");
    const run = accept(fixture.dist, { root: fixture.root });
    expect(run.code).toBe(1);
    expect(run.output).toContain("LICENSE differs from META-INF/LICENSE in splice.jar");
    expect(run.output).not.toContain("installed splice command");
  });

  test("the argv it does not take is refused", () => {
    expect(accept("", { argv: ["--nope"] }).output).toContain("unknown argument --nope");
    expect(accept("", { argv: ["a", "b"] }).output).toContain("one dist directory, got a second");
    expect(accept("", { argv: ["--version"] }).output).toContain("--version needs the version");
  });

  test("a bundle without third-party notices is refused even if the manifest omits them", () => {
    const dist = bundle();
    rmSync(join(dist, "THIRD_PARTY_NOTICES.md"));
    const sums = join(dist, "sha256sums.txt");
    writeFileSync(sums, readFileSync(sums, "utf8").replace(/^.*  THIRD_PARTY_NOTICES\.md\n/m, ""));
    const run = accept(dist);
    expect(run.code).toBe(1);
    expect(run.output).toContain("THIRD_PARTY_NOTICES.md is missing from the release");
  });

  test("a missing manifest reports as EMPTY", () => {
    const dir = bundle();
    rmSync(join(dir, "sha256sums.txt"));
    const run = accept(dir);
    expect(run.code).toBe(1);
    expect(run.output).toContain("missing or EMPTY");
    expect(run.output).toContain("sha256sums.txt");
  });

  // DR-25 redo: `-f` accepted zero-byte artifacts whose checksums were computed AFTER truncation.
  test("a zero-byte artifact is EMPTY, not merely present", () => {
    const dir = bundle({ "PROVENANCE.md": "" });
    const run = accept(dir);
    expect(run.code).toBe(1);
    expect(run.output).toContain("missing or EMPTY");
    expect(run.output).toContain("PROVENANCE.md");
  });

  test("a non-empty PLACEHOLDER provenance fails the semantic floor", () => {
    const run = accept(bundle({ "PROVENANCE.md": "placeholder\n" }));
    expect(run.code).toBe(1);
    expect(run.output).toContain("PROVENANCE.md does not open with the provenance header");
  });

  test("the launcher and the jar must agree on a version", () => {
    const dir = bundle({
      "splice-launch": '#!/bin/sh\nSPLICE_GATEWAY_VERSION="0.0.1"\nSPLICE_SHIM_VERSION="shim-5"\n',
    });
    const run = accept(dir);
    expect(run.code).toBe(1);
    expect(run.output).toContain(`launcher expects gateway 0.0.1 but jar is ${JAR_VERSION}`);
  });

  // The shim marker is a plain sh assignment as of shim-19; the old Node spelling must not be readable by accident, or
  // two blanks would compare equal and the leg above would pass on a shim it never read.
  test("a shim with no sh marker fails the version comparison rather than passing it", () => {
    const dir = bundle({ "splice-launch": '#!/usr/bin/env node\nconst SPLICE_GATEWAY_VERSION = "9.9.9";\n' });
    expect(accept(dir).output).toContain(`launcher expects gateway undefined but jar is ${JAR_VERSION}`);
  });

  test("a checksum that is not the file's own fails", () => {
    const dir = bundle();
    writeFileSync(join(dir, "LICENSE"), "tampered\n");
    const run = accept(dir);
    expect(run.code).toBe(1);
    expect(run.output).toContain("LICENSE: FAILED");
    expect(run.output).toContain("did NOT match");
  });

  // The old leg compared the manifest's LINE COUNT to a hand copy of the asset list — a
  // denominator taken from the list being checked (§24). The directory is the denominator now.
  test("a staged file the manifest does not cover fails the coverage leg", () => {
    const dir = bundle({}, { "EXTRA-README.md": "stray\n" });
    const run = accept(dir);
    expect(run.code).toBe(1);
    expect(run.output).toContain("sha256sums.txt does not cover the exact asset set");
  });

  // POSITIVE CONTROL for every leg above: the same bundle, unmutated, gets past all of them and
  // fails at the NEXT one — so none of the reds above was the bundle being broken in general.
  test("an unmutated bundle passes every leg above and reds on the SBOM", () => {
    const run = accept(bundle());
    expect(run.code).toBe(1);
    expect(run.output).toContain("SBOM is not a non-empty CycloneDX document");
  });
});
