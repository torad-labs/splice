// The matrix with each row's receipt for one exact build, for a person to read: which rows are proven on that
// build, which fail and on what, and which have no receipt at all. A release is cut on this page being all "pass".
import { existsSync, readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";
import { CLAUDE, CONFIGS, historyOf, idOf, NETWORKS, ORDERS, PLATFORMS, QUESTIONS, ROOTS, type Row, rowOf, RUNNING, SHAPES } from "./matrix.ts";
import { type Receipt, receiptProblems } from "./receipt.ts";

export interface Filed {
  readonly path: string;
  readonly receipt: Receipt;
}

/** Every receipt under `dir`, and every file named like one that is not one, with why. */
export function receiptsUnder(dir: string): { filed: Filed[]; rejected: string[] } {
  const filed: Filed[] = [];
  const rejected: string[] = [];
  if (!existsSync(dir)) return { filed, rejected };
  for (const name of readdirSync(dir, { recursive: true, encoding: "utf8" })) {
    if (!name.endsWith("receipt.json")) continue;
    const path = join(dir, name);
    let value: unknown;
    try {
      value = JSON.parse(readFileSync(path, "utf8"));
    } catch (error) {
      if (!(error instanceof SyntaxError)) throw error;
      rejected.push(`${name}: not JSON (${error.message})`);
      continue;
    }
    const problems = receiptProblems(value);
    if (problems.length > 0) rejected.push(`${name}: ${problems.join("; ")}`);
    else filed.push({ path, receipt: value as Receipt });
  }
  return { filed, rejected };
}

/** Two receipts are for one build when the tree and the jar are the same. */
const buildOf = (receipt: Receipt): string => `${receipt.build.tree}:${receipt.build.jarSha256}`;
const short = (hash: string): string => hash.slice(0, 12);
const cell = (text: string): string => text.replaceAll("|", "\\|").replaceAll("\n", " ");

/** What is true of the row beyond its shape and release, in words: every value that is not the plain one. */
function besides(row: Row): string {
  const plain = rowOf({ from: row.from, shape: row.shape });
  const said: string[] = [];
  if (row.platform !== plain.platform) said.push(PLATFORMS[row.platform].is);
  if (row.root !== plain.root) said.push(ROOTS[row.root].is);
  if (row.config !== plain.config) said.push(CONFIGS[row.config].is);
  if (row.running !== plain.running) said.push(RUNNING[row.running].is);
  if (row.order !== plain.order) said.push(ORDERS[row.order].is);
  if (row.network !== plain.network) said.push(NETWORKS[row.network].is);
  if (row.question !== plain.question) said.push(QUESTIONS[row.question].is);
  if (row.claude !== plain.claude) said.push(CLAUDE[row.claude].is);
  return said.join("; ");
}

export interface Summary {
  /** The page, as Markdown. */
  readonly text: string;
  /** Every row of the matrix has a passing receipt for the build, and the build had no uncommitted file. */
  readonly proven: boolean;
}

/**
 * The matrix against the receipts for one build: the one whose tree or jar checksum starts with `build`, or the
 * build of the newest receipt. A receipt for any other build proves nothing about this one and is only counted.
 */
export function summarize(rows: readonly Row[], found: { filed: readonly Filed[]; rejected: readonly string[] }, build?: string): Summary {
  const newest = [...found.filed].sort((a, b) => b.receipt.at.localeCompare(a.receipt.at));
  const chosen = build === undefined
    ? newest[0]?.receipt
    : newest.find(({ receipt }) => receipt.build.tree.startsWith(build) || receipt.build.jarSha256.startsWith(build) || receipt.build.commit.startsWith(build))?.receipt;
  if (!chosen) {
    const why = build === undefined ? "There is no receipt here." : `No receipt here is for a build whose commit, tree or jar checksum starts with ${build}.`;
    return { text: `# Upgrade proofs\n\n${why} ${rows.length} rows are unproven.\n`, proven: false };
  }
  const key = buildOf(chosen);
  // The newest receipt of a row for this build is the one that counts.
  const mine = new Map<string, Filed>();
  for (const filed of newest) if (buildOf(filed.receipt) === key && !mine.has(filed.receipt.row)) mine.set(filed.receipt.row, filed);
  const others = found.filed.filter(({ receipt }) => buildOf(receipt) !== key).length;
  const names = new Set(rows.map(idOf));
  const strays = [...mine.keys()].filter((row) => !names.has(row));

  const verdict = (row: Row): "pass" | "fail" | "none" => mine.get(idOf(row))?.receipt.verdict ?? "none";
  const count = (which: "pass" | "fail" | "none") => rows.filter((row) => verdict(row) === which).length;
  const dirty = chosen.build.dirty.length;
  const proven = count("pass") === rows.length && dirty === 0;

  const line = (row: Row): string => {
    const receipt = mine.get(idOf(row))?.receipt;
    const history = historyOf(row).join(" → ");
    const what = [SHAPES[row.shape].is, besides(row)].filter((part) => part !== "").join(". ");
    if (!receipt) return `| \`${idOf(row)}\` | ${history} | ${cell(what)} | **no receipt** | |`;
    const failed = receipt.assertions.filter((assertion) => assertion.verdict === "fail");
    const held = receipt.assertions.length - failed.length;
    const owed = receipt.aborted
      ? receipt.aborted
      : failed.map((assertion) => `${assertion.id}${assertion.detail ? ` (${assertion.detail})` : ""}`).join("; ");
    const said = receipt.verdict === "pass" ? "pass"
      : receipt.aborted?.startsWith("not run") ? "**fail**, not run"
      : `**fail**, ${held} of ${receipt.assertions.length} hold${receipt.aborted ? ", cut short" : ""}`;
    return `| \`${idOf(row)}\` | ${history} | ${cell(what)} | ${said} | ${cell(owed.length > 400 ? `${owed.slice(0, 400)}…` : owed)} |`;
  };

  const text = [
    `# Upgrade proofs for build ${short(chosen.build.commit)}`,
    "",
    `Version ${chosen.build.version}, tree \`${short(chosen.build.tree)}\`, jar \`${short(chosen.build.jarSha256)}\`.`,
    "",
    `**${count("pass")} of ${rows.length} rows pass.** ${count("fail")} fail and ${count("none")} have no receipt for this build.`,
    proven ? "Every row of the matrix is proven on this build." : "This build is not proven: a release needs a passing receipt for every row.",
    ...(dirty > 0 ? ["", `The build had ${dirty} uncommitted file(s) when it was staged, so these receipts do not count for a release.`] : []),
    ...(others > 0 ? ["", `${others} receipt(s) here are for other builds and are left out.`] : []),
    ...(strays.length > 0 ? ["", `Receipts for rows the matrix does not have: ${strays.map((row) => `\`${row}\``).join(", ")}.`] : []),
    ...(found.rejected.length > 0 ? ["", "Files that are not receipts:", ...found.rejected.map((reason) => `- ${reason}`)] : []),
    "",
    "| Row | Upgrading from | What the install is | Receipt | What it still owes |",
    "| --- | --- | --- | --- | --- |",
    ...rows.map(line),
    "",
  ].join("\n");
  return { text, proven };
}
