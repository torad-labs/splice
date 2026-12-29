import { describe, expect, test } from "bun:test";
import { mkdirSync, mkdtempSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { liveStateDir, mgmtKey, readMgmtKey } from "./state.ts";

function withTempDir(run: (root: string) => void): void {
  const root = mkdtempSync(join(tmpdir(), "tools-lib-state-"));
  try {
    run(root);
  } finally {
    rmSync(root, { recursive: true, force: true });
  }
}

describe("liveStateDir", () => {
  test("honors SPLICE_STATE_DIR then CLAUDEX_STATE_DIR, ignoring blank/whitespace values", () => {
    withTempDir((root) => {
      const home = join(root, "home");
      mkdirSync(join(home, ".claude-codex", "state"), { recursive: true });

      expect(liveStateDir(home, { SPLICE_STATE_DIR: "/pointed/new", CLAUDEX_STATE_DIR: "/pointed/old" })).toBe(
        "/pointed/new",
      );
      expect(liveStateDir(home, { SPLICE_STATE_DIR: "", CLAUDEX_STATE_DIR: "/pointed/old" })).toBe("/pointed/old");
      expect(liveStateDir(home, { SPLICE_STATE_DIR: "   ", CLAUDEX_STATE_DIR: "/pointed/old" })).toBe("/pointed/old");
      expect(liveStateDir(home, { SPLICE_STATE_DIR: "   ", CLAUDEX_STATE_DIR: "" })).toBe(
        join(home, ".claude-codex", "state"),
      );
    });
  });

  test("defaults to ~/.splice/state when neither root exists, and adopts ~/.claude-codex/state when alone", () => {
    withTempDir((root) => {
      const home = join(root, "home");
      mkdirSync(home, { recursive: true });
      const current = join(home, ".splice", "state");
      const legacy = join(home, ".claude-codex", "state");

      expect(liveStateDir(home, {})).toBe(current);

      // Legacy root without state leaf (e.g., head config dir only) is never adopted.
      mkdirSync(join(home, ".claude-codex", "projects"), { recursive: true });
      expect(liveStateDir(home, {})).toBe(current);

      mkdirSync(legacy, { recursive: true });
      expect(liveStateDir(home, {})).toBe(legacy);
    });
  });

  test("when both state dirs exist, an empty current dir yields to a keyed legacy dir", () => {
    withTempDir((root) => {
      const home = join(root, "home");
      const current = join(home, ".splice", "state");
      const legacy = join(home, ".claude-codex", "state");
      mkdirSync(current, { recursive: true });
      mkdirSync(legacy, { recursive: true });

      // Neither keyed -> current wins.
      expect(liveStateDir(home, {})).toBe(current);

      // Only legacy keyed -> legacy wins.
      writeFileSync(join(legacy, "mgmt-key"), "legacy-token\n");
      expect(liveStateDir(home, {})).toBe(legacy);

      // Both keyed -> current wins.
      writeFileSync(join(current, "mgmt-key"), "current-token\n");
      expect(liveStateDir(home, {})).toBe(current);
    });
  });

  test("does not adopt legacy when current root or state path is a regular file", () => {
    withTempDir((root) => {
      const home = join(root, "home");
      mkdirSync(join(home, ".claude-codex", "state"), { recursive: true });
      writeFileSync(join(home, ".splice"), "not a directory");

      expect(liveStateDir(home, {})).toBe(join(home, ".splice", "state"));
    });
  });
});

describe("readMgmtKey", () => {
  test("reads and trims mgmt-key from an explicit directory", () => {
    withTempDir((root) => {
      writeFileSync(join(root, "mgmt-key"), "  sandbox-token  \n");
      expect(readMgmtKey(root)).toBe("sandbox-token");
    });
  });

  test("throws when mgmt-key is missing or blank", () => {
    withTempDir((root) => {
      expect(() => readMgmtKey(root)).toThrow(`mgmt-key missing at ${join(root, "mgmt-key")}`);
      writeFileSync(join(root, "mgmt-key"), "   \n");
      expect(() => readMgmtKey(root)).toThrow(`mgmt-key empty at ${join(root, "mgmt-key")}`);
    });
  });
});

describe("mgmtKey", () => {
  test("honors SPLICE_MGMT_KEY, then explicit overrides without fallthrough, then liveStateDir", () => {
    withTempDir((root) => {
      const home = join(root, "home");
      const current = join(home, ".splice", "state");
      const legacy = join(home, ".claude-codex", "state");
      const overrideDir = join(root, "override");
      const missingDir = join(root, "missing");
      mkdirSync(current, { recursive: true });
      mkdirSync(legacy, { recursive: true });
      mkdirSync(overrideDir, { recursive: true });

      writeFileSync(join(current, "mgmt-key"), "current-token\n");
      writeFileSync(join(legacy, "mgmt-key"), "legacy-token\n");
      writeFileSync(join(overrideDir, "mgmt-key"), "override-token\n");

      expect(mgmtKey({ SPLICE_MGMT_KEY: " env-token ", SPLICE_STATE_DIR: missingDir }, home)).toBe("env-token");
      expect(mgmtKey({ SPLICE_STATE_DIR: overrideDir, CLAUDEX_STATE_DIR: missingDir }, home)).toBe("override-token");
      expect(() => mgmtKey({ SPLICE_STATE_DIR: missingDir, CLAUDEX_STATE_DIR: overrideDir }, home)).toThrow(
        `no management key at ${join(missingDir, "mgmt-key")} (from SPLICE_STATE_DIR)`,
      );
      expect(mgmtKey({ SPLICE_STATE_DIR: "  ", CLAUDEX_STATE_DIR: overrideDir }, home)).toBe("override-token");
      expect(() => mgmtKey({ CLAUDEX_STATE_DIR: missingDir }, home)).toThrow(
        `no management key at ${join(missingDir, "mgmt-key")} (from CLAUDEX_STATE_DIR)`,
      );
      expect(mgmtKey({ SPLICE_STATE_DIR: " ", CLAUDEX_STATE_DIR: "" }, home)).toBe("current-token");

      rmSync(join(current, "mgmt-key"));
      expect(mgmtKey({}, home)).toBe("legacy-token");

      rmSync(join(legacy, "mgmt-key"));
      expect(() => mgmtKey({}, home)).toThrow("no management key");
    });
  });

  test("a command given a state directory whose name ends in a space reads that directory's key", () => {
    withTempDir((root) => {
      const spaced = join(root, "state ");
      const plain = join(root, "state");
      for (const [dir, key] of [[spaced, "spaced-token"], [plain, "plain-token"]] as const) {
        mkdirSync(dir);
        writeFileSync(join(dir, "mgmt-key"), key);
      }
      for (const name of ["SPLICE_STATE_DIR", "CLAUDEX_STATE_DIR"]) {
        const run = Bun.spawnSync(
          [process.execPath, "-e", 'import { mgmtKey } from "./state.ts"; console.log(mgmtKey());'],
          { cwd: import.meta.dir, env: { PATH: process.env.PATH, HOME: root, [name]: spaced } },
        );
        expect(run.stderr.toString()).toBe("");
        expect(run.stdout.toString()).toBe("spaced-token\n");
      }
    });
  });
});
