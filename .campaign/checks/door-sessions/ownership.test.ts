import { expect, test } from "bun:test";
import { writeFileSync } from "node:fs";
import { join } from "node:path";
import { Splice } from "../server/lib/harness.ts";
import { start } from "./lib/launch.ts";

test("a launcher cannot give cleanup a PID belonging to another process", async () => {
  const s = await Splice.create("");
  try {
    const other = Bun.spawn(["true"]);
    await other.exited;
    writeFileSync(join(s.home, ".local/share/splice/splice-launch"), `#!/bin/sh
echo WRONG=1 > "$HOME/stand-in-env-${other.pid}.txt"
echo ${other.pid} > "$HOME/stand-in-started-$STAND_IN_SESSION"
exec sleep 600
`);
    await expect(start(s)).rejects.toThrow(/PID mismatch/);
  } finally {
    await s.dispose();
  }
});
