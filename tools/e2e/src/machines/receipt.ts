// What a row leaves behind: one file that says which build was proven, on what, what was on the machine before and
// after, everything the person was shown, and a verdict per assertion. A receipt is written for a row that fails
// and for a row the harness could not finish; a row with no receipt has not been run.
import { mkdirSync, writeFileSync } from "node:fs";
import { dirname } from "node:path";

export const RECEIPT_KIND = "splice-machine-upgrade";
export const RECEIPT_SCHEMA = 2;

/** The build a receipt is for. Two receipts are for the same build when `tree` and `jarSha256` are equal. */
export interface Build {
  readonly commit: string;
  readonly tree: string;
  /** Files that differed from `commit` when the jar was staged. A receipt that counts for a release has none. */
  readonly dirty: readonly string[];
  readonly jarSha256: string;
  /** What the checkout calls itself. */
  readonly version: string;
  /** What it was stamped as for this row, when the release it upgrades from has the same version. */
  readonly stampedAs?: string;
}

/** One machine as a person or a route would describe it. Secrets are in it only as file names and checksums. */
export interface Inventory {
  /** `splice version`, and the version the daemon's own health answer gives. */
  readonly cli: string;
  readonly daemon: string;
  readonly config: { readonly path: string; readonly sha256: string; readonly tables: readonly string[] };
  /** Commands on the person's PATH that start Splice, by name. */
  readonly commands: readonly string[];
  /** Every address a process of the person's is listening on. */
  readonly listeners: readonly string[];
  readonly units: readonly string[];
  /** Models the gateway lists, under the names it lists them. */
  readonly models: readonly string[];
  /** Logins, as `provider/label (kind)`. */
  readonly accounts: readonly string[];
  /** Each Claude Code transcript and the checksum of its bytes. */
  readonly sessions: Readonly<Record<string, string>>;
  /** Files that hold a key or a login, and the checksum of each: never a byte of what is in them. */
  readonly secrets: Readonly<Record<string, string>>;
  readonly state: readonly string[];
}

/** Something the person saw: a command they ran, or one the upgrade ran in front of them, and all it printed. */
export interface Shown {
  readonly step: string;
  readonly machine: string;
  readonly command: string;
  readonly exit: number;
  readonly seconds: number;
  readonly output: string;
}

export interface Assertion {
  readonly id: string;
  /** Whether it is about what the person was shown by the upgrade, or about what still works after it. */
  readonly about: "sees" | "works";
  /** What must be true, in the words of the row. */
  readonly claim: string;
  readonly verdict: "pass" | "fail";
  readonly detail: string;
}

export interface Receipt {
  readonly kind: typeof RECEIPT_KIND;
  readonly schema: typeof RECEIPT_SCHEMA;
  readonly row: string;
  /** What the row is: the release, and one value on each axis of the matrix, each in words. */
  readonly scenario: Readonly<Record<string, string>>;
  readonly at: string;
  readonly seconds: number;
  readonly build: Build;
  readonly from: { readonly release: string; readonly origin: string };
  /** What the machines ran on. Absent when the row started none. */
  readonly host?: {
    readonly os: string; readonly arch: string; readonly accel: string; readonly qemu: string;
    readonly image: string; readonly baked: string; readonly claudeCode: string;
  };
  readonly before: Readonly<Record<string, Inventory>>;
  readonly after: Readonly<Record<string, Inventory>>;
  readonly shown: readonly Shown[];
  readonly assertions: readonly Assertion[];
  /** The turns each provider stand-in answered, in order, with the step the row was in. */
  readonly providerTurns: readonly { readonly at: string; readonly provider: string; readonly model?: string; readonly during: string }[];
  /** Why the row stopped early, when it did. A row that stopped early has failed. */
  readonly aborted?: string;
  readonly verdict: "pass" | "fail";
}

const ANSI = /\u001b\[[0-9;?]*[A-Za-z]/g;
const LIMIT = 24_000;

/** Terminal colour codes removed and a long output cut in the middle, with the cut said. */
export function plain(output: string): string {
  const text = output.replace(ANSI, "").replace(/\r/g, "");
  if (text.length <= LIMIT) return text;
  const half = LIMIT / 2;
  return `${text.slice(0, half)}\n… ${text.length - LIMIT} characters left out …\n${text.slice(-half)}`;
}

/** A row passes when it was not cut short, asserted something, and every assertion passed. */
export function verdictOf(assertions: readonly Assertion[], aborted?: string): "pass" | "fail" {
  return !aborted && assertions.length > 0 && assertions.every((assertion) => assertion.verdict === "pass") ? "pass" : "fail";
}

/** The problems that stop `value` being a receipt this harness wrote; none when it is one. */
export function receiptProblems(value: unknown): string[] {
  const problems: string[] = [];
  if (value === null || typeof value !== "object") return ["not an object"];
  const receipt = value as Partial<Receipt>;
  if (receipt.kind !== RECEIPT_KIND) problems.push(`kind is ${JSON.stringify(receipt.kind)}`);
  if (receipt.schema !== RECEIPT_SCHEMA) problems.push(`schema is ${JSON.stringify(receipt.schema)}`);
  if (typeof receipt.row !== "string" || receipt.row === "") problems.push("no row");
  if (!receipt.build || typeof receipt.build.tree !== "string" || typeof receipt.build.jarSha256 !== "string") problems.push("no build");
  if (!Array.isArray(receipt.assertions)) problems.push("no assertions");
  else if (receipt.verdict !== verdictOf(receipt.assertions, receipt.aborted)) problems.push("the verdict does not follow from the assertions");
  return problems;
}

/** Every place `secret` appears in what a receipt would publish. A seeded key must appear in none. */
export function leaks(receipt: Receipt, secrets: readonly string[]): string[] {
  const found: string[] = [];
  const text = JSON.stringify(receipt);
  for (const secret of secrets) if (secret !== "" && text.includes(secret)) found.push("the receipt");
  return found;
}

export function writeReceipt(path: string, receipt: Receipt): void {
  mkdirSync(dirname(path), { recursive: true });
  writeFileSync(path, `${JSON.stringify(receipt, null, 2)}\n`);
}
