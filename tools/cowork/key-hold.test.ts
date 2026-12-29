import { expect, test } from "bun:test";
import { dlopen, FFIType, ptr } from "bun:ffi";
import { spawn } from "node:child_process";
import { copyFileSync, existsSync, mkdtempSync, readdirSync, readFileSync, rmSync, writeFileSync } from "node:fs";
import { tmpdir } from "node:os";
import { join } from "node:path";
import { createInterface } from "node:readline";

const O_RDONLY = 0;
const O_WRONLY = 1;
const O_NONBLOCK = 0x800;
const EV_SYN = 0x00;
const EV_KEY = 0x01;
const KEY_LEFTSHIFT = 42;
const KEY_A = 30;
const KEY_B = 48;
const KEY_ENTER = 28;
const KEY_MAX = 0x2ff;
const INPUT_EVENT_SIZE = 24;

const EVIOCGRAB = 0x40044590;
const UI_SET_EVBIT = 0x40045564;
const UI_SET_KEYBIT = 0x40045565;
const UI_DEV_SETUP = 0x405c5503;
const UI_DEV_CREATE = 0x5501;
const UI_DEV_DESTROY = 0x5502;

const libc = process.platform === "linux"
  ? dlopen("libc.so.6", {
    open: { args: [FFIType.cstring, FFIType.i32], returns: FFIType.i32 },
    close: { args: [FFIType.i32], returns: FFIType.i32 },
    ioctl: { args: [FFIType.i32, FFIType.u64, FFIType.u64], returns: FFIType.i32 },
    read: { args: [FFIType.i32, FFIType.ptr, FFIType.u64], returns: FFIType.i64 },
    write: { args: [FFIType.i32, FFIType.ptr, FFIType.u64], returns: FFIType.i64 },
  })
  : null;

const cstr = (s: string) => Buffer.from(s + "\0", "utf8");

function hasUinput(): boolean {
  if (!libc || !existsSync("/dev/uinput")) return false;
  const fd = libc.symbols.open(cstr("/dev/uinput"), O_WRONLY | O_NONBLOCK);
  if (fd < 0) return false;
  libc.symbols.close(fd);
  return true;
}

function findNode(name: string): string {
  for (const entry of readdirSync("/sys/class/input")) {
    if (!/^event\d+$/.test(entry)) continue;
    const path = join("/sys/class/input", entry, "device/name");
    if (existsSync(path) && readFileSync(path, "utf8").trim() === name) return join("/dev/input", entry);
  }
  return "";
}

async function createTestKeyboard(name: string) {
  const fd = libc!.symbols.open(cstr("/dev/uinput"), O_WRONLY | O_NONBLOCK);
  expect(fd).toBeGreaterThanOrEqual(0);
  libc!.symbols.ioctl(fd, BigInt(UI_SET_EVBIT), BigInt(EV_KEY));
  libc!.symbols.ioctl(fd, BigInt(UI_SET_EVBIT), BigInt(EV_SYN));
  for (let code = 1; code <= KEY_MAX; code++) libc!.symbols.ioctl(fd, BigInt(UI_SET_KEYBIT), BigInt(code));
  const setup = new Uint8Array(92);
  const view = new DataView(setup.buffer);
  view.setUint16(0, 0x06, true);
  view.setUint16(2, 0x1234, true);
  view.setUint16(4, 0x5679, true);
  view.setUint16(6, 1, true);
  setup.set(Buffer.from(name, "utf8").subarray(0, 79), 8);
  expect(libc!.symbols.ioctl(fd, BigInt(UI_DEV_SETUP), BigInt(ptr(setup)))).toBe(0);
  expect(libc!.symbols.ioctl(fd, BigInt(UI_DEV_CREATE), 0n)).toBe(0);
  let node = "";
  for (let i = 0; i < 60 && !node; i++) {
    const candidate = findNode(name);
    if (candidate) {
      const probe = libc!.symbols.open(cstr(candidate), O_RDONLY | O_NONBLOCK);
      if (probe >= 0) {
        libc!.symbols.close(probe);
        node = candidate;
        break;
      }
    }
    await Bun.sleep(20);
  }
  expect(node).not.toBe("");
  const tx = new Uint8Array(1024);
  const txPtr = ptr(tx);
  const txView = new DataView(tx.buffer);
  const emit = (type: number, code: number, value: number) => {
    tx.fill(0, 0, INPUT_EVENT_SIZE);
    txView.setUint16(16, type, true);
    txView.setUint16(18, code, true);
    txView.setInt32(20, value, true);
    libc!.symbols.write(fd, txPtr, BigInt(INPUT_EVENT_SIZE));
  };
  const key = (code: number, value: number) => {
    emit(EV_KEY, code, value);
    emit(EV_SYN, 0, 0);
  };
  const close = () => {
    libc!.symbols.ioctl(fd, BigInt(UI_DEV_DESTROY), 0n);
    libc!.symbols.close(fd);
  };
  return { fd, node, key, close };
}

async function grabReadFd(node: string): Promise<number> {
  let fd = -1;
  for (let i = 0; i < 50 && fd < 0; i++) {
    fd = libc!.symbols.open(cstr(node), O_RDONLY | O_NONBLOCK);
    if (fd < 0) await Bun.sleep(20);
  }
  expect(fd).toBeGreaterThanOrEqual(0);
  expect(libc!.symbols.ioctl(fd, BigInt(EVIOCGRAB), 1n)).toBe(0);
  return fd;
}

function readKeys(fd: number): Array<[number, number]> {
  const out: Array<[number, number]> = [];
  const buf = new Uint8Array(INPUT_EVENT_SIZE * 64);
  const bufPtr = ptr(buf);
  for (;;) {
    const n = Number(libc!.symbols.read(fd, bufPtr, BigInt(buf.byteLength)));
    if (n <= 0) break;
    for (let off = 0; off + INPUT_EVENT_SIZE <= n; off += INPUT_EVENT_SIZE) {
      const dv = new DataView(buf.buffer, buf.byteOffset + off, INPUT_EVENT_SIZE);
      if (dv.getUint16(16, true) === EV_KEY) out.push([dv.getUint16(18, true), dv.getInt32(20, true)]);
    }
  }
  return out;
}

test.if(hasUinput())("key-hold grabs exclusively, preserves order with modifiers, handles held keys, kill -9, and 2s limit", async () => {
  const script = join(import.meta.dir, "key-hold.ts");
  const srcName = "splice-test-src-" + process.pid;
  const replayName = "splice-test-replay-" + process.pid;
  const src = await createTestKeyboard(srcName);
  try {
    // 1. Grab, exact order, modifiers (Shift+A, B, Enter), and isolated replay capture (zero keys escape to live desktop).
    const hold1 = spawn("bun", [script, "hold"], {
      stdio: ["pipe", "pipe", "inherit"],
      env: {
        ...process.env,
        SPLICE_KEY_HOLD_DEVICES: src.node,
        SPLICE_KEY_HOLD_UINPUT_NAME: replayName,
        SPLICE_KEY_HOLD_TEST: "1",
      },
    });
    const lines1 = createInterface(hold1.stdout)[Symbol.asyncIterator]();
    const uinputLine = String((await lines1.next()).value);
    expect(uinputLine.startsWith("uinput /dev/input/event")).toBe(true);
    const replayNode = uinputLine.slice("uinput ".length).trim();
    expect((await lines1.next()).value).toBe("grabbed");

    // Grab the replay device BEFORE injecting any keys so nothing can reach the live desktop.
    const replayReadFd = await grabReadFd(replayNode);
    try {
      const sequence: Array<[number, number]> = [
        [KEY_LEFTSHIFT, 1],
        [KEY_A, 1],
        [KEY_A, 0],
        [KEY_LEFTSHIFT, 0],
        [KEY_B, 1],
        [KEY_B, 0],
        [KEY_ENTER, 1],
        [KEY_ENTER, 0],
      ];
      for (const [code, val] of sequence) src.key(code, val);
      await Bun.sleep(40);
      // Nothing replayed yet while held.
      expect(readKeys(replayReadFd)).toEqual([]);

      hold1.stdin.write("release\n");
      expect((await lines1.next()).value).toBe("released");
      expect(readKeys(replayReadFd)).toEqual(sequence);
    } finally {
      libc!.symbols.ioctl(replayReadFd, BigInt(EVIOCGRAB), 0n);
      libc!.symbols.close(replayReadFd);
    }

    // 2. Held key: EVIOCGKEY waits until the held key is released before grabbing.
    // Grab src ourselves first so the held-key injection never reaches the live desktop.
    const srcGuard = await grabReadFd(src.node);
    src.key(KEY_A, 1);
    await Bun.sleep(20);
    // Release our guard right after starting hold2; hold2 must still wait because KEY_A is down in kernel state.
    const hold2 = spawn("bun", [script, "hold"], {
      stdio: ["pipe", "pipe", "inherit"],
      env: {
        ...process.env,
        SPLICE_KEY_HOLD_DEVICES: src.node,
        SPLICE_KEY_HOLD_UINPUT_NAME: replayName,
        SPLICE_KEY_HOLD_HELD_WAIT_MS: "1000",
      },
    });
    const lines2 = createInterface(hold2.stdout)[Symbol.asyncIterator]();
    let grabbed2 = false;
    const wait2 = lines2.next().then(r => { grabbed2 = r.value === "grabbed"; return r.value; });
    await Bun.sleep(150);
    expect(grabbed2).toBe(false);
    src.key(KEY_A, 0);
    libc!.symbols.ioctl(srcGuard, BigInt(EVIOCGRAB), 0n);
    libc!.symbols.close(srcGuard);
    expect(await wait2).toBe("grabbed");
    hold2.stdin.write("release\n");
    expect((await lines2.next()).value).toBe("released");

    // 2b. Modifier held past HELD_WAIT_MS: answers "held" and does not grab.
    const modGuard = await grabReadFd(src.node);
    src.key(KEY_LEFTSHIFT, 1);
    await Bun.sleep(20);
    const hold2b = spawn("bun", [script, "hold"], {
      stdio: ["pipe", "pipe", "inherit"],
      env: {
        ...process.env,
        SPLICE_KEY_HOLD_DEVICES: src.node,
        SPLICE_KEY_HOLD_UINPUT_NAME: replayName,
        SPLICE_KEY_HOLD_HELD_WAIT_MS: "180",
      },
    });
    const lines2b = createInterface(hold2b.stdout)[Symbol.asyncIterator]();
    expect((await lines2b.next()).value).toBe("held");
    await new Promise(resolve => hold2b.once("exit", resolve));
    src.key(KEY_LEFTSHIFT, 0);
    libc!.symbols.ioctl(modGuard, BigInt(EVIOCGRAB), 0n);
    libc!.symbols.close(modGuard);

    // 3. kill -9: kernel drops EVIOCGRAB immediately.
    const hold3 = spawn("bun", [script, "hold"], {
      stdio: ["pipe", "pipe", "inherit"],
      env: { ...process.env, SPLICE_KEY_HOLD_DEVICES: src.node, SPLICE_KEY_HOLD_UINPUT_NAME: replayName },
    });
    const lines3 = createInterface(hold3.stdout)[Symbol.asyncIterator]();
    expect((await lines3.next()).value).toBe("grabbed");
    hold3.kill("SIGKILL");
    await new Promise(resolve => hold3.once("exit", resolve));
    const afterKillFd = await grabReadFd(src.node);
    libc!.symbols.ioctl(afterKillFd, BigInt(EVIOCGRAB), 0n);
    libc!.symbols.close(afterKillFd);

    // 4. Hard time limit: emits "expiring" before deadline; if caller never sends "release", drops EVIOCGRAB
    //    with "timeout" and does NOT replay buffered keys into an unverified window.
    const hold4 = spawn("bun", [script, "hold"], {
      stdio: ["pipe", "pipe", "inherit"],
      env: {
        ...process.env,
        SPLICE_KEY_HOLD_DEVICES: src.node,
        SPLICE_KEY_HOLD_UINPUT_NAME: replayName,
        SPLICE_KEY_HOLD_LIMIT_MS: "300",
        SPLICE_KEY_HOLD_TEST: "1",
      },
    });
    const lines4 = createInterface(hold4.stdout)[Symbol.asyncIterator]();
    const uinputLine4 = String((await lines4.next()).value);
    const replayNode4 = uinputLine4.slice("uinput ".length).trim();
    expect((await lines4.next()).value).toBe("grabbed");
    const replayReadFd4 = await grabReadFd(replayNode4);
    try {
      src.key(KEY_ENTER, 1);
      src.key(KEY_ENTER, 0);
      expect((await lines4.next()).value).toBe("expiring");
      expect((await lines4.next()).value).toBe("timeout");
      await new Promise(resolve => hold4.once("exit", resolve));
      expect(readKeys(replayReadFd4)).toEqual([]);
    } finally {
      libc!.symbols.ioctl(replayReadFd4, BigInt(EVIOCGRAB), 0n);
      libc!.symbols.close(replayReadFd4);
    }
    const afterTimeoutFd = await grabReadFd(src.node);
    libc!.symbols.ioctl(afterTimeoutFd, BigInt(EVIOCGRAB), 0n);
    libc!.symbols.close(afterTimeoutFd);
  } finally {
    src.close();
  }
});

/** Runs the actual script on a keyboard and a uinput of its own, types Shift+A at it, and hands over what it said and did. */
async function onStandInDevices(env: Record<string, string>, talk: (say: (words: string) => void) => Promise<void>) {
  const dir = mkdtempSync(join(tmpdir(), "key-hold-"));
  try {
    copyFileSync(join(import.meta.dir, "test/input-devices.ts"), join(dir, "input-devices.ts"));
    // Only the way to the devices is another; everything else is the script as it ships.
    const script = readFileSync(join(import.meta.dir, "key-hold.ts"), "utf8").replace('from "bun:ffi"', 'from "./input-devices.ts"');
    writeFileSync(join(dir, "key-hold.ts"), script);
    const hold = spawn(process.execPath, [join(dir, "key-hold.ts"), "hold"], {
      stdio: ["pipe", "pipe", "inherit"],
      env: { ...process.env, SPLICE_KEY_HOLD_DEVICES: "stand-in", DEVICE_LOG: join(dir, "log"), ...env },
    });
    const ended = new Promise(resolve => hold.once("exit", resolve));
    const said: string[] = [];
    try {
      const lines = createInterface(hold.stdout)[Symbol.asyncIterator]();
      said.push(String((await lines.next()).value));
      await talk(words => void hold.stdin.write(words));
      for (let line = await lines.next(); !line.done; line = await lines.next()) said.push(line.value);
      await ended;
    } finally { hold.kill("SIGKILL"); }
    return { said, did: readFileSync(join(dir, "log"), "utf8").trim().split("\n") };
  } finally { rmSync(dir, { recursive: true }); }
}
const linux = test.if(process.platform === "linux");
const shiftA = ["key 42 1", "key 30 1", "key 30 0", "key 42 0"];

linux("keys that could not be typed back are reported, and the keyboard is let go all the same", async () => {
  const release = async (say: (words: string) => void) => say("release\n");
  expect(await onStandInDevices({}, release)).toEqual({ said: ["grabbed", "released"], did: ["grab", ...shiftA, "ungrab"] });
  expect(await onStandInDevices({ REFUSED_KEY: "3" }, release)).toEqual({
    said: ["grabbed", "incomplete"], did: ["grab", ...shiftA.slice(0, 2), "ungrab"],
  });
});

linux("only a whole line that says release types the keys back", async () => {
  const limit = { SPLICE_KEY_HOLD_LIMIT_MS: "300" };
  const other = await onStandInDevices(limit, async say => say("do-not-release\n"));
  expect(other).toEqual({ said: ["grabbed", "expiring", "timeout"], did: ["grab", "ungrab"] });
  const inPieces = await onStandInDevices({}, async say => {
    say("rel");
    await Bun.sleep(50);
    say("ease\n");
  });
  expect(inPieces).toEqual({ said: ["grabbed", "released"], did: ["grab", ...shiftA, "ungrab"] });
});
