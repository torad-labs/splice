// GNOME's clipboard for clipboard.js: what a person copied, and Mutter's side of the helper's session. No GI, display or
// bus. The first argument is what was copied last, by format; a format that is null never comes. A line {"copy": {...}}
// on stdin is the person copying again, and {"paste": true} prints what a paste gets now. Every other line is the helper's,
// as are the arguments after the first.
import { readFileSync } from "node:fs";
import { join } from "node:path";
import { createInterface } from "node:readline";
import { runInNewContext } from "node:vm";

let copied = JSON.parse(process.argv[2]);
/** The formats the helper offers, while the clipboard is the helper's. */
let offered;
let signal, serials = 0;
const transfers = new Map();
const send = (name, ...values) => signal(null, null, null, null, name, { recursiveUnpack: () => values });
const changed = () => send("SelectionOwnerChanged", offered ? { "session-is-owner": true } :
  { "session-is-owner": false, "mime-types": [Object.keys(copied)] });

const paste = async () => !offered ? copied : Object.fromEntries(await Promise.all(offered.map(type => new Promise(resolve => {
  transfers.set(++serials, bytes => resolve([type, Buffer.from(bytes.get_data()).toString()]));
  send("SelectionTransfer", type, serials);
}))));

const lines = createInterface({ input: process.stdin })[Symbol.asyncIterator]();
async function helperLine() {
  for (;;) {
    const { value, done } = await lines.next();
    if (done) return null;
    const asked = JSON.parse(value);
    if (asked.copy) {
      copied = asked.copy;
      offered = undefined;
      changed();
    } else if (asked.paste) console.log(JSON.stringify(await paste()));
    else return value;
  }
}

const methods = {
  EnableClipboard() { queueMicrotask(changed); },
  SetSelection([{ "mime-types": types }]) { offered = types.value; queueMicrotask(changed); },
  SelectionRead: ([type]) => ({ type }),
  SelectionWrite: ([serial]) => ({ serial }),
  SelectionWriteDone() {},
};
const bus = {
  call_sync: () => ({ deepUnpack: () => ["/session"] }),
  signal_subscribe(...args) { signal = args.at(-1); },
  call_with_unix_fd_list_sync(_name, _path, _iface, method, args) {
    const file = methods[method](args.value);
    return [null, { steal_fds: () => [file] }];
  },
};
class Bytes {
  constructor(data) { this.data = data; }
  get_data() { return this.data; }
}
const Gio = {
  BusType: {}, OutputStreamSpliceFlags: {},
  bus_get_sync: () => bus,
  Cancellable: class {
    cancel() { this.cancelled = true; this.end?.(); }
    is_cancelled() { return !!this.cancelled; }
  },
  MemoryInputStream: { new_from_bytes: bytes => ({ bytes }) },
  MemoryOutputStream: { new_resizable: () => ({
    splice_async(from, _flags, _priority, stop, done) {
      const text = copied[from.fd.type];
      if (text === null) stop.end = () => done(this);
      else {
        this.bytes = new Bytes(Buffer.from(text));
        queueMicrotask(() => done(this));
      }
    },
    splice_finish() { if (!this.bytes) throw Error("cancelled"); },
    steal_as_bytes() { return this.bytes; },
  }) },
  DataInputStream: class {
    read_line_async(_priority, _cancel, done) { void helperLine().then(line => done(this, line)); }
    read_line_finish_utf8(line) { return [line]; }
  },
};
const GioUnix = {
  InputStream: class { constructor({ fd }) { this.fd = fd; } },
  OutputStream: class {
    constructor({ fd }) { this.serial = fd.serial; }
    splice_async(from, _flags, _priority, _cancel, done) {
      transfers.get(this.serial)(from.bytes);
      queueMicrotask(() => done(this));
    }
    splice_finish() {}
  },
};
const GLib = {
  Bytes, Variant: class { constructor(_type, value) { this.value = value; } },
  // What was copied outlives the helper, so this goes on answering after the helper's loop has ended.
  MainLoop: class { run() {} quit() {} },
  timeout_add: (_, ms, run) => setTimeout(run, ms / 100), source_remove: clearTimeout, SOURCE_REMOVE: false,
};

const code = readFileSync(join(import.meta.dir, "../clipboard.js"), "utf8").replace(/^import .*;$/gm, "");
runInNewContext(code, { ARGV: process.argv.slice(3), Gio, GioUnix, GLib, TextDecoder, TextEncoder, print: console.log });
