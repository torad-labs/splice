// The input devices key-hold.ts opens, for a machine that has none: one keyboard with Shift+A typed at it once it is
// grabbed, and a uinput that refuses the key REFUSED_KEY counts to. What reaches them goes to DEVICE_LOG; stdin is real.
import { dlopen as open, FFIType, type Pointer, ptr, toArrayBuffer } from "bun:ffi";
import { appendFileSync } from "node:fs";

export { FFIType, ptr };

const KEYBOARD = 1000, UINPUT = 1001;
const EV_SYN = 0, EV_KEY = 1, SHIFT = 42, A = 30, ENTER = 28, EVENT = 24;
const GRAB = 0x4590, EVENT_KINDS = 0x4520, KEYS = 0x4521;
const TYPED = [[SHIFT, 1], [A, 1], [A, 0], [SHIFT, 0]].flatMap(([code, value]) => [[EV_KEY, code!, value!], [EV_SYN, 0, 0]] as const);

const log = (line: string) => appendFileSync(process.env.DEVICE_LOG!, line + "\n");
const at = (address: number | bigint, bytes: number) => new DataView(toArrayBuffer(Number(address) as Pointer, 0, bytes));
const real = open("libc.so.6", {
  read: { args: [FFIType.i32, FFIType.ptr, FFIType.u64], returns: FFIType.i64 },
  poll: { args: [FFIType.ptr, FFIType.u64, FFIType.i32], returns: FFIType.i32 },
}).symbols;

let reads = 0;
let written = 0;
const symbols = {
  open: (path: Uint8Array) => Buffer.from(path).toString().startsWith("/dev/uinput") ? UINPUT : KEYBOARD,
  close: () => 0,
  ioctl(_fd: number, request: bigint, argument: bigint) {
    const asked = Number(request) & 0xffff;
    if (asked === GRAB) log(argument ? "grab" : "ungrab");
    if (asked === EVENT_KINDS) at(argument, 1).setUint8(0, 1 << EV_KEY);
    if (asked === KEYS) for (const key of [A, ENTER]) {
      const bits = at(argument, 96);
      bits.setUint8(key >> 3, bits.getUint8(key >> 3) | 1 << (key & 7));
    }
    return 0;
  },
  read(fd: number, buffer: Pointer, bytes: bigint) {
    if (fd !== KEYBOARD) return real.read(fd, buffer, bytes);
    // The first read throws away what was typed before the grab.
    if (++reads !== 2) return -1;
    const events = at(buffer, TYPED.length * EVENT);
    for (const [i, [type, code, value]] of TYPED.entries()) {
      events.setUint16(i * EVENT + 16, type, true);
      events.setUint16(i * EVENT + 18, code, true);
      events.setInt32(i * EVENT + 20, value, true);
    }
    return TYPED.length * EVENT;
  },
  write(_fd: number, buffer: Pointer, bytes: bigint) {
    const event = at(buffer, EVENT);
    if (event.getUint16(16, true) !== EV_KEY) return Number(bytes);
    if (++written === Number(process.env.REFUSED_KEY)) return -1;
    log(`key ${event.getUint16(18, true)} ${event.getInt32(20, true)}`);
    return Number(bytes);
  },
  /** Only the first of them, stdin, is a real file. */
  poll: (files: Pointer, _count: bigint, ms: number) => real.poll(files, 1n, ms) + (reads < 2 ? 1 : 0),
};

export const dlopen = () => ({ symbols });
