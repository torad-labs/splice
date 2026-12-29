// NEW: local review persistence, discovery, and HTTP boundary controls over synthetic files only.
import { afterEach, beforeEach, describe, expect, spyOn, test } from "bun:test";
import { mkdirSync, readFileSync, readdirSync, rmSync, statSync, symlinkSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { discover, parseMutation, ReviewStore } from "./store.ts";
import { startReview } from "./server.ts";
import { fixture } from "./fixtures/fixture.ts";
import type { Feedback, Screen } from "./types.ts";

let f: ReturnType<typeof fixture>;
beforeEach(() => { f = fixture(); });
afterEach(() => f.remove());

describe("screen review", () => {
  test("verdict and normalized note position survive a new store, with private file permissions", () => {
    const at = "2026-10-07T12:00:00-05:00";
    const store = new ReviewStore(f.feedbackFile, () => at);
    store.apply({ action: "verdict", screen: "01-overview", verdict: "approved" });
    store.apply({ action: "pin", screen: "01-overview", id: "synthetic-pin", x: .25, y: .72, width: 1440, text: "Synthetic note" });
    const saved = new ReviewStore(f.feedbackFile).read().screens["01-overview"]!;
    expect(saved.verdict).toBe("approved");
    expect(saved.pins).toEqual([{ screen: "01-overview", id: "synthetic-pin", x: .25, y: .72, width: 1440, text: "Synthetic note", at }]);
    expect(statSync(f.feedbackFile).mode & 0o777).toBe(0o600);
  });
  test("editing a pin is idempotent and deletion survives reload", () => {
    const store = new ReviewStore(f.feedbackFile);
    const pin = { action: "pin" as const, screen: "01-overview", id: "synthetic-pin", x: .2, y: .8, width: 1440, text: "First" };
    store.apply(pin);
    store.apply({ ...pin, text: "Revised" });
    expect(store.read().screens["01-overview"]!.pins).toHaveLength(1);
    expect(store.read().screens["01-overview"]!.pins[0]!.text).toBe("Revised");
    store.apply({ screen: "01-overview", action: "delete-pin", id: pin.id });
    expect(new ReviewStore(f.feedbackFile).read().screens["01-overview"]!.pins).toEqual([]);
  });
  test("incomplete folders do not hide ready screens and become ready after their files land", () => {
    const added = join(f.screensRoot, "03-building");
    mkdirSync(added);
    expect(discover(f.screensRoot).map((screen) => screen.ready)).toEqual([true, true, false]);
    writeFileSync(join(added, "index.html"), "<html><body>Synthetic</body></html>");
    writeFileSync(join(added, "justification.json"), "{partial");
    expect(discover(f.screensRoot).map((screen) => screen.ready)).toEqual([true, true, false]);
    writeFileSync(join(added, "justification.json"), JSON.stringify({ title: "Added", why: "Why", value: "Value", dashboard: "Fit" }));
    expect(discover(f.screensRoot).map((screen) => screen.ready)).toEqual([true, true, true]);
  });
  test("invalid positions and actions are rejected rather than saved", () => {
    for (const x of [-.01, 1.01, NaN, Infinity]) {
      expect(() => parseMutation({ screen: "01-overview", action: "pin", id: "p", x, y: .5, width: 1440, text: "Synthetic" })).toThrow();
    }
    for (const width of [0, -1, 1.5, 100_001, NaN, Infinity, undefined]) {
      expect(() => parseMutation({ screen: "01-overview", action: "pin", id: "p", x: .5, y: .5, width, text: "Synthetic" })).toThrow();
    }
    expect(() => parseMutation({ screen: "../private", action: "verdict", verdict: "approved" })).toThrow();
    expect(() => parseMutation({ screen: "01-overview", action: "verdict", verdict: "invented" })).toThrow();
  });
  test("corrupt feedback is never replaced by an empty document", () => {
    writeFileSync(f.feedbackFile, "{broken");
    expect(() => new ReviewStore(f.feedbackFile)).toThrow();
    expect(readFileSync(f.feedbackFile, "utf8")).toBe("{broken");
  });
  test("symlinked proposal files cannot expose unrelated local data", async () => {
    const page = "<!doctype html><p>Synthetic private page</p>";
    const proposal = JSON.stringify({ title: "Added", why: "Why", value: "Value", dashboard: "Fit" });
    writeFileSync(join(f.root, "private.html"), page);
    writeFileSync(join(f.root, "private.json"), proposal);
    for (const name of ["03-regular", "04-linked-page", "05-linked-proposal"]) mkdirSync(join(f.screensRoot, name));
    writeFileSync(join(f.screensRoot, "03-regular", "index.html"), page);
    writeFileSync(join(f.screensRoot, "03-regular", "justification.json"), proposal);
    symlinkSync(join(f.root, "private.html"), join(f.screensRoot, "04-linked-page", "index.html"));
    writeFileSync(join(f.screensRoot, "04-linked-page", "justification.json"), proposal);
    writeFileSync(join(f.screensRoot, "05-linked-proposal", "index.html"), page);
    symlinkSync(join(f.root, "private.json"), join(f.screensRoot, "05-linked-proposal", "justification.json"));
    const server = await startReview({ ...f, port: 0 });
    try {
      const screens = await (await fetch(new URL("/api/screens", server.url))).json() as Screen[];
      expect(screens.map((screen) => [screen.id, screen.ready])).toEqual([
        ["01-overview", true], ["02-activity", true], ["03-regular", true], ["04-linked-page", false], ["05-linked-proposal", false],
      ]);
      const served = (id: string) => fetch(new URL(`/screens/${id}/index.html`, server.url));
      expect(await (await served("03-regular")).text()).toContain("Synthetic private page");
      expect((await served("04-linked-page")).status).toBe(404);
      expect((await served("05-linked-proposal")).status).toBe(404);
    } finally { await server.stop(true); }
  });
  test("a stored screen with an empty or repeated pin id is refused and its file left alone", async () => {
    const pin = (id: string) => ({ screen: "01-overview", id, x: .5, y: .5, width: 1440, text: "Synthetic", at: "" });
    const stored = (...ids: string[]) => JSON.stringify({ version: 1, screens: { "01-overview": { verdict: "pending", at: "", pins: ids.map(pin) } } });
    for (const invalid of [stored(""), stored("p", "p")]) {
      writeFileSync(f.feedbackFile, invalid);
      await expect(startReview({ ...f, port: 0 })).rejects.toThrow("Feedback is invalid. The existing file was left unchanged.");
      expect(readFileSync(f.feedbackFile, "utf8")).toBe(invalid);
    }
    writeFileSync(f.feedbackFile, stored("p", "q"));
    const server = await startReview({ ...f, port: 0 });
    try {
      const feedback = await (await fetch(new URL("/api/feedback", server.url))).json() as Feedback;
      expect(feedback.screens["01-overview"]!.pins.map((one) => one.id)).toEqual(["p", "q"]);
    } finally { await server.stop(true); }
  });
  test("a save stays private beside a leftover readable file, and a failed one leaves nothing behind", async () => {
    const leftover = `${f.feedbackFile}.tmp`;
    writeFileSync(leftover, "Synthetic leftover", { mode: 0o644 });
    const server = await startReview({ ...f, port: 0 });
    const approve = () => fetch(new URL("/api/feedback", server.url), {
      method: "POST", headers: { Origin: server.url.origin, "Content-Type": "application/json" },
      body: JSON.stringify({ screen: "01-overview", action: "verdict", verdict: "approved" }),
    });
    try {
      expect((await approve()).status).toBe(200);
      expect(statSync(f.feedbackFile).mode & 0o777).toBe(0o600);
      rmSync(f.feedbackFile);
      mkdirSync(f.feedbackFile);
      const before = readdirSync(f.root);
      expect((await approve()).status).toBe(400);
      expect(readdirSync(f.root)).toEqual(before);
    } finally { await server.stop(true); }
  });
  test("shell assets stay in the startup bundle snapshot during source edits", async () => {
    const server = await startReview({ ...f, port: 0 });
    const files = spyOn(Bun, "file").mockImplementation(() => { throw new Error("Synthetic source edit after startup"); });
    try {
      for (const path of ["/", "/style.css", "/app.js"]) {
        const result = await fetch(new URL(path, server.url));
        expect(result.status).toBe(200);
        expect((await result.text()).length).toBeGreaterThan(0);
      }
    } finally {
      files.mockRestore();
      server.stop(true);
    }
  });
  test("the server binds loopback, rejects foreign writes, and retains approved feedback", async () => {
    const server = await startReview({ ...f, port: 0 });
    try {
      expect(server.hostname).toBe("127.0.0.1");
      const origin = server.url.origin;
      const mutation = { screen: "01-overview", action: "verdict", verdict: "approved" };
      const post = (source: string) => fetch(new URL("/api/feedback", origin), {
        method: "POST", headers: { Origin: source, "Content-Type": "application/json" }, body: JSON.stringify(mutation),
      });
      expect((await post("https://unrelated.invalid")).status).toBe(403);
      expect((await post(origin)).status).toBe(200);
      const response = await fetch(new URL("/api/feedback", origin));
      expect((await response.json()).screens["01-overview"].verdict).toBe("approved");
      const mock = await fetch(new URL("/screens/01-overview/index.html", origin));
      expect(await mock.text()).toContain("screen-review:size");
      expect(mock.headers.get("Content-Security-Policy")).toContain("default-src 'none'");
      expect((await fetch(new URL("/screens/01-overview/justification.json", origin))).status).toBe(404);
      mkdirSync(join(f.screensRoot, "03-building"));
      const incomplete = await fetch(new URL("/api/feedback", origin), {
        method: "POST", headers: { Origin: origin, "Content-Type": "application/json" },
        body: JSON.stringify({ ...mutation, screen: "03-building" }),
      });
      expect(incomplete.status).toBe(404);
      expect((await fetch(new URL("/screens/03-building/index.html", origin))).status).toBe(404);
    } finally { server.stop(true); }
  });
});
