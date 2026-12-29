// install.sh over an install `splice upgrade` moved onto a release. The upgrade leaves share/splice.jar a link to
// releases/<release>/splice.jar (UpgradeActivation.kt), and the daemon it restarts opens its jar through that link. A
// person who then runs install.sh with a jar reporting that same release (a checkout's build, a prebuilt jar) is told "a
// splice that is already running keeps the old build until it restarts", so the daemon's open jar must still hold the
// bytes it opened. The JVM reads each class from its open jar at the offset it recorded on opening it: a jar rewritten
// in place under it fails every class it has not loaded yet.
//
// The sandbox is install-fixture.ts's, in SPLICE_JAR mode, the path a checkout's build also takes once its jar is
// copied in. The daemon is this test, holding the jar open through the link and reading it at an offset.
import { afterAll, describe, expect, test } from "bun:test";
import { closeSync, openSync, readFileSync, readSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { type Box, install, jarBytes, releasedInstall, removeSandboxes, sandbox, shimBytes } from "./install-fixture.ts";

afterAll(removeSandboxes);

const RELEASE = "0.7.0";
const OPENED = jarBytes(RELEASE, "old");
const REBUILT = jarBytes(RELEASE, "new");
// The live launcher is a real file a host may have edited since the upgrade published it.
const PUBLISHED = shimBytes(RELEASE, "old") + "// published\n";
const HUB = ["splice-mcp-holder", "splice-mcp-front"];

/** A sandbox whose share dir is the one `splice upgrade` leaves on RELEASE: the release's jar and launcher under
 *  releases/, `current` naming it, the live jar a link into it and the live launcher a real file (UpgradeLayout.kt).
 *  The candidate is another build of RELEASE. */
function upgradedInstall(): Box {
  const box = sandbox(RELEASE);
  releasedInstall(box, RELEASE);
  writeFileSync(join(box.share, "splice-launch"), PUBLISHED);
  for (const name of HUB) writeFileSync(join(box.share, name), name);
  writeFileSync(join(box.share, "managed-install"), "splice upgrade\n");
  return box;
}

/** What a reader of the open jar finds at offset 0, read by position as the JVM reads an entry. */
function readAtStart(fd: number): string {
  const bytes = Buffer.alloc(4096);
  return bytes.subarray(0, readSync(fd, bytes, 0, bytes.length, 0)).toString("utf8");
}

describe("install.sh over a release `splice upgrade` made current", () => {
  test("a run for that same release leaves the running daemon's jar holding the bytes it opened", async () => {
    const box = upgradedInstall();
    // The daemon runs `java -jar <share>/splice.jar daemon`: it opens the jar through the link and keeps it open.
    const daemonJar = openSync(join(box.share, "splice.jar"), "r");
    try {
      const r = await install(box);
      expect(r.code, r.out).toBe(0);
      expect(readAtStart(daemonJar)).toBe(OPENED);
      // The install still lands: the live jar and the release's kept copy are the new build.
      expect(readFileSync(join(box.share, "splice.jar"), "utf8")).toBe(REBUILT);
      expect(readFileSync(join(box.share, "releases", RELEASE, "splice.jar"), "utf8")).toBe(REBUILT);
      const repeat = await install(box);
      expect(repeat.code, repeat.out).toBe(0);
      const previous = join(box.share, "releases", "previous");
      expect(readFileSync(join(previous, "splice.jar"), "utf8")).toBe(OPENED);
      expect(readFileSync(join(previous, "splice-launch"), "utf8")).toBe(PUBLISHED);
      for (const name of HUB) {
        expect(readFileSync(join(previous, name), "utf8")).toBe(name);
      }
    } finally {
      closeSync(daemonJar);
    }
  });
});
