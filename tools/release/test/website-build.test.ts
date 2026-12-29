// The website build run as it is used, from a copy of the folder it reads, so a test can change or take away one of its
// files: what the build can't make it says, and the site it built before stays as it was.
import { afterAll, describe, expect, test } from "bun:test";
import { appendFileSync, cpSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { MEDIA } from "../downloads/website/build.ts";

const REPO = join(import.meta.dir, "..", "..", "..");
const SITE = "tools/release/downloads/website";
/** What build.ts reads outside its own folder: the console's brand images and the sources of the page's {{...}} values. */
const READS = [
  "app/src/main/resources/console/brand",
  "core/src/main/kotlin/splice/core/Versions.kt",
  "core/src/main/kotlin/splice/core/perf/HistoryWindow.kt",
  "core/src/main/kotlin/splice/core/topology/LanShareConfig.kt",
];

const made: string[] = [];
afterAll(() => {
  for (const dir of made) rmSync(dir, { recursive: true, force: true });
});

/** A copy of the site's sources, and the build run in it. */
function copy() {
  const root = mkdtempSync(join(tmpdir(), "splice-site-copy-"));
  made.push(root);
  for (const path of [SITE, ...READS]) cpSync(join(REPO, path), join(root, path), { recursive: true });
  const media = join(root, "media");
  for (const name of MEDIA) cpSync(join(REPO, SITE, "README.md"), join(media, name));
  const out = join(root, "site");
  const build = () => {
    const r = Bun.spawnSync([process.execPath, join(root, SITE, "build.ts"), out, "--media", media], { stderr: "pipe", stdout: "pipe" });
    return { code: r.exitCode, err: r.stderr.toString() };
  };
  return { site: join(root, SITE), out, build };
}

describe("the website build, from a copy of its sources", () => {
  test("keeps the site it built before when a file the host's root answers with is missing, and names it", () => {
    const { site, out, build } = copy();
    expect(build()).toEqual({ code: 0, err: "" });
    writeFileSync(join(out, "index.html"), "the site before");
    rmSync(join(site, "social-card.jpg"));
    const again = build();
    expect(again.code).toBe(1);
    expect(again.err).toContain("the site does not have: /splice-og.jpg");
    expect(readFileSync(join(out, "index.html"), "utf8")).toBe("the site before");
  });

  test("fails on a {{name}} it has no value for, also one every object has", () => {
    const { site, build } = copy();
    appendFileSync(join(site, "bands/fit.html"), "<p>{{constructor}}</p>\n");
    const r = build();
    expect(r.code).toBe(1);
    expect(r.err).toContain("the page names {{constructor}}");
  });
});
