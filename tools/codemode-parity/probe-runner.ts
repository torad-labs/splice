import { resolve } from "node:path";
import { identity, type Identity } from "./qualification";

/** The separately built executable runner lays probe classes beside the production candidate jar. */
export const DEFAULT_PROBE_RUNNER_PATH = resolve(import.meta.dir, "../../integrations/codemode-probes/build/libs/codemode-probes.jar");

export function probeRunnerPath(probeRunner: Identity | string): string {
  return typeof probeRunner === "string" ? probeRunner : probeRunner.path;
}

export async function resolveProbeRunner(options: Map<string, string>): Promise<Identity> {
  return identity(options.get("--probe-jar") ?? DEFAULT_PROBE_RUNNER_PATH);
}
