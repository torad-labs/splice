// Shared live state-root and management-key resolution for Splice TypeScript tooling.
// Mirrors core/src/main/kotlin/splice/core/config/StatePaths.kt and app/src/main/dist/bin/splice-launch.
// Sandboxed fixtures with their own temp state dir must pass that explicit dir to `readMgmtKey(stateDir)`
// rather than calling `liveStateDir()` or `mgmtKey()`.
import { readFileSync, statSync } from "node:fs";
import { homedir } from "node:os";
import { join } from "node:path";
import { isErrno } from "../gate/src/lib/handled-error";

const STATE_DIR_ENV_ORDER = ["SPLICE_STATE_DIR", "CLAUDEX_STATE_DIR"] as const;

type DirProbe = "dir" | "absent" | "unusable";
type KeyProbe = "file" | "absent" | "unusable";

function probeDir(dir: string): DirProbe {
  try {
    return statSync(dir).isDirectory() ? "dir" : "unusable";
  } catch (failure) {
    // EACCES on the parent, ENOTDIR: present-or-absent is UNKNOWN, which is not absent.
    return isErrno(failure, "ENOENT") ? "absent" : "unusable";
  }
}

function probeKeyFile(file: string): KeyProbe {
  try {
    return statSync(file).isFile() ? "file" : "unusable";
  } catch (failure) {
    return isErrno(failure, "ENOENT") ? "absent" : "unusable";
  }
}

/**
 * V4-177: the same state-root rule as StatePaths.kt and app/src/main/dist/bin/splice-launch —
 * SPLICE_STATE_DIR, then the pre-0.4 CLAUDEX_STATE_DIR, then ~/.splice/state, adopting
 * ~/.claude-codex/state in place when that is the only root on the box (or when ~/.splice/state
 * exists with no mgmt-key beside a keyed pre-0.4 root).
 *
 * Exported under this exact signature because StateDirAgreementTest drives every copy of the rule
 * against StatePaths.kt across all filesystem shapes.
 */
export function liveStateDir(
  home: string = homedir(),
  env: Record<string, string | undefined> = process.env,
): string {
  // Blank-check PER VARIABLE: whitespace is not an answer, and `??` would skip CLAUDEX_STATE_DIR
  // when SPLICE_STATE_DIR is exported empty.
  for (const name of STATE_DIR_ENV_ORDER) {
    const value = env[name];
    if (value !== undefined && value.trim() !== "") return value;
  }
  const current = join(home, ".splice", "state");
  const legacy = join(home, ".claude-codex", "state");
  const currentRoot = probeDir(current);
  const legacyRoot = probeDir(legacy);
  if (legacyRoot !== "dir") return current;
  if (currentRoot === "absent") return legacy;
  const passedOver =
    currentRoot === "dir" &&
    probeKeyFile(join(current, "mgmt-key")) === "absent" &&
    probeKeyFile(join(legacy, "mgmt-key")) === "file";
  return passedOver ? legacy : current;
}

/**
 * Reads and trims `<stateDir>/mgmt-key` from an explicit state directory (e.g. a sandbox or
 * isolated fixture). Throws if the file is missing or empty; rethrows non-ENOENT filesystem errors.
 */
export function readMgmtKey(stateDir: string): string {
  const file = join(stateDir, "mgmt-key");
  let value: string;
  try {
    value = readFileSync(file, "utf8").trim();
  } catch (err) {
    if (isErrno(err, "ENOENT")) {
      throw new Error(`mgmt-key missing at ${file}`);
    }
    throw err;
  }
  if (!value) {
    throw new Error(`mgmt-key empty at ${file}`);
  }
  return value;
}

/**
 * Resolves the live management key:
 * 1. `SPLICE_MGMT_KEY` env var (trimmed, when non-empty).
 * 2. Explicit state-root env override (`SPLICE_STATE_DIR`, then `CLAUDEX_STATE_DIR`): an explicit
 *    override NEVER falls through to another root or to live default roots.
 * 3. Live state root via `liveStateDir(home, env)`.
 */
export function mgmtKey(
  env: Record<string, string | undefined> = process.env,
  home: string = homedir(),
): string {
  const fromEnv = env.SPLICE_MGMT_KEY?.trim();
  if (fromEnv) return fromEnv;

  for (const name of STATE_DIR_ENV_ORDER) {
    const root = env[name]?.trim();
    if (!root) continue;
    const file = join(root, "mgmt-key");
    let value: string;
    try {
      value = readFileSync(file, "utf8").trim();
    } catch (err) {
      if (isErrno(err, "ENOENT")) {
        throw new Error(`no management key at ${file} (from ${name})`);
      }
      throw err;
    }
    if (!value) {
      throw new Error(`empty management key at ${file} (from ${name})`);
    }
    return value;
  }

  const stateDir = liveStateDir(home, env);
  const file = join(stateDir, "mgmt-key");
  let value: string;
  try {
    value = readFileSync(file, "utf8").trim();
  } catch (err) {
    if (isErrno(err, "ENOENT")) {
      throw new Error("no management key: set SPLICE_MGMT_KEY or SPLICE_STATE_DIR");
    }
    throw err;
  }
  if (!value) {
    throw new Error(`empty management key at ${file}`);
  }
  return value;
}
