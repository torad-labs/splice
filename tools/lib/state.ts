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

/** The trimmed key in `file`. Throws `missing` when the file is absent and `empty` when it is blank. */
function readKeyFile(file: string, missing: string, empty: string): string {
  let value: string;
  try {
    value = readFileSync(file, "utf8").trim();
  } catch (err) {
    if (isErrno(err, "ENOENT")) throw new Error(missing);
    throw err;
  }
  if (!value) throw new Error(empty);
  return value;
}

/**
 * Reads and trims `<stateDir>/mgmt-key` from an explicit state directory (e.g. a sandbox or
 * isolated fixture). Throws if the file is missing or empty; rethrows non-ENOENT filesystem errors.
 */
export function readMgmtKey(stateDir: string): string {
  const file = join(stateDir, "mgmt-key");
  return readKeyFile(file, `mgmt-key missing at ${file}`, `mgmt-key empty at ${file}`);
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
    // Blank-checked but never trimmed, as in liveStateDir: a path may end in a space.
    const root = env[name];
    if (root === undefined || root.trim() === "") continue;
    const file = join(root, "mgmt-key");
    return readKeyFile(file, `no management key at ${file} (from ${name})`, `empty management key at ${file} (from ${name})`);
  }

  const file = join(liveStateDir(home, env), "mgmt-key");
  return readKeyFile(
    file,
    "no management key: set SPLICE_MGMT_KEY or SPLICE_STATE_DIR",
    `empty management key at ${file}`,
  );
}
