// Shared Playwright Chromium launch helper for console, screen-review, and e2e browser checks.
import type { Browser, LaunchOptions } from "@playwright/test";

export const DEFAULT_BROWSER_ARGS: readonly string[] = [
  "--no-sandbox",
  "--disable-background-networking",
];

export interface LaunchBrowserOptions extends Omit<LaunchOptions, "args"> {
  /** Override the default Chromium flags (default: `--no-sandbox`, `--disable-background-networking`). */
  readonly args?: readonly string[];
  /** Additional Chromium flags appended after `args` (deduplicated). */
  readonly extraArgs?: readonly string[];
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
  return chromium.launch(browserLaunchOptions(options));
}
