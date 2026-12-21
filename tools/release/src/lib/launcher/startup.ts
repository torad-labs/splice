import { existsSync, mkdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { randomUUID } from "node:crypto";
import { join } from "node:path";
import { resolveJdk21 } from "../../../../gate/src/lib/jdk.ts";
import { SELECTORS, type Ctx, type Arm, read, selectorValue } from "./environment.ts";

export const HEAP_CEILING_ARM =
  "the daemon's heap ceiling is 16 GiB, or 75% of the memory the machine or its limit holds, where that is less";

const SIXTEEN_GIB = 16 * 1024 * 1024 * 1024;
const FOUR_GIB = 4 * 1024 * 1024 * 1024;
const THIRTY_TWO_MIB = 32 * 1024 * 1024;

/** The real JDK the heap arm asks, found once, when this module loads and before any rehearsal starts: resolveJdk21 runs
 *  `java -version` synchronously, and inside an arm that would hold the event loop the mock daemons answer from (Arm). */
const REAL_JDK = resolveJdk21();

/** The heap sizes a real JVM settles on when started with `flags`, as -XX:+PrintFlagsFinal prints them, run behind
 *  `limit` (a command prefix, empty for none). Spawned, never run synchronously, for the same reason as REAL_JDK: each of
 *  the rehearsals running side by side would wait for a /health that cannot be answered while the JVM starts. */
async function finalFlags(
  java: string,
  flags: readonly string[],
  limit: readonly string[],
): Promise<{ MaxHeapSize?: number; G1HeapRegionSize?: number }> {
  const proc = Bun.spawn([...limit, java, ...flags, "-XX:+PrintFlagsFinal", "-version"], {
    stdin: "ignore",
    stdout: "pipe",
    stderr: "ignore",
  });
  const printed = await new Response(proc.stdout).text();
  await proc.exited;
  const value = (name: string): number | undefined => {
    const match = new RegExp(`^\\s*\\S+\\s+${name}\\s+:?=\\s+(\\d+)`, "m").exec(printed);
    return match ? Number(match[1]) : undefined;
  };
  return { MaxHeapSize: value("MaxHeapSize"), G1HeapRegionSize: value("G1HeapRegionSize") };
}

export const startupArms: readonly Arm[] = [
  {
    name: "the TOML control port",
    run: async (ctx) => {
      await ctx.launch(ctx.harness, ["", "line one\nline two"]);
      const launch = ctx.daemon.lastLaunch;
      if (launch?.url !== `http://127.0.0.1:${ctx.daemon.toml}/launch/test`) {
        return `expected the TOML control port, got ${launch?.url ?? "<no request>"}`;
      }
      // curl --data-urlencode writes the request; every argv word is one `arg` field, in order, empty ones included.
      const args = new URLSearchParams(launch.body).getAll("arg");
      if (JSON.stringify(args) !== JSON.stringify(["", "line one\nline two"])) {
        return `the argv must reach the daemon verbatim, got ${JSON.stringify(args)}`;
      }
      if (launch.authorization !== "Bearer test-key") {
        return `the launch must carry the mgmt-key, got ${JSON.stringify(launch.authorization)}`;
      }
      return null;
    },
  },
  {
    // State config is above TOML in ConfigService's precedence and the shim must resolve the same
    // port or it will probe/launch the daemon at one address and call another.
    name: "state config outranks the TOML port",
    run: async (ctx) => {
      writeFileSync(join(ctx.stateDir, "config.json"), `{"controlPort":${ctx.daemon.state}}\n`);
      await ctx.launch(ctx.harness);
      const url = ctx.daemon.lastLaunch?.url;
      return url === `http://127.0.0.1:${ctx.daemon.state}/launch/test`
        ? null
        : `state config must outrank the TOML port, got ${url ?? "<no request>"}`;
    },
  },
  {
    name: "a stale daemon is shut down and replaced",
    run: async (ctx) => {
      writeFileSync(ctx.daemonState, "old\n");
      ctx.daemon.forget();
      const run = await ctx.launch(ctx.harness);
      const shutdown = ctx.daemon.lastShutdown;
      if (shutdown?.url !== `http://127.0.0.1:${ctx.daemon.state}/api/daemon/shutdown`) {
        return `a stale daemon must be shut down at the resolved port, got ${shutdown?.url ?? "<no request>"}`;
      }
      if (shutdown.authorization !== "Bearer test-key") {
        return `the shutdown must carry the mgmt-key, got ${JSON.stringify(shutdown.authorization)}`;
      }
      return read(ctx.daemonState) === "new" ? null : `the stale daemon was not replaced: ${run.output}`;
    },
  },
  {
    // Fail-closed boot: the new jar refuses this splice.toml, so the old daemon is NOT stopped and the launch ends
    // with the list. Order matters: it runs straight after the replace arm and puts the daemon back to "old".
    name: "a stale daemon is left running when the new jar refuses the config",
    run: async (ctx) => {
      writeFileSync(ctx.daemonState, "old\n");
      ctx.daemon.forget();
      const run = await ctx.launch({ ...ctx.harness, LAUNCHER_CONFIG_REFUSES: "1" });
      if (ctx.daemon.lastShutdown) return "the stale daemon was shut down although the new jar refuses splice.toml";
      if (read(ctx.daemonState) !== "old") return "the stale daemon was replaced although the new jar refuses splice.toml";
      if (!run.stderr.includes("heads.one.provider")) return `the launch must print the findings, got: ${run.stderr}`;
      const said = run.stderr.includes("was not stopped") ? null : `the launch must say the daemon was not stopped, got: ${run.stderr}`;
      // Hand the arms after this one the state the replace arm left them: a current daemon.
      writeFileSync(ctx.daemonState, "new\n");
      ctx.daemon.forget();
      return said;
    },
  },
  {
    // A daemon of the same release number from before this launcher's line form answers the handshake and then
    // cannot read the launch request. The launcher says so and how to fix it; it never sends the request.
    name: "a daemon older than this launcher is named and the launch is not sent",
    run: async (ctx) => {
      writeFileSync(ctx.daemonState, "earlier\n");
      ctx.daemon.forget();
      const sentBefore = ctx.daemon.launches;
      const run = await ctx.launch(ctx.harness);
      writeFileSync(ctx.daemonState, "new\n");
      ctx.daemon.forget();
      if (run.code === 0) return "the launch must stop when the daemon is older than the launcher";
      if (!run.stderr.includes("splice restart")) return `the launch must tell the user to run splice restart, got: ${run.stderr}`;
      return ctx.daemon.launches === sentBefore ? null : "the launch request was sent to a daemon that cannot read it";
    },
  },
  {
    // Only a clean answer permits the stop: a check that cannot give a verdict (no such verb, a crash) keeps the
    // serving daemon exactly as a refusal does, and the launch says why.
    name: "a stale daemon is left running when the new jar's config check cannot answer",
    run: async (ctx) => {
      writeFileSync(ctx.daemonState, "old\n");
      ctx.daemon.forget();
      const run = await ctx.launch({ ...ctx.harness, LAUNCHER_CONFIG_UNCHECKABLE: "1" });
      if (ctx.daemon.lastShutdown) return "the stale daemon was shut down although the config check could not answer";
      if (read(ctx.daemonState) !== "old") return "the stale daemon was replaced although the config check could not answer";
      const said = run.stderr.includes("could not check splice.toml") && run.stderr.includes("was not stopped")
        ? null
        : `the launch must say the check could not run and the daemon was not stopped, got: ${run.stderr}`;
      writeFileSync(ctx.daemonState, "new\n");
      ctx.daemon.forget();
      return said;
    },
  },
  {
    // Regression: a recipe env key that is not a bare identifier must never reach the launched
    // process. The bash shim's risk was `eval "$CMD"` executing `X$(touch …)`; the Node shim
    // rejects the key by name, so BOTH are asserted — the file the substitution would have created
    // is absent, and the shim said why.
    name: "a malformed recipe env key is dropped, never executed",
    run: async (ctx) => {
      writeFileSync(ctx.daemonState, "new\n");
      rmSync(ctx.captures.pwned, { force: true });
      ctx.daemon.injectEnvKey = true;
      const run = await ctx.launch(ctx.harness);
      ctx.daemon.injectEnvKey = false;
      if (existsSync(ctx.captures.pwned)) return "a recipe env key was executed as a command substitution";
      if (!run.stderr.includes("ignoring malformed env key from daemon")) {
        return `the dropped key must be named on stderr, got: ${run.stderr}`;
      }
      return run.code === 0 ? null : `the rest of the recipe must still launch, exit was ${run.code}`;
    },
  },
  {
    // JW-01: a boot-dead daemon must leave a tailable trace, and the launcher must SHOW it on the
    // handshake failure instead of just "got <none>". The java stub writes its stack trace to
    // stderr, which the shim's redirect must capture in daemon-boot.log.
    name: "JW-01 the boot log is written and shown",
    run: async (ctx) => {
      writeFileSync(ctx.daemonState, "down\n");
      rmSync(ctx.captures.bootLog, { force: true });
      const run = await ctx.launch({ ...ctx.harness, LAUNCHER_JAVA_BOOT_FAILS: "1" });
      if (run.code === 0) return "a daemon that dies at boot must fail the launch";
      if (!run.output.includes("daemon-boot.log")) return `launcher must name the boot log, got: ${run.output}`;
      if (!run.output.includes("kaboom-at-boot")) return `launcher must print the boot-log tail, got: ${run.output}`;
      return readFileSync(ctx.captures.bootLog, "utf8").includes("kaboom-at-boot")
        ? null
        : "the boot log must hold the daemon's stderr";
    },
  },
  {
    // JW-04: a daemon reporting topologyStale=true must produce the non-fatal restart warning while
    // the launch still proceeds (warning shape mirrors the shim-staleness one).
    name: "JW-04 a stale topology warns and still launches",
    run: async (ctx) => {
      writeFileSync(ctx.daemonState, "up\n");
      ctx.daemon.topologyStale = true;
      const run = await ctx.launch(ctx.harness);
      ctx.daemon.topologyStale = false;
      if (!run.stderr.includes("running topology is stale")) {
        return `expected the stale-topology warning, got: ${run.stderr}`;
      }
      if (!run.stderr.includes("splice restart")) return `the warning must name the fix, got: ${run.stderr}`;
      return run.code === 0 ? null : `the launch must still proceed, exit was ${run.code}`;
    },
  },
  {
    // V4-189 / UF-01: with no selector override and splice.service on the box, a cold start STARTS
    // THE UNIT and waits for it; java is never spawned beside it (the raw nohup spawn is how three
    // stray daemons squatted :3096 on 2026-09-21).
    name: "UF-01 a cold start goes through the unit",
    run: async (ctx) => {
      ctx.cold();
      await ctx.launch({});
      if (read(ctx.captures.unit) !== "splice.service") {
        return `a cold start must start the unit, got ${read(ctx.captures.unit) || "<nothing>"}`;
      }
      if (existsSync(ctx.captures.java)) return "java must never be spawned beside the unit";
      const url = ctx.daemon.lastLaunch?.url;
      return url === `http://127.0.0.1:${ctx.daemon.toml}/launch/test`
        ? null
        : `the launch must reach the daemon the unit started, got ${url ?? "<no request>"}`;
    },
  },
  {
    // UF-02: the unit name is the operator's SPLICE_SUPERVISOR_UNIT, never a hardcoded splice.service.
    name: "UF-02 the unit is SPLICE_SUPERVISOR_UNIT",
    run: async (ctx) => {
      ctx.cold();
      await ctx.launch({ SPLICE_SUPERVISOR_UNIT: "splice-canary.service" });
      if (read(ctx.captures.unit) !== "splice-canary.service") {
        return `the unit must be SPLICE_SUPERVISOR_UNIT, got ${read(ctx.captures.unit) || "<nothing>"}`;
      }
      return existsSync(ctx.captures.java) ? "java must never be spawned beside the unit" : null;
    },
  },
  // UF-03: any selector override means a harness's own daemon — the unit is never touched, the raw
  // spawn runs. One arm per selector the guard names.
  ...SELECTORS.map((selector) => ({
    name: `UF-03 ${selector} raw-spawns instead of the unit`,
    run: async (ctx: Ctx) => {
      ctx.cold();
      const run = await ctx.launch({ [selector]: selectorValue(selector, ctx) });
      const unitStarted = existsSync(ctx.captures.unit);
      const javaStarted = read(ctx.captures.java) === "spawned";
      if (!unitStarted && javaStarted) return null;
      const outputPath = join("/tmp", `splice-launcher-failure-${randomUUID()}.log`);
      writeFileSync(outputPath, run.output, { flag: "wx", mode: 0o600 });
      const failure = unitStarted ? `${selector} set must never start the unit` : `${selector} set must raw-spawn`;
      return `${failure}; exit=${run.code}, unit_started=${unitStarted}, java_started=${javaStarted}, private_output=${outputPath}`;
    },
  })),
  {
    // UF-04: a unit that never answers is reported on a wall-clock deadline and the shim exits 1 —
    // it never falls through to a raw spawn beside the unit it just started.
    name: "UF-04 a dead unit is a deadline, never a second daemon",
    run: async (ctx) => {
      ctx.cold();
      const run = await ctx.launch({ LAUNCHER_UNIT_BOOTS: "0", SPLICE_UNIT_WAIT_SECONDS: "1" });
      if (run.code !== 1) return `expected exit 1, got ${run.code}`;
      if (!run.output.includes("splice.service did not answer /health within 1s")) {
        return `expected the deadline message, got: ${run.output}`;
      }
      if (read(ctx.captures.unit) !== "splice.service") return "the unit must still have been started";
      return existsSync(ctx.captures.java) ? "a dead unit must never fall through to a raw spawn" : null;
    },
  },
  {
    // UF-05: no unit on the box (systemctl cat fails) — the raw spawn is still the cold start.
    name: "UF-05 no unit on the box means the raw spawn",
    run: async (ctx) => {
      ctx.cold();
      await ctx.launch({ LAUNCHER_UNIT_PRESENT: "0" });
      if (existsSync(ctx.captures.unit)) return "no unit on the box means no unit start";
      return read(ctx.captures.java) === "spawned" ? null : "without a unit the cold start is the raw spawn";
    },
  },
  {
    // Nov 21, 2026: with no selector the unit serves this home, so its stale daemon is the unit's to replace. RED on
    // the shim before: it asked the daemon to shut itself down and then started the unit, a start that reaches a unit
    // still active in its shutdown tail and does nothing.
    name: "a stale daemon the unit runs is restarted through the unit",
    run: async (ctx) => {
      writeFileSync(ctx.daemonState, "old\n");
      ctx.daemon.forget();
      rmSync(ctx.captures.unitRestarts, { force: true });
      const run = await ctx.launch({});
      if (ctx.daemon.lastShutdown) return `the unit's stale daemon was asked to shut itself down: ${run.output}`;
      if (read(ctx.captures.unitRestarts) !== "splice.service") {
        return `the unit must be restarted, got ${read(ctx.captures.unitRestarts) || "<nothing>"}: ${run.output}`;
      }
      return read(ctx.daemonState) === "new" ? null : `the stale daemon was not replaced: ${run.output}`;
    },
  },
  {
    // V4-258: the daemon printed every daemon.log line to its stderr, which the raw spawn sends into
    // daemon-boot.log, so the boot log grew as a second, unbounded copy of daemon.log. The shim tells
    // the daemon its stderr is the boot log with the flag DaemonLaunch's argv passes too
    // (BOOT_LOG_FLAG), and the daemon then keeps daemon.log's lines out of it.
    name: "V4-258 the raw spawn tells the daemon its stderr is the boot log",
    run: async (ctx) => {
      ctx.cold();
      rmSync(ctx.captures.javaArgv, { force: true });
      await ctx.launch({ LAUNCHER_UNIT_PRESENT: "0" });
      const runs = read(ctx.captures.javaArgv).split("\n").filter(Boolean).map((line) => JSON.parse(line) as string[]);
      const daemon = runs.find((javaArgv) => javaArgv.includes("daemon"));
      if (daemon === undefined) return `the raw spawn never ran the daemon: ${JSON.stringify(runs)}`;
      return daemon.slice(daemon.indexOf("daemon")).join(" ") === "daemon --stderr-is-boot-log"
        ? null
        : `the daemon must be told its stderr is the boot log, argv: ${JSON.stringify(daemon)}`;
    },
  },
  {
    name: "V4-457 daemon OOM diagnostics use one fixed state path even with custom JVM options",
    run: async (ctx) => {
      const stateDir = join(ctx.dir, "state with spaces ' and $ characters");
      mkdirSync(stateDir, { recursive: true });
      writeFileSync(join(stateDir, "mgmt-key"), "test-key\n");
      const paths: readonly (readonly [string, readonly string[]])[] = [
        ["test", []],
        ["splice", ["daemon", "--stderr-is-boot-log", "literal argument with spaces"]],
      ];
      for (const [head, argv] of paths) {
        ctx.cold();
        const run = await ctx.launch({
          ...ctx.harness,
          SPLICE_HEAD: head,
          SPLICE_STATE_DIR: stateDir,
          SPLICE_JVM_OPTS: "-Xmx96m -XX:-ExitOnOutOfMemoryError -XX:-HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=wrong.hprof",
          LAUNCHER_UNIT_PRESENT: "0",
        }, argv);
        if (run.code !== 0) return `${head}: the isolated daemon must launch: ${run.output}`;
        const runs = read(ctx.captures.javaArgv).split("\n").filter(Boolean).map((line) => JSON.parse(line) as string[]);
        const daemon = runs.find((args) => args.includes("daemon"));
        if (daemon === undefined) return `${head}: java never ran the daemon`;
        const flags = daemon.slice(0, daemon.indexOf("-jar"));
        const exitFlags = flags.filter((flag) => /^-XX:[+-]ExitOnOutOfMemoryError$/.test(flag));
        const dumpFlags = flags.filter((flag) => /^-XX:[+-]HeapDumpOnOutOfMemoryError$/.test(flag));
        const dumpPaths = flags.filter((flag) => flag.startsWith("-XX:HeapDumpPath="));
        const expectedPath = `-XX:HeapDumpPath=${join(stateDir, "splice-oom.hprof")}`;
        if (exitFlags.at(-1) !== "-XX:+ExitOnOutOfMemoryError") return `${head}: OOM must terminate with custom JVM options`;
        if (dumpFlags.at(-1) !== "-XX:+HeapDumpOnOutOfMemoryError") return `${head}: OOM must dump with custom JVM options`;
        if (dumpPaths.at(-1) !== expectedPath) return `${head}: the fixed dump path must be one argv item under the state`;
        if (head === "splice" && JSON.stringify(daemon.slice(daemon.indexOf("daemon"))) !== JSON.stringify(argv)) {
          return "the admin daemon argv must remain unchanged";
        }
      }
      return null;
    },
  },
  {
    // The daemon's heap ceiling (2026-10-25, a cap near 16 GB approved, though the cap is not to be the
    // only way things are kept under control). The heap may grow to 16 GiB, or to 75% of the memory the machine or its
    // limit holds where that is less, and where the 16 GiB ceiling applies G1 keeps the 32 MB regions it picked for the
    // old 75% ceiling on a big machine, so only an object of 16 MB or more is humongous. The real JVM is asked, with the flags the shim gives the
    // daemon, what ceiling it ends up with: what is checked is the heap the daemon gets, not the text of its flags.
    name: HEAP_CEILING_ARM,
    run: async (ctx) => {
      // Under a memory limit the shim and both JVMs below run inside one systemd scope each, all holding the same limit.
      const limit =
        ctx.memoryMax === undefined ? [] : ["systemd-run", "--user", "--scope", "--quiet", "-p", `MemoryMax=${ctx.memoryMax}`, "--"];
      ctx.cold();
      const [runner, ...runnerArgs] = limit;
      if (runner === undefined) await ctx.launch({ LAUNCHER_UNIT_PRESENT: "0" });
      else await ctx.launch({ LAUNCHER_UNIT_PRESENT: "0" }, [...runnerArgs, ctx.shim], runner);
      const runs = read(ctx.captures.javaArgv).split("\n").filter(Boolean).map((line) => JSON.parse(line) as string[]);
      const daemon = runs.find((javaArgv) => javaArgv.includes("daemon"));
      if (daemon === undefined) return `the raw spawn never ran the daemon: ${JSON.stringify(runs)}`;
      if ("error" in REAL_JDK) return REAL_JDK.error;
      const java = join(REAL_JDK.javaHome, "bin", "java");
      // -Xlog would open the sandbox's GC log; everything else the daemon is given goes to the JVM as it is.
      const flags = daemon.slice(0, daemon.indexOf("-jar")).filter((flag) => !flag.startsWith("-Xlog"));
      const daemonHeap = await finalFlags(java, flags, limit);
      // 75% of the memory the JVM sees, the machine's or its limit's, by the JVM's own reading of it.
      const machine = await finalFlags(java, ["-XX:+UseG1GC", "-XX:MaxRAMPercentage=75"], limit);
      if (daemonHeap.MaxHeapSize === undefined || machine.MaxHeapSize === undefined) {
        return `the JVM did not report MaxHeapSize: ${JSON.stringify({ daemonHeap, machine })}`;
      }
      const ceiling = Math.min(SIXTEEN_GIB, machine.MaxHeapSize);
      if (daemonHeap.MaxHeapSize !== ceiling) {
        return `the daemon's heap ceiling is ${daemonHeap.MaxHeapSize} bytes, want ${ceiling} (16 GiB, or 75% of the memory: ${machine.MaxHeapSize})`;
      }
      if (ceiling === SIXTEEN_GIB && daemonHeap.G1HeapRegionSize !== THIRTY_TWO_MIB) {
        return `under the 16 GiB ceiling G1's regions are ${daemonHeap.G1HeapRegionSize} bytes, want 32 MiB`;
      }
      return null;
    },
  },
  {
    // Nov 17, 2026: a command ran with no heap flag, so the JVM took its default quarter of the machine, and on a
    // 120 GiB machine one `splice trace --last 4000 --json` grew to 20 GiB before the kernel killed another program
    // for the memory. A command's heap may grow to 4 GiB, or to the JVM's own quarter where that is less, and
    // SPLICE_CLI_JVM_OPTS replaces the ceiling. The real JVM is asked what it ends up with, as for the daemon above.
    name: "a command's heap ceiling is 4 GiB, or the JVM's own quarter of the memory where that is less",
    run: async (ctx) => {
      const command = async (env: Record<string, string>, argv = ["status"]): Promise<string[] | undefined> => {
        rmSync(ctx.captures.javaArgv, { force: true });
        await ctx.launch({ SPLICE_HEAD: "splice", ...env }, argv);
        return read(ctx.captures.javaArgv).split("\n").filter(Boolean).map((line) => JSON.parse(line) as string[])
          .find((javaArgv) => javaArgv.includes(argv[0]!));
      };
      const plain = await command({});
      if (plain === undefined) return "java never ran the command";
      if ("error" in REAL_JDK) return REAL_JDK.error;
      const java = join(REAL_JDK.javaHome, "bin", "java");
      const given = await finalFlags(java, plain.slice(0, plain.indexOf("-jar")), []);
      const own = await finalFlags(java, [], []);
      if (given.MaxHeapSize === undefined || own.MaxHeapSize === undefined) {
        return `the JVM did not report MaxHeapSize: ${JSON.stringify({ given, own })}`;
      }
      const ceiling = Math.min(FOUR_GIB, own.MaxHeapSize);
      if (given.MaxHeapSize !== ceiling) {
        return `a command's heap ceiling is ${given.MaxHeapSize} bytes, want ${ceiling} (4 GiB, or the JVM's own: ${own.MaxHeapSize})`;
      }
      const bridge = ["peer", "mcp"];
      const peer = await command({}, bridge);
      if (!peer || !peer.includes("-XX:+UseSerialGC") || !peer.includes("-XX:TieredStopAtLevel=1")) {
        return "peer mcp did not select the small stdio JVM";
      }
      const empty = await command({ SPLICE_CLI_JVM_OPTS: "" }, bridge);
      if (!empty || empty.some((word) => word.startsWith("-X")) || plain.includes("-XX:+UseSerialGC")) {
        return "the small JVM must be confined to peer mcp with no CLI override";
      }
      const custom = await command({ SPLICE_CLI_JVM_OPTS: "-Xmx96m -Xss2m" });
      const flags = custom?.slice(0, custom.indexOf("-jar")) ?? [];
      if (!flags.includes("-Xmx96m") || !flags.includes("-Xss2m") || flags.includes("-Xmx4g")) {
        return `SPLICE_CLI_JVM_OPTS must replace the ceiling, one flag per word: ${JSON.stringify(custom)}`;
      }
      return null;
    },
  },
];
