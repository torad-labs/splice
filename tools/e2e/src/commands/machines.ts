/**
 * `e2e machines [--list | --show ID | --coverage | --summary [--build HASH]] [--row ID]... [--tier pr|nightly]
 * [--jar PATH --shim PATH] [--out DIR] [--slow]`: prove an upgrade on real machines.
 *
 * Each row boots a clean virtual machine, installs a published release with that release's own installer, shapes
 * and uses the install as a person would against provider stand-ins, upgrades it to the build under test, and
 * writes a receipt: what was there before, what is there after, what the person was shown, and a verdict per
 * assertion. Nothing of the computer that runs it is used: no config, login or key.
 *
 *   --list     Print the rows and run nothing: each row's name, the release it upgrades from, when it runs (`pr`
 *              on pull requests and nightly, `nightly` only then), and whether the harness can lay it down yet.
 *   --show ID  Print one row in words: what the install is, what the person must see, what must still work.
 *   --coverage Print every pair of values no row has together, and fail if there is one.
 *   --summary  Run nothing: print the matrix against the receipts under --out for one build, as Markdown, and exit 0
 *              only when every row has a passing receipt for that build. The build is the newest receipt's, or the
 *              one whose commit, tree or jar checksum starts with --build.
 *   --row ID   Run this row (repeatable). Without it every row runs.
 *   --tier T   Run only the rows of this tier.
 *   --jar, --shim  The build under test. Default: this checkout's app/build/libs/app-all.jar and its launcher;
 *              on a Mac build the jar with -Psplice.allPlatforms=true, since the machines are Linux.
 *   --out DIR  Where receipts go. Default: tools/e2e/receipts/machines/<tree>.
 *   --slow     Run without KVM or Hypervisor.framework (software emulation; many minutes a row).
 *
 * A row the harness cannot lay down yet is not skipped: it gets a receipt that fails and says what is missing.
 * Every run leaves summary.md beside its receipts (and in the job summary on GitHub). Exits 0 only when every row
 * it ran passed.
 */
import { appendFileSync, existsSync, mkdirSync, readFileSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { layout } from "../../../gate/src/lib/repo.ts";
import { detectHost } from "../machines/host.ts";
import { ensureGolden } from "../machines/image.ts";
import { historyOf, idOf, problemsOf, type Row, seesOf, SHAPES, uncovered, worksOf } from "../machines/matrix.ts";
import { type Candidate, candidate, checkoutTree, parseSums, published } from "../machines/releases.ts";
import { type Bench, runRow, unbuilt } from "../machines/row.ts";
import { NAMED, ROWS, SIGNED_IN } from "../machines/rows.ts";
import { nextPatch, stamp } from "../machines/stamp.ts";
import { receiptsUnder, summarize } from "../machines/summary.ts";

export const usage = "machines [--list|--show ID|--coverage|--summary] [--row ID]... [--tier T] [--jar P --shim P] [--out DIR] [--slow]   upgrade proofs on virtual machines";

type Tier = "pr" | "nightly";

/** A named shape on Linux runs on pull requests too; every row runs nightly, and a release needs a receipt for each. */
function tierOf(row: Row): Tier {
  return (NAMED.includes(row) || SIGNED_IN.includes(row)) && row.platform === "linux" ? "pr" : "nightly";
}

/** One row as a person would be told it. */
function shown(row: Row): string {
  const not = unbuilt(row);
  return [
    `${idOf(row)}  (${tierOf(row)})`,
    `  upgrading from ${historyOf(row).join(", then ")}`,
    ...Object.entries(row).filter(([axis]) => axis !== "from").map(([axis, value]) => `  ${axis}: ${value}`),
    `  machines: ${SHAPES[row.shape].machines.join(", ")}`,
    "  the person must see:",
    ...seesOf(row).map((claim) => `    ${claim.id}: ${claim.claim}`),
    "  must still work:",
    ...worksOf(row).map((claim) => `    ${claim.id}: ${claim.claim}`),
    ...(not.length > 0 ? [`  not run yet: the harness cannot lay down ${not.join(", ")}`] : []),
  ].join("\n");
}

/** What is wrong with the table itself: a row that cannot exist, two rows with one name, a pair nothing covers. */
function holes(): string[] {
  const names = ROWS.map(idOf);
  return [
    ...ROWS.flatMap((row) => problemsOf(row).map((problem) => `${idOf(row)}: ${problem}`)),
    ...names.filter((name, at) => names.indexOf(name) !== at).map((name) => `two rows are named ${name}`),
    ...uncovered(ROWS).map((pair) => `no row has ${pair.a} together with ${pair.b}`),
  ];
}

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
  coverage: boolean;
  summary: boolean;
  slow: boolean;
  rows: string[];
  show?: string;
  build?: string;
  tier?: Tier;
  jar?: string;
  shim?: string;
  out?: string;
}

function parse(argv: string[]): Options | string {
  const options: Options = { list: false, coverage: false, summary: false, slow: false, rows: [] };
  for (let at = 0; at < argv.length; at++) {
    const arg = argv[at]!;
    const value = () => argv[++at];
    if (arg === "--list") options.list = true;
    else if (arg === "--coverage") options.coverage = true;
    else if (arg === "--summary") options.summary = true;
    else if (arg === "--slow") options.slow = true;
    else if (arg === "--row" || arg === "--show" || arg === "--tier" || arg === "--build" || arg === "--jar" || arg === "--shim" || arg === "--out") {
      const given = value();
      if (given === undefined) return `${arg} needs a value`;
      if (arg === "--row") options.rows.push(given);
      else if (arg === "--tier") {
        if (given !== "pr" && given !== "nightly") return `--tier is pr or nightly, not "${given}"`;
        options.tier = given;
      } else options[arg.slice(2) as "show" | "build" | "jar" | "shim" | "out"] = given;
    } else return `unknown argument "${arg}"`;
  }
  if ((options.jar === undefined) !== (options.shim === undefined)) return "--jar and --shim go together";
  const unknown = [...options.rows, ...(options.show === undefined ? [] : [options.show])].filter((id) => !ROWS.some((row) => idOf(row) === id));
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
    for (const row of ROWS) console.log(`${idOf(row)}\tfrom ${row.from}\t${tierOf(row)}\t${unbuilt(row).length === 0 ? "runs" : "cannot be laid down yet"}`);
    return 0;
  }
  if (options.show !== undefined) {
    console.log(shown(ROWS.find((row) => idOf(row) === options.show)!));
    return 0;
  }
  if (options.coverage) {
    const found = holes();
    for (const hole of found) console.log(hole);
    console.log(`${ROWS.length} rows, ${NAMED.length} of them named shapes; ${found.length === 0 ? "every pair of values an install can have together is in a row" : `${found.length} hole(s)`}`);
    return found.length === 0 ? 0 : 1;
  }
  const receipts = () => options.out ?? join(layout().repoRoot, "tools/e2e/receipts/machines", checkoutTree().slice(0, 12));
  if (options.summary) {
    const summary = summarize(ROWS, receiptsUnder(receipts()), options.build);
    console.log(summary.text);
    return summary.proven ? 0 : 1;
  }
  const rows = ROWS.filter((row) => (options.rows.length === 0 || options.rows.includes(idOf(row))) && (options.tier === undefined || tierOf(row) === options.tier));
  // The emulator is looked for before anything is staged, and only when a row is going to start a machine.
  const host = rows.some((row) => unbuilt(row).length === 0) ? detectHost({ allowSlow: options.slow }) : undefined;
  if (host instanceof Error) {
    console.error(host.message);
    return 2;
  }
  const say = (line: string) => console.log(line);
  const given = options.jar && options.shim ? { jar: options.jar, shim: options.shim } : {};
  const out = receipts();
  const build = candidate(join(out, "build", "candidate"), given);
  let stamped: ReturnType<Bench["stamped"]> | undefined;
  let golden: ReturnType<typeof ensureGolden> | undefined;
  const machine = (): NonNullable<typeof host> => {
    if (!host) throw new Error("machines: a row asked for a machine that no row was going to start");
    return host;
  };
  const bench: Bench = {
    candidate: build, out, say,
    machines: async () => ({ host: machine(), golden: await (golden ??= ensureGolden(machine(), say)) }),
    stamped: () => stamped ??= stampedBuild(machine().cache, build, given),
    release: (tag) => published(machine(), tag),
  };
  say(`build under test: ${build.version}, tree ${build.tree.slice(0, 12)}${build.dirty.length ? `, ${build.dirty.length} uncommitted file(s)` : ""}`);
  let failed = 0;
  for (const row of rows) {
    const receipt = await runRow(row, bench);
    if (receipt.verdict !== "pass") failed += 1;
  }
  say(`${rows.length - failed} of ${rows.length} row(s) passed`);
  // The page a person reads: the whole matrix against what this folder now holds for this build.
  const summary = summarize(ROWS, receiptsUnder(out), build.jarSha256);
  mkdirSync(out, { recursive: true });
  writeFileSync(join(out, "summary.md"), summary.text);
  const job = process.env.GITHUB_STEP_SUMMARY;
  if (job) appendFileSync(job, summary.text);
  say(`summary ${join(out, "summary.md")}`);
  return failed === 0 ? 0 : 1;
}
