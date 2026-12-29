// install.sh's rollback says what it did (V4-299). After a failed commit it moved the previous jar and
// shim back without checking the moves: under `set -e` the first failed move ended the script with no
// line of its own, and the EXIT trap then deleted both backups, the only copy of the previous install.
//
// The sandbox is install-fixture.ts's. Here mv is faked too: it fails the shim's commit, so the rollback
// runs, and it fails every move out of a backup, so the rollback itself fails.
import { afterAll, describe, expect, test } from "bun:test";
import { readFileSync, readdirSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { install, intercept, removeSandboxes, sandbox } from "./install-fixture.ts";

afterAll(removeSandboxes);

const PREVIOUS_JAR = "previous jar\n";
const PREVIOUS_SHIM = "previous shim\n";

/** Runs the installer over a previous install whose restore cannot move the backups back. */
async function failedRollback() {
  const box = sandbox();
  intercept(box, "mv", `for arg in "$@"; do case "$arg" in *.backup.*) echo "mv: refused out of a backup" >&2; exit 1 ;; esac; done
case "\${@: -1}" in */splice-launch) echo "mv: refused the shim commit" >&2; exit 1 ;; esac`);
  writeFileSync(join(box.share, "splice.jar"), PREVIOUS_JAR);
  writeFileSync(join(box.share, "splice-launch"), PREVIOUS_SHIM);

  const { code, out } = await install(box);
  const backups = readdirSync(box.share).filter((name) => name.includes(".backup.")).map((name) => join(box.share, name));
  return { code, out, share: box.share, backups };
}

describe("install.sh rollback (V4-299)", () => {
  test("a rollback whose moves fail says so, keeps the backups and names the moves to make by hand", async () => {
    const r = await failedRollback();

    expect(r.code).not.toBe(0);
    expect(r.backups.length).toBe(2);
    expect(r.out).not.toContain("previous installation restored");
    expect(r.out).toContain("could NOT be restored");
    const jarBackup = r.backups.find((backup) => backup.includes(".splice.jar.backup."))!;
    const shimBackup = r.backups.find((backup) => backup.includes(".splice-launch.backup."))!;
    expect(readFileSync(jarBackup, "utf8")).toBe(PREVIOUS_JAR);
    expect(readFileSync(shimBackup, "utf8")).toBe(PREVIOUS_SHIM);
    expect(r.out).toContain(`  mv -f '${jarBackup}' '${join(r.share, "splice.jar")}'\n`);
    expect(r.out).toContain(`  mv -f '${shimBackup}' '${join(r.share, "splice-launch")}'\n`);
  });
});
