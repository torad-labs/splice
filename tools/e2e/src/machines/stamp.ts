// A build that says it is the release it is upgrading from is never taken: the launcher sees the version it already
// has and leaves the running daemon alone. Until the checkout's own version is past every published release, the
// build under test is stamped with the next patch version for such a row. The stamp rewrites the version where
// Kotlin inlined it (Versions.kt declares constants) and in the launcher's marker, in a copy; the code is the same,
// and a receipt says both what the checkout called itself and what it was stamped as.
import { existsSync, mkdtempSync, readFileSync, realpathSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { dirname, join } from "node:path";
import { type Candidate, sha256 } from "./releases.ts";

function jarTool(): string {
  const java = Bun.which("java");
  const macHome = process.platform === "darwin" ? Bun.spawnSync(["/usr/libexec/java_home"]).stdout.toString().trim() : "";
  const found = [
    Bun.env.JAVA_HOME ? join(Bun.env.JAVA_HOME, "bin", "jar") : "",
    macHome ? join(macHome, "bin", "jar") : "",
    java ? join(dirname(realpathSync(java)), "jar") : "",
    Bun.which("jar") ?? "",
  ].find((path) => path !== "" && existsSync(path));
  if (!found) throw new Error("machines: the jar tool of a JDK is needed to stamp a build; set JAVA_HOME");
  return found;
}

function must(argv: string[]): void {
  const ran = Bun.spawnSync(argv, { stdout: "ignore", stderr: "pipe" });
  if (ran.exitCode !== 0) throw new Error(`machines: ${argv[0]} failed while stamping: ${ran.stderr.toString().trim()}`);
}

/** The version a build is stamped with to upgrade from a release that has the same one: its next patch. */
export function nextPatch(version: string): string {
  const match = /^(\d+)\.(\d+)\.(\d+)$/.exec(version);
  if (!match || match[3] === "9") throw new Error(`machines: cannot stamp a build that calls itself ${version}`);
  return `${match[1]}.${match[2]}.${Number(match[3]) + 1}`;
}

/** `staged`, rewritten in place to say it is `version`. The same width is required: class files hold the length. */
export function stamp(staged: Candidate, version: string): Candidate & { readonly stampedFrom: string } {
  const from = staged.version;
  if (from.length !== version.length) throw new Error(`machines: ${from} cannot be stamped as ${version}: the lengths differ`);
  const jar = join(staged.dir, "splice.jar");
  const classes = mkdtempSync(join(tmpdir(), "stamp-classes-"));
  try {
    must(["unzip", "-qq", jar, "splice/*.class", "-d", classes]);
    const update = [jarTool(), "--update", "--file", jar];
    for (const name of new Bun.Glob("splice/**/*.class").scanSync(classes)) {
      const bytes = readFileSync(join(classes, name));
      let at = bytes.indexOf(from);
      if (at === -1) continue;
      for (; at !== -1; at = bytes.indexOf(from, at + from.length)) bytes.write(version, at, "ascii");
      writeFileSync(join(classes, name), bytes);
      update.push("-C", classes, name);
    }
    if (update.length === 4) throw new Error(`machines: no class in ${jar} carries the version ${from}`);
    must(update);
  } finally {
    rmSync(classes, { recursive: true, force: true });
  }
  const shim = join(staged.dir, "splice-launch");
  const marker = `SPLICE_GATEWAY_VERSION="${from}"`;
  const source = readFileSync(shim, "utf8");
  if (!source.includes(marker)) throw new Error(`machines: ${shim} has no ${marker}`);
  writeFileSync(shim, source.replace(marker, `SPLICE_GATEWAY_VERSION="${version}"`));
  const sums = new Map(staged.sums);
  for (const name of ["splice.jar", "splice-launch"]) sums.set(name, sha256(readFileSync(join(staged.dir, name))));
  writeFileSync(join(staged.dir, "sha256sums.txt"), [...sums].map(([name, sum]) => `${sum}  ${name}\n`).join(""));
  return { ...staged, version, sums, stampedFrom: from };
}
