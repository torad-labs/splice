// A machine a row owns from a clean boot to its receipt: started from the baked image, used as the person who owns
// it would, rebooted or cut off when the row says so, and thrown away at the end.
import { mkdirSync, mkdtempSync, readFileSync, rmSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import type { Subprocess } from "bun";
import { freePort } from "../../../lib/testing/ports.ts";
import type { Host } from "./host.ts";
import type { Golden } from "./image.ts";
import { createDisk, powerOn } from "./qemu.ts";
import { awaitBoot, type Door, type Ran, run, type RunOptions, sshBase, type User } from "./ssh.ts";

export interface Forward {
  /** A loopback port on the machine. */
  readonly guest: number;
  /** The loopback port on the host it reaches. */
  readonly host: number;
}

export class Machine {
  private qemu: Subprocess | undefined;
  private tunnel: Subprocess | undefined;
  private readonly forwards: Forward[] = [];
  private readonly sockets = mkdtempSync(join(tmpdir(), "sm-"));
  private readonly door: Door;
  /** How many times this machine has been switched on. */
  boots = 0;

  private constructor(
    readonly name: string,
    readonly dir: string,
    private readonly host: Host,
    readonly golden: Golden,
    sshPort: number,
  ) {
    this.door = { port: sshPort, key: golden.key, sockets: this.sockets };
  }

  /** A new machine with a clean disk, switched on and answering. */
  static async boot(host: Host, golden: Golden, name: string, root: string): Promise<Machine> {
    const dir = join(root, name);
    mkdirSync(dir, { recursive: true });
    createDisk(host, golden.disk, join(dir, "disk.qcow2"));
    const machine = new Machine(name, dir, host, golden, await freePort());
    await machine.start();
    // The name is in /etc/hosts too: sudo looks its own host up, and this machine has no name server to ask.
    const named = await machine.run("harness", `echo "127.0.1.1 ${name}" | sudo tee -a /etc/hosts >/dev/null && sudo hostnamectl set-hostname ${name}`);
    if (named.code !== 0) throw new Error(`machines: could not name ${name}: ${named.err}`);
    return machine;
  }

  get console(): string {
    return join(this.dir, "console.log");
  }

  /** Switch it on and wait until it answers. The forwards it had are put back. */
  async start(): Promise<void> {
    if (this.qemu) throw new Error(`machines: ${this.name} is already on`);
    const qemu = powerOn(this.host, { dir: this.dir, disk: join(this.dir, "disk.qcow2"), sshPort: this.door.port, cpus: 4, memoryMb: 4096, offline: true });
    this.qemu = qemu;
    this.boots += 1;
    await awaitBoot(this.door, "harness", this.host.accel === "tcg" ? 1800 : 600, () => qemu.exitCode === null && qemu.signalCode === null);
    // The person's systemd session is up before the first command runs, as it is once a person has logged in.
    await this.run("person", "systemctl --user is-system-running --wait >/dev/null 2>&1; true", { timeoutS: 120 });
    await this.openTunnel();
  }

  /** As the person who owns the machine, unless `user` says the harness. */
  run(user: User, script: string, options: RunOptions = {}): Promise<Ran> {
    return run(this.door, user, script, options);
  }

  /** Write `bytes` to `path` on the machine as `user`, with `mode`. */
  async put(user: User, path: string, bytes: string | Uint8Array, mode = "0644"): Promise<void> {
    const wrote = await this.run(user, `install -D -m ${mode} /dev/stdin ${JSON.stringify(path)}`, { input: bytes });
    if (wrote.code !== 0) throw new Error(`machines: could not write ${path} on ${this.name}: ${wrote.err}`);
  }

  /**
   * Make a loopback port on the machine reach a loopback port on the host. A provider stand-in or a release server
   * running beside the harness is then an address the machine's Splice is configured with, and no secret or account
   * of the host is anywhere near it.
   */
  async expose(...forwards: Forward[]): Promise<void> {
    this.forwards.push(...forwards);
    await this.openTunnel();
  }

  private async closeTunnel(): Promise<void> {
    const tunnel = this.tunnel;
    this.tunnel = undefined;
    if (!tunnel) return;
    tunnel.kill();
    await tunnel.exited;
  }

  private async listening(port: number): Promise<boolean> {
    const bound = await this.run("harness", `ss -Hltn 'sport = :${port}' | grep -q .`, { timeoutS: 10 });
    return bound.code === 0;
  }

  private async openTunnel(): Promise<void> {
    await this.closeTunnel();
    if (this.forwards.length === 0) return;
    const forwards = this.forwards.flatMap((f) => ["-R", `127.0.0.1:${f.guest}:127.0.0.1:${f.host}`]);
    const last = this.forwards.at(-1)!;
    const until = performance.now() + 60_000;
    let said = "";
    // The machine frees a closed tunnel's ports a moment after the tunnel is gone, and a tunnel opened in that moment
    // is refused its port and exits. So a tunnel that closes is opened again, until the deadline.
    while (performance.now() < until) {
      const tunnel = Bun.spawn(
        [...sshBase(this.door, false), "-o", "ExitOnForwardFailure=yes", "-N", ...forwards, "harness@127.0.0.1"],
        { stdin: "ignore", stdout: "ignore", stderr: "pipe" },
      );
      while (tunnel.exitCode === null && tunnel.signalCode === null && performance.now() < until) {
        if (await this.listening(last.guest)) {
          this.tunnel = tunnel;
          return;
        }
        await Bun.sleep(200);
      }
      if (tunnel.exitCode === null && tunnel.signalCode === null) tunnel.kill();
      await tunnel.exited;
      said = (await new Response(tunnel.stderr).text()).trim() || said;
      await Bun.sleep(500);
    }
    throw new Error(`machines: port ${last.guest} on ${this.name} never opened (${said || "the tunnel said nothing"})`);
  }

  /** A restart the machine's own system performs: services stop in order and start again. */
  async reboot(): Promise<void> {
    await this.shutdown();
    await this.start();
  }

  /** The operating system shuts down and the machine switches off. */
  async shutdown(): Promise<void> {
    const qemu = this.qemu;
    if (!qemu) return;
    await this.closeTunnel();
    await this.run("harness", "sudo systemctl poweroff", { timeoutS: 30 });
    const off = await Promise.race([qemu.exited, Bun.sleep(120_000).then(() => "timeout" as const)]);
    if (off === "timeout") throw new Error(`machines: ${this.name} did not power off`);
    this.qemu = undefined;
  }

  /** The plug is pulled: nothing on the machine is told, and whatever it had not written to disk is gone. */
  async powerCut(): Promise<void> {
    await this.closeTunnel();
    this.qemu?.kill("SIGKILL");
    await this.qemu?.exited;
    this.qemu = undefined;
  }

  /** The last lines the machine wrote to its console, for a failure nobody could ssh in to read. */
  consoleTail(lines = 40): string {
    return readFileSync(this.console, "latin1").split("\n").slice(-lines).join("\n");
  }

  /** Switch it off and delete its sockets. Its folder (disk, console log) stays for whoever reads the receipt. */
  async discard(options: { keepDisk?: boolean } = {}): Promise<void> {
    await this.powerCut();
    rmSync(this.sockets, { recursive: true, force: true });
    if (!options.keepDisk) rmSync(join(this.dir, "disk.qcow2"), { force: true });
  }
}
