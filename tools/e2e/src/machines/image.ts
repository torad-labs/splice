// The clean machine every row starts from: Ubuntu's own cloud image, pinned by checksum, booted once to become a
// computer a person would install Splice on (a user account, Java, Claude Code), then frozen. A row's machine is a
// copy-on-write disk over that frozen image, so each one starts clean and none can change what the next one sees.
import { createHash } from "node:crypto";
import { chmodSync, copyFileSync, createReadStream, existsSync, mkdirSync, mkdtempSync, readFileSync, renameSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { layout } from "../../../gate/src/lib/repo.ts";
import { freePort } from "../../../lib/testing/ports.ts";
import type { Arch, Host } from "./host.ts";
import { createDisk, MAC, powerOn } from "./qemu.ts";
import { awaitBoot, type Door, run } from "./ssh.ts";

/** Ubuntu 24.04 LTS, the dated build, from Canonical's own server; the checksums are the ones it publishes. */
export const BASE = {
  name: "noble-20261213",
  url: (arch: Arch) =>
    `https://cloud-images.ubuntu.com/releases/noble/release-20261213/ubuntu-24.04-server-cloudimg-${arch === "aarch64" ? "arm64" : "amd64"}.img`,
  sha256: {
    aarch64: "ea34206e23c020547e9545654f3ac9369bfd6e02b5d29e0686b143a14cbe73a7",
    x86_64: "ce8aacfc51dca2628edf87901336f21d0443bb9961d8523e727f33d76c2c77e2",
  } satisfies Record<Arch, string>,
} as const;

export interface Golden {
  /** Names the recipe: two machines with the same id started from the same bytes. */
  readonly id: string;
  readonly disk: string;
  readonly key: string;
  readonly base: string;
  readonly claudeCode: string;
}

function sha256File(path: string): Promise<string> {
  return new Promise((resolve, reject) => {
    const hash = createHash("sha256");
    createReadStream(path).on("data", (chunk) => hash.update(chunk)).on("error", reject).on("end", () => resolve(hash.digest("hex")));
  });
}

/** The Claude Code release Splice is tested against, read from the one place that pins it. */
export function testedClaudeCode(): string {
  const source = readFileSync(join(layout().repoRoot, "core/src/main/kotlin/splice/core/Versions.kt"), "utf8");
  const pin = /const val TESTED_CLAUDE_CODE: String = "(\d+(?:\.\d+)+)"/.exec(source)?.[1];
  if (!pin) throw new Error("machines: TESTED_CLAUDE_CODE is missing from Versions.kt");
  return pin;
}

async function ensureBase(host: Host, say: (line: string) => void): Promise<string> {
  const dir = join(host.cache, "images");
  const image = join(dir, `${BASE.name}-${host.arch}.img`);
  const wanted = BASE.sha256[host.arch];
  if (existsSync(image)) return image;
  mkdirSync(dir, { recursive: true });
  const part = `${image}.${process.pid}.part`;
  say(`downloading ${BASE.url(host.arch)} (about 600 MB, once)`);
  const fetched = Bun.spawnSync(["curl", "-fsSL", "--retry", "3", "-o", part, BASE.url(host.arch)], { stderr: "pipe" });
  if (fetched.exitCode !== 0) throw new Error(`machines: could not download the base image: ${fetched.stderr.toString().trim()}`);
  const got = await sha256File(part);
  if (got !== wanted) {
    rmSync(part, { force: true });
    throw new Error(`machines: the base image's checksum is ${got}, and the pinned one is ${wanted}; nothing was kept`);
  }
  renameSync(part, image);
  return image;
}

/**
 * What the first boot does to the image. Two accounts: `person`, who has no sudo and is who installs and uses
 * Splice, and `harness`, which the harness uses for what a person cannot do (reboot, read another user's files).
 * cloud-init is switched off at the end, so later boots are a plain boot and not a first boot again.
 *
 * The last step takes the machine off the internet for good: one fixed address, no route out and no name server.
 * QEMU also drops everything a row's machine sends beyond the ports the harness forwards, but a dropped packet
 * is a wait; with no route and no name server the machine is told at once, as a computer with no connection is.
 */
export function recipe(publicKey: string, claudeCode: string): string {
  return `#cloud-config
users:
  - name: person
    uid: 1000
    shell: /bin/bash
    lock_passwd: true
    ssh_authorized_keys: ["${publicKey}"]
  - name: harness
    shell: /bin/bash
    lock_passwd: true
    sudo: "ALL=(ALL) NOPASSWD:ALL"
    ssh_authorized_keys: ["${publicKey}"]
ssh_pwauth: false
write_files:
  - path: /etc/netplan/60-machine.yaml
    permissions: "0600"
    content: |
      network:
        version: 2
        ethernets:
          nic0:
            match: {macaddress: "${MAC}"}
            addresses: [10.0.2.15/24]
package_update: true
packages: [openjdk-21-jre-headless, curl, ca-certificates, tmux, unzip, jq]
runcmd:
  - [loginctl, enable-linger, person]
  - [systemctl, disable, --now, apt-daily.timer, apt-daily-upgrade.timer, unattended-upgrades.service]
  - [sudo, -iu, person, bash, -c, "curl -fsSL https://claude.ai/install.sh | bash -s ${claudeCode}"]
  - [sudo, -iu, person, bash, -lc, "claude --version"]
  - [touch, /etc/cloud/cloud-init.disabled]
  - [rm, -f, /etc/netplan/50-cloud-init.yaml]
  - [touch, /var/lib/machine-baked]
`;
}

function holdsLock(lock: string): boolean {
  try {
    mkdirSync(lock);
    writeFileSync(join(lock, "pid"), String(process.pid));
    return true;
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code !== "EEXIST") throw error;
    return false;
  }
}

function lockOwnerGone(lock: string): boolean {
  const pidFile = join(lock, "pid");
  if (!existsSync(pidFile)) return false;
  const pid = Number(readFileSync(pidFile, "utf8"));
  try {
    process.kill(pid, 0);
    return false;
  } catch (error) {
    if ((error as NodeJS.ErrnoException).code === "ESRCH") return true;
    throw error;
  }
}

async function bake(host: Host, base: string, out: { disk: string; key: string }, claudeCode: string, say: (line: string) => void): Promise<void> {
  const dir = mkdtempSync(join(host.cache, "golden", "bake-"));
  const sockets = mkdtempSync(join(tmpdir(), "sm-"));
  const key = join(dir, "key");
  const made = Bun.spawnSync(["ssh-keygen", "-q", "-t", "ed25519", "-N", "", "-C", "splice-machines", "-f", key], { stderr: "pipe" });
  if (made.exitCode !== 0) throw new Error(`machines: ssh-keygen failed: ${made.stderr.toString().trim()}`);
  const userData = recipe(readFileSync(`${key}.pub`, "utf8").trim(), claudeCode);
  const seed = Bun.serve({
    hostname: "127.0.0.1",
    port: 0,
    fetch(request) {
      const path = new URL(request.url).pathname;
      if (path === "/user-data") return new Response(userData);
      if (path === "/meta-data") return new Response("instance-id: splice-machine-bake\nlocal-hostname: machine\n");
      if (path === "/vendor-data") return new Response("");
      return new Response("", { status: 404 });
    },
  });
  const disk = join(dir, "disk.qcow2");
  createDisk(host, base, disk);
  const door: Door = { port: await freePort(), key, sockets };
  const qemu = powerOn(host, { dir, disk, sshPort: door.port, seedPort: seed.port! });
  try {
    say("baking the machine image: first boot, Java and Claude Code (a few minutes, once per recipe)");
    const slow = host.accel === "tcg" ? 8 : 1;
    await awaitBoot(door, "harness", 900 * slow, () => qemu.exitCode === null && qemu.signalCode === null);
    const done = await run(door, "harness", "cloud-init status --wait; test -f /var/lib/machine-baked && sudo -iu person bash -lc 'claude --version'", { timeoutS: 900 * slow });
    if (done.code !== 0 || !done.out.includes(claudeCode)) {
      const why = await run(door, "harness", "sudo tail -n 40 /var/log/cloud-init-output.log", { timeoutS: 30 });
      throw new Error(`machines: the image did not finish baking:\n${done.out}${done.err}\n${why.out}`);
    }
    await run(door, "harness", "sudo cloud-init clean --logs >/dev/null 2>&1; sudo touch /etc/cloud/cloud-init.disabled; sudo sync; sudo poweroff", { timeoutS: 60 });
    const off = await Promise.race([qemu.exited, Bun.sleep(90_000).then(() => "timeout" as const)]);
    if (off === "timeout") throw new Error("machines: the baked machine did not power off");
    renameSync(key, out.key);
    chmodSync(out.key, 0o600);
    renameSync(disk, out.disk);
  } catch (error) {
    // The bake folder is deleted below; the console is the only account of a machine that never answered.
    const kept = `${out.disk}.failed-console.log`;
    if (existsSync(join(dir, "console.log"))) copyFileSync(join(dir, "console.log"), kept);
    throw new Error(`${error instanceof Error ? error.message : String(error)} (console kept at ${kept})`);
  } finally {
    qemu.kill("SIGKILL");
    seed.stop(true);
    rmSync(dir, { recursive: true, force: true });
    rmSync(sockets, { recursive: true, force: true });
  }
}

/** The baked image for this host, made now if no run has made it yet. Concurrent runs wait for the one that bakes. */
export async function ensureGolden(host: Host, say: (line: string) => void = () => {}): Promise<Golden> {
  const claudeCode = testedClaudeCode();
  const id = createHash("sha256").update(`${BASE.sha256[host.arch]}\n${recipe("KEY", claudeCode)}`).digest("hex").slice(0, 12);
  const dir = join(host.cache, "golden");
  mkdirSync(dir, { recursive: true });
  const out = { disk: join(dir, `${id}-${host.arch}.qcow2`), key: join(dir, `${id}-${host.arch}.key`) };
  const base = await ensureBase(host, say);
  const lock = join(dir, `${id}-${host.arch}.lock`);
  const ready = () => existsSync(out.disk) && existsSync(out.key);
  const until = performance.now() + 45 * 60_000;
  while (!ready()) {
    if (holdsLock(lock)) {
      try {
        if (!ready()) await bake(host, base, out, claudeCode, say);
      } finally {
        rmSync(lock, { recursive: true, force: true });
      }
    } else if (lockOwnerGone(lock)) {
      rmSync(lock, { recursive: true, force: true });
    } else if (performance.now() > until) {
      throw new Error(`machines: another run has held ${lock} for 45 minutes; remove it if that run is gone`);
    } else {
      await Bun.sleep(2000);
    }
  }
  return { id, ...out, base: BASE.name, claudeCode };
}
