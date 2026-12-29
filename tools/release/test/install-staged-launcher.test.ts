// install.sh checks a launcher against the jar and then installs it. For a prebuilt jar with no launcher beside it, the
// launcher may be the one already installed, and it was checked before the installer took the lock `splice upgrade`
// holds and copied after: an upgrade that finished in between left another release's launcher at that path, and the
// installer put it beside the jar it had checked the earlier one against. The launcher is now copied once, before the
// check, and that copy is what is installed.
import { afterAll, expect, test } from "bun:test";
import { readFileSync, rmSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { flatInstall, install, intercept, jarBytes, removeSandboxes, sandbox, shimBytes } from "./install-fixture.ts";

afterAll(removeSandboxes);

test("the installed launcher that was checked is the one installed, though an upgrade replaced it before the lock", async () => {
  const box = sandbox();
  // The same release is installed, another build of it: its launcher pairs with the candidate jar, which has none beside it.
  flatInstall(box, "9.9.9");
  rmSync(box.candidate.shim);
  const upgraded = join(box.dir, "upgraded-launch");
  writeFileSync(upgraded, shimBytes("9.9.10", "upgraded"));
  // The installer makes its lock's pipe after every check and just before it takes the lock: an upgrade to another
  // release that ends then has replaced the installed launcher.
  intercept(box, "mkfifo", `cat ${JSON.stringify(upgraded)} > ${JSON.stringify(join(box.share, "splice-launch"))}`);

  const r = await install(box);

  expect(r.code, r.out).toBe(0);
  expect(readFileSync(join(box.share, "splice.jar"), "utf8")).toBe(jarBytes("9.9.9", "new"));
  expect(readFileSync(join(box.share, "splice-launch"), "utf8")).toBe(shimBytes("9.9.9", "old"));
  expect(readFileSync(join(box.share, "releases", "9.9.9", "splice-launch"), "utf8")).toBe(shimBytes("9.9.9", "old"));
});
