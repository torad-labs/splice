import { chmodSync, copyFileSync, existsSync, mkdirSync, rmSync, symlinkSync, writeFileSync } from "node:fs";
import { execFileSync } from "node:child_process";
import { join } from "node:path";
import { writeStub } from "../sandbox.ts";
import { type Arm, read, javaRuns, delegated } from "./environment.ts";

export const homeArms: readonly Arm[] = [
  {
    name: "V4-218 every java the shim starts runs under the launch's HOME",
    run: async (ctx) => {
      const home = `-Duser.home=${ctx.env.HOME}`;
      const paths: readonly (readonly [string, readonly string[]])[] = [
        ["splice", ["status"]], ["test", ["login"]], ["splice", ["daemon"]], ["test", []],
      ];
      for (const [head, argv] of paths) {
        rmSync(ctx.captures.javaArgv, { force: true });
        const run = await ctx.launch({ SPLICE_HEAD: head, SPLICE_CLI_JVM_OPTS: "-Xmx128m -Xss2m" }, argv);
        if (run.code !== 0) return `the HOME launch failed: ${run.output}`;
        const runs = javaRuns(ctx);
        const label = `${head} ${argv.join(" ")}`;
        if (runs.length === 0) return `${label}: java never ran`;
        for (const args of runs) {
          if (!args.includes("ensure-launch") && !args.includes("target")) continue;
          const flags = args.slice(0, args.indexOf("-jar"));
          if (!flags.includes("-Djdk.console=java.base") || !flags.includes("-Xmx128m") || !flags.includes("-Xss2m")) {
            return `${label}: target discovery lost CLI JVM flags: ${JSON.stringify(flags)}`;
          }
        }
        if (!runs.every((javaArgv) => javaArgv.includes(home))) {
          return `${label}: java ran without ${home}: ${JSON.stringify(runs)}`;
        }
      }
      return null;
    },
  },
  {
    // Foreign callers supply their own target. No launch or supervisor mutation after refusal.
    name: "V4-218 another HOME never borrows the unit's daemon",
    run: async (ctx) => {
      const otherHome = join(ctx.dir, "other-home");
      const config = join(otherHome, ".config", "splice", "splice.toml");
      mkdirSync(join(otherHome, ".local", "share", "splice"), { recursive: true });
      mkdirSync(join(otherHome, ".splice", "state"), { recursive: true });
      mkdirSync(join(otherHome, ".config", "splice"), { recursive: true });
      writeFileSync(join(otherHome, ".local", "share", "splice", "splice.jar"), "");
      writeFileSync(join(otherHome, ".splice", "state", "mgmt-key"), "test-key\n");
      writeFileSync(config, `[daemon]\ncontrol_port = ${ctx.daemon.toml}\n`);
      ctx.cold();
      const readsBefore = ctx.daemon.healthPorts.length;
      const refusal = "another HOME owns the port; use an isolated SPLICE_CONTROL_PORT";
      const conflict = await ctx.launch({ HOME: otherHome, LAUNCHER_REFUSAL: refusal });
      if (ctx.daemon.healthPorts.length !== readsBefore) return "another HOME contacted the unit's daemon before refusing";
      if (conflict.code !== 1 || !conflict.stderr.includes("SPLICE_CONTROL_PORT")) {
        return `a second HOME on the unit's port must refuse before health: ${conflict.output}`;
      }
      if (ctx.daemon.launches) return "the conflicting HOME must not send a launch";
      ctx.cold();
      const aliasReads = ctx.daemon.healthPorts.length;
      const aliased = await ctx.launch({
        HOME: otherHome, LAUNCHER_REFUSAL: refusal,
        SPLICE_CONTROL_PORT: String(ctx.daemon.toml).padStart(6, "0"),
      });
      if (ctx.daemon.healthPorts.length !== aliasReads || aliased.code !== 1 || !aliased.stderr.includes(refusal)) {
        return `a zero-padded spelling of the unit's port must reach lifecycle as it is and be refused before health: ${aliased.output}`;
      }
      writeFileSync(config, `[daemon]\ncontrol_port = ${ctx.daemon.state}\n`);
      ctx.cold();
      const isolated = await ctx.launch({ HOME: otherHome, LAUNCHER_PORT: String(ctx.daemon.state) });
      return delegated(ctx, isolated, ctx.daemon.state);
    },
  },
  {
    name: "wrapped Claude under another HOME runs unwrapped without contacting splice",
    run: async (ctx) => {
      const otherHome = join(ctx.dir, "wrapped-other-home");
      const state = join(ctx.dir, "home", ".splice", "state", "claude-head-wrap.json");
      const binary = join(ctx.dir, "real-claude");
      const capture = join(ctx.dir, "real-claude-capture");
      const wrapped = join(ctx.dir, "claude");
      symlinkSync(ctx.shim, wrapped);
      mkdirSync(join(otherHome, ".config", "splice"), { recursive: true });
      writeFileSync(join(otherHome, ".config", "splice", "splice.toml"), `[daemon]\ncontrol_port = ${ctx.daemon.toml}\n`);
      writeStub(binary,
        'import { writeFileSync } from "node:fs";\n' +
        `writeFileSync(${JSON.stringify(capture)}, JSON.stringify({ argv: process.argv.slice(2), home: process.env.HOME, marker: process.env.SYNTHETIC_KEEP, config: process.env.CLAUDE_CONFIG_DIR }));\n` +
        "process.exit(23);\n",
      );
      const argv = ["plugin", "validate", "--strict", "synthetic plugin dir", "", "line one\nline two"];
      const managerConfig = join(ctx.dir, "manager.toml");
      const launches = [
        [undefined, argv, undefined],
        [String(ctx.daemon.state), argv, undefined],
        [String(ctx.daemon.state), argv, managerConfig],
        [undefined, ["login", "--label", "synthetic"], undefined],
      ] as const;
      for (const [port, words, config] of launches) {
        writeFileSync(state, "not json");
        const record = join(ctx.dir, "home", ".splice", "state", "claude-unwrapped");
        rmSync(record, { force: true });
        symlinkSync(binary, record);
        const unitState = port === undefined ? undefined : join(ctx.dir, "unit selected state");
        if (unitState !== undefined) {
          mkdirSync(unitState, { recursive: true });
          const saved = join(unitState, "claude-unwrapped");
          rmSync(saved, { force: true });
          symlinkSync(binary, saved);
          rmSync(record);
          if (config) writeFileSync(config, `[daemon]\nstate_dir = "${unitState}"\n`);
          writeFileSync(state, JSON.stringify({ real_binary_path: join(ctx.dir, "wrong-default") }));
        }
        ctx.cold();
        const reads = ctx.daemon.healthPorts.length;
        const run = await ctx.launch({
          HOME: otherHome, SPLICE_HEAD: undefined, SPLICE_CONTROL_PORT: port,
          LAUNCHER_UNIT_STATE_DIR: config ? undefined : unitState,
          LAUNCHER_UNIT_CONFIG: config, LAUNCHER_SELECTED_STATE: config ? unitState : undefined,
          SYNTHETIC_KEEP: "unchanged", CLAUDE_CONFIG_DIR: join(otherHome, "synthetic-config"),
        }, words, wrapped);
        if (run.code !== 23) return `wrapped Claude must propagate the real binary's exit: ${run.output}`;
        const expected = { argv: words, home: otherHome, marker: "unchanged", config: join(otherHome, "synthetic-config") };
        if (read(capture) !== JSON.stringify(expected)) return "unwrapped argv or caller environment changed";
        const unexpected = javaRuns(ctx).some((args) => !config || !args.includes("target"));
        if (ctx.daemon.healthPorts.length !== reads || ctx.daemon.lastLaunch || ctx.daemon.lastShutdown || unexpected) {
          return "foreign-HOME wrapped Claude contacted or started splice";
        }
        if (run.stderr.trim().split("\n").length !== 1 || !run.stderr.includes("unwrapped")) {
          return `unwrapped Claude must print only its one explanatory line: ${run.stderr}`;
        }
      }
      ctx.cold();
      const reads = ctx.daemon.healthPorts.length;
      const named = await ctx.launch({ HOME: otherHome, SPLICE_HEAD: "synthetic-named", LAUNCHER_REFUSAL: "foreign HOME" });
      if (named.code !== 1 || ctx.daemon.healthPorts.length !== reads) return "a foreign-HOME named head must still refuse";
      rmSync(capture, { force: true });
      const same = await ctx.launch({ SPLICE_HEAD: undefined }, [], wrapped);
      if (same.code !== 0 || ctx.daemon.lastLaunch?.url !== `http://127.0.0.1:${ctx.daemon.toml}/launch/claude` ||
          existsSync(capture)) return "same-HOME wrapped Claude must still route through splice";
      return null;
    },
  },
  {
    // A session started around splice never comes back through it: it stays on the caller's own login for its whole
    // life, and no other login can take its turns. So a plain `claude` that gets no launch is never run without
    // splice, whether the daemon refused the launch in words or never answered. The reason is printed, then the one
    // line that runs Claude Code that way for the person who wants it. A named head is told the reason alone.
    name: "plain claude that gets no launch says why and how to run without splice, and is not run that way",
    run: async (ctx) => {
      const state = join(ctx.dir, "home", ".splice", "state", "claude-head-wrap.json");
      const binary = join(ctx.dir, "plain-real-claude");
      const ran = join(ctx.dir, "plain-real-claude-ran");
      const wrapped = join(ctx.dir, "plain", "claude");
      mkdirSync(join(ctx.dir, "plain"), { recursive: true });
      symlinkSync(ctx.shim, wrapped);
      writeStub(binary, `import { writeFileSync } from "node:fs";\nwriteFileSync(${JSON.stringify(ran)}, "ran");\n`);
      writeFileSync(state, "not json");
      const saved = join(ctx.dir, "home", ".splice", "state", "claude-unwrapped");
      rmSync(saved, { force: true });
      symlinkSync(binary, saved);
      const refusal = "this -r names a session another command wrote, so it was not opened here";

      ctx.daemon.forget();
      writeFileSync(ctx.daemonState, "up\n");
      ctx.daemon.refusal = refusal;
      const refused = await ctx.launch({ SPLICE_HEAD: undefined }, ["-r", "a session's name"], wrapped);
      const asked = ctx.daemon.launches;
      if (existsSync(ran)) return "a launch the daemon refused was run without splice";
      if (refused.code !== 1) return `a refused launch must end the launch, got exit ${refused.code}: ${refused.output}`;
      if (!refused.stderr.includes(refusal)) return `a refused launch must say the daemon's words: ${refused.stderr}`;
      if (!refused.stderr.includes(binary)) return `a refused plain claude must be told how to run without splice: ${refused.stderr}`;
      if (asked !== 1) return `a launch refused in words must not be asked again, got ${asked} requests`;

      const named = await ctx.launch({}, ["-r", "a session's name"]);
      if (named.code !== 1 || !named.stderr.includes(refusal)) return `a refused named head must say the daemon's words: ${named.output}`;
      if (named.stderr.includes(binary)) return `a named head has no way to run without splice to be told: ${named.stderr}`;

      ctx.cold();
      const down = await ctx.launch({ SPLICE_HEAD: undefined, LAUNCHER_REFUSAL: "splice.service did not answer /health" }, [], wrapped);
      if (existsSync(ran)) return "a plain claude whose daemon never answered was run without splice";
      if (down.code !== 1 || !down.stderr.includes("did not answer /health")) {
        return `a daemon that never answers must end the launch with its reason, got exit ${down.code}: ${down.output}`;
      }
      if (!down.stderr.includes(binary)) return `an unreachable splice must tell plain claude how to run without it: ${down.stderr}`;
      rmSync(state, { force: true });
      ctx.cold();
      writeFileSync(ctx.daemonState, "up\n");
      return null;
    },
  },
  {
    name: "wrapped Claude keeps its owner when the caller's user bus is unreachable",
    run: async (ctx) => {
      const share = join(ctx.dir, "bus-owner-share");
      const state = join(ctx.dir, "bus-owner-state");
      const otherHome = join(ctx.dir, "bus-other-home");
      const installed = join(share, "splice-launch");
      const wrapped = join(ctx.dir, "bus-wrapped", "claude");
      const binary = join(ctx.dir, "bus-real-claude");
      const capture = join(ctx.dir, "bus-real-capture");
      for (const dir of [share, state, otherHome, join(ctx.dir, "bus-wrapped")]) mkdirSync(dir, { recursive: true });
      copyFileSync(ctx.shim, installed);
      chmodSync(installed, 0o755);
      symlinkSync(installed, wrapped);
      const customConfig = join(ctx.dir, "owner-custom.toml");
      writeFileSync(customConfig, `[daemon]\ncontrol_port = ${ctx.daemon.state}\n`);
      writeFileSync(join(share, "splice-launch-owner.json"), JSON.stringify({
        home: ctx.env.HOME, state_dir: state, selectors: { SPLICE_CONFIG: customConfig },
      }));
      symlinkSync(binary, join(state, "claude-unwrapped"));
      writeStub(binary,
        'import { writeFileSync } from "node:fs";\n' +
        `writeFileSync(${JSON.stringify(capture)}, JSON.stringify({ argv: process.argv.slice(2), home: process.env.HOME, runtime: process.env.XDG_RUNTIME_DIR, bus: process.env.DBUS_SESSION_BUS_ADDRESS }));\n` +
        "process.exit(23);\n",
      );
      const environments = [
        { XDG_RUNTIME_DIR: join(otherHome, "isolated-runtime"), DBUS_SESSION_BUS_ADDRESS: undefined },
        { XDG_RUNTIME_DIR: undefined, DBUS_SESSION_BUS_ADDRESS: "unix:path=/synthetic-dead-bus" },
        { XDG_RUNTIME_DIR: join(otherHome, "isolated-runtime"), DBUS_SESSION_BUS_ADDRESS: "unix:path=/synthetic-dead-bus" },
      ];
      const argv = ["--print", "--output-format", "json", "synthetic peer request", "", "line one\nline two"];
      const problems: string[] = [];
      for (const [index, environment] of environments.entries()) {
        ctx.cold();
        rmSync(capture, { force: true });
        const reads = ctx.daemon.healthPorts.length;
        const run = await ctx.launch({
          ...environment, HOME: otherHome, SPLICE_HEAD: undefined, SPLICE_CONTROL_PORT: String(ctx.daemon.toml),
        }, argv, wrapped);
        const expected = { argv, home: otherHome, runtime: environment.XDG_RUNTIME_DIR, bus: environment.DBUS_SESSION_BUS_ADDRESS };
        if (run.code !== 23 || read(capture) !== JSON.stringify(expected)) problems.push(`bus case ${index}: unwrapped launch failed: ${run.output}`);
        if (ctx.daemon.healthPorts.length !== reads || ctx.daemon.lastLaunch || existsSync(ctx.captures.javaArgv)) {
          problems.push(`bus case ${index}: foreign HOME contacted or started splice`);
        }
        ctx.cold();
        const namedReads = ctx.daemon.healthPorts.length;
        const named = await ctx.launch({
          ...environment, HOME: otherHome, SPLICE_HEAD: "synthetic-named", SPLICE_CONTROL_PORT: String(ctx.daemon.toml),
        }, ["--version"], installed);
        if (named.code !== 1 || !named.stderr.includes("no daemon was contacted") || ctx.daemon.healthPorts.length !== namedReads) {
          problems.push(`bus case ${index}: a foreign locator must not authorize an unowned named head: ${named.output}`);
        }
      }
      const ownHome = join(ctx.dir, "bus-owned-other-profile");
      const ownState = join(ownHome, ".splice", "state");
      mkdirSync(ownState, { recursive: true });
      mkdirSync(join(ownHome, ".local", "share", "splice"), { recursive: true });
      writeFileSync(join(ownHome, ".local", "share", "splice", "splice.jar"), "");
      writeFileSync(join(ownState, "mgmt-key"), "test-key\n");
      writeFileSync(join(ownState, "config.json"), JSON.stringify({ controlPort: ctx.daemon.state }));
      ctx.cold();
      const conflictReads = ctx.daemon.healthPorts.length;
      const conflict = await ctx.launch({
        HOME: ownHome, SPLICE_HEAD: "synthetic-named", XDG_RUNTIME_DIR: join(ownHome, "isolated-runtime"),
        LAUNCHER_PORT: String(ctx.daemon.state), LAUNCHER_OWNER_CONFIG: customConfig, LAUNCHER_OWNER_PORT: String(ctx.daemon.state),
      }, ["--version"], installed);
      if (conflict.code !== 1 || !conflict.stderr.includes("SPLICE_CONTROL_PORT") ||
          ctx.daemon.healthPorts.length !== conflictReads || ctx.daemon.launches) {
        problems.push(`the owner's selected topology port must refuse a named-head collision: ${conflict.output}`);
      }
      ctx.cold();
      rmSync(capture, { force: true });
      const same = await ctx.launch({
        HOME: `${ctx.env.HOME}/.`, SPLICE_HEAD: "claude", XDG_RUNTIME_DIR: join(otherHome, "isolated-runtime"),
      }, ["--version"], installed);
      if (same.code !== 0 || ctx.daemon.lastLaunch?.url !== `http://127.0.0.1:${ctx.daemon.toml}/launch/claude` || existsSync(capture)) {
        problems.push(`an equivalent owner HOME spelling must keep splice routing: ${same.output}`);
      }
      writeFileSync(join(ownState, "config.json"), JSON.stringify({ controlPort: ctx.daemon.toml }));
      ctx.cold();
      const own = await ctx.launch({
        HOME: ownHome, SPLICE_HEAD: "synthetic-named", XDG_RUNTIME_DIR: join(ownHome, "isolated-runtime"),
        LAUNCHER_OWNER_CONFIG: customConfig, LAUNCHER_OWNER_PORT: String(ctx.daemon.state),
      }, ["--version"], installed);
      if (own.code !== 0 || ctx.daemon.lastLaunch?.url !== `http://127.0.0.1:${ctx.daemon.toml}/launch/synthetic-named`) {
        problems.push(`a named head with its own state must launch despite a foreign locator: ${own.output}`);
      }
      return problems.length === 0 ? null : problems.join("\n");
    },
  },
  {
    name: "an unreachable bus and absent owner refuse plain and named heads before daemon contact",
    run: async (ctx) => {
      const otherHome = join(ctx.dir, "bus-unowned-home");
      mkdirSync(join(otherHome, ".config", "splice"), { recursive: true });
      writeFileSync(join(otherHome, ".config", "splice", "splice.toml"), `[daemon]\ncontrol_port = ${ctx.daemon.toml}\n`);
      const environments = [
        { XDG_RUNTIME_DIR: join(otherHome, "isolated-runtime"), DBUS_SESSION_BUS_ADDRESS: undefined },
        { XDG_RUNTIME_DIR: undefined, DBUS_SESSION_BUS_ADDRESS: "unix:path=/synthetic-dead-bus" },
      ];
      const problems: string[] = [];
      for (const environment of environments) {
        for (const head of ["claude", "synthetic-named"]) {
          ctx.cold();
          const reads = ctx.daemon.healthPorts.length;
          const run = await ctx.launch({ ...environment, HOME: otherHome, SPLICE_HEAD: head }, ["--version"]);
          if (run.code !== 1 || !run.stderr.includes("no daemon was contacted")) problems.push(`${head}: missing owner must refuse: ${run.output}`);
          if (ctx.daemon.healthPorts.length !== reads || ctx.daemon.lastLaunch || existsSync(ctx.captures.javaArgv)) {
            problems.push(`${head}: an unowned HOME contacted or started splice`);
          }
        }
      }
      return problems.length === 0 ? null : problems.join("\n");
    },
  },
  {
    // A new user's first claudex: `splice install` put the launcher inside this HOME, no daemon has ever run (no
    // mgmt-key) and no wrapped claude has written an owner record. The launcher's own HOME owns it, so the launch goes
    // on to start the daemon; the refusal above is for a launcher that is NOT inside the HOME it is run under.
    name: "a launcher installed inside the HOME starts the first launch before any key or owner record exists",
    run: async (ctx) => {
      const home = join(ctx.dir, "first-launch-home");
      const share = join(home, ".local", "share", "splice");
      const installed = join(share, "splice-launch");
      mkdirSync(share, { recursive: true });
      writeFileSync(join(share, "splice.jar"), "");
      mkdirSync(join(home, ".splice", "state"), { recursive: true });
      mkdirSync(join(home, ".config", "splice"), { recursive: true });
      writeFileSync(join(home, ".config", "splice", "splice.toml"), `[daemon]\ncontrol_port = ${ctx.daemon.toml}\n`);
      copyFileSync(ctx.shim, installed);
      chmodSync(installed, 0o755);
      ctx.cold();
      const run = await ctx.launch({
        HOME: home, SPLICE_HEAD: "test", LAUNCHER_UNIT_PRESENT: "0", LAUNCHER_FIRST_BOOT: "1",
        XDG_RUNTIME_DIR: join(home, "no-bus"), DBUS_SESSION_BUS_ADDRESS: undefined,
      }, ["--version"], installed);
      return delegated(ctx, run, ctx.daemon.toml);
    },
  },
  {
    name: "no user manager or owner locator still launches this HOME's existing splice state",
    run: async (ctx) => {
      // Includes the first plain-claude launch after upgrade, before reconcile backfills its locator.
      for (const head of ["test", "claude"]) {
        ctx.cold();
        const run = await ctx.launch({
          SPLICE_HEAD: head, LAUNCHER_UNIT_PRESENT: "0",
          XDG_RUNTIME_DIR: join(ctx.dir, "isolated-runtime"), DBUS_SESSION_BUS_ADDRESS: "unix:path=/synthetic-dead-bus",
        }, ["--version"]);
        if (run.code !== 0 || ctx.daemon.lastLaunch?.url !== `http://127.0.0.1:${ctx.daemon.toml}/launch/${head}`) {
          return `own-HOME ${head} must keep working without a locator or bus: ${run.output}`;
        }
      }
      return null;
    },
  },
  {
    name: "wrapped Claude refuses missing or recursive recorded binaries before daemon contact",
    run: async (ctx) => {
      const otherHome = join(ctx.dir, "wrapped-other-home");
      const state = join(ctx.dir, "home", ".splice", "state", "claude-unwrapped");
      const alias = join(ctx.dir, "recursive-claude");
      symlinkSync(ctx.shim, alias);
      const cases: readonly (readonly [string | null, string])[] = [
        [null, "real binary"],
        [join(ctx.dir, "gone"), "real binary"],
        [ctx.dir, "real binary"],
        [alias, "launcher"],
      ];
      for (const [target, reason] of cases) {
        rmSync(state, { force: true });
        if (target !== null) symlinkSync(target, state);
        ctx.cold();
        const reads = ctx.daemon.healthPorts.length;
        const run = await ctx.launch({ HOME: otherHome, SPLICE_HEAD: "claude" });
        if (run.code !== 1 || !run.stderr.includes(reason)) return `invalid wrap state must name ${reason}: ${run.output}`;
        if (ctx.daemon.healthPorts.length !== reads || ctx.daemon.lastLaunch || ctx.daemon.lastShutdown ||
            existsSync(ctx.captures.javaArgv)) {
          return "a missing or recursive binary contacted or started splice";
        }
      }
      return null;
    },
  },
  {
    // Blank and whitespace-only HOME are not directories. The shim and JVM must agree on the
    // passwd fallback, including when an explicit config and jar point into a test sandbox.
    name: "V4-218 an unset or blank HOME uses the JVM's fallback home",
    run: async (ctx) => {
      // The passwd home, which the JVM's user.home falls back to. Bun's userInfo() can echo the sandbox HOME. macOS has
      // no getent: its passwd database is Directory Services, which dscl reads.
      const user = execFileSync("id", ["-un"], { encoding: "utf8" }).trim();
      const fallback =
        process.platform === "darwin"
          ? execFileSync("dscl", [".", "-read", `/Users/${user}`, "NFSHomeDirectory"], { encoding: "utf8" })
              .trim()
              .replace(/^NFSHomeDirectory:\s*/, "")
          : (execFileSync("getent", ["passwd", user], { encoding: "utf8" }).trim().split(":")[5] ?? "");
      const expected = `-Duser.home=${fallback}`;
      for (const home of [undefined, "", "  "]) {
        rmSync(ctx.captures.javaArgv, { force: true });
        await ctx.launch({ ...ctx.harness, SPLICE_HEAD: "splice", HOME: home }, ["status"]);
        const runs = javaRuns(ctx);
        if (runs.length !== 1 || !runs[0]?.includes(expected)) {
          return `HOME=${JSON.stringify(home)} must use ${expected}, got ${JSON.stringify(runs)}`;
        }
      }
      return null;
    },
  },
];
