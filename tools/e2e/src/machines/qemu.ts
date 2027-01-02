// One QEMU process: the machine's power. Started, it is a computer switched on; killed, it is the plug pulled.
import { copyFileSync, existsSync, openSync, closeSync } from "node:fs";
import { join } from "node:path";
import type { Subprocess } from "bun";
import type { Host } from "./host.ts";

export interface Power {
  /** The machine's own folder on the host: its disk, firmware variables and console log. */
  readonly dir: string;
  /** The qcow2 disk it boots. */
  readonly disk: string;
  /** The host loopback port that reaches the machine's sshd. */
  readonly sshPort: number;
  readonly memoryMb?: number;
  readonly cpus?: number;
  /** A cloud-init NoCloud seed served over HTTP on the host's loopback; only the bake uses one. */
  readonly seedPort?: number;
  /**
   * No way out: the machine reaches nothing but what the harness forwards to it. A row runs this way, so an old
   * release cannot update itself from the real download site in the middle of a row, and nothing in a row depends
   * on the internet. The bake is the one boot that is online.
   */
  readonly offline?: boolean;
}

// Every machine has a network of its own behind QEMU's user-mode NAT, so one fixed address is never seen twice on a
// network, and the image's network configuration, which cloud-init binds to the address it first saw, keeps matching.
export const MAC = "52:54:00:12:34:56";

export function createDisk(host: Host, backing: string, disk: string, size = "24G"): void {
  const made = Bun.spawnSync(
    [host.qemuImg, "create", "-q", "-f", "qcow2", "-F", "qcow2", "-b", backing, disk, size],
    { stdout: "pipe", stderr: "pipe" },
  );
  if (made.exitCode !== 0) throw new Error(`machines: qemu-img could not make ${disk}: ${made.stderr.toString().trim()}`);
}

export function powerOn(host: Host, power: Power): Subprocess {
  const firmware: string[] = [];
  if (host.firmware) {
    const vars = join(power.dir, "firmware-vars.fd");
    if (!existsSync(vars)) copyFileSync(host.firmware.vars, vars);
    firmware.push(
      "-drive", `if=pflash,format=raw,readonly=on,file=${host.firmware.code}`,
      "-drive", `if=pflash,format=raw,file=${vars}`,
    );
  }
  const machine = host.arch === "aarch64" ? "virt" : "q35";
  const cpu = host.accel === "tcg" ? "max" : "host";
  const seed = power.seedPort ? ["-smbios", `type=1,serial=ds=nocloud;s=http://10.0.2.2:${power.seedPort}/`] : [];
  // The console is appended to across power cycles, so a receipt can show every boot of a machine.
  const console = join(power.dir, "console.log");
  closeSync(openSync(console, "a"));
  return Bun.spawn(
    [
      host.qemu, "-machine", machine, "-accel", host.accel, "-cpu", cpu,
      "-smp", String(power.cpus ?? 2), "-m", String(power.memoryMb ?? 2048),
      ...firmware,
      "-drive", `if=none,id=disk0,format=qcow2,file=${power.disk},discard=unmap`,
      "-device", "virtio-blk-pci,drive=disk0,bootindex=0",
      "-netdev", `user,id=net0,restrict=${power.offline ? "on" : "off"},hostfwd=tcp:127.0.0.1:${power.sshPort}-:22`,
      "-device", `virtio-net-pci,netdev=net0,mac=${MAC}`,
      "-device", "virtio-rng-pci",
      ...seed,
      "-display", "none", "-chardev", `file,id=console0,path=${console},append=on`, "-serial", "chardev:console0",
    ],
    { stdin: "ignore", stdout: "ignore", stderr: "inherit" },
  );
}
