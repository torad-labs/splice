import { describe, expect, test } from "bun:test";
import { DEFAULT_BROWSER_ARGS, browserLaunchOptions, resolveFallbackBrowser } from "./browser.ts";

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

describe("resolveFallbackBrowser", () => {
  test("prefers Playwright bundled executable when present on disk", () => {
    expect(
      resolveFallbackBrowser(
        "/cache/ms-playwright/chromium/chrome",
        (path) => path === "/cache/ms-playwright/chromium/chrome",
        () => "/usr/bin/google-chrome",
      ),
    ).toBeUndefined();
  });

  test("falls back to installed system Chromium/Chrome when bundled executable is absent", () => {
    expect(
      resolveFallbackBrowser(
        "/cache/ms-playwright/missing/chrome",
        () => false,
        (cmd) => (cmd === "google-chrome" ? "/usr/bin/google-chrome" : null),
      ),
    ).toBe("/usr/bin/google-chrome");

    expect(resolveFallbackBrowser("/cache/ms-playwright/missing/chrome", () => false, () => null)).toBeUndefined();
  });
});
