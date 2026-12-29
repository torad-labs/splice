#!/usr/bin/env bun
// Holds physical/virtual evdev keyboards exclusively with EVIOCGRAB around a short Wayland focus borrow,
// buffers input events in memory only (never logged or written to disk), and replays them in order via /dev/uinput
// once the user's window is active again. Hard 2s ceiling; kernel drops all grabs automatically on crash or kill -9.
import { dlopen, FFIType, ptr } from "bun:ffi";
import { existsSync, readdirSync, readFileSync } from "node:fs";
import { join } from "node:path";

const O_RDONLY = 0;
const O_WRONLY = 1;
const O_NONBLOCK = 0x800;
const POLLIN = 0x0001;

const EV_SYN = 0x00;
const EV_KEY = 0x01;
const KEY_ENTER = 28;
const KEY_A = 30;
const KEY_MAX = 0x2ff; // 767
const KEY_BYTES = Math.ceil((KEY_MAX + 1) / 8); // 96 bytes
const INPUT_EVENT_SIZE = 24;

// Linux asm-generic ioctl numbers (identical on x86_64 and aarch64)
const EVIOCGRAB = 0x40044590;
const EVIOCGKEY_96 = ((2 << 30) | (KEY_BYTES << 16) | (0x45 << 8) | 0x18) >>> 0;
const EVIOCGBIT_EV_4 = ((2 << 30) | (4 << 16) | (0x45 << 8) | 0x20) >>> 0;
const EVIOCGBIT_KEY_96 = ((2 << 30) | (KEY_BYTES << 16) | (0x45 << 8) | (0x20 + EV_KEY)) >>> 0;
const UI_SET_EVBIT = 0x40045564;
const UI_SET_KEYBIT = 0x40045565;
const UI_DEV_SETUP = 0x405c5503;
const UI_DEV_CREATE = 0x5501;
const UI_DEV_DESTROY = 0x5502;

const UINPUT_NAME = process.env.SPLICE_KEY_HOLD_UINPUT_NAME || "splice-cowork-replay";
const HARD_LIMIT_MS = Number(process.env.SPLICE_KEY_HOLD_LIMIT_MS) || 2000;
const HELD_WAIT_MS = Number(process.env.SPLICE_KEY_HOLD_HELD_WAIT_MS) || 1500;

const libc = dlopen("libc.so.6", {
  open: { args: [FFIType.cstring, FFIType.i32], returns: FFIType.i32 },
  close: { args: [FFIType.i32], returns: FFIType.i32 },
  ioctl: { args: [FFIType.i32, FFIType.u64, FFIType.u64], returns: FFIType.i32 },
  read: { args: [FFIType.i32, FFIType.ptr, FFIType.u64], returns: FFIType.i64 },
  write: { args: [FFIType.i32, FFIType.ptr, FFIType.u64], returns: FFIType.i64 },
  poll: { args: [FFIType.ptr, FFIType.u64, FFIType.i32], returns: FFIType.i32 },
  __errno_location: { args: [], returns: FFIType.ptr },
});

function cstr(s: string): Uint8Array {
  return Buffer.from(s + "\0", "utf8");
}

function testBit(buf: Uint8Array, bit: number): boolean {
  return (buf[bit >> 3]! & (1 << (bit & 7))) !== 0;
}

function sysfsName(devPath: string): string {
  const base = devPath.split("/").at(-1);
  if (!base) return "";
  const path = join("/sys/class/input", base, "device/name");
  return existsSync(path) ? readFileSync(path, "utf8").trim() : "";
}

function isKeyboardFd(fd: number): boolean {
  const evBits = new Uint8Array(128);
  if (libc.symbols.ioctl(fd, BigInt(EVIOCGBIT_EV_4), BigInt(ptr(evBits))) < 0) return false;
  if (!testBit(evBits, EV_KEY)) return false;
  const keyBits = new Uint8Array(128);
  if (libc.symbols.ioctl(fd, BigInt(EVIOCGBIT_KEY_96), BigInt(ptr(keyBits))) < 0) return false;
  return testBit(keyBits, KEY_A) && testBit(keyBits, KEY_ENTER);
}

function openKeyboardFds(): number[] {
  const explicit = process.env.SPLICE_KEY_HOLD_DEVICES?.split(",").map(s => s.trim()).filter(Boolean);
  const paths = explicit && explicit.length > 0
    ? explicit
    : existsSync("/dev/input")
      ? readdirSync("/dev/input").filter(n => /^event\d+$/.test(n)).map(n => join("/dev/input", n))
      : [];
  const fds: number[] = [];
  for (const dev of paths) {
    if (sysfsName(dev) === UINPUT_NAME) continue;
    const fd = libc.symbols.open(cstr(dev), O_RDONLY | O_NONBLOCK);
    if (fd < 0) continue;
    if (isKeyboardFd(fd)) fds.push(fd);
    else libc.symbols.close(fd);
  }
  return fds;
}

function anyKeyDown(fds: number[]): boolean {
  const state = new Uint8Array(128);
  const statePtr = BigInt(ptr(state));
  for (const fd of fds) {
    state.fill(0, 0, KEY_BYTES);
    if (libc.symbols.ioctl(fd, BigInt(EVIOCGKEY_96), statePtr) < 0) continue;
    for (let i = 0; i < KEY_BYTES; i++) {
      if (state[i] !== 0) return true;
    }
  }
  return false;
}

function createUinputKeyboard(): number {
  const fd = libc.symbols.open(cstr("/dev/uinput"), O_WRONLY | O_NONBLOCK);
  if (fd < 0) return -1;
  const fail = () => { libc.symbols.close(fd); return -1; };
  if (libc.symbols.ioctl(fd, BigInt(UI_SET_EVBIT), BigInt(EV_KEY)) < 0) return fail();
  if (libc.symbols.ioctl(fd, BigInt(UI_SET_EVBIT), BigInt(EV_SYN)) < 0) return fail();
  for (let code = 1; code <= KEY_MAX; code++) {
    if (libc.symbols.ioctl(fd, BigInt(UI_SET_KEYBIT), BigInt(code)) < 0) return fail();
  }
  // struct uinput_setup { struct input_id id (8 bytes); char name[80]; __u32 ff_effects_max; } = 92 bytes
  const setup = new Uint8Array(128);
  const view = new DataView(setup.buffer);
  view.setUint16(0, 0x06, true); // BUS_VIRTUAL
  view.setUint16(2, 0x1234, true); // vendor
  view.setUint16(4, 0x5678, true); // product
  view.setUint16(6, 1, true); // version
  const nameBytes = Buffer.from(UINPUT_NAME, "utf8").subarray(0, 79);
  setup.set(nameBytes, 8);
  if (libc.symbols.ioctl(fd, BigInt(UI_DEV_SETUP), BigInt(ptr(setup))) < 0) return fail();
  if (libc.symbols.ioctl(fd, BigInt(UI_DEV_CREATE), 0n) < 0) return fail();
  return fd;
}

function findEventNodeByName(name: string): string {
  if (!existsSync("/sys/class/input")) return "";
  for (const entry of readdirSync("/sys/class/input")) {
    if (!/^event\d+$/.test(entry)) continue;
    const path = join("/sys/class/input", entry, "device/name");
    if (existsSync(path) && readFileSync(path, "utf8").trim() === name) return join("/dev/input", entry);
  }
  return "";
}

type KeyEvent = { type: number; code: number; value: number };

function drainEvents(fds: number[], out: KeyEvent[]): void {
  const buf = new Uint8Array(INPUT_EVENT_SIZE * 64);
  const bufPtr = ptr(buf);
  const view = new DataView(buf.buffer);
  for (const fd of fds) {
    for (;;) {
      const n = Number(libc.symbols.read(fd, bufPtr, BigInt(buf.byteLength)));
      if (n <= 0) break;
      for (let off = 0; off + INPUT_EVENT_SIZE <= n; off += INPUT_EVENT_SIZE) {
        const type = view.getUint16(off + 16, true);
        if (type === EV_KEY || type === EV_SYN) {
          out.push({ type, code: view.getUint16(off + 18, true), value: view.getInt32(off + 20, true) });
        }
      }
    }
  }
}

/**
 * Types the keys back in order, and says whether every one went in. It stops at the first that didn't: what follows a
 * lost Shift or Ctrl would mean something else, and the kernel lets go of what is down once the device is gone.
 */
function replayEvents(uinputFd: number, events: KeyEvent[]): boolean {
  const tx = new Uint8Array(1024);
  const txPtr = ptr(tx);
  const view = new DataView(tx.buffer);
  for (const ev of events) {
    tx.fill(0, 0, INPUT_EVENT_SIZE);
    view.setUint16(16, ev.type, true);
    view.setUint16(18, ev.code, true);
    view.setInt32(20, ev.value, true);
    if (Number(libc.symbols.write(uinputFd, txPtr, BigInt(INPUT_EVENT_SIZE))) !== INPUT_EVENT_SIZE) return false;
  }
  return true;
}

async function modeCheck(): Promise<number> {
  const ufd = libc.symbols.open(cstr("/dev/uinput"), O_WRONLY | O_NONBLOCK);
  if (ufd < 0) {
    console.log("unavailable");
    return 1;
  }
  libc.symbols.close(ufd);
  const kbds = openKeyboardFds();
  for (const fd of kbds) libc.symbols.close(fd);
  if (kbds.length === 0) {
    console.log("unavailable");
    return 1;
  }
  console.log("ok");
  return 0;
}

async function modeHold(): Promise<number> {
  const kbds = openKeyboardFds();
  if (kbds.length === 0) {
    console.log("unavailable");
    return 1;
  }
  const uinputFd = createUinputKeyboard();
  if (uinputFd < 0) {
    for (const fd of kbds) libc.symbols.close(fd);
    console.log("unavailable");
    return 1;
  }

  // Give udev/libinput a moment to attach our virtual keyboard before we ever need to replay.
  await Bun.sleep(60);

  const grabbed: number[] = [];
  const queue: KeyEvent[] = [];
  let cleaned = false;

  const ungrabAll = () => {
    for (const fd of grabbed) libc.symbols.ioctl(fd, BigInt(EVIOCGRAB), 0n);
    grabbed.length = 0;
  };

  /** Whether every key that was to be typed back was. */
  const cleanup = (replay: boolean, destroyNow = true): boolean => {
    if (cleaned) return true;
    cleaned = true;
    let complete = true;
    if (replay) {
      drainEvents(grabbed, queue);
      complete = replayEvents(uinputFd, queue);
      queue.length = 0;
      // Catch any events that arrived during replay and send them right behind in exact order.
      drainEvents(grabbed, queue);
      complete = complete && replayEvents(uinputFd, queue);
      queue.length = 0;
    }
    ungrabAll();
    for (const fd of kbds) libc.symbols.close(fd);
    if (destroyNow) {
      libc.symbols.ioctl(uinputFd, BigInt(UI_DEV_DESTROY), 0n);
      libc.symbols.close(uinputFd);
    }
    return complete;
  };

  process.on("SIGTERM", () => { cleanup(false); process.exit(0); });
  process.on("SIGINT", () => { cleanup(false); process.exit(0); });

  // Wait until no key is down, then grab all keyboards exclusively and re-verify no key went down in the race window.
  const heldDeadline = Date.now() + HELD_WAIT_MS;
  let locked = false;
  while (Date.now() < heldDeadline) {
    if (anyKeyDown(kbds)) {
      await Bun.sleep(10);
      continue;
    }
    let ok = true;
    for (const fd of kbds) {
      if (libc.symbols.ioctl(fd, BigInt(EVIOCGRAB), 1n) < 0) {
        ok = false;
        break;
      }
      grabbed.push(fd);
    }
    if (!ok) {
      ungrabAll();
      await Bun.sleep(10);
      continue;
    }
    if (anyKeyDown(grabbed)) {
      ungrabAll();
      await Bun.sleep(10);
      continue;
    }
    // Discard any stale pre-grab buffered bytes.
    const stale: KeyEvent[] = [];
    drainEvents(grabbed, stale);
    locked = true;
    break;
  }

  if (!locked) {
    cleanup(false);
    console.log("held");
    return 0;
  }

  if (process.env.SPLICE_KEY_HOLD_TEST === "1") {
    let node = "";
    for (let i = 0; i < 30 && !node; i++) {
      node = findEventNodeByName(UINPUT_NAME);
      if (!node) await Bun.sleep(10);
    }
    console.log("uinput " + node);
  }
  console.log("grabbed");

  // Poll grabbed keyboards and stdin (fd 0) until a "release" line, EOF, or hard 2s limit.
  // Before the hard limit, emit "expiring" so the caller can return focus to the user's window and send "release".
  // Never replay buffered keys without an explicit "release" (which confirms focus is back off Claude).
  const pollCount = grabbed.length + 1;
  const pollBuf = new Uint8Array(Math.max(128, pollCount * 8));
  const pollView = new DataView(pollBuf.buffer);
  const pollPtr = ptr(pollBuf);
  // On an ArrayBuffer of its own: a small array is moved by its first subarray(), and stdinPtr would name the old place.
  const stdinBuf = new Uint8Array(new ArrayBuffer(128));
  const stdinPtr = ptr(stdinBuf);
  let stdinText = "";
  const startedAt = Date.now();
  const deadline = startedAt + HARD_LIMIT_MS;
  const graceMs = Math.min(500, Math.floor(HARD_LIMIT_MS / 4));
  const warnAt = startedAt + Math.max(50, HARD_LIMIT_MS - graceMs);
  let warned = false;
  let releaseRequested = false;
  let timedOut = false;

  for (;;) {
    const now = Date.now();
    const remaining = deadline - now;
    if (remaining <= 0) {
      timedOut = true;
      break;
    }
    if (!warned && now >= warnAt) {
      warned = true;
      console.log("expiring");
    }
    pollView.setInt32(0, 0, true);
    pollView.setInt16(4, POLLIN, true);
    pollView.setInt16(6, 0, true);
    for (let i = 0; i < grabbed.length; i++) {
      const off = (i + 1) * 8;
      pollView.setInt32(off, grabbed[i]!, true);
      pollView.setInt16(off + 4, POLLIN, true);
      pollView.setInt16(off + 6, 0, true);
    }
    const ready = libc.symbols.poll(pollPtr, BigInt(pollCount), Math.min(20, remaining));
    if (ready > 0) {
      drainEvents(grabbed, queue);
      const revents0 = pollView.getInt16(6, true);
      if (revents0 !== 0) {
        const n = Number(libc.symbols.read(0, stdinPtr, BigInt(stdinBuf.byteLength)));
        if (n <= 0) break;
        stdinText += Buffer.from(stdinBuf.subarray(0, n)).toString("utf8");
        if (stdinText.split("\n").slice(0, -1).includes("release")) {
          releaseRequested = true;
          break;
        }
      }
    }
  }

  const complete = cleanup(releaseRequested, false);
  console.log(timedOut ? "timeout" : complete ? "released" : "incomplete");
  // Let libinput / readers consume the replayed events before destroying the virtual keyboard.
  if (releaseRequested) await Bun.sleep(60);
  libc.symbols.ioctl(uinputFd, BigInt(UI_DEV_DESTROY), 0n);
  libc.symbols.close(uinputFd);
  return 0;
}

const mode = process.argv[2];
if (mode === "check") process.exit(await modeCheck());
if (mode === "hold") process.exit(await modeHold());
console.error("usage: key-hold.ts <check|hold>");
process.exit(2);
