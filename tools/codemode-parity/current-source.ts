import { mkdir, realpath, stat } from "node:fs/promises";
import { resolve } from "node:path";
import { homedir } from "node:os";
import { capturedCommand } from "./current-command";
import { isErrno } from "../gate/src/lib/handled-error";

type SourcePin = { sourceRevision: string; tag: string; repository: string };
const git = (cwd: string, args: string[]) => capturedCommand(["git", ...args], cwd);
/** The Codex clone the historical formatter and audio oracles read their pinned revision from: the one
 *  CODEX_REFERENCE_REPO names, as for the current oracles. No machine's folder is assumed. */
export function historicalCodexSource(revision: string): string {
  const named = process.env.CODEX_REFERENCE_REPO;
  if (!named) throw new Error(`set CODEX_REFERENCE_REPO to a Codex clone that holds ${revision}`);
  return named;
}
/** A fresh checkout obtains the exact public source automatically; existing overrides remain read-only. */
export async function resolveCurrentSource(pin: SourcePin, explicit?: string): Promise<string> {
  if (!/^[a-f0-9]{40}$/.test(pin.sourceRevision) || !/^rust-v\d+\.\d+\.\d+$/.test(pin.tag) || pin.repository !== "https://github.com/openai/codex") throw new Error("invalid official current source bootstrap pin");
  const supplied = explicit ?? process.env.CODEX_REFERENCE_REPO;
  if (supplied) {
    const path = await realpath(supplied), result = await git(path, ["cat-file", "-e", `${pin.sourceRevision}^{commit}`]);
    if (result.exitCode) throw new Error(`reference override lacks pinned ${pin.sourceRevision}; fetch ${pin.tag} from ${pin.repository} or omit --source-repo/CODEX_REFERENCE_REPO for automatic bootstrap`);
    return path;
  }
  const cache = resolve(process.env.XDG_CACHE_HOME ?? resolve(homedir(), ".cache"), "splice/codemode-reference", `${pin.sourceRevision}.git`);
  await mkdir(cache, { recursive: true });
  try { await stat(resolve(cache, "HEAD")); }
  catch (err) {
    if (!isErrno(err, "ENOENT")) throw err;
    const initialized = await git(cache, ["init", "--bare", "--quiet"]);
    if (initialized.exitCode) throw new Error(`cannot initialize current source cache ${cache}: ${initialized.stderr.trim()}`);
  }
  if ((await git(cache, ["cat-file", "-e", `${pin.sourceRevision}^{commit}`])).exitCode !== 0) {
    const fetched = await git(cache, ["fetch", "--depth=1", "--no-tags", `${pin.repository}.git`, `refs/tags/${pin.tag}:refs/tags/${pin.tag}`]);
    if (fetched.exitCode && (await git(cache, ["cat-file", "-e", `${pin.sourceRevision}^{commit}`])).exitCode !== 0) throw new Error(`pinned source bootstrap failed; retry with network access or set CODEX_REFERENCE_REPO to a clone containing ${pin.sourceRevision}: ${fetched.stderr.trim()}`);
  }
  const tag = await git(cache, ["rev-parse", `${pin.tag}^{commit}`]);
  if (tag.exitCode || tag.stdout.trim() !== pin.sourceRevision) throw new Error("official reference tag moved or does not match the frozen source SHA");
  return cache;
}
