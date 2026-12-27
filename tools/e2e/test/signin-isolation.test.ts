import { readRegistryKinds, type Report } from "../src/lib/signin-registry.ts";
import { expect, test } from "bun:test";
import { existsSync, mkdtempSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { daemonEnv } from "../src/daemon-env.ts";
import { waitForDaemonHealth, withDaemonHome } from "../src/lib/private-daemon.ts";
import { PROFILES, startStandIn } from "../src/lib/signin-standin.ts";

test("a private child ignores both control aliases, host state and provider secrets", () => {
  const env = daemonEnv({ HOME: "/fixture", SPLICE_CONFIG: "/fixture/profile", KIMI_OAUTH_HOST: "fixture" }, {
    HOME: "/operator", SPLICE_CONTROL_PORT: "4001", CONTROL_PROXY_PORT: "4002",
    XDG_CONFIG_HOME: "/operator/config", JAVA_TOOL_OPTIONS: "-Duser.home=/operator",
    CLAUDE_CONFIG_DIR: "/operator/login", ANTHROPIC_API_KEY: "foreign", KIMI_OAUTH_HOST: "foreign",
    HTTPS_PROXY: "foreign", INVOCATION_ID: "foreign", LANG: "C",
  });
  // Inspect the actual exec environment, before a second Bun runtime can add its own settings.
  const probe = Bun.spawnSync({ cmd: ["/usr/bin/env"], env, cwd: "/", stdout: "pipe", stderr: "pipe" });
  expect(probe.exitCode, probe.stderr.toString()).toBe(0);
  const child = new Map(probe.stdout.toString().split("\n").map(entry => {
    const at = entry.indexOf("=");
    return [entry.slice(0, at), entry.slice(at + 1)] as const;
  }));
  for (const key of ["SPLICE_CONTROL_PORT", "CONTROL_PROXY_PORT", "XDG_CONFIG_HOME", "JAVA_TOOL_OPTIONS",
    "CLAUDE_CONFIG_DIR", "ANTHROPIC_API_KEY", "HTTPS_PROXY", "INVOCATION_ID"]) {
    expect(child.has(key), key).toBe(false);
  }
  expect(child.get("HOME")).toBe("/fixture");
  expect(child.get("SPLICE_CONFIG")).toBe("/fixture/profile");
  expect(child.get("KIMI_OAUTH_HOST")).toBe("fixture");
  expect(child.get("LANG")).toBe("C");
});

test("a healthy stranger cannot satisfy startup; the live child is reaped and its home goes away", async () => {
  const stranger = Bun.serve({
    hostname: "127.0.0.1", port: 0,
    fetch: () => Response.json({ ok: true, pid: process.pid }),
  });
  let dir = "";
  let child: ReturnType<typeof Bun.spawn> | undefined;
  try {
    const startup = withDaemonHome("signin-failed-", async ({ home, start }) => {
      dir = home;
      child = start([process.execPath, "-e", "setInterval(() => {}, 1000)"], daemonEnv({ HOME: home }));
      await waitForDaemonHealth(child, stranger.port!);
    });
    await expect(startup).rejects.toThrow(/different process/);
    expect(child && (child.signalCode !== null || child.exitCode !== null)).toBe(true);
    expect(existsSync(dir)).toBe(false);
    expect((await fetch(new URL("/health", stranger.url))).ok).toBe(true);
  } finally {
    stranger.stop(true);
  }
});

test("an early exit removes the private home without echoing child logs", async () => {
  let dir = "";
  await expect(withDaemonHome("signin-exit-", async ({ start, home }) => {
    dir = home;
    const child = start([process.execPath, "-e", "console.error('sensitive fixture log');process.exit(7)"],
      daemonEnv({ HOME: home }));
    await waitForDaemonHealth(child, 1);
  })).rejects.toThrow(/^private daemon exited before health \(7\)$/);
  expect(existsSync(dir)).toBe(false);
});

test.each(["single", "on Actions"])("sign-in isolates both cases and keeps startup output private (%s)", async mode => {
  const single = mode === "single";
  const expected = single ? ["kimi-oauth"] : readRegistryKinds(join(import.meta.dir, "../../.."));
  const scratch = mkdtempSync(join(tmpdir(), "signin-startup-"));
  const jar = join(scratch, "candidate.jar");
  const log = join(scratch, "java.homes");
  const report = join(scratch, "result.json");
  try {
    writeFileSync(jar, "");
    writeFileSync(join(scratch, "java"), `#!/bin/sh
echo 'https://example.invalid/login?state=private-fixture-marker' >&2
if [ -n "$CONTROL_PROXY_PORT$SPLICE_CONTROL_PORT$TEST_FOREIGN_KEY" ]; then exit 3; fi
printf '%s\\n' "$HOME" >> "$0.homes"
exit 7
`, { mode: 0o755 });
    const check = Bun.spawn([process.execPath, join(import.meta.dir, "../index.ts"), "signin",
      ...(single ? ["--kind", "kimi-oauth"] : []), "--jar", jar, "--json", report], {
      env: {
        HOME: scratch, PATH: `${scratch}:/usr/bin:/bin`, SCREEN_REVIEW_BROWSER: process.execPath,
        GITHUB_ACTIONS: String(!single), SPLICE_CONTROL_PORT: "4001", CONTROL_PROXY_PORT: "4002", TEST_FOREIGN_KEY: "foreign",
      },
      stdout: "pipe", stderr: "pipe",
    });
    const [code, stdout, stderr] = await Promise.all([
      check.exited, new Response(check.stdout).text(), new Response(check.stderr).text(),
    ]);
    expect(code).toBe(1);
    const homes = readFileSync(log, "utf8").trim().split("\n");
    const result = JSON.parse(readFileSync(report, "utf8")) as Report;
    expect(result.kinds.map(k => k.kind)).toEqual(expected);
    expect(result.kinds.every(k => !k.ok)).toBe(true);
    expect(new Set(homes).size).toBe(expected.length * 2);
    expect(homes.every(home => home !== scratch && !existsSync(home))).toBe(true);
    expect((stdout + stderr + readFileSync(report, "utf8")).includes("private-fixture-marker")).toBe(false);
  } finally {
    rmSync(scratch, { recursive: true, force: true });
  }
});

test("a machine without a browser is told so, before any daemon starts", async () => {
  const scratch = mkdtempSync(join(tmpdir(), "signin-browser-"));
  const jar = join(scratch, "candidate.jar");
  const report = join(scratch, "result.json");
  try {
    writeFileSync(jar, "");
    writeFileSync(join(scratch, "java"), '#!/bin/sh\n: > "$0.started"\nexit 7\n', { mode: 0o755 });
    const check = Bun.spawn([process.execPath, join(import.meta.dir, "../index.ts"), "signin",
      "--kind", "kimi-oauth", "--jar", jar, "--json", report], {
      env: { HOME: scratch, PATH: `${scratch}:/usr/bin:/bin`, PLAYWRIGHT_BROWSERS_PATH: join(scratch, "none") },
      stdout: "pipe", stderr: "pipe",
    });
    const [code, stderr] = await Promise.all([check.exited, new Response(check.stderr).text()]);
    expect(code, stderr).toBe(1);
    expect(JSON.parse(readFileSync(report, "utf8")).kinds[0].steps[0].said).toBe("missing Chromium");
    expect(existsSync(join(scratch, "java.started"))).toBe(false);
  } finally {
    rmSync(scratch, { recursive: true, force: true });
  }
});

for (const kind of ["client", "muse-oauth"]) {
  test(`${kind}: after B signs in, A's credential still identifies A, not the latest login`, async () => {
    const fixture = startStandIn(PROFILES[kind]!);
    try {
      const first = fixture.mintNext("a");
      const second = fixture.mintNext("b");
      const profile = kind === "client";
      const endpoint = fixture.baseUrl + (profile ? "/api/oauth/profile" : "/muse-code/key");
      for (const login of [first, second]) {
        const result = await fetch(endpoint, {
          method: profile ? "GET" : "POST", headers: { authorization: `Bearer ${login.accessToken}` },
        });
        const body = await result.json() as { account?: { uuid: string }; api_key?: string };
        expect(profile ? body.account?.uuid === login.accountId : body.api_key === login.apiKey).toBe(true);
      }
      expect((await fetch(endpoint, { method: profile ? "GET" : "POST" })).status).toBe(401);
    } finally {
      fixture.stop();
    }
  });
}
