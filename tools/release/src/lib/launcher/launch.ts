import { copyFileSync, existsSync, mkdirSync, readFileSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { execFileSync } from "node:child_process";
import { createHash } from "node:crypto";
import { join } from "node:path";
import { writeStub } from "../sandbox.ts";
import { type Arm, type Ctx, read, javaRuns } from "./environment.ts";

export const launchArms: readonly Arm[] = [
  {
    // A body with no Content-Length is sent chunked, and the daemon's ingress charges a chunked body at its
    // whole cap: six launches at once were five 529s on a 2 GB daemon. The stand-in
    // below charges a body with a length 1 and a chunked one 4 against a budget of 6, so six launches that arrive
    // together fit only when every one states its length. Launches that arrive apart fit either way, so each length is
    // read too.
    name: "concurrent launches all reach the daemon without being refused",
    run: async (ctx) => {
      ctx.daemon.forget();
      ctx.daemon.ingressBudget = 6;
      const runs = await Promise.all([0, 1, 2, 3, 4, 5].map(() => ctx.launch(ctx.harness)));
      const refused = ctx.daemon.refused;
      const received = ctx.daemon.launches;
      const lengths = ctx.daemon.launchLengths;
      ctx.daemon.forget();
      const failed = runs.filter((run) => run.code !== 0);
      if (failed.length > 0) return `${failed.length} of 6 concurrent launches failed: ${failed[0]?.output ?? ""}`;
      if (refused !== 0 || received !== 6) {
        return `six concurrent launches must be six requests and no 529, got ${received} requests and ${refused} refused`;
      }
      return lengths.includes("") ? `every launch must state its body's length, got ${JSON.stringify(lengths)}` : null;
    },
  },
  {
    name: "a launch refused 529 is tried again and then succeeds",
    run: async (ctx) => {
      ctx.daemon.forget();
      ctx.daemon.refuseLaunches = 2;
      const run = await ctx.launch(ctx.harness);
      const received = ctx.daemon.launches;
      const length = ctx.daemon.lastLaunch?.contentLength;
      ctx.daemon.forget();
      if (run.code !== 0) return `a busy daemon must not fail the launch: ${run.output}`;
      if (received !== 3) return `two 529s must be two more tries, got ${received} launch requests`;
      return length === undefined || length === "" ? "the retried launch must still carry its Content-Length" : null;
    },
  },
  {
    // curl gives 127.0.0.1 no exemption from the proxy variables. A shell behind a company proxy failed the handshake
    // with a healthy daemon, and `splice peer mcp`, which goes on to its ping without one, sent the management key to
    // the proxy in clear text. A proxy named in ~/.curlrc is the same mistake.
    name: "a proxy in the environment or in ~/.curlrc never gets the launcher's requests to the daemon",
    run: async (ctx) => {
      let proxied = "";
      const proxy = Bun.listen({
        hostname: "127.0.0.1",
        port: 0,
        socket: {
          data(socket, chunk) {
            proxied += chunk.toString();
            socket.end("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n");
          },
        },
      });
      const url = `http://127.0.0.1:${proxy.port}`;
      const curlrc = join(ctx.env.HOME!, ".curlrc");
      const verbs: readonly (readonly [string, readonly string[]])[] = [["test", []], ["splice", ["peer", "mcp"]]];
      try {
        for (const source of ["environment", "curlrc"]) {
          if (source === "curlrc") writeFileSync(curlrc, `proxy = "${url}"\n`);
          const env = source === "environment" ? { http_proxy: url, ALL_PROXY: url } : {};
          for (const [head, argv] of verbs) {
            ctx.daemon.forget();
            const run = await ctx.launch({ ...ctx.harness, ...env, SPLICE_HEAD: head }, argv);
            const label = `${head} ${argv.join(" ")} with a proxy in its ${source}`;
            if (proxied !== "") return `${label} sent the proxy ${JSON.stringify(proxied)}`;
            if (run.code !== 0) return `${label} failed: ${run.output}`;
            const received = head === "test" ? ctx.daemon.lastLaunch : ctx.daemon.lastRelay;
            if (received?.authorization !== "Bearer test-key") return `${label} never reached the daemon: ${run.output}`;
          }
        }
        return null;
      } finally {
        proxy.stop(true);
        rmSync(curlrc, { force: true });
      }
    },
  },
  {
    // The recipe is read with `read`, one record per line, and a value's backslash, newline and carriage return are
    // written \\, \n and \r (LaunchRecipeLines.kt). An empty word, a trailing newline, a word that curl would read as
    // a file name and a word with spaces at both ends are the ones a shell loses first.
    name: "a recipe's argv and environment reach the launched program byte for byte",
    run: async (ctx) => {
      const capture = join(ctx.dir, "exec-capture");
      const stub = join(ctx.dir, "exec-stub");
      writeStub(stub,
        'import { writeFileSync } from "node:fs";\n' +
        "writeFileSync(process.argv[2], JSON.stringify({ argv: process.argv.slice(3), foo: process.env.FOO ?? null, gone: process.env.GONE ?? null }));\n",
      );
      const escape = (value: string): string => value.replaceAll("\\", "\\\\").replaceAll("\n", "\\n").replaceAll("\r", "\\r");
      const words = ["", "back\\slash", "trailing\n", "line one\nline two", "@/etc/hostname", "  padded  ", "cr\rhere"];
      rmSync(capture, { force: true });
      ctx.daemon.forget();
      ctx.daemon.recipe = ["U GONE", `E FOO=${escape("a\nb\\c")}`, ...[stub, capture, ...words].map((word) => `A ${escape(word)}`)].join("\n") + "\n";
      const run = await ctx.launch({ ...ctx.harness, GONE: "set by the caller" });
      ctx.daemon.recipe = undefined;
      if (run.code !== 0) return `the recipe must launch: ${run.output}`;
      const got = JSON.stringify(JSON.parse(read(capture)));
      const want = JSON.stringify({ argv: words, foo: "a\nb\\c", gone: null });
      return got === want ? null : `the launched program saw ${got}, wanted ${want}`;
    },
  },
  {
    // LAN share: a node's session carries ANTHROPIC_AUTH_TOKEN=splice-lan, the word its launch plants for the server
    // (RemoteLaunches.kt, NODE_TOKEN). A command launched from inside that session, such as plain `claude` through a
    // head that forwards the caller's own login, must not send the word ahead of that login: Anthropic refuses it 401
    // and Claude Code retries. A token the person set themselves rides on.
    name: "a LAN node's token inherited from its session is dropped, and the caller's own token kept",
    run: async (ctx) => {
      const lan = await inheritedTokenSeen(ctx, "splice-lan");
      if (lan !== null) return `an inherited splice-lan must be dropped, the launched program saw ${JSON.stringify(lan)}`;
      const own = await inheritedTokenSeen(ctx, "sk-ant-the-person");
      return own === "sk-ant-the-person" ? null : `the caller's own token must ride on, it saw ${JSON.stringify(own)}`;
    },
  },
  {
    // Key rotation (Oct 26, 2026): a session launched before the key helper holds the turn key a rotation retired. A
    // command launched from inside it, such as plain `claude` through a head that forwards the caller's own login, must
    // not send that key ahead of the login: it opens nothing, Anthropic refuses it 401 and Claude Code retries (PR #247,
    // review round 4). The daemon keeps each retired key's SHA-256 beside the management key, and the shim drops an
    // inherited token whose digest is there. A token the person set themselves rides on.
    name: "a key a rotation retired, inherited from a session launched before it, is dropped",
    run: async (ctx) => {
      const retired = `retired-turn-key-${"5".repeat(48)}`;
      const digests = join(ctx.stateDir, "retired-keys");
      writeFileSync(digests, `${createHash("sha256").update(retired).digest("hex")}\n`, { mode: 0o600 });
      try {
        const old = await inheritedTokenSeen(ctx, retired);
        if (old !== null) return `an inherited retired key must be dropped, the launched program saw ${JSON.stringify(old)}`;
        const own = await inheritedTokenSeen(ctx, "sk-ant-the-person");
        return own === "sk-ant-the-person" ? null : `the caller's own token must ride on, it saw ${JSON.stringify(own)}`;
      } finally {
        rmSync(digests, { force: true });
      }
    },
  },
  {
    // curl is the one tool the shim needs that the machine may not have; it says what to install instead of failing
    // inside a request. The PATH holds only what the shim runs before it needs curl.
    name: "a missing curl is named, with what to install",
    run: async (ctx) => {
      const bare = join(ctx.dir, "no-curl-bin");
      mkdirSync(bare, { recursive: true });
      for (const tool of ["awk", "sed", "head", "tr", "cat", "dirname", "id"]) {
        const found = execFileSync("sh", ["-c", `command -v ${tool}`], { encoding: "utf8" }).trim();
        if (found) symlinkSync(found, join(bare, tool), "file");
      }
      for (const tool of ["java", "systemctl"]) copyFileSync(join(ctx.dir, "bin", tool), join(bare, tool));
      ctx.daemon.forget();
      const run = await ctx.launch({ ...ctx.harness, PATH: bare });
      if (run.code !== 1 || !run.stderr.includes("needs curl") || !run.stderr.includes("Install curl")) {
        return `a missing curl must exit 1 and say what to install, got ${run.code}: ${run.output}`;
      }
      return ctx.daemon.lastLaunch === undefined ? null : "a launch was sent with no curl";
    },
  },
  {
    // v0.4.0 review: the CLI asks System.console() whether a person is at a terminal, and on JDK 22-24
    // it answers yes into a pipe unless java runs with -Djdk.console=java.base, and a verb that prints to
    // a terminal only then prints into an agent's transcript. Both paths that run the CLI must carry it.
    name: "the CLI's java runs with the terminal-only console",
    run: async (ctx) => {
      const paths: readonly (readonly [string, readonly string[]])[] = [["splice", ["status"]], ["test", ["login"]]];
      for (const [head, argv] of paths) {
        rmSync(ctx.captures.javaArgv, { force: true });
        const run = await ctx.launch({ SPLICE_HEAD: head }, argv);
        const runs = javaRuns(ctx);
        const label = `${head} ${argv.join(" ")}`;
        if (run.code !== 0) return `${label} failed: ${run.output}`;
        if (!runs.some((javaArgv) => javaArgv[javaArgv.indexOf("-jar") + 2] === argv[0])) {
          return `${label}: java never ran the command, only ${JSON.stringify(runs)}`;
        }
        if (!runs.every((javaArgv) => javaArgv[0] === "-Djdk.console=java.base")) {
          return `${label}: java ran without -Djdk.console=java.base: ${JSON.stringify(runs)}`;
        }
      }
      return null;
    },
  },
  {
    // `splice launch claude` must reach the CLI (LaunchCommand / ClaudeSeatLauncher) so seatd flags,
    // pre-launch availability checks, and `--help` are never hijacked in shell, while `claude-splice`
    // keeps the zero-JVM-hop path directly into `/launch/claude-splice`.
    name: "splice launch claude routes to the CLI while claude-splice keeps the direct fast path",
    run: async (ctx) => {
      const cliCases: readonly (readonly string[])[] = [
        ["launch", "claude", "--name", "w1", "--detach", "--brief", "hello", "--fail-if-exhausted"],
        ["launch", "claude", "-p", "hi", "--output-format", "text"],
      ];
      for (const argv of cliCases) {
        ctx.daemon.forget();
        rmSync(ctx.captures.javaArgv, { force: true });
        const run = await ctx.launch({ ...ctx.harness, SPLICE_HEAD: "splice" }, argv);
        if (run.code !== 0) return `splice ${argv.join(" ")} must exit 0: ${run.output}`;
        if (ctx.daemon.lastLaunch !== undefined) {
          return `splice ${argv.join(" ")} bypassed the CLI and called ${ctx.daemon.lastLaunch.url}`;
        }
        const runs = javaRuns(ctx);
        if (runs.length !== 1) return `splice ${argv.join(" ")} must invoke java once, got ${JSON.stringify(runs)}`;
        const forwarded = runs[0]?.slice(runs[0].indexOf("-jar") + 2);
        if (JSON.stringify(forwarded) !== JSON.stringify(argv)) {
          return `splice ${argv.join(" ")} forwarded ${JSON.stringify(forwarded)} to the CLI`;
        }
      }
      // Direct launch reuses an unchanged target. record-launch still writes the exec declaration.
      const directArgs = ["-p", "hi", "--output-format", "text"];
      ctx.daemon.forget();
      rmSync(ctx.captures.javaArgv, { force: true });
      writeFileSync(ctx.daemonState, "up\n");
      const state = join(ctx.env.HOME!, ".splice", "state");
      const config = join(ctx.env.HOME!, ".config", "splice", "splice.toml");
      const receipt = join(state, "launch-target");
      const digest = createHash("sha256").update(readFileSync(config)).digest("hex");
      const warm = { SPLICE_HEAD: "claude-splice" };
      writeFileSync(receipt, `${process.pid} ${ctx.daemon.toml} ${digest} -\n`, { mode: 0o600 });
      const direct = await ctx.launch(warm, directArgs);
      if (direct.code !== 0) return `claude-splice direct launch failed: ${direct.output}`;
      if (existsSync(ctx.captures.javaArgv)) return "a matching warm target must need no discovery or lifecycle JVM";
      const launch = ctx.daemon.lastLaunch;
      if (launch?.url !== `http://127.0.0.1:${ctx.daemon.toml}/launch/claude-splice`) {
        return `claude-splice must hit /launch/claude-splice, got ${launch?.url ?? "<no request>"}`;
      }
      const sentArgs = new URLSearchParams(launch.body).getAll("arg");
      if (JSON.stringify(sentArgs) !== JSON.stringify(directArgs)) return `claude-splice sent ${JSON.stringify(sentArgs)}`;
      const probes = ctx.daemon.healthPorts.length;
      ctx.daemon.forget();
      const overridden = await ctx.launch({
        ...warm, SPLICE_CONTROL_PORT: String(ctx.daemon.state), LAUNCHER_REFUSAL: "explicit port",
      });
      if (overridden.code === 0 || !overridden.stderr.includes("explicit port") || ctx.daemon.launches ||
          ctx.daemon.healthPorts.length !== probes) return "an explicit endpoint must bypass the warm receipt before health";
      // A changed generation or config revokes discovery. Never send a launch to the stale receipt.
      for (const [pid, configSha, stateSha] of [
        [process.pid + 1, digest, "-"], [process.pid, "0".repeat(64), "-"], [process.pid, digest, "0".repeat(64)],
      ] as const) {
        ctx.daemon.forget();
        writeFileSync(receipt, `${pid} ${ctx.daemon.toml} ${configSha} ${stateSha}\n`);
        const reads = ctx.daemon.healthPorts.length;
        const refused = await ctx.launch({ ...warm, LAUNCHER_REFUSAL: "target changed" });
        if (refused.code === 0 || ctx.daemon.launches || !refused.stderr.includes("target changed")) {
          return `a stale receipt must yield to lifecycle, not authorize launch: ${refused.output}`;
        }
        if (pid === process.pid && ctx.daemon.healthPorts.length !== reads) {
          return "a changed file must invalidate warm discovery before a probe";
        }
      }
      return null;
    },
  },
];

/** What a program the shim launches sees in ANTHROPIC_AUTH_TOKEN when the shell that ran the shim held [inherited], as a
 *  session's environment hands it on to a command started inside it: null when it saw none, or why nothing launched. */
async function inheritedTokenSeen(ctx: Ctx, inherited: string): Promise<unknown> {
  const capture = join(ctx.dir, "token-capture");
  const stub = join(ctx.dir, "token-stub");
  writeStub(stub,
    'import { writeFileSync } from "node:fs";\n' +
    "writeFileSync(process.argv[2], JSON.stringify(process.env.ANTHROPIC_AUTH_TOKEN ?? null));\n",
  );
  rmSync(capture, { force: true });
  ctx.daemon.forget();
  ctx.daemon.recipe = [stub, capture].map((word) => `A ${word}`).join("\n") + "\n";
  const run = await ctx.launch({ ...ctx.harness, ANTHROPIC_AUTH_TOKEN: inherited });
  ctx.daemon.recipe = undefined;
  return run.code === 0 ? JSON.parse(read(capture)) : `no launch: ${run.output}`;
}
