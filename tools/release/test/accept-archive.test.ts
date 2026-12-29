// `release accept` compares the documents a bundle ships with the copies inside splice.jar, so a damaged jar or a
// checksum list that contradicts itself has to be refused, and a valid jar has to be read whatever its comment holds.
// Each bundle here is synthetic and goes through the real command. A bundle whose documents all match is refused at the
// next check, for the seatd archives it does not carry: that is how a jar that was read right shows.
import { afterAll, describe, expect, test } from "bun:test";
import { chmodSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { createHash } from "node:crypto";
import { tmpdir } from "node:os";
import { join } from "node:path";

const REPO = join(import.meta.dir, "..", "..", "..");
const DOCUMENTS_MATCH = "required release asset missing";
const workspaces: string[] = [];
afterAll(() => {
  for (const dir of workspaces) rmSync(dir, { recursive: true, force: true });
});
function workspace(): string {
  const dir = mkdtempSync(join(tmpdir(), "release-archive-"));
  workspaces.push(dir);
  return dir;
}

const DOCUMENTS: Record<string, string> = {
  LICENSE: "abc",
  "THIRD_PARTY_NOTICES.md": "notices\n",
  "THIRD_PARTY_LICENSES.txt": "license texts\n",
  "PROVENANCE.md": "# Provenance\n",
  "bom.cdx.json": JSON.stringify({ bomFormat: "CycloneDX", specVersion: "1.6", serialNumber: "urn:uuid:synthetic", components: [{}] }),
  "dependency-licenses.json": JSON.stringify({ dependencies: [{ moduleName: "x" }] }),
};

/** A jar holding every document as it is, uncompressed. [record] changes one entry's directory record. */
function jar(comment = Buffer.alloc(0), record: (name: string, header: Buffer) => void = () => {}): Buffer {
  const local: Buffer[] = [];
  const central: Buffer[] = [];
  let offset = 0;
  for (const [document, text] of Object.entries(DOCUMENTS)) {
    const name = Buffer.from(`META-INF/${document}`);
    const body = Buffer.from(text);
    const header = Buffer.alloc(30);
    header.writeUInt32LE(0x04034b50, 0);
    header.writeUInt32LE(body.length, 18);
    header.writeUInt32LE(body.length, 22);
    header.writeUInt16LE(name.length, 26);
    local.push(header, name, body);
    const entry = Buffer.alloc(46);
    entry.writeUInt32LE(0x02014b50, 0);
    entry.writeUInt32LE(body.length, 20);
    entry.writeUInt32LE(body.length, 24);
    entry.writeUInt16LE(name.length, 28);
    entry.writeUInt32LE(offset, 42);
    record(document, entry);
    central.push(entry, name);
    offset += header.length + name.length + body.length;
  }
  const directory = Buffer.concat(central);
  const end = Buffer.alloc(22);
  end.writeUInt32LE(0x06054b50, 0);
  end.writeUInt16LE(Object.keys(DOCUMENTS).length, 8);
  end.writeUInt16LE(Object.keys(DOCUMENTS).length, 10);
  end.writeUInt32LE(directory.length, 12);
  end.writeUInt32LE(offset, 16);
  end.writeUInt16LE(comment.length, 20);
  return Buffer.concat([...local, directory, end, comment]);
}

/** `bun tools/release accept` on a bundle of [archive] and its documents, with [first] at the head of its checksums. */
function accept(archive: Buffer, first = "") {
  const dist = workspace();
  const files: Record<string, string | Buffer> = {
    ...DOCUMENTS,
    "splice.jar": archive,
    "splice-launch": '#!/bin/sh\nSPLICE_GATEWAY_VERSION="9.9.9"\nSPLICE_SHIM_VERSION="shim-5"\n',
    "install.sh": "true\n",
  };
  for (const [name, body] of Object.entries(files)) writeFileSync(join(dist, name), body);
  const sums = Object.keys(files).map((name) => `${createHash("sha256").update(readFileSync(join(dist, name))).digest("hex")}  ${name}\n`);
  writeFileSync(join(dist, "sha256sums.txt"), first + sums.join(""));
  const java = workspace();
  writeFileSync(join(java, "java"), "#!/bin/sh\necho splice 9.9.9\n");
  chmodSync(join(java, "java"), 0o755);
  const run = Bun.spawnSync([process.execPath, "tools/release", "accept", dist], {
    cwd: REPO,
    env: { ...process.env, PATH: `${java}:${process.env.PATH}` },
    stdout: "pipe",
    stderr: "pipe",
  });
  return { code: run.exitCode, output: `${run.stdout.toString()}${run.stderr.toString()}` };
}

describe("release accept reads splice.jar", () => {
  test("a comment that holds the end record's signature does not hide the entries", () => {
    const signature = Buffer.from([0x50, 0x4b, 0x05, 0x06]);
    // One byte longer than an end record, and exactly one: an empty directory that ends the file.
    for (const zeros of [19, 18]) {
      const run = accept(jar(Buffer.concat([signature, Buffer.alloc(zeros)])));
      expect(run.output).toContain(DOCUMENTS_MATCH);
      expect(run.code).toBe(1);
    }
  });

  test("a directory whose last record runs past its end is refused", () => {
    const run = accept(jar(undefined, (name, header) => {
      if (name === "dependency-licenses.json") header.writeUInt16LE(1, 32);
    }));
    expect(run.code).toBe(1);
    expect(run.output).toContain("central directory record 5 runs past the directory");
  });

  test("an uncompressed entry shorter than its directory says is refused, though its bytes match", () => {
    const run = accept(jar(undefined, (name, header) => {
      if (name === "LICENSE") header.writeUInt32LE(4, 24);
    }));
    expect(run.code).toBe(1);
    expect(run.output).toContain("LICENSE differs from META-INF/LICENSE in splice.jar");
    expect(run.output).toContain("stored in 3 bytes, the directory says 4");
  });
});

test("release accept refuses checksums that name a file twice", () => {
  expect(accept(jar()).output).toContain(DOCUMENTS_MATCH);
  const run = accept(jar(), `${"0".repeat(64)}  LICENSE\n`);
  expect(run.code).toBe(1);
  expect(run.output).toContain("sha256sums.txt names LICENSE twice");
});
