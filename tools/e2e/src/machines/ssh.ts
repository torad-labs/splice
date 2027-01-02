// How the harness reaches a machine: sshd on the machine, through a loopback port QEMU forwards. Nothing of the
// person running the harness goes with it: no ssh config, no agent and no key but the one baked into the image.

export interface Door {
  readonly port: number;
  /** The private key the baked image trusts. It opens throwaway machines on loopback and nothing else. */
  readonly key: string;
  /** A short folder for ssh's control sockets (a unix socket path holds about a hundred bytes). */
  readonly sockets: string;
}

export type User = "person" | "harness";

export interface Ran {
  readonly code: number;
  readonly out: string;
  readonly err: string;
  readonly seconds: number;
}

export interface RunOptions {
  readonly timeoutS?: number;
  /** Bytes for the command's standard input. */
  readonly input?: string | Uint8Array;
  /** Give the command a terminal, as a person at a keyboard has; `input` is then what they type. */
  readonly tty?: boolean;
}

export function sshBase(door: Door, multiplex = true): string[] {
  const shared = multiplex
    ? ["-o", "ControlMaster=auto", "-o", `ControlPath=${door.sockets}/%r`, "-o", "ControlPersist=20"]
    : ["-o", "ControlMaster=no"];
  return [
    "ssh", "-F", "/dev/null", "-i", door.key, "-p", String(door.port),
    "-o", "IdentitiesOnly=yes", "-o", "IdentityAgent=none", "-o", "BatchMode=yes",
    "-o", "StrictHostKeyChecking=no", "-o", "UserKnownHostsFile=/dev/null", "-o", "LogLevel=ERROR",
    "-o", "ConnectTimeout=5", "-o", "ServerAliveInterval=5", "-o", "ServerAliveCountMax=3",
    ...shared,
  ];
}

/** Run `script` on the machine as `user`, in a login shell, so PATH and the user's systemd session are a person's. */
export async function run(door: Door, user: User, script: string, options: RunOptions = {}): Promise<Ran> {
  const started = performance.now();
  const encoded = Buffer.from(script).toString("base64");
  const remote = `bash -lc "$(printf %s ${encoded} | base64 -d)"`;
  const child = Bun.spawn([...sshBase(door), ...(options.tty ? ["-tt"] : []), `${user}@127.0.0.1`, remote], {
    stdin: options.input === undefined ? "ignore" : new Response(options.input),
    stdout: "pipe",
    stderr: "pipe",
    timeout: (options.timeoutS ?? 120) * 1000,
    killSignal: "SIGKILL",
  });
  const [out, err, exit] = await Promise.all([
    new Response(child.stdout).text(), new Response(child.stderr).text(), child.exited,
  ]);
  const seconds = (performance.now() - started) / 1000;
  // A command the timeout killed has no exit code of its own; 124 is what timeout(1) says for it.
  const code = child.signalCode ? 124 : exit;
  return { code, out, err: child.signalCode ? `${err}\n(timed out after ${options.timeoutS ?? 120}s)` : err, seconds };
}

/** Wait until sshd answers, which on a baked image means the machine has booted. */
export async function awaitBoot(door: Door, user: User, deadlineS: number, alive: () => boolean): Promise<void> {
  const until = performance.now() + deadlineS * 1000;
  let last = "";
  while (performance.now() < until) {
    if (!alive()) throw new Error("machines: QEMU exited before the machine booted");
    const probe = await run(door, user, "true", { timeoutS: 10 });
    if (probe.code === 0) return;
    last = probe.err.trim();
    await Bun.sleep(500);
  }
  throw new Error(`machines: no ssh on 127.0.0.1:${door.port} after ${deadlineS}s (${last || "no answer"})`);
}
