/**
 * `e2e machines [--list] [--row ID]... [--jar PATH --shim PATH] [--out DIR] [--slow]`: prove an upgrade on real
 * machines.
 *
 * Each row boots a clean virtual machine, installs a published release with that release's own installer, shapes
 * and uses the install as a person would against provider stand-ins, upgrades it to the build under test, and
 * writes a receipt: what was there before, what is there after, what the person was shown, and a verdict per
 * assertion. Nothing of the computer that runs it is used: no config, login or key.
 *
 *   --list     Print the rows and run nothing.
 *   --row ID   Run this row (repeatable). Without it every row runs.
 *   --jar, --shim  The build under test. Default: this checkout's app/build/libs/app-all.jar and its launcher;
 *              on a Mac build the jar with -Psplice.allPlatforms=true, since the machines are Linux.
 *   --out DIR  Where receipts go. Default: tools/e2e/receipts/machines/<tree>.
 *   --slow     Run without KVM or Hypervisor.framework (software emulation; many minutes a row).
 *
 * Exits 0 only when every row it ran passed.
 */
import { existsSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { layout } from "../../../gate/src/lib/repo.ts";
import { detectHost } from "../machines/host.ts";
import { ensureGolden } from "../machines/image.ts";
import { type Candidate, candidate, checkoutTree, parseSums, published } from "../machines/releases.ts";
import { type Bench, type Row, runRow } from "../machines/row.ts";
import { nextPatch, stamp } from "../machines/stamp.ts";

export const usage = "machines [--list] [--row ID]... [--jar P --shim P] [--out DIR] [--slow]   upgrade proofs on virtual machines";

/** The rows. The scenario matrix replaces this list with a table of every install shape. */
export const ROWS: readonly Row[] = [
  {
    id: "linux-0.9.0-gateway-idle",
    from: "v0.9.0",
    sees: ["activated\\s+{to}", "daemon\\s+restarted, serving {to}"],
  },
];

/** The stamped copy of a build, kept by the jar's checksum: rewriting a jar this size takes over a minute. */
function stampedBuild(cache: string, build: Candidate, given: { jar?: string; shim?: string }): ReturnType<Bench["stamped"]> {
  const version = nextPatch(build.version);
  const dir = join(cache, "stamped", `${build.jarSha256.slice(0, 16)}-${version}`);
  const done = join(dir, "stamped-from");
  if (existsSync(done)) {
    const sums = parseSums(readFileSync(join(dir, "sha256sums.txt"), "utf8"));
    return { ...build, dir, version, sums, stampedFrom: readFileSync(done, "utf8") };
  }
  const stamped = stamp(candidate(dir, given), version);
  writeFileSync(done, stamped.stampedFrom);
  return stamped;
}

interface Options {
  list: boolean;
  slow: boolean;
  rows: string[];
  jar?: string;
  shim?: string;
  out?: string;
}

function parse(argv: string[]): Options | string {
  const options: Options = { list: false, slow: false, rows: [] };
  for (let at = 0; at < argv.length; at++) {
    const arg = argv[at]!;
    const value = () => argv[++at];
    if (arg === "--list") options.list = true;
    else if (arg === "--slow") options.slow = true;
    else if (arg === "--row" || arg === "--jar" || arg === "--shim" || arg === "--out") {
      const given = value();
      if (given === undefined) return `${arg} needs a value`;
      if (arg === "--row") options.rows.push(given);
      else options[arg.slice(2) as "jar" | "shim" | "out"] = given;
    } else return `unknown argument "${arg}"`;
  }
  if ((options.jar === undefined) !== (options.shim === undefined)) return "--jar and --shim go together";
  const unknown = options.rows.filter((id) => !ROWS.some((row) => row.id === id));
  if (unknown.length > 0) return `no such row: ${unknown.join(", ")} (see --list)`;
  return options;
}

export async function machines(argv: string[]): Promise<number> {
  if (argv.includes("--help") || argv.includes("-h")) {
    console.log(`usage: bun tools/e2e ${usage}`);
    return 0;
  }
  const options = parse(argv);
  if (typeof options === "string") {
    console.error(`e2e machines: ${options}`);
    return 2;
  }
  if (options.list) {
    for (const row of ROWS) console.log(`${row.id}\tfrom ${row.from}`);
    return 0;
  }
  const host = detectHost({ allowSlow: options.slow });
  if (host instanceof Error) {
    console.error(host.message);
    return 2;
  }
  const say = (line: string) => console.log(line);
  const golden = await ensureGolden(host, say);
  const given = options.jar && options.shim ? { jar: options.jar, shim: options.shim } : {};
  const out = options.out ?? join(layout().repoRoot, "tools/e2e/receipts/machines", checkoutTree().slice(0, 12));
  const build = candidate(join(out, "build", "candidate"), given);
  let stamped: ReturnType<Bench["stamped"]> | undefined;
  const bench: Bench = {
    host, golden, candidate: build, out, say,
    stamped: () => stamped ??= stampedBuild(host.cache, build, given),
    release: (tag) => published(host, tag),
  };
  const rows = options.rows.length > 0 ? ROWS.filter((row) => options.rows.includes(row.id)) : ROWS;
  say(`build under test: ${build.version}, tree ${build.tree.slice(0, 12)}${build.dirty.length ? `, ${build.dirty.length} uncommitted file(s)` : ""}`);
  let failed = 0;
  for (const row of rows) {
    const receipt = await runRow(row, bench);
    if (receipt.verdict !== "pass") failed += 1;
  }
  say(`${rows.length - failed} of ${rows.length} row(s) passed`);
  return failed === 0 ? 0 : 1;
}
