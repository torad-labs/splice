import { createHash } from "node:crypto";
import { closeSync, existsSync, fstatSync, mkdirSync, openSync, readFileSync, readSync, writeFileSync } from "node:fs";
import { dirname, join } from "node:path";
import { dumps, dumpsIndent, isPyObj, loads, obj, type PyObj, type PyValue } from "../../compat/python-json.ts";
import {
  AttributeError, BadZipFile, get, isHTTPException, isKeyError, isOSError, isTypeError, isValueError,
  iter, OSError, osError, pyName, setKey, sub, truthy, typeName, ValueError,
} from "../../compat/python-values.ts";
import { GUIDANCE_SCENARIO, type Scenario } from "../code-mode-guidance.ts";
import { MAX_REQUESTS, INPUT_BUDGET, OUTPUT_BUDGET, int, sortKeysDump } from "./protocol.ts";
import { PROBE_CASES, probeSeams } from "./probe.ts";
import type { Budget } from "./proxy.ts";

// ---------------------------------------------------------------------------------------------
// zipfile: the namelist() the prompt-only guard reads, and (for the tests) a stored-entry writer.
// ---------------------------------------------------------------------------------------------

/** ZipFile(path).namelist(): the central directory's names, zip64 included. Raw bytes are compared,
 *  which is exact for the ASCII name the guard looks for under both cp437 and UTF-8 decoding. */
export function zipNames(path: string): string[] {
  let fd: number;
  try {
    fd = openSync(path, "r");
  } catch (e) {
    throw (isOSError(e) ? e : new OSError(String(e)));
  }
  try {
    const size = fstatSync(fd).size;
    const tailLen = Math.min(size, 65557);
    const tail = Buffer.alloc(tailLen);
    readSync(fd, tail, 0, tailLen, size - tailLen);
    const eocd = tail.lastIndexOf(Buffer.from([0x50, 0x4b, 0x05, 0x06]));
    if (eocd < 0) throw new BadZipFile("File is not a zip file");
    let count = tail.readUInt16LE(eocd + 10);
    let cdSize = tail.readUInt32LE(eocd + 12);
    let cdOffset = tail.readUInt32LE(eocd + 16);
    const loc = eocd - 20;
    if (loc >= 0 && tail.readUInt32LE(loc) === 0x07064b50) {
      const recOff = Number(tail.readBigUInt64LE(loc + 8));
      const rec = Buffer.alloc(56);
      readSync(fd, rec, 0, 56, recOff);
      if (rec.readUInt32LE(0) !== 0x06064b50) throw new BadZipFile("Corrupt zip64 end of central directory locator");
      count = Number(rec.readBigUInt64LE(32));
      cdSize = Number(rec.readBigUInt64LE(40));
      cdOffset = Number(rec.readBigUInt64LE(48));
    }
    const cd = Buffer.alloc(cdSize);
    readSync(fd, cd, 0, cdSize, cdOffset);
    const names: string[] = [];
    let p = 0;
    for (let i = 0; i < count; i++) {
      if (cd.readUInt32LE(p) !== 0x02014b50) throw new BadZipFile("Bad magic number for central directory");
      const nameLen = cd.readUInt16LE(p + 28);
      const extraLen = cd.readUInt16LE(p + 30);
      const commentLen = cd.readUInt16LE(p + 32);
      names.push(cd.subarray(p + 46, p + 46 + nameLen).toString("latin1"));
      p += 46 + nameLen + extraLen + commentLen;
    }
    return names;
  } finally {
    closeSync(fd);
  }
}

export interface ComparisonArgs {
  artifact: string;
  receipt: string;
  model: string;
  baseline_port: number;
  code_mode_port: number;
  metrics_port: number;
  prompt_guidance?: boolean;
}

export function validatePromptExperiment(args: { artifact: string; prompt_guidance?: boolean }): void {
  if (!args.prompt_guidance) return;
  if (zipNames(args.artifact).includes("splice/codemode/bridge/code-mode-orchestration.txt")) {
    throw new ValueError("prompt-only A/B requires a pre-injection artifact; this build adds guidance automatically");
  }
}

const sha256 = (data: Uint8Array | string) => createHash("sha256").update(data).digest("hex");
/** Path(path).read_bytes(), raising the OSError subclass Python would. */
const readBytes = (path: string): Buffer => {
  try {
    return readFileSync(path);
  } catch (e) {
    throw osError(e, path);
  }
};

/** after[key] - before[key]: ints subtract exactly, a float makes a float, anything else is a
 *  TypeError as `-` is in Python. */
function pySubtract(a: PyValue, b: PyValue): PyValue {
  const numeric = (v: PyValue) => typeof v === "boolean" || (typeof v === "object" && v !== null && "__pyNum" in v);
  if (!numeric(a) || !numeric(b)) {
    throw new TypeError(`unsupported operand type(s) for -: '${typeName(a)}' and '${typeName(b)}'`);
  }
  const asInt = (v: PyValue) => (typeof v === "boolean" ? (v ? 1n : 0n) : BigInt((v as { __pyNum: string }).__pyNum));
  const isF = (v: PyValue) => typeof v === "object" && v !== null && (v as { isFloat: boolean }).isFloat;
  if (!isF(a) && !isF(b)) return int(asInt(a) - asInt(b));
  const f = (v: PyValue) => (typeof v === "boolean" ? (v ? 1 : 0) : Number((v as { __pyNum: string }).__pyNum));
  return { __pyNum: String(f(a) - f(b)), isFloat: true };
}

export async function runComparison(args: ComparisonArgs): Promise<void> {
  validatePromptExperiment(args);
  const rows: PyObj[] = [];
  const receipt = args.receipt;
  if (existsSync(receipt)) throw new ValueError("refusing to overwrite an existing receipt");
  const digest = sha256(readBytes(args.artifact));
  let scenario: Scenario | null = null;
  let experiment: PyObj = obj([["kind", "bridge-on-off"]]);
  if (args.prompt_guidance) {
    scenario = GUIDANCE_SCENARIO;
    experiment = obj([
      ["kind", "code-mode-prompt-guidance"], ["base_system_sha256", sha256(scenario.SYSTEM)],
      ["guidance_sha256", sha256(readFileSync(scenario.GUIDANCE_PATH))],
      ["fixture_sha256", sha256(sortKeysDump(obj(scenario.FILES)))],
      ["catalog_sha256", sha256(sortKeysDump(scenario.TOOLS))],
    ]);
  }
  // Keep the original receipt key and hash the driver, guidance and every harness module in stable order.
  const harnessDigest = createHash("sha256");
  for (const file of [
    "../code-mode.ts", "../code-mode-guidance.ts", "assertions.ts", "daemon.ts", "driver.ts",
    "probe.ts", "protocol.ts", "proxy.ts", "receipts.ts",
  ]) {
    harnessDigest.update(readFileSync(join(import.meta.dir, file)));
  }
  setKey(experiment, "harness_sha256", obj([["code-mode.ts", harnessDigest.digest("hex")]]));
  let failure: string | null = null;
  let accounting: PyValue = null;
  try {
    for (let repetition = 0; repetition < 2; repetition++) {
      for (const [caseName, prompt] of scenario ? scenario.CASES : PROBE_CASES) {
        // Alternate ordering to reduce a consistent warm-cache/order advantage.
        const variants: [string, number][] = scenario
          ? [["existing", args.baseline_port], ["guided", args.code_mode_port]]
          : [["baseline", args.baseline_port], ["code_mode", args.code_mode_port]];
        for (const [variant, port] of repetition === 0 ? variants : [...variants].reverse()) {
          const before = await probeSeams.requestJson(args.metrics_port, "GET", "/metrics");
          accounting = before;
          if (truthy(sub(before, "error")) || num(sub(before, "requests")) >= MAX_REQUESTS
            || num(sub(before, "input_tokens")) >= INPUT_BUDGET || num(sub(before, "output_tokens")) >= OUTPUT_BUDGET) {
            throw new ValueError("proxy budget halted");
          }
          const row = await probeSeams.runCase(port, args.model, caseName, prompt, scenario,
            scenario && variant === "guided" ? scenario.GUIDANCE : "");
          setKey(row, "variant", variant);
          setKey(row, "repetition", int(repetition + 1));
          setKey(row, "accounting_complete", false);
          rows.push(row);
          const after = await probeSeams.requestJson(args.metrics_port, "GET", "/metrics");
          accounting = after;
          for (const key of iter(before)) {
            if (key !== "error") setKey(row, key as string, pySubtract(sub(after, key as string), sub(before, key as string)));
          }
          const unproven = missingEvidence(row, scenario !== null, variant);
          setKey(row, "accounting_complete", !truthy(sub(after, "error")) && unproven === null);
          process.stdout.write(dumps(row) + "\n");
          if (!truthy(sub(row, "passed")) || truthy(sub(after, "error"))) {
            throw new ValueError("correctness failure or upstream accounting failure; comparison stopped");
          }
          if (unproven !== null) throw new ValueError(`${variant} run of ${caseName}: ${unproven}; comparison stopped`);
        }
      }
    }
  } catch (exc) {
    if (isOSError(exc) || isValueError(exc) || isKeyError(exc) || isTypeError(exc) || isHTTPException(exc)) failure = pyName(exc);
    throw exc;
  } finally {
    mkdirSync(dirname(receipt), { recursive: true });
    writeFileSync(receipt, dumpsIndent(obj([
      ["artifact_sha256", digest], ["model", args.model], ["experiment", experiment],
      ["planned_runs", int(16)], ["completed_runs", int(rows.length)],
      ["failure", failure], ["last_observed_accounting", accounting],
      ["cache_condition", "uncontrolled; observed cached tokens recorded per run"],
      ["budgets", obj([["requests", int(MAX_REQUESTS)], ["input_tokens", int(INPUT_BUDGET)], ["output_tokens", int(OUTPUT_BUDGET)]])],
      ["runs", rows],
    ]), 2) + "\n");
  }
  process.stdout.write(dumps(obj([
    ["artifact_sha256", digest], ["completed_runs", int(rows.length)], ["passed", rows.every((r) => truthy(sub(r, "passed")))],
  ])) + "\n");
}
/** What the proxy's counters fail to show for one run, or null. A correct answer alone does not say that the run went
 *  through this proxy, nor that its head was in the mode the variant names. Both heads of the prompt-only comparison
 *  have code mode on, and only the guided one carries the guidance. */
function missingEvidence(row: PyObj, promptOnly: boolean, variant: string): string | null {
  const saw = (key: string) => num(sub(row, key)) > 0;
  if (!saw("requests") || !saw("request_bytes")) return "the proxy saw no model request";
  if (saw("code_tool_requests") !== (promptOnly || variant === "code_mode")) return "the proxy saw the wrong code-mode setting";
  if (promptOnly && saw("guidance_requests") !== (variant === "guided")) return "the proxy saw the wrong guidance setting";
  return null;
}
/** A numeric wire value for a budget comparison; a non-number compares as Python would refuse. */
function num(v: PyValue): number {
  if (typeof v === "boolean") return v ? 1 : 0;
  if (typeof v === "object" && v !== null && "__pyNum" in v) return Number(v.__pyNum);
  throw new TypeError(`'>=' not supported between instances of '${typeName(v)}' and 'int'`);
}

export function finalizeReceipt(receipt: string, artifactSha256: string, phase: string, category: string,
  exitStatus: number | null, budget: Budget): void {
  const finalAccounting = budget.snapshot();
  if (get(finalAccounting, "error") === "comparison ended") setKey(finalAccounting, "error", null);
  let saved: PyObj;
  if (existsSync(receipt)) {
    const bytes = readBytes(receipt);
    let text: string;
    try {
      text = new TextDecoder("utf-8", { fatal: true }).decode(bytes);
    } catch (err) {
      const e = new SyntaxError("'utf-8' codec can't decode bytes", { cause: err }); // UnicodeDecodeError is a ValueError
      e.name = "UnicodeDecodeError";
      throw e;
    }
    const parsed = loads(text.replaceAll("\r\n", "\n").replaceAll("\r", "\n"));
    // saved.update(...) on anything but a dict is an AttributeError, which nothing here catches.
    if (!isPyObj(parsed)) throw new AttributeError(`'${typeName(parsed)}' object has no attribute 'update'`);
    saved = parsed;
  } else {
    saved = obj([["model", "gpt-6-astra"], ["planned_runs", int(16)], ["completed_runs", int(0)], ["runs", []]]);
  }
  setKey(saved, "artifact_sha256", artifactSha256);
  setKey(saved, "phase", phase);
  setKey(saved, "category", category);
  setKey(saved, "exit_status", exitStatus === null ? null : int(exitStatus));
  setKey(saved, "final_accounting", finalAccounting);
  mkdirSync(dirname(receipt), { recursive: true });
  writeFileSync(receipt, dumpsIndent(saved, 2) + "\n");
}
