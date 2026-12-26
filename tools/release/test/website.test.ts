// Goal (Oct 31, 2026): redo the website so it uses the latest console UI. Instead of full
// screenshots it shows the actual components with fake data to highlight features, looks like a real product page,
// shows rather than tells, and discloses progressively as people scroll.
//
// So splice.torad.ai is one page whose product parts are the console's own markup on the console's own stylesheets,
// with made-up data, and a visitor can tell it works by opening it:
//   - every file the page loads is on the host, and no site file sits under /download, which the worker keeps for
//     releases (worker.ts);
//   - the install command the page shows is the one the host's /download page gives;
//   - the console stylesheets the page loads are the console's current ones, byte for byte, so the site keeps up with
//     the console;
//   - nothing the page offered before the redo is lost: every command, path, question, link and control in keep.json;
//   - nothing private is on it: no address, no key, no path or host of the machine that built it.
// The build is run as it is used, `bun tools/release/downloads/website/build.ts <out> --media <dir>`, and it never
// replaces a folder it did not write, and writes nothing when a file the page loads is missing.
import { afterAll, describe, expect, test } from "bun:test";
import { existsSync, mkdtempSync, readdirSync, readFileSync, rmSync, statSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join, relative, resolve } from "node:path";
import worker from "../downloads/worker.ts";
import { MEDIA } from "../downloads/website/build.ts";

const REPO = join(import.meta.dir, "..", "..", "..");
const BUILD = join(REPO, "tools/release/downloads/website/build.ts");
const SHEETS = join(REPO, "tools/release/downloads/website/console");
const KEEP = JSON.parse(readFileSync(join(REPO, "tools/release/downloads/website/keep.json"), "utf8")) as Record<string, string[]>;

/** A fresh folder under the system's temp folder, removed when the file's tests end. */
const made: string[] = [];
function temp(prefix: string): string {
  const dir = mkdtempSync(join(tmpdir(), prefix));
  made.push(dir);
  return dir;
}
afterAll(() => {
  for (const dir of made) rmSync(dir, { recursive: true, force: true });
});

/** A media folder holding a small stand-in for each film file the page loads, minus [without]. */
function media(without: string[] = []): string {
  const dir = temp("splice-site-media-");
  for (const name of MEDIA) if (!without.includes(name)) writeFileSync(join(dir, name), `stand-in ${name}`);
  return dir;
}

function run(out: string, mediaDir: string) {
  const r = Bun.spawnSync([process.execPath, BUILD, out, "--media", mediaDir], { cwd: REPO, stderr: "pipe", stdout: "pipe" });
  return { code: r.exitCode, err: r.stderr.toString() };
}

function files(dir: string): string[] {
  return readdirSync(dir, { recursive: true, encoding: "utf8" }).filter((f) => statSync(join(dir, f)).isFile()).map((f) => f.split("\\").join("/"));
}

/** Every path on this host a page or stylesheet names: href, src, poster, srcset candidates, CSS url()s and the
 *  host's own full address. */
function rootPaths(text: string, base: string): string[] {
  const found = new Set<string>();
  const add = (url: string) => {
    if (/^(data:|https?:|mailto:|#|\/\/)/.test(url) || url === "") return;
    const path = url.startsWith("/") ? url : `${base}${url}`;
    found.add(path.split(/[?#]/)[0]!);
  };
  for (const m of text.matchAll(/\b(?:href|src|poster)="([^"]*)"/g)) add(m[1]!);
  for (const m of text.matchAll(/\bsrcset="([^"]+)"/g)) for (const c of m[1]!.split(",")) add(c.trim().split(/\s+/)[0] ?? "");
  const css = text.replace(/url\(\s*"data:[^"]*"\s*\)|url\(\s*'data:[^']*'\s*\)|url\(\s*data:[^)]*\)/g, "");
  for (const m of css.matchAll(/url\(\s*["']?([^"')]+)["']?\s*\)/g)) add(m[1]!.trim());
  for (const m of text.matchAll(/https:\/\/splice\.torad\.ai(\/[^"\s#?)]*)/g)) if (!m[1]!.startsWith("/download")) found.add(m[1]!);
  return [...found];
}

/** The page's words as a reader sees them: no scripts, styles or tags, entities decoded, quotes straightened. A <wbr>
 *  only marks where a long line may break, so it adds nothing to the words. */
function words(html: string): string {
  return html
    .replace(/<(script|style)\b[\s\S]*?<\/\1>/g, " ")
    .replace(/<wbr\s*\/?>/g, "")
    .replace(/<[^>]+>/g, " ")
    .replace(/&nbsp;|&#160;/g, " ").replace(/&lt;/g, "<").replace(/&gt;/g, ">").replace(/&quot;|&#34;/g, '"')
    .replace(/&#39;|&apos;|&#x27;/g, "'").replace(/&amp;/g, "&")
    .replace(/[\u2018\u2019]/g, "'").replace(/[\u201C\u201D]/g, '"')
    .replace(/\s+/g, " ");
}

/** The page's head as keep.json's head list writes it: `key = content` for each meta tag with a name or property (its
 *  media after the key), and `rel = href` for each link but stylesheets and preloads. */
function headEntries(html: string): string[] {
  const head = html.slice(0, html.indexOf("</head>"));
  const attr = (tag: string, a: string) => new RegExp(`\\b${a}="([^"]*)"`).exec(tag)?.[1];
  const found: string[] = [];
  for (const m of head.matchAll(/<meta\b[^>]*>/g)) {
    const key = attr(m[0], "name") ?? attr(m[0], "property");
    const media = attr(m[0], "media");
    if (key) found.push(`${key}${media ? ` ${media}` : ""} = ${attr(m[0], "content") ?? ""}`);
  }
  for (const m of head.matchAll(/<link\b[^>]*>/g)) {
    const rel = attr(m[0], "rel");
    if (rel && rel !== "stylesheet" && rel !== "preload") found.push(`${rel} = ${attr(m[0], "href") ?? ""}`);
  }
  return found;
}

/** The page cut at each band: the text from one `<section class="pg-band` to the next, keyed by the band's id. */
function bands(html: string): Map<string, string> {
  const cut = html.split(/(?=<section class="pg-band)/).slice(1);
  return new Map(cut.map((b) => [/^<section [^>]*\bid="([^"]+)"/.exec(b)?.[1] ?? "", b]));
}

describe("splice.torad.ai's website", () => {
  const out = join(temp("splice-site-"), "site");
  const built = run(out, media());
  const page = existsSync(join(out, "index.html")) ? readFileSync(join(out, "index.html"), "utf8") : "";

  test("the build writes the page", () => {
    expect(built.err).toBe("");
    expect(built.code).toBe(0);
    expect(page).toContain("<html");
  });

  test("every file the page and its stylesheets load is on the host", () => {
    const have = new Set(files(out).map((f) => `/${f}`));
    const missing: string[] = [];
    for (const p of rootPaths(page, "/")) if (p !== "/" && !have.has(p)) missing.push(`index.html -> ${p}`);
    for (const css of files(out).filter((f) => f.endsWith(".css"))) {
      const base = `/${css.slice(0, css.lastIndexOf("/") + 1)}`;
      for (const p of rootPaths(readFileSync(join(out, css), "utf8"), base)) if (!have.has(p)) missing.push(`${css} -> ${p}`);
    }
    expect(missing).toEqual([]);
  });

  test("no site file sits under /download, which the worker keeps for releases", () => {
    expect(files(out).filter((f) => f === "download" || f.startsWith("download/"))).toEqual([]);
  });

  test("the install command on the page is the one the host's /download page gives", async () => {
    const none = { async get() { return null; }, async head() { return null; } };
    const home = await worker.fetch(new Request("https://splice.torad.ai/download"), { RELEASES: none, ASSETS: { fetch: async () => new Response("") } });
    const command = (await home.text()).split("\n").map((l) => l.trim()).find((l) => l.startsWith("curl "));
    expect(command).toBeDefined();
    expect(words(page)).toContain(command!);
  });

  // (Rewritten Nov 2026: the console moved to the Night Deck kit, and the bands' console markup kept its own copies of
  // the stylesheets it was drawn on, beside the page in console/.)
  test("the page draws on its copies of the console's stylesheets, byte for byte", () => {
    for (const name of ["tokens.css", "console.css"]) {
      expect(page).toContain(`href="/console/${name}"`);
      expect(readFileSync(join(out, "console", name), "utf8")).toBe(readFileSync(join(SHEETS, name), "utf8"));
    }
    for (const css of files(join(out, "console")).filter((f) => f.endsWith(".css"))) {
      expect(readFileSync(join(out, "console", css), "utf8")).toBe(readFileSync(join(SHEETS, css), "utf8"));
    }
  });

  test("every command, path, question and control the page offered before is still on it", () => {
    const text = words(page);
    const gone = [...KEEP.commands!, ...KEEP.code!, ...KEEP.questions!, ...KEEP.controls!].filter((item) => !text.includes(item));
    expect(gone).toEqual([]);
  });

  test("the open-source page offers installation and source without a sales pitch", () => {
    expect(words(page)).not.toMatch(/contact sales/i);
    expect(page).toContain('href="#setup">Install Splice');
    expect(page).toContain('href="https://github.com/torad-labs/splice/blob/main/docs/wiki/team-server-mode.md"');
  });

  test("personal and hosted paths explain account limits and routing before the tour", () => {
    const choices = /<nav [^>]*aria-label="Ways to use Splice"[^>]*>[^]*?<\/nav>/.exec(page)?.[0] ?? "";
    for (const id of ["same-setup", "server", "trust"]) expect(choices).toContain('href="#' + id + '"');
    expect(words(choices)).toMatch(/personal subscription/i);
    expect(words(choices)).toMatch(/provider API keys/i);
    expect(words(choices)).toMatch(/ban/i);
    expect(words(choices)).toMatch(/prompts.*server/i);
    expect(words(bands(page).get("more")!)).not.toContain("and on a team server");
  });

  test("the compact Menu links directly to Splice decisions as well as other products", () => {
    const menu = page.split('id="fr-chapters"')[1]?.split("</nav>")[0] ?? "";
    for (const id of ["apps", "server", "trust", "fit", "setup", "questions"]) {
      expect(menu).toContain('href="#' + id + '"');
      expect(page).toContain('id="' + id + '"');
    }
    expect(menu).toContain('href="https://torad.ai/seatd"');
  });

  test("the model picker explains both the billing label and the illustrated amount", () => {
    const picker = words(bands(page).get("same-setup")!);
    expect(picker).toMatch(/API Usage Billing.*Anthropic/i);
    expect(picker).toMatch(/estimate at API rates/i);
  });

  test("every link the page offered before is still on it", () => {
    const hrefs = new Set([...page.matchAll(/\bhref="([^"]*)"/g)].map((m) => m[1]!.replace(/&amp;/g, "&")));
    expect(KEEP.links!.filter((link) => !hrefs.has(link))).toEqual([]);
  });

  // A link to the page shared in a chat or a post shows the social card the site itself serves, a JPEG at the size the
  // head gives, so a preview draws it whole. (Rewritten Nov 1, 2026: the old card, held with the film in the torad
  // repository, drew "Runs on your computer", the line that was struck; the new card lives beside the page.)
  test("a shared link shows the social card the site serves, at the size the head gives", () => {
    const meta = (p: string) => new RegExp(`<meta property="${p}" content="([^"]*)"`).exec(page)?.[1];
    const url = meta("og:image") ?? "";
    expect(url.startsWith("https://splice.torad.ai/")).toBe(true);
    const jpg = readFileSync(join(out, url.slice("https://splice.torad.ai/".length)));
    expect([jpg[0], jpg[1]]).toEqual([0xff, 0xd8]);
    let at = 2;
    let size: number[] | undefined;
    while (at + 8 < jpg.length && !size) {
      const marker = jpg[at + 1]!;
      // a frame header (SOF0 to SOF2): length, precision, then the height and the width
      if (marker >= 0xc0 && marker <= 0xc2) size = [jpg.readUInt16BE(at + 7), jpg.readUInt16BE(at + 5)];
      at += 2 + jpg.readUInt16BE(at + 2);
    }
    expect(size).toEqual([Number(meta("og:image:width")), Number(meta("og:image:height"))]);
    expect(size).toEqual([1200, 630]);
  });

  // Search engines, link previews and browsers read the head, not the page: what the live page's head told them is still
  // told, and its JSON-LD graph still names the app, the page and the company behind it.
  test("the head still tells search engines, link previews and browsers what the page before it did", () => {
    const have = headEntries(page);
    const gone = KEEP.head!.filter((e) => (e.includes(" = ") ? !have.includes(e) : !have.some((h) => h.startsWith(`${e} = `))));
    expect(gone).toEqual([]);
    const ld = /<script type="application\/ld\+json">([\s\S]*?)<\/script>/.exec(page)?.[1];
    expect(ld).toBeDefined();
    const graph = (JSON.parse(ld!) as { "@graph": Array<{ "@type": string; name?: string; url?: string }> })["@graph"];
    expect(KEEP.schema!.filter((t) => !graph.some((n) => n["@type"] === t))).toEqual([]);
    expect(graph.find((n) => n["@type"] === "SoftwareApplication")).toMatchObject({ name: "splice", url: "https://splice.torad.ai/" });
  });

  // A phone's browser bar takes the page's colour: the console's own ground in each theme, so the bar and the page meet
  // without a seam.
  test("the browser bar wears the page's own ground in each theme", () => {
    const tokens = readFileSync(join(SHEETS, "tokens.css"), "utf8");
    const token = (name: string) => new RegExp(`--splice-${name}:\\s*(#[0-9A-Fa-f]{6})`).exec(tokens)?.[1]?.toLowerCase();
    const bar = (scheme: string) => headEntries(page).find((e) => e.startsWith(`theme-color (prefers-color-scheme: ${scheme}) = `))?.split(" = ")[1]?.toLowerCase();
    expect(bar("light")).toBe(token("paper"));
    expect(bar("dark")).toBe(token("night"));
  });

  // Links people shared to a section of the page before the redo (#faq, #teamwork ...) open at the band that took its
  // place, not at the top.
  test("a link to a section of the page before the redo opens at the band that took its place", () => {
    const took: Record<string, string> = { "same-setup": "same-setup", switch: "resume", teamwork: "teams", dashboard: "console", limits: "more", setup: "setup", faq: "questions", install: "install" };
    const cut = bands(page);
    const astray = KEEP.anchors!.filter((id) => {
      const band = took[id];
      if (!band || !cut.has(band)) return true;
      return (page.match(new RegExp(`\\bid="${id}"`, "g")) ?? []).length !== 1 || !new RegExp(`\\bid="${id}"`).test(cut.get(band)!);
    });
    expect(astray).toEqual([]);
  });

  // page.js reveals each [data-reveal] as it scrolls into view. A band with none would show everything at once and take no
  // part in the page's progressive disclosure.
  test("every band takes part in the reveal as it scrolls into view", () => {
    const cut = bands(page);
    expect(cut.size).toBeGreaterThan(0);
    expect([...cut].filter(([, b]) => !/\bdata-reveal\b/.test(b)).map(([id]) => id)).toEqual([]);
  });

  // Browsers, bookmarks, home screens and link previews ask the host's root for its icons without reading the page, and
  // the page before the redo answered all of them.
  test("the icons asked for at the host's root are there", () => {
    const root = ["favicon.ico", "favicon.svg", "favicon-32.png", "apple-touch-icon.png", "site.webmanifest"];
    expect(root.filter((f) => !existsSync(join(out, f)))).toEqual([]);
    const png = [0x89, 0x50, 0x4e, 0x47];
    const ico = readFileSync(join(out, "favicon.ico"));
    expect([...ico.subarray(0, 6)]).toEqual([0, 0, 1, 0, 1, 0]); // an icon file holding one image
    expect([...ico.subarray(ico.readUInt32LE(18), ico.readUInt32LE(18) + 4)]).toEqual(png);
    expect([...readFileSync(join(out, "apple-touch-icon.png")).subarray(0, 4)]).toEqual(png);
    expect([...readFileSync(join(out, "favicon-32.png")).subarray(0, 4)]).toEqual(png);
    const manifest = JSON.parse(readFileSync(join(out, "site.webmanifest"), "utf8")) as { name: string; icons: Array<{ src: string }> };
    expect(manifest.name).toBe("splice");
    expect(manifest.icons.length).toBeGreaterThan(0);
    expect(manifest.icons.map((i) => i.src).filter((src) => !existsSync(join(out, src.replace(/^\//, ""))))).toEqual([]);
  });

  // The page before the redo copied only the install line. Pasting more lines at once hands the later ones to whatever
  // reads the terminal next: `splice add codex` would run before splice is on the PATH, and `claudex` would answer the
  // sign-in's prompt.
  test("a Copy button that copies the install command copies that line alone", () => {
    const copies = [...page.matchAll(/\bdata-copy="([^"]*)"/g)].map((m) => m[1]!.replace(/&#10;/g, "\n").replace(/&amp;/g, "&"));
    const install = copies.filter((c) => c.includes("install.sh"));
    expect(install.length).toBeGreaterThan(0);
    expect(install.filter((c) => c !== "curl -fsSL https://splice.torad.ai/download/install.sh | bash")).toEqual([]);
  });

  // "Each release of splice is tested with one version of Claude Code": the version the page names is the one this
  // splice is pinned to (Versions.kt), wherever the page draws Claude Code's version. The status line drawn for a newer
  // one says what the daemon says then, in its words, about a version that is really newer than the pin.
  test("the page names the Claude Code version splice is tested with, and draws a newer one as newer", () => {
    const tested = /TESTED_CLAUDE_CODE: String = "([^"]+)"/.exec(readFileSync(join(REPO, "core/src/main/kotlin/splice/core/Versions.kt"), "utf8"))?.[1];
    expect(tested).toBeDefined();
    // every regex metacharacter, not only the dot: a version holds only digits and dots, and the escape says so for any string
    const esc = (s: string) => s.replace(/[.*+?^${}()|[\]\\]/g, "\\$&");
    const text = words(page);
    const said = new RegExp(`Claude Code (\\d+\\.\\d+\\.\\d+) is newer than the version splice \\d+\\.\\d+\\.\\d+ was tested with \\(${esc(tested!)}\\)`).exec(text);
    expect(said).not.toBeNull();
    expect(Bun.semver.order(said![1]!, tested!)).toBe(1);
    const line = tested!.split(".").slice(0, 2).join(".");
    const drawn = [...text.matchAll(new RegExp(`(?<![\\d.])${esc(line)}\\.\\d+(?!\\d)`, "g"))].map((m) => m[0]);
    expect(drawn.filter((v) => v !== tested && v !== said![1])).toEqual([]);
    expect(drawn.filter((v) => v === tested).length).toBeGreaterThan(1);
  });

  // "Where do my prompts go?" promises how long splice keeps them. Unless someone sets "Keep prompts and answers for",
  // saved prompts and answers follow the history window, which a fresh install sets to HISTORY_DEFAULT_DAYS
  // (SpliceConfig.traceKeptDays): the answer says that number, in its peek and its figure, and no other.
  test("the answer on where prompts go says how long a fresh install keeps them", () => {
    const days = /HISTORY_DEFAULT_DAYS: Int = (\d+)/.exec(readFileSync(join(REPO, "core/src/main/kotlin/splice/core/perf/HistoryWindow.kt"), "utf8"))?.[1];
    expect(days).toBeDefined();
    const answer = /<details class="qa-q" id="qa-q-prompts">[\s\S]*?<\/details>/.exec(page)?.[0] ?? "";
    expect(answer).toContain(`<b>${days}</b> days</span></summary>`);
    expect(answer).toContain(`aria-label="Kept for ${days} days`);
    expect([...words(answer).matchAll(/\b(\d+) days\b/g)].map((m) => m[1]).filter((n) => n !== days)).toEqual([]);
  });

  // Nov 1, 2026: one feature gets its own section, the ability to connect another computer to a running splice on
  // another computer, the way the Mac uses the subscriptions and heads of this computer after one setup command. Its band shows the machine with the logins
  // sharing its door, the one command the other machine runs (its Copy button copies that line alone), and the door
  // every model rides on (docs/specs/door-network.md), and the header links to it. Every `splice share` and
  // `splice remote` the page draws is a verb those commands take today, and every address it draws is on the port
  // splice shares on.
  test("a band shows another computer running on this one's door after one command", () => {
    const band = bands(page).get("share") ?? "";
    expect(band).toContain("data-reveal");
    const source = (path: string) => readFileSync(join(REPO, path), "utf8");
    const port = /SHARE_DEFAULT_PORT: Int = (\d+)/.exec(source("core/src/main/kotlin/splice/core/topology/LanShareConfig.kt"))?.[1];
    expect(port).toBeDefined();
    const one = `splice remote add http://tower.lan:${port} --as claude-remote`;
    const text = words(band);
    expect(["splice share on", one, "splice remote", "splice share off"].filter((s) => !text.includes(s))).toEqual([]);
    // A machine shares its door alone: an address per command, a login or a list of models is gone from the band.
    expect(["?auth=", "?models="].filter((s) => text.includes(s))).toEqual([]);
    const copies = [...band.matchAll(/\bdata-copy="([^"]*)"/g)].map((m) => m[1]!.replace(/&amp;/g, "&"));
    expect(copies).toContain(one);
    expect(page).toContain('href="#share"');
    // A usage string is one constant, written as one literal or as several joined with `+` where a line would run long.
    const verbs = (path: string, name: string) => {
      const literals = new RegExp(`${name}(?:: String)? =((?:\\s*\\+?\\s*"[^"]*")+)`).exec(source(path))![1]!;
      const usage = [...literals.matchAll(/"([^"]*)"/g)].map((m) => m[1]!).join("");
      return usage.split(" | ").map((p) => p.trim().replace(/^\[|\]$/g, "").split(/\s+/)[0]!);
    };
    const share = verbs("features/share/src/main/kotlin/splice/share/command/ShareCommand.kt", "SHARE_USAGE");
    const remote = verbs("features/share/src/main/kotlin/splice/share/command/RemoteCommand.kt", "REMOTE_USAGE");
    const all = words(page);
    const unknown = [
      ...[...all.matchAll(/\bsplice share (\w+)/g)].map((m) => m[1]!).filter((v) => !share.includes(v)).map((v) => `splice share ${v}`),
      ...[...all.matchAll(/\bsplice remote (\w+)/g)].map((m) => m[1]!).filter((v) => !remote.includes(v)).map((v) => `splice remote ${v}`),
      ...[...all.matchAll(/\btower\.lan:(\d+)/g)].map((m) => m[1]!).filter((p) => p !== port).map((p) => `port ${p}`),
    ];
    expect(unknown).toEqual([]);
  });

  // The share band draws the door and nothing per command: every address a reader can paste is on the share port and
  // names the door, never one command's own name.
  test("the share band draws the door's address and no per-command address", () => {
    const band = bands(page).get("share") ?? "";
    const source = (path: string) => readFileSync(join(REPO, path), "utf8");
    const port = /SHARE_DEFAULT_PORT: Int = (\d+)/.exec(source("core/src/main/kotlin/splice/core/topology/LanShareConfig.kt"))?.[1];
    const paths = [...band.matchAll(new RegExp(`tower\\.lan:${port}/([\\w<>.\\-/]*)`, "g"))].map((m) => m[1]!);
    expect(paths.length).toBeGreaterThan(0);
    expect(paths.filter((p) => p !== "" && !p.startsWith("door"))).toEqual([]);
  });

  // Nov 1, 2026: a line like "runs on your computer" is filler, since of course it runs on the person's computer.
  // A shared link shows the page in small: its picture, described by the alt text, says what the page's headline says,
  // and neither the picture's description nor anything a visitor reads on the page carries the line that was struck.
  // (The film window keeps the film's own captions, which are the film's words.)
  test("the link preview carries the page's headline, and the page never says it runs on your computer", () => {
    const h1 = words(/<h1\b[\s\S]*?<\/h1>/.exec(page)?.[0] ?? "").trim();
    expect(h1.length).toBeGreaterThan(0);
    const head = headEntries(page);
    for (const key of ["og:image:alt", "twitter:image:alt"]) {
      const alt = head.find((e) => e.startsWith(`${key} = `)) ?? "";
      expect(alt).toContain(h1);
      expect(alt.toLowerCase()).not.toContain("runs on your computer");
    }
    const read = words(page.replace(/<dialog\b[\s\S]*?<\/dialog>/g, " ")).toLowerCase();
    expect(read).not.toContain("runs on your computer");
  });

  // The product parts are pictures of the console with made-up data, so their Allow, Save or preset buttons do nothing
  // here. A visitor's Tab key never lands on one: every button and field on the page does something (copies, picks
  // a theme, opens the menu, replays a session, plays or closes the film), switches a tab or step, or is drawn only and out of the focus
  // order.
  test("every button and field on the page does something, or is drawn only and skipped by the Tab key", () => {
    expect(page).toContain("<main");
    const acts = /\bdata-(copy|theme-choice|menu|film|film-close|replay)\b/;
    const sessions = bands(page).get("sessions") ?? "";
    expect(sessions).toContain("data-replay");
    for (const action of ["list", "read", "stop", "resume"]) {
      expect(sessions).toContain(`splice session ${action}`);
    }
    const dead: string[] = [];
    for (const m of page.matchAll(/<(button|input|select|textarea)\b([^>]*)>/g)) {
      const [tag, kind, attrs] = [m[0], m[1]!, m[2]!];
      const type = /\btype="([^"]*)"/.exec(attrs)?.[1] ?? (kind === "input" ? "text" : "");
      if (kind === "input" && ["radio", "checkbox", "hidden"].includes(type)) continue;
      if (acts.test(attrs)) continue;
      if (/\bdata-drawn\b/.test(attrs) && /\btabindex="-1"/.test(attrs)) continue;
      dead.push(tag.length > 120 ? `${tag.slice(0, 117)}...` : tag);
    }
    expect(dead).toEqual([]);
  });

  test("nothing private is on the page or in any file it ships", () => {
    const leaks: string[] = [];
    const patterns: Array<[string, RegExp]> = [
      ["an email address", /[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\.[A-Za-z]{2,}/],
      ["a path of the machine that built it", /file:\/\/|\/home\/|\/Users\/|\/tmp\//],
      ["a local host", /127\.0\.0\.1|localhost|0\.0\.0\.0/],
      ["a key or token", /\b(sk-[A-Za-z0-9_-]{12,}|sk-ant-[A-Za-z0-9_-]{8,}|ghp_[A-Za-z0-9]{20,}|gh[ousr]_[A-Za-z0-9]{20,}|xox[abpr]-[A-Za-z0-9-]{10,}|AKIA[A-Z0-9]{16}|eyJ[A-Za-z0-9_-]{20,}\.[A-Za-z0-9_-]{10,})/],
    ];
    for (const f of files(out).filter((f) => /\.(html|css|js|json|svg|vtt|webmanifest|txt)$/.test(f))) {
      const text = readFileSync(join(out, f), "utf8");
      for (const [what, re] of patterns) if (re.test(text)) leaks.push(`${f}: ${what} (${re.exec(text)![0]})`);
    }
    expect(leaks).toEqual([]);
  });
});

describe("the website build", () => {
  test("never replaces a folder it did not write", () => {
    const out = temp("splice-site-foreign-");
    writeFileSync(join(out, "notes.txt"), "someone's work");
    const r = run(out, media());
    expect(r.code).not.toBe(0);
    expect(r.err).toContain(out);
    expect(readFileSync(join(out, "notes.txt"), "utf8")).toBe("someone's work");
  });

  test("replaces its own earlier output", () => {
    const out = join(temp("splice-site-again-"), "site");
    expect(run(out, media()).code).toBe(0);
    writeFileSync(join(out, "left-over.txt"), "from the last build");
    const again = run(out, media());
    expect(again.err).toBe("");
    expect(again.code).toBe(0);
    expect(existsSync(join(out, "left-over.txt"))).toBe(false);
    expect(existsSync(join(out, "index.html"))).toBe(true);
  });

  test("writes nothing when a file the page loads is missing, and names it", () => {
    const parent = temp("splice-site-missing-");
    const out = join(parent, "site");
    const film = MEDIA.find((m) => m.endsWith(".mp4"));
    expect(film).toBeDefined();
    const r = run(out, media([film!]));
    expect(r.code).not.toBe(0);
    expect(r.err).toContain(film!);
    expect(existsSync(out)).toBe(false);
  });

  // The config says how to build the site, and deploys the folder that command writes, which git never carries.
  test("the wrangler config deploys the folder the build writes", () => {
    const config = readFileSync(join(REPO, "tools/release/downloads/wrangler.jsonc"), "utf8");
    const deploys = /"directory":\s*"([^"]+)"/.exec(config)?.[1];
    const writes = /bun tools\/release\/downloads\/website\/build\.ts (\S+)/.exec(config)?.[1];
    expect(deploys).toBeDefined();
    expect(writes).toBeDefined();
    expect(resolve(REPO, "tools/release/downloads", deploys!)).toBe(resolve(REPO, writes!));
    const ignored = readFileSync(join(REPO, ".gitignore"), "utf8").split("\n").map((l) => l.trim().replace(/^\//, "").replace(/\/$/, ""));
    expect(ignored).toContain(relative(REPO, resolve(REPO, writes!)));
  });
});
