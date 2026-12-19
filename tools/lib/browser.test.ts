import { describe, expect, test } from "bun:test";
import { DEFAULT_BROWSER_ARGS, browserLaunchOptions } from "./browser.ts";

describe("browserLaunchOptions", () => {
  test("applies standard sandbox-safe flags and leaves executablePath undefined when unset", () => {
    const opts = browserLaunchOptions({}, {});
    expect(opts.executablePath).toBeUndefined();
    expect(opts.args).toEqual([...DEFAULT_BROWSER_ARGS]);
    // Must return a fresh array so caller mutation cannot affect defaults.
    opts.args?.push("--mutated");
    expect(DEFAULT_BROWSER_ARGS).not.toContain("--mutated");
  });

  test("honors SCREEN_REVIEW_BROWSER when executablePath is not provided", () => {
    expect(browserLaunchOptions({}, { SCREEN_REVIEW_BROWSER: "/usr/bin/chromium" }).executablePath).toBe(
      "/usr/bin/chromium",
    );
    expect(browserLaunchOptions({}, { SCREEN_REVIEW_BROWSER: "   " }).executablePath).toBeUndefined();
    expect(
      browserLaunchOptions({ executablePath: "/custom/chrome" }, { SCREEN_REVIEW_BROWSER: "/usr/bin/chromium" })
        .executablePath,
    ).toBe("/custom/chrome");
  });

  test("supports args replacement, extraArgs deduplication, and Playwright options passthrough", () => {
    const withExtra = browserLaunchOptions(
      { extraArgs: ["--disable-gpu", "--no-sandbox"], headless: true },
      {},
    );
    expect(withExtra.args).toEqual(["--no-sandbox", "--disable-background-networking", "--disable-gpu"]);
    expect(withExtra.headless).toBe(true);

    const replaced = browserLaunchOptions({ args: ["--single-flag"] }, {});
    expect(replaced.args).toEqual(["--single-flag"]);
  });
});
