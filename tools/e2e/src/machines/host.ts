// What this computer can run a machine with. A machine here is a real virtual machine: its own kernel, its own
// systemd, its own disk and network, and nothing of the computer it runs on mounted into it. QEMU is the one
// driver, so a row runs the same way on a Linux CI runner (KVM) and on an Apple silicon Mac (Hypervisor.framework).
import { accessSync, constants, existsSync } from "node:fs";
import { homedir } from "node:os";
import { dirname, join } from "node:path";
import { isErrno } from "../../../gate/src/lib/handled-error.ts";

export type Arch = "aarch64" | "x86_64";
export type Accel = "kvm" | "hvf" | "tcg";

export interface Host {
  readonly os: NodeJS.Platform;
  readonly arch: Arch;
  readonly accel: Accel;
  /** qemu-system-<arch>, and the qemu-img beside it. */
  readonly qemu: string;
  readonly qemuImg: string;
  readonly qemuVersion: string;
  /** UEFI firmware for an aarch64 guest; an x86_64 guest boots on QEMU's built-in BIOS. */
  readonly firmware?: { readonly code: string; readonly vars: string };
  /** Where base images, baked images and old releases are kept between runs. */
  readonly cache: string;
}

const INSTALL = {
  darwin: "brew install qemu",
  linux: "sudo apt-get install -y qemu-system qemu-utils qemu-efi-aarch64",
} as const;

function kvmUsable(): boolean {
  try {
    accessSync("/dev/kvm", constants.R_OK | constants.W_OK);
    return true;
  } catch (error) {
    if (isErrno(error, "ENOENT", "EACCES", "EPERM")) return false;
    throw error;
  }
}

function firmwareFor(qemu: string): Host["firmware"] | undefined {
  const share = join(dirname(dirname(qemu)), "share", "qemu");
  const pairs = [
    [join(share, "edk2-aarch64-code.fd"), join(share, "edk2-aarch64-vars.fd")],
    [join(share, "edk2-aarch64-code.fd"), join(share, "edk2-arm-vars.fd")],
    ["/usr/share/AAVMF/AAVMF_CODE.fd", "/usr/share/AAVMF/AAVMF_VARS.fd"],
  ] as const;
  const found = pairs.find(([code, vars]) => existsSync(code) && existsSync(vars));
  return found ? { code: found[0], vars: found[1] } : undefined;
}

export function cacheRoot(env: Record<string, string | undefined> = process.env): string {
  if (env.SPLICE_MACHINES_CACHE) return env.SPLICE_MACHINES_CACHE;
  if (process.platform === "darwin") return join(homedir(), "Library", "Caches", "splice-machines");
  return join(env.XDG_CACHE_HOME || join(homedir(), ".cache"), "splice-machines");
}

/**
 * The host as the harness will use it, or the reason it cannot run a machine, with the line that fixes it. Software
 * emulation (no KVM, no Hypervisor.framework) boots a machine in minutes, so it is used only when `allowSlow` asks.
 */
export function detectHost(options: { allowSlow?: boolean } = {}): Host | Error {
  const arch: Arch | undefined = process.arch === "arm64" ? "aarch64" : process.arch === "x64" ? "x86_64" : undefined;
  if (!arch) return new Error(`machines: no guest image for this CPU (${process.arch})`);
  const hint = INSTALL[process.platform as keyof typeof INSTALL] ?? "install QEMU 8 or later";
  const qemu = Bun.which(`qemu-system-${arch}`);
  const qemuImg = Bun.which("qemu-img");
  if (!qemu || !qemuImg) return new Error(`machines: qemu-system-${arch} and qemu-img are needed: ${hint}`);
  const accel: Accel = process.platform === "darwin" ? "hvf" : kvmUsable() ? "kvm" : "tcg";
  if (accel === "tcg" && !options.allowSlow) {
    return new Error(
      "machines: /dev/kvm is missing or not writable by this user, so a machine would be emulated in software and "
        + "take minutes to boot. Give this user /dev/kvm, or pass --slow to run it anyway.",
    );
  }
  const firmware = arch === "aarch64" ? firmwareFor(qemu) : undefined;
  if (arch === "aarch64" && !firmware) return new Error(`machines: no aarch64 UEFI firmware beside QEMU: ${hint}`);
  const banner = Bun.spawnSync([qemu, "--version"]).stdout.toString();
  const qemuVersion = /version (\d+\.\d+\.\d+)/.exec(banner)?.[1] ?? "unknown";
  return { os: process.platform, arch, accel, qemu, qemuImg, qemuVersion, ...(firmware ? { firmware } : {}), cache: cacheRoot() };
}
