import { existsSync, mkdirSync, rmSync, symlinkSync, utimesSync, writeFileSync } from "node:fs";
import { join } from "node:path";
import { resolveJdk21 } from "../../../../gate/src/lib/jdk.ts";
import { exitStatusOf } from "../../../../gate/src/lib/status.ts";
import { type Arm, type Ctx, SELECTORS, read, javaRuns, delegated, selectorValue } from "./environment.ts";

export const HEAP_BOUNDS_ARM =
  "the daemon's heap is 1.5 to 16 GiB, or 512 MiB to 75% of the memory the machine or its limit holds, where that is less than 16";

const SIXTEEN_GIB = 16 * 1024 * 1024 * 1024;
const FOUR_GIB = 4 * 1024 * 1024 * 1024;
const ONE_AND_A_HALF_GIB = 1536 * 1024 * 1024;
const HALF_GIB = 512 * 1024 * 1024;
const THIRTY_TWO_MIB = 32 * 1024 * 1024;

/** The real JDK the heap arm asks, found once, when this module loads and before any rehearsal starts: resolveJdk21 runs
 *  `java -version` synchronously, and inside an arm that would hold the event loop the mock daemons answer from (Arm). */
const REAL_JDK = resolveJdk21();

/** The heap sizes a real JVM settles on when started with `flags`, as -XX:+PrintFlagsFinal prints them, run behind
 *  `limit` (a command prefix, empty for none). Spawned, never run synchronously, for the same reason as REAL_JDK: each of
 *  the rehearsals running side by side would wait for a /health that cannot be answered while the JVM starts. A JVM that
 *  prints its flags and then fails has settled on nothing, so it is the arm's red. */
async function finalFlags(
  java: string,
  flags: readonly string[],
  limit: readonly string[],
): Promise<{ MinHeapSize?: number; MaxHeapSize?: number; G1HeapRegionSize?: number }> {
  const proc = Bun.spawn([...limit, java, ...flags, "-XX:+PrintFlagsFinal", "-version"], {
    stdin: "ignore",
    stdout: "pipe",
    stderr: "pipe",
  });
  const [printed, stderr] = await Promise.all([new Response(proc.stdout).text(), new Response(proc.stderr).text()]);
  await proc.exited;
  if (proc.exitCode !== 0) throw new Error(`the JVM asked for its heap sizes exited ${exitStatusOf(proc)}: ${stderr}`);
  const value = (name: string): number | undefined => {
    const match = new RegExp(`^\\s*\\S+\\s+${name}\\s+:?=\\s+(\\d+)`, "m").exec(printed);
    return match ? Number(match[1]) : undefined;
  };
  return { MinHeapSize: value("MinHeapSize"), MaxHeapSize: value("MaxHeapSize"), G1HeapRegionSize: value("G1HeapRegionSize") };
}

/** An arm whose lifecycle refuses to replace an old daemon: the launch ends there, in lifecycle's own words. */
function refusedReplacement(name: string, refusal: string, said: readonly string[]): Arm {
  return {
    name,
    run: async (ctx) => {
      ctx.cold();
      writeFileSync(ctx.daemonState, "old\n");
      const run = await ctx.launch({ ...ctx.harness, LAUNCHER_REFUSAL: refusal });
      if (run.code === 0 || ctx.daemon.launches || read(ctx.daemonState) !== "old") return "the launch went on past lifecycle's refusal";
      return said.every((words) => run.stderr.includes(words)) ? null : `the launch must print the refusal: ${run.output}`;
    },
  };
}

export const startupArms: readonly Arm[] = [
  {
    name: "the resolved control port and verbatim launch arguments",
    run: async (ctx) => {
      const run = await ctx.launch({ ...ctx.harness, LAUNCHER_PORT: String(ctx.daemon.toml), LAUNCHER_UNIT_PRESENT: "0" }, ["", "line one\nline two"]);
      const launch = ctx.daemon.lastLaunch;
      if (launch?.url !== `http://127.0.0.1:${ctx.daemon.toml}/launch/test`) {
        return `expected the resolved control port, got ${launch?.url ?? "<no request>"}: ${run.output}`;
      }
      // curl --data-urlencode writes the request; every argv word is one `arg` field, in order, empty ones included.
      const args = new URLSearchParams(launch.body).getAll("arg");
      if (JSON.stringify(args) !== JSON.stringify(["", "line one\nline two"])) {
        return `the argv must reach the daemon verbatim, got ${JSON.stringify(args)}`;
      }
      return delegated(ctx, run, ctx.daemon.toml);
    },
  },
  {
    // The JVM returns one pair. Neither the apparent TOML port nor a key selected independently by the
    // shell may be used. The state path is data, including spaces, quotes and shell metacharacters.
    name: "the returned state and endpoint travel together before any health probe",
    run: async (ctx) => {
      const selected = join(ctx.dir, "state ' $(touch pwned)");
      mkdirSync(selected);
      writeFileSync(join(selected, "mgmt-key"), "selected-key\n");
      writeFileSync(join(selected, "config.json"), JSON.stringify({ controlPort: ctx.daemon.state }));
      const config = join(ctx.dir, "selected.toml");
      writeFileSync(config, `[daemon] # selected\nstate_dir = "${selected}"\ncontrol_port = ${ctx.daemon.toml}\n`);
      ctx.daemon.forget();
      const before = ctx.daemon.healthPorts.length;
      const run = await ctx.launch({ ...ctx.harness, SPLICE_CONFIG: config, LAUNCHER_STATE: selected });
      if (existsSync(ctx.captures.pwned)) return "the state directory was run as shell code";
      if (ctx.daemon.healthPorts.slice(before).some((port) => port !== ctx.daemon.state)) {
        return "the shell probed a guessed port before resolving the selected state";
      }
      const launch = ctx.daemon.lastLaunch;
      if (run.code !== 0 || launch?.url !== `http://127.0.0.1:${ctx.daemon.state}/launch/test` ||
          launch.authorization !== "Bearer selected-key") {
        return `the launch did not use the returned endpoint and key together: ${run.output}`;
      }
      return null;
    },
  },
  {
    name: "a stale standalone launch goes through lifecycle, never shell shutdown",
    run: async (ctx) => {
      ctx.cold();
      writeFileSync(ctx.daemonState, "old\n");
      return delegated(ctx, await ctx.launch(ctx.harness), ctx.daemon.state);
    },
  },
  refusedReplacement("a stale launch refused by lifecycle reports config findings without replacing or launching",
    "heads.one.provider (line 9): daemon was not stopped", ["heads.one.provider", "was not stopped"]),
  {
    // A daemon of the same release number from before this launcher's line form answers the handshake and then
    // cannot read the launch request. The launcher says so and how to fix it; it never sends the request.
    name: "a daemon older than this launcher is named and the launch is not sent",
    run: async (ctx) => {
      writeFileSync(ctx.daemonState, "earlier\n");
      ctx.daemon.forget();
      const run = await ctx.launch(ctx.harness);
      writeFileSync(ctx.daemonState, "new\n");
      if (run.code === 0) return "the launch must stop when the daemon is older than the launcher";
      if (!run.stderr.includes("splice restart")) return `the launch must tell the user to run splice restart, got: ${run.stderr}`;
      return ctx.daemon.launches === 0 ? null : "the launch request was sent to a daemon that cannot read it";
    },
  },
  refusedReplacement("a lifecycle failure never falls through to the old daemon",
    "could not check splice.toml; daemon was not stopped", ["could not check splice.toml", "was not stopped"]),
  {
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
    name: "JW-01 the launcher relays lifecycle's boot failure and diagnostic tail",
    run: async (ctx) => {
      ctx.cold();
      const run = await ctx.launch({ ...ctx.harness, LAUNCHER_REFUSAL: "last boot output (daemon-boot.log):\nkaboom-at-boot" });
      if (run.code === 0 || ctx.daemon.launches) return "a daemon that dies at boot must fail the launch";
      return run.stderr.includes("daemon-boot.log") && run.stderr.includes("kaboom-at-boot")
        ? null : `launcher must show the boot diagnostic: ${run.output}`;
    },
  },
  {
    // JW-04: a daemon reporting topologyStale=true must produce the non-fatal restart warning while
    // the launch still proceeds (warning shape mirrors the shim-staleness one).
    name: "JW-04 a stale topology warns and still launches",
    run: async (ctx) => {
      writeFileSync(ctx.daemonState, "up\n");
      ctx.daemon.forget();
      ctx.daemon.topologyStale = true;
      const run = await ctx.launch(ctx.harness);
      ctx.daemon.topologyStale = false;
      if (!run.stderr.includes("running topology is stale")) {
        return `expected the stale-topology warning, got: ${run.stderr}`;
      }
      if (!run.stderr.includes("splice restart")) return `the warning must name the fix, got: ${run.stderr}`;
      return delegated(ctx, run, ctx.daemon.state);
    },
  },
  {
    name: "UF-01 a cold start with no selectors delegates to lifecycle",
    run: async (ctx) => {
      ctx.cold();
      return delegated(ctx, await ctx.launch({}), ctx.daemon.toml);
    },
  },
  {
    name: "UF-02 the operator's SPLICE_SUPERVISOR_UNIT reaches lifecycle",
    run: async (ctx) => {
      ctx.cold();
      return delegated(ctx, await ctx.launch({ SPLICE_SUPERVISOR_UNIT: "splice-canary.service" }), ctx.daemon.toml);
    },
  },
  ...SELECTORS.map((selector) => ({
    name: `UF-03 ${selector} reaches lifecycle unchanged`,
    run: async (ctx: Ctx) => {
      ctx.cold();
      const run = await ctx.launch({ [selector]: selectorValue(selector, ctx), LAUNCHER_UNIT_PRESENT: "0" });
      return delegated(ctx, run, ctx.daemon.toml);
    },
  })),
  {
    name: "UF-04 a supervisor failure is final, never a second daemon",
    run: async (ctx) => {
      ctx.cold();
      const reason = "splice.service did not answer /health within 1s";
      const run = await ctx.launch({ LAUNCHER_REFUSAL: reason });
      return run.code === 1 && !ctx.daemon.launches && run.stderr.includes(reason)
        ? null : `the launch must stop with the supervisor's reason: ${run.output}`;
    },
  },
  {
    name: "UF-05 no user unit still delegates the cold launch",
    run: async (ctx) => {
      ctx.cold();
      return delegated(ctx, await ctx.launch({ LAUNCHER_UNIT_PRESENT: "0" }), ctx.daemon.toml);
    },
  },
  {
    name: "a stale managed launch with a redundant state symlink delegates without shell replacement",
    run: async (ctx) => {
      const alias = join(ctx.dir, "same state");
      symlinkSync(join(ctx.env.HOME!, ".splice", "state"), alias);
      ctx.cold();
      writeFileSync(ctx.daemonState, "old\n");
      return delegated(ctx, await ctx.launch({ SPLICE_STATE_DIR: alias }), ctx.daemon.toml);
    },
  },
  {
    name: "V4-258 the daemon entry point preserves the boot-log flag and never ensures a second daemon",
    run: async (ctx) => {
      ctx.cold();
      const run = await ctx.launch({ SPLICE_HEAD: "splice" }, ["daemon", "--stderr-is-boot-log"]);
      const runs = javaRuns(ctx);
      if (runs.some((args) => args.includes("ensure-launch"))) return "the daemon entry point recursively ensured a daemon";
      const daemon = runs.find((args) => args.includes("daemon"));
      return run.code === 0 && daemon?.slice(daemon.indexOf("daemon")).join(" ") === "daemon --stderr-is-boot-log"
        ? null : `the daemon lost its boot-log flag: ${run.output}`;
    },
  },
  {
    // The daemon resolves its own state and points its heap dump and GC log there, so the launcher starts the daemon's JVM
    // and no other, and the flags that turn the dump on survive any options the caller sets.
    name: "V4-457 the daemon is the only JVM the launcher starts, with its OOM flags last and its argv unchanged",
    run: async (ctx) => {
      const argv = ["daemon", "--stderr-is-boot-log", "literal argument with spaces"];
      ctx.cold();
      const run = await ctx.launch({
        ...ctx.harness, SPLICE_HEAD: "splice",
        SPLICE_JVM_OPTS: "-Xmx96m -XX:-ExitOnOutOfMemoryError -XX:-HeapDumpOnOutOfMemoryError",
      }, argv);
      if (run.code !== 0) return `the isolated daemon must launch: ${run.output}`;
      const runs = javaRuns(ctx);
      if (runs.length !== 1) return `the daemon must be the only JVM started, got ${JSON.stringify(runs)}`;
      const daemon = runs[0]!;
      const flags = daemon.slice(0, daemon.indexOf("-jar"));
      const exitFlags = flags.filter((flag) => /^-XX:[+-]ExitOnOutOfMemoryError$/.test(flag));
      const dumpFlags = flags.filter((flag) => /^-XX:[+-]HeapDumpOnOutOfMemoryError$/.test(flag));
      if (exitFlags.at(-1) !== "-XX:+ExitOnOutOfMemoryError") return "OOM must terminate with custom JVM options";
      if (dumpFlags.at(-1) !== "-XX:+HeapDumpOnOutOfMemoryError") return "OOM must dump with custom JVM options";
      return JSON.stringify(daemon.slice(daemon.indexOf("daemon"))) === JSON.stringify(argv)
        ? null : "the admin daemon argv must remain unchanged";
    },
  },
  {
    // java turns its own shared classes off when the file is missing, so the launcher names an archive only when it is
    // there and was recorded after the jar was.
    name: "java starts on the class archive beside the jar, and only on one at least as new as the jar",
    run: async (ctx) => {
      const jar = join(ctx.dir, "home", ".local", "share", "splice", "splice.jar");
      const archive = join(ctx.dir, "home", ".local", "share", "splice", "splice.jsa");
      const passed = async (command: string): Promise<string | undefined> => {
        rmSync(ctx.captures.javaArgv, { force: true });
        const launched = await ctx.launch({ SPLICE_HEAD: "splice" }, [command]);
        const run = javaRuns(ctx).find((args) => args[args.indexOf("-jar") + 2] === command);
        if (launched.code !== 0 || !run) throw new Error(`splice ${command} did not start java: ${launched.output}`);
        return run.slice(0, run.indexOf("-jar")).find((flag) => flag.startsWith("-XX:SharedArchiveFile="));
      };
      ctx.cold();
      const want = `-XX:SharedArchiveFile=${archive}`;
      try {
        for (const command of ["daemon", "status"]) {
          rmSync(archive, { force: true });
          const absent = await passed(command);
          if (absent !== undefined) return `${command}: no archive exists, yet java got ${absent}`;
          writeFileSync(archive, "archive");
          utimesSync(jar, 1_000, 1_000);
          const fresh = await passed(command);
          if (fresh !== want) return `${command}: want ${want}, got ${fresh}`;
          utimesSync(archive, 500, 500);
          const stale = await passed(command);
          if (stale !== undefined) return `${command}: the archive is older than the jar, yet java got ${stale}`;
        }
        return null;
      } finally {
        rmSync(archive, { force: true });
      }
    },
  },
  {
    // The daemon, not a helper ahead of it, refuses a splice.toml it cannot serve, with every finding listed (boot fails
    // closed). A launcher that asked a JVM for the state first would stop on that helper's one line.
    name: "a splice.toml the daemon will refuse still reaches the daemon, with no helper JVM ahead of it",
    run: async (ctx) => {
      const config = join(ctx.dir, "broken.toml");
      writeFileSync(config, '[daemon]\ncontrol_port = "not a port"\n');
      ctx.cold();
      const run = await ctx.launch({ ...ctx.harness, SPLICE_HEAD: "splice", SPLICE_CONFIG: config }, ["daemon"]);
      const runs = javaRuns(ctx);
      return run.code === 0 && runs.length === 1 && runs[0]!.includes("daemon")
        ? null : `the daemon must start and read the file itself: ${JSON.stringify(runs)} ${run.output}`;
    },
  },
  {
    // The daemon's heap ceiling (2026-10-25, a cap near 16 GB approved, though the cap is not to be the
    // only way things are kept under control). The heap may grow to 16 GiB, or to 75% of the memory the machine or its
    // limit holds where that is less, and where the 16 GiB ceiling applies G1 keeps the 32 MB regions it picked for the
    // old 75% ceiling on a big machine, so only an object of 16 MB or more is humongous. Such a machine also spares the
    // 1.5 GiB the heap never shrinks below, so the daemon collects far less often; a smaller one keeps 512 MiB. The real
    // JVM is asked, with the flags the shim gives the daemon, what bounds it ends up with: what is checked is the heap
    // the daemon gets, not the text of its flags.
    name: HEAP_BOUNDS_ARM,
    run: async (ctx) => {
      // Under a memory limit the shim and both JVMs below run inside one systemd scope each, all holding the same limit.
      const limit =
        ctx.memoryMax === undefined ? [] : ["systemd-run", "--user", "--scope", "--quiet", "-p", `MemoryMax=${ctx.memoryMax}`, "--"];
      ctx.cold();
      const [runner, ...runnerArgs] = limit;
      const env = { SPLICE_HEAD: "splice" };
      const run = runner === undefined ? await ctx.launch(env, ["daemon"])
        : await ctx.launch(env, [...runnerArgs, ctx.shim, "daemon"], runner);
      if (run.code !== 0) return `the daemon entry point failed: ${run.output}`;
      const daemon = javaRuns(ctx).find((args) => args.includes("daemon"));
      if (!daemon) return "the daemon entry point never ran the daemon";
      if ("error" in REAL_JDK) return REAL_JDK.error;
      const java = join(REAL_JDK.javaHome, "bin", "java");
      const flags = daemon.slice(0, daemon.indexOf("-jar"));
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
      const floor = ceiling === SIXTEEN_GIB ? ONE_AND_A_HALF_GIB : HALF_GIB;
      if (daemonHeap.MinHeapSize !== floor) {
        return `the daemon's heap may shrink to ${daemonHeap.MinHeapSize} bytes, want ${floor} under a ceiling of ${ceiling}`;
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
      const command = async (env: Record<string, string>): Promise<string[] | undefined> => {
        rmSync(ctx.captures.javaArgv, { force: true });
        await ctx.launch({ SPLICE_HEAD: "splice", ...env }, ["status"]);
        return javaRuns(ctx).find((args) => args.includes("status"));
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
      const custom = await command({ SPLICE_CLI_JVM_OPTS: "-Xmx96m -Xss2m" });
      const flags = custom?.slice(0, custom.indexOf("-jar")) ?? [];
      if (!flags.includes("-Xmx96m") || !flags.includes("-Xss2m") || flags.includes("-Xmx4g")) {
        return `SPLICE_CLI_JVM_OPTS must replace the ceiling, one flag per word: ${JSON.stringify(custom)}`;
      }
      return null;
    },
  },
];
