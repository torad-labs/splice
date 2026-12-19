// Shared Playwright Chromium launch helper for console, screen-review, and e2e browser checks.
import { existsSync } from "node:fs";
import type { Browser, LaunchOptions } from "@playwright/test";

export const DEFAULT_BROWSER_ARGS: readonly string[] = [
  "--no-sandbox",
  "--disable-background-networking",
];

const SYSTEM_BROWSERS = ["chromium", "google-chrome", "chromium-browser"] as const;

export interface LaunchBrowserOptions extends Omit<LaunchOptions, "args"> {
  /** Override the default Chromium flags (default: `--no-sandbox`, `--disable-background-networking`). */
  readonly args?: readonly string[];
  /** Additional Chromium flags appended after `args` (deduplicated). */
  readonly extraArgs?: readonly string[];
}

/**
 * Returns a system Chrome/Chromium binary only when Playwright's bundled executable is absent on
 * disk (for example on a build box whose ms-playwright cache lags behind `@playwright/test`).
 * Returns `undefined` whenever Playwright's bundled binary exists so CI and pinned installs keep it.
 */
export function resolveFallbackBrowser(
  bundledPath: string | undefined,
  exists: (path: string) => boolean = existsSync,
  which: (cmd: string) => string | null = (cmd) => Bun.which(cmd),
): string | undefined {
  if (bundledPath && exists(bundledPath)) return undefined;
  for (const name of SYSTEM_BROWSERS) {
    const found = which(name);
    if (found) return found;
  }
  return undefined;
}

/**
 * Builds Playwright Chromium launch options honoring `SCREEN_REVIEW_BROWSER` when `executablePath`
 * is not explicitly supplied. Pure and synchronous so callers and tests can inspect resolved flags.
 */
export function browserLaunchOptions(
  options: LaunchBrowserOptions = {},
  env: Record<string, string | undefined> = process.env,
): LaunchOptions {
  const { args, extraArgs, executablePath, ...rest } = options;
  const baseArgs = args ?? DEFAULT_BROWSER_ARGS;
  const mergedArgs = extraArgs ? [...new Set([...baseArgs, ...extraArgs])] : [...baseArgs];
  const resolvedExecutable =
    executablePath !== undefined
      ? executablePath
      : env.SCREEN_REVIEW_BROWSER?.trim() || undefined;
  return {
    ...rest,
    executablePath: resolvedExecutable,
    args: mergedArgs,
  };
}

/**
 * Launches headless Chromium through `@playwright/test` using Splice's standard sandbox-safe flags
 * and optional `SCREEN_REVIEW_BROWSER` override. Lazily imports Playwright so non-browser CLI paths
 * do not pay its module load cost.
 */
export async function launchBrowser(options: LaunchBrowserOptions = {}): Promise<Browser> {
  const { chromium } = await import("@playwright/test");
  const launchOpts = browserLaunchOptions(options);
  if (launchOpts.executablePath === undefined) {
    launchOpts.executablePath = resolveFallbackBrowser(chromium.executablePath());
  }
  return chromium.launch(launchOpts);
}
