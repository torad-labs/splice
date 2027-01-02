#!/usr/bin/env bun
// tools/e2e — the repository's end-to-end CLI. Dispatch only, the same shape as tools/gate:
// every verb's behaviour lives in src/commands/<verb>.ts, and everything two verbs share lives in
// src/lib/. Exit codes come back from the verb; a signalled child reports as a shell would
// (128+signum, tools/gate/src/lib/status.ts), never `exitCode ?? 1`.
import { codeMode, usage as codeModeUsage } from "./src/commands/code-mode.ts";
import { conformance, usage as conformanceUsage } from "./src/commands/conformance.ts";
import { heads, usage as headsUsage } from "./src/commands/heads.ts";
import { machines, usage as machinesUsage } from "./src/commands/machines.ts";
import { matrix, usage as matrixUsage } from "./src/commands/matrix.ts";
import { mods, usage as modsUsage } from "./src/commands/mods.ts";
import { oracle, usage as oracleUsage } from "./src/commands/oracle.ts";
import { signin, usage as signinUsage } from "./src/commands/signin.ts";

const VERBS = {
  "code-mode": { usage: codeModeUsage, exec: (argv: string[]) => codeMode(argv) },
  conformance: { usage: conformanceUsage, exec: (argv: string[]) => conformance(argv) },
  heads: { usage: headsUsage, exec: (argv: string[]) => heads(argv) },
  machines: { usage: machinesUsage, exec: (argv: string[]) => machines(argv) },
  matrix: { usage: matrixUsage, exec: (argv: string[]) => matrix(argv) },
  mods: { usage: modsUsage, exec: (argv: string[]) => mods(argv) },
  oracle: { usage: oracleUsage, exec: (argv: string[]) => oracle(argv) },
  signin: { usage: signinUsage, exec: (argv: string[]) => signin(argv) },
} satisfies Record<string, { usage: string; exec: (argv: string[]) => number | Promise<number> }>;

const [verb, ...argv] = process.argv.slice(2);

if (!verb || verb === "--help" || verb === "-h" || verb === "help") {
  console.log("usage: bun tools/e2e <verb> [args]\n");
  for (const { usage } of Object.values(VERBS)) console.log(`  ${usage}`);
  process.exit(verb ? 0 : 2);
}

if (!Object.hasOwn(VERBS, verb)) {
  console.error(`e2e: no such verb "${verb}" — expected one of ${Object.keys(VERBS).join(", ")}`);
  process.exit(2);
}
process.exit(await VERBS[verb as keyof typeof VERBS].exec(argv));
