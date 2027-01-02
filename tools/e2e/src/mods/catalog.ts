// bun tools/e2e/src/mods/catalog.ts app/build/libs/app-all.jar [--shots <folder>]
// One catalog. A packaged daemon on loopback holds one extension of every kind: TypeScript mods (an installed copy, a
// linked folder, a folder dropped into the mods folder), built-in modes, a JAR splice.toml pins, a JAR dropped into the
// mods folder, a trusted project's archive, and two capabilities of splice.toml. GET /api/mods lists each once with how
// it runs and where it is declared; `splice mod list` prints that list; the console's Splice Mods window draws it; and
// GET /api/modes still lists the daemon's own modes and nothing else. With --shots, the window's pictures are saved in
// both themes at 1440 and 3840 px, with a report of anything cut or past the right edge. No real client login.
import assert from "node:assert/strict";
import { chromium, type Page } from "@playwright/test";
import { createHash } from "node:crypto";
import { appendFileSync, chmodSync, mkdirSync, readFileSync, realpathSync, renameSync, writeFileSync } from "node:fs";
import { homedir } from "node:os";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";
import { parseArgs } from "node:util";
import { freePort } from "../../../lib/testing/ports.ts";
import { consoleKey } from "../lib/console-key.ts";
import { makeJar, makeTs } from "./folder-fixtures.ts";
import { MANAGEMENT, ModRun } from "./run.ts";

type Entry = {
  id: string; name: string; extension: "mod" | "mode" | "capability"; runtime: string; runs: string;
  declared: { where: string; text: string }; project?: string;
};
type Card = { id: string; name: string; state: string; facts: string[] };
const SHARED = ["id", "extension", "runtime", "runs", "declared"];
// the contract's example whose manifest uses every field: tools as objects, hook settings and settings
const SUPPORT = fileURLToPath(new URL("../../../../mods/contract/examples/support", import.meta.url));
const SIZES = [{ width: 1440, height: 900 }, { width: 3840, height: 2160 }];

/** What this run expects of each extension it set up: how it runs and where it is declared. */
const EXPECTED: Record<string, [runtime: string, where: string]> = {
  "mod:recorder": ["ts", "installed"], "mod:narrow": ["ts", "installed"], "mod:support": ["ts", "installed"],
  "mod:linked": ["ts", "linked"], "mod:globalts": ["ts", "mods-folder"],
  "mode:pinnote": ["jar", "splice.toml"], "mode:dropnote": ["jar", "mods-folder"],
  "capability:ledger": ["http", "splice.toml"], "capability:brief": ["mcp", "splice.toml"],
};

async function read<T>(run: ModRun, path: string): Promise<T> {
  const response = await run.daemon.api(path);
  assert.equal(response.status, 200, `GET ${path}`);
  return await response.json() as T;
}

/** The scratch home with one extension of each kind that is there before the daemon starts. */
function furnish(run: ModRun): { project: string; global: string } {
  const home = run.home.root;
  const global = join(home, ".splice/mods");
  mkdirSync(global, { recursive: true });
  for (const dir of [home, dirname(global), global]) chmodSync(dir, 0o700);
  renameSync(makeJar(run, "dropnote", 1), join(global, "dropnote.jar"));
  const pinned = join(home, "pinnote.jar");
  renameSync(makeJar(run, "pinnote", 1), pinned);
  const project = join(home, "alpha");
  mkdirSync(join(project, ".splice/mods"), { recursive: true });
  renameSync(makeJar(run, "alphajar", 1), join(project, ".splice/mods/probe.jar"));
  writeFileSync(join(home, ".claude.json"),
    JSON.stringify({ projects: { [project]: { hasTrustDialogAccepted: true } } }), { mode: 0o600 });
  appendFileSync(run.home.config, `
[[mods.jar]]
name = "pinnote"
path = ${JSON.stringify(pinned)}
sha256 = "${createHash("sha256").update(readFileSync(pinned)).digest("hex")}"

[capabilities.ledger]
heads = ["acme"]
worker = { kind = "http", url = "http://127.0.0.1:8998/apply" }

[capabilities.brief]
worker = { kind = "mcp", server = "notes", tool = "brief" }
`);
  return { project, global };
}

/** The route lists every extension once, each kind as it runs and where it is declared, and the older route is as it was. */
async function route(run: ModRun, project: string): Promise<Entry[]> {
  let entries: Entry[] = [];
  for (let tries = 0; tries < 60 && !entries.some(e => e.id === "mod:globalts"); tries++) {
    if (tries) await Bun.sleep(500);
    entries = (await read<{ mods: Entry[] }>(run, "/api/mods")).mods;
  }
  const byId = new Map(entries.map(e => [e.id, e]));
  assert.equal(byId.size, entries.length, "two entries share an id");
  for (const e of entries) for (const field of SHARED) assert.ok(field in e, `${e.name} has no ${field}`);
  for (const [id, [runtime, where]] of Object.entries(EXPECTED)) {
    const e = byId.get(id);
    assert.ok(e, `GET /api/mods does not list ${id}`);
    assert.deepEqual([e.runtime, e.declared.where], [runtime, where], id);
  }
  // the daemon names a project by its real path, which on macOS is not the /tmp path the scratch home was made at
  const archive = entries.filter(e => e.project === realpathSync(project) && e.extension === "mode");
  assert.deepEqual(archive.map(e => [e.name, e.runtime, e.declared.where]), [["alphajar", "jar", "project"]]);

  const modes = (await read<{ modes: Record<string, unknown>[] }>(run, "/api/modes")).modes;
  const own = entries.filter(e => e.extension === "mode" && !e.project);
  assert.deepEqual(modes.map(m => m.name), own.map(e => e.name), "GET /api/modes lists the daemon's own modes");
  for (const row of modes) {
    assert.ok(!SHARED.some(field => field in row), `GET /api/modes row ${String(row.name)} gained a field`);
    const entry = { ...byId.get(`mode:${String(row.name)}`) } as Record<string, unknown>;
    for (const field of SHARED) delete entry[field];
    assert.deepEqual(entry, row, `the entry of ${String(row.name)} is its GET /api/modes row`);
  }
  const builtIn = own.filter(e => e.declared.where === "splice.jar");
  assert.ok(builtIn.length > 0 && builtIn.every(e => e.runtime === "builtin"), "built-in modes run built in");
  assert.equal((await run.daemon.api("/api/mods/pinnote")).status, 404, "GET /api/mods/<name> finds TypeScript mods only");
  console.log(`GET /api/mods: ${entries.length} entries: ${entries.map(e => `${e.id} [${e.runtime}, ${e.declared.where}]`).join("; ")}`);
  return entries;
}

/** The example's row carries its manifest's own fields, and names what this version lists and does not act on. */
function manifestFields(entries: Entry[]): void {
  const row = entries.find(e => e.id === "mod:support") as Record<string, unknown> | undefined;
  assert.ok(row, "the support example is listed");
  const manifest = JSON.parse(readFileSync(join(SUPPORT, ".splice-mod/mod.json"), "utf8")) as Record<string, unknown>;
  for (const field of ["tools", "hooks", "config"]) assert.deepEqual(row[field], manifest[field], `${field} is listed as written`);
  const said = (row.declaredNotServed as string[]).join("\n");
  for (const words of ["listed and not run yet: lookup_order", "listed and not applied yet: ", "listed and not read yet: "]) {
    assert.ok(said.includes(words), `the row says ${words}: ${said}`);
  }
}

/** `splice mod list` prints one line for each entry, in the route's order, with the route's words under it. */
async function terminal(run: ModRun, entries: Entry[]): Promise<string> {
  const listed = await run.command("mod", "list");
  const lines = listed.split("\n");
  const heads = lines.filter(line => !line.startsWith("  "));
  assert.equal(heads.length, entries.length, "splice mod list prints one line for each entry");
  entries.forEach((e, at) => {
    assert.ok(heads[at]?.startsWith(e.name), `line ${at} is ${e.name}: ${heads[at]}`);
    assert.ok(lines.includes(`  Runs as ${e.runs}. Declared in ${e.declared.text}.`), `${e.id} says how it runs`);
  });
  return listed;
}

// What runs inside the console's page is written as script text: this project is checked without the browser's types.
const SPILL = "document.documentElement.scrollWidth - innerWidth";
// the collapsed card's one-line preview is cut on purpose; the card says it in full once open
const CUT = `[...document.querySelectorAll('.mods-modal *, [data-part="modes"] *')].filter((e) => {
  if (!e.getClientRects().length || e.matches(".mod-preview, .mods-body, .mods-search")) return false;
  const style = getComputedStyle(e);
  return (style.overflowX === "hidden" || style.textOverflow === "ellipsis") && e.scrollWidth > e.clientWidth + 1;
}).map(e => "cut: " + (e.textContent ?? "").trim().slice(0, 60))`;
const CARDS = `[...document.querySelectorAll(".mods-modal .mod-card")].map(el => ({
  id: el.dataset.extCard || "mode:" + el.dataset.modCard,
  name: (el.querySelector(".mod-name")?.textContent ?? "").trim(),
  state: (el.querySelector(".mod-state")?.textContent ?? "").trim(),
  facts: [...el.querySelectorAll(".mod-info > .mod-facts dd")].slice(0, 2).map(dd => (dd.textContent ?? "").trim()),
}))`;

/** Whether the page, the window or the Splice Mods part of Settings cut any text or ran past the right edge. */
async function faults(page: Page): Promise<string[]> {
  const spill = await page.evaluate<number>(SPILL);
  const cut = await page.evaluate<string[]>(CUT);
  return spill > 1 ? [...cut, `${spill}px past the right edge`] : cut;
}

/** The console's Splice Mods window draws a card for every entry, with the route's own words, in both themes and at
 *  both widths; nothing is cut and the page throws nothing. */
async function consoleWindow(run: ModRun, entries: Entry[], shots: string | undefined): Promise<string[]> {
  const report: string[] = [];
  const key = await consoleKey(run.daemon.url, MANAGEMENT);
  const browser = await chromium.launch({ executablePath: process.env.SCREEN_REVIEW_BROWSER || undefined, args: ["--no-sandbox"] });
  try {
    for (const theme of ["night", "day"]) for (const size of SIZES) {
      const context = await browser.newContext({
        viewport: size, serviceWorkers: "block",
        storageState: { cookies: [], origins: [{ origin: run.daemon.url, localStorage: [
          { name: "splice-console-access-key", value: key }, { name: "splice-console-theme", value: theme },
        ] }] },
      });
      const page = await context.newPage();
      const errors: string[] = [];
      page.on("pageerror", error => errors.push(error.message));
      const look = async (scene: string) => {
        await page.waitForTimeout(350);
        const name = `${scene}-${theme}-${size.width}`;
        if (shots) await page.screenshot({ path: join(shots, `${name}.jpg`), type: "jpeg", quality: 88 });
        const found = [...errors.map(e => `threw: ${e}`), ...await faults(page)];
        report.push(`${name}: ${found.length ? found.join("; ") : "no page error, nothing cut, nothing past the right edge"}`);
        assert.deepEqual(found, [], name);
      };
      await page.goto(run.daemon.url + "/settings.html", { waitUntil: "load" });
      const part = page.locator('[data-part="modes"]');
      await part.waitFor();
      await page.waitForTimeout(1500);
      await part.scrollIntoViewIfNeeded();
      const partText = (await part.innerText()).replace(/\s+/g, " ").trim();
      await look("settings-part");
      await part.click();
      const modal = page.locator(".mods-modal");
      await modal.locator(".mods-body .mod-card").first().waitFor();
      await look("window-top");
      await modal.locator('[data-section="typescript"]').evaluate(el => el.scrollIntoView({ block: "start" }));
      await look("window-other-kinds");

      await modal.locator(".mods-expand-all").click();
      await page.waitForTimeout(400);
      const drawn = await page.evaluate<Card[]>(CARDS);
      assert.deepEqual(
        drawn.map(card => [card.id, ...card.facts]).sort(),
        entries.map(e => [e.id, e.runs, e.declared.text]).sort(),
        `the window draws the route's entries (${theme}, ${size.width})`,
      );
      assert.equal(await modal.locator('[data-ext-card] [role="radio"], [data-ext-card] input').count(), 0,
        "the window switches the modes alone");
      if (!report.some(line => line.startsWith("window cards"))) {
        report.push(`settings part: ${partText}`);
        report.push(`window header: ${(await modal.locator(".mods-hd-l").innerText()).replace(/\s+/g, " ").trim()}`);
        for (const head of await modal.locator(".mods-sec-hd").allInnerTexts()) report.push(`section: ${head.replace(/\s+/g, " ").trim()}`);
        report.push(`window cards: ${drawn.map(card => `${card.name} [${card.state}]`).join("; ")}`);
      }
      report.push(`console ${theme} ${size.width}: ${drawn.length} cards for ${entries.length} route entries, each with the route's words`);

      // one card of each kind open: a JAR mode, then a TypeScript mod and a capability
      await modal.locator(".mods-expand-all").click();
      await modal.locator('[data-mod-toggle="pinnote"]').click();
      await modal.locator('[data-mod-card="pinnote"]').evaluate(el => el.scrollIntoView({ block: "start" }));
      await look("card-jar-mode");
      await modal.locator('[data-mod-toggle="pinnote"]').click();
      await modal.locator('[data-ext-toggle="mod:recorder"]').click();
      await modal.locator('[data-ext-toggle="capability:ledger"]').click();
      await modal.locator('[data-ext-card="mod:recorder"]').evaluate(el => el.scrollIntoView({ block: "start" }));
      await look("card-mod-and-capability");
      await modal.locator(".mods-body").evaluate((el) => { el.scrollTop = el.scrollHeight; });
      await look("window-end");
      await modal.locator('[data-ext-toggle="mod:support"]').click();
      await modal.locator('[data-ext-card="mod:support"]').evaluate(el => el.scrollIntoView({ block: "start" }));
      await look("card-manifest-fields");
      await modal.locator('[data-ext-toggle="mod:support"]').click();
      await modal.locator('[data-ext-toggle="mod:narrow"]').click();
      await modal.locator('[data-ext-card="mod:narrow"]').evaluate(el => el.scrollIntoView({ block: "start" }));
      await look("card-grant");
      await context.close();
    }
  } finally {
    await browser.close();
  }
  return report;
}

/** What the narrow mod lacks is said in the terminal and by the doctor, and the command they give grants it. */
async function grants(run: ModRun): Promise<void> {
  const command = "splice mod enable narrow --grant watch-turns";
  const missing = async () => ((await run.mod("narrow")) as unknown as { missing: { command: string }[] }).missing;
  assert.deepEqual((await missing()).map(need => need.command), [command]);
  assert.ok((await run.command("mod", "list")).includes("To grant it: " + command), "splice mod list offers the grant");
  assert.ok((await run.cli("doctor")).out.includes(command), "splice doctor offers the grant");
  const { pid } = await run.running("narrow");
  console.log(await run.command("mod", "enable", "narrow", "--grant", "watch-turns"));
  assert.deepEqual(await missing(), []);
  assert.equal((await run.running("narrow")).pid, pid, "the grant reaches the process that runs");
  assert.ok(!(await run.cli("doctor")).out.includes(command), "splice doctor has nothing left to offer");
}

async function exercise(artifact: string, shots: string | undefined): Promise<void> {
  const run = new ModRun(await freePort());
  const interrupt = () => {
    void run.cleanup().then(() => process.exit(130), (error) => { console.error(error); process.exit(1); });
  };
  const signals = ["SIGHUP", "SIGTERM", "SIGINT"] as const;
  for (const signal of signals) process.once(signal, interrupt);
  try {
    await run.prepare(artifact);
    const { project, global } = furnish(run);
    await run.start();
    await run.install("recorder");
    // the same module, declaring less than it uses
    await run.install("narrow", "recorder", { capabilities: ["watch-sessions"] });
    await run.command("mod", "install", SUPPORT);
    await run.running("support");
    await run.command("mod", "install", "--link", makeTs(run, "linked", 1));
    renameSync(makeTs(run, "globalts", 1), join(global, "globalts"));
    // a session in the trusted project, so the daemon serves that project's archive
    await run.client(crypto.randomUUID(), ["hello"], { cwd: project }).report;

    const entries = await route(run, project);
    manifestFields(entries);
    const listed = await terminal(run, entries);
    const report = await consoleWindow(run, entries, shots);
    console.log(report.join("\n"));
    await grants(run);
    if (shots) {
      // what is saved is for showing to others: neither the scratch home's name nor this account's own folder is in it
      const scrub = (text: string) => text.replaceAll("/private" + run.home.root, "<scratch home>")
        .replaceAll(run.home.root, "<scratch home>").replaceAll(homedir(), "<home>");
      writeFileSync(join(shots, "splice-mod-list.txt"), scrub(listed) + "\n");
      writeFileSync(join(shots, "api-mods.json"), scrub(JSON.stringify({ mods: entries }, null, 2)) + "\n");
      writeFileSync(join(shots, "report.txt"), scrub(report.join("\n")) + "\n");
    }
  } finally {
    await run.cleanup();
    for (const signal of signals) process.off(signal, interrupt);
  }
}

if (import.meta.main) {
  process.umask(0o077); // Build private packages even on a shared-development umask.
  const { values, positionals } = parseArgs({
    args: Bun.argv.slice(2), allowPositionals: true, options: { shots: { type: "string" } },
  });
  assert.ok(positionals.length === 1 && positionals[0], "Usage: bun tools/e2e/src/mods/catalog.ts <app-all.jar> [--shots <folder>]");
  const shots = values.shots ? resolve(values.shots) : undefined;
  if (shots) mkdirSync(shots, { recursive: true });
  await exercise(resolve(positionals[0]), shots);
  console.log("PASS: one catalog on the route, the terminal and the console.");
}
