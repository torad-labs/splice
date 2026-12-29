// rv-tools: a tool call is one chip saying what ran (the tool and its main argument), which opens its input and its
// result below, read as fields and text, never as raw JSON. A long result is not on the page until then, and scrolls in
// a box of its own. A result whose call is not drawn is a line of its own. Thinking is one closed line until toggled.
// None of the harness's wrapping shows inside a result. Each line and chip stays one line at 375 and at 1440.
import { afterAll, beforeAll, expect, test } from "bun:test";
import { expect as pw, type Browser } from "@playwright/test";
import { browser, CHAT, DESK, host, mount, PHONE, readable, spills, stub, TOOLS, type Stub } from "./lib/rv.ts";

let b: Browser;
let st: Stub;
beforeAll(async () => {
  b = await browser();
  st = stub();
}, 30_000);
afterAll(async () => {
  await b?.close();
  st?.stop();
});

const RAW_JSON = /\{\s*"|"\s*:\s*["{[\d]|\[\s*"|"\s*,\s*"/;

test("each tool call is one closed chip naming what it ran and on what", async () => {
  const o = await host(b, st);
  try {
    await mount(o.page, [...CHAT.slice(0, 1), ...TOOLS]);
    const calls = o.page.locator(".rv button.rv-chip");
    await pw(calls).toHaveCount(5);
    const chips = await calls.evaluateAll((els) => els.map((c) => ({
      open: c.getAttribute("aria-expanded"), line: (c as HTMLElement).innerText, tip: (c as HTMLElement).title,
    })));
    expect(chips.map((c) => c.open)).toEqual(Array(5).fill("false"));
    // a shell command is its own name on the chip; the tool is named in the chip's tip
    expect(chips[0]!.line).toContain("bun test parser");
    expect(chips[0]!.tip).toContain("Bash");
    expect(chips[1]!.line).toContain("Read");
    expect(chips[1]!.line).toContain("header-row.ts");
    expect(chips[2]!.line).toContain("Grep");
    expect(chips[2]!.line).toContain("splitHeader");
    expect(chips[3]!.line).toContain("Edit");
    expect(chips[3]!.line).toContain("header-row.ts");
    expect(chips[4]!.line).toContain("lookup");
    expect(chips[4]!.line).toContain("North Pier");
    const text = await readable(o.page);
    expect(text).not.toMatch(RAW_JSON);
    expect(text).not.toContain("3 pass");
    expect(text).toContain("Running the parser tests first.");
    // the result whose call is on an earlier page is a closed line of its own
    const lone = o.page.locator(".rv details.rv-result");
    await pw(lone).toHaveCount(1);
    expect(text).not.toContain("Output from a call on an earlier page.");
    await lone.locator("summary").first().click();
    expect(await readable(o.page)).toContain("Output from a call on an earlier page.");
    expect(o.errors).toEqual([]);
    expect(await o.csp()).toEqual([]);
  } finally {
    await o.close();
  }
}, 60_000);

test("opened, a call shows its input and its result as fields and text, with no raw JSON and no harness wrapping", async () => {
  const o = await host(b, st);
  try {
    await mount(o.page, TOOLS);
    const calls = o.page.locator(".rv button.rv-chip");
    const drawer = o.page.locator(".rv .rv-tool-drawer:visible");
    const opened: string[] = [];
    for (let i = 0; i < 5; i++) {
      await calls.nth(i).click();
      await pw(drawer).toHaveCount(1);
      opened.push(await drawer.innerText());
      await calls.nth(i).click();
      await pw(drawer).toHaveCount(0);
    }
    const [bash, , grep, edit, lookup] = opened as [string, string, string, string, string];
    expect(bash).toContain("bun test parser");
    expect(bash).toContain("3 pass");
    expect(grep).toContain("src/tide.ts:12: const cols = splitHeader(row)");
    expect(edit).toContain('row.split("\\t")');
    expect(edit).toContain("row.split(/[\\t,]/)");
    expect(edit).toContain("has been updated");
    // the MCP call's nested input and its JSON result read as fields
    for (const word of ["North Pier", "06:00", "18:00", "height", "09:12", "3.4"]) expect(lookup).toContain(word);
    for (const text of opened) {
      expect(text).not.toContain("system-reminder");
      expect(text).not.toContain("Made-up reminder inside a result.");
      expect(text).not.toMatch(RAW_JSON);
    }
    expect(o.errors).toEqual([]);
  } finally {
    await o.close();
  }
}, 60_000);

test("a long result is not on the page until its call is opened, and then scrolls in a box of its own", async () => {
  const o = await host(b, st);
  try {
    await mount(o.page, TOOLS);
    expect(await readable(o.page)).not.toContain("line 300 of the tide table");
    await o.page.locator(".rv button.rv-chip").nth(1).click();
    const out = o.page.locator(".rv .rv-tool-drawer:visible .rv-result-in pre");
    await pw(out).toContainText("line 300 of the tide table");
    const box = await out.evaluate((p) => ({ shown: p.clientHeight, all: p.scrollHeight, scrolls: getComputedStyle(p).overflowY }));
    expect(box.scrolls).toBe("auto");
    expect(box.shown).toBeLessThan(box.all / 4);
    expect(await spills(o.page)).toEqual([]);
  } finally {
    await o.close();
  }
}, 60_000);

test("thinking is one closed line until toggled", async () => {
  const o = await host(b, st);
  try {
    await mount(o.page, TOOLS);
    const thinking = o.page.locator(".rv details.rv-thinking");
    await pw(thinking).toHaveCount(1);
    expect(await thinking.evaluate((d) => (d as HTMLDetailsElement).open)).toBe(false);
    expect(await readable(o.page)).not.toContain("commas as well as tabs");
    await thinking.locator("summary").first().click();
    expect(await readable(o.page)).toContain("commas as well as tabs");
    await thinking.locator("summary").first().click();
    expect(await readable(o.page)).not.toContain("commas as well as tabs");
  } finally {
    await o.close();
  }
}, 60_000);

for (const size of [PHONE, DESK]) {
  test(`at ${size.width} px every closed line and chip is one line, and opened calls spill nothing sideways`, async () => {
    const o = await host(b, st, size);
    try {
      await mount(o.page, TOOLS);
      // a line's content box is one line tall: under one and a half of its line height (an icon may stand a little taller)
      const lines = await o.page.locator(".rv details > summary, .rv button.rv-chip").evaluateAll((els) =>
        els.map((s) => {
          const cs = getComputedStyle(s);
          const px = (v: string) => parseFloat(v) || 0;
          const lh = px(cs.lineHeight) || px(cs.fontSize) * 1.6;
          const content = s.getBoundingClientRect().height - px(cs.paddingTop) - px(cs.paddingBottom) - px(cs.borderTopWidth) - px(cs.borderBottomWidth);
          return { text: (s as HTMLElement).innerText.slice(0, 40), content, limit: Math.max(lh * 1.5, 26) };
        }),
      );
      expect(lines.length).toBeGreaterThanOrEqual(7);
      for (const l of lines) expect(l.content, `"${l.text}" wraps`).toBeLessThan(l.limit);
      for (const d of await o.page.locator(".rv details").all()) {
        if (!(await d.evaluate((el) => (el as HTMLDetailsElement).open))) await d.locator("summary").first().click();
      }
      for (const chip of await o.page.locator(".rv button.rv-chip").all()) {
        await chip.click();
        expect(await spills(o.page)).toEqual([]);
      }
      expect(await spills(o.page)).toEqual([]);
    } finally {
      await o.close();
    }
  }, 60_000);
}
