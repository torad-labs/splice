import type { Identity } from "./qualification";

/** The candidate jar supplies production classes; the separate probe runner supplies the parity entry and probes. */
export const PROBE_MAIN_CLASS = "splice.codemode.probes.CodeModeProbeMainKt";

export function candidateCommand(java: string, jar: string, probeRunner: Identity | string, ...arguments_: string[]): string[] {
  const runnerPath = typeof probeRunner === "string" ? probeRunner : probeRunner.path;
  return [java, "-cp", `${jar}:${runnerPath}`, PROBE_MAIN_CLASS, ...arguments_];
}
