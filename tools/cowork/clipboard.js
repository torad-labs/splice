// Run by gjs -m. Lends the GNOME clipboard to a paste and gives it back in every format it had. A clipboard lives in
// the program that owns it, so after giving it back this stays to serve it until something else is copied.
// stdin: one JSON line each, {"text": "..."} or {"back": true}. stdout: "ok" for each, or for a text that was not offered
// "unread" where a format of his copy could not be kept, "taken" where he copied something else since. Closing stdin
// gives it back too. With the argument "replace", what of his copy can not be kept is discarded.
import Gio from "gi://Gio";
import GioUnix from "gi://GioUnix";
import GLib from "gi://GLib";

const NAME = "org.gnome.Mutter.RemoteDesktop";
const SESSION = NAME + ".Session";
const bus = Gio.bus_get_sync(Gio.BusType.SESSION, null);
const loop = new GLib.MainLoop(null, false);
// Never started, so it can neither see the screen nor press a key: it is only a clipboard.
const session = bus.call_sync(NAME, "/org/gnome/Mutter/RemoteDesktop", NAME, "CreateSession", null, null, 0, -1, null).deepUnpack()[0];
const call = (method, args) => bus.call_with_unix_fd_list_sync(NAME, session, SESSION, method, args, null, 0, 5000, null, null);
// A pipe's end is seen only once every copy of it is closed, so each is taken out of its list, never copied.
const TEXT = ["text/plain;charset=utf-8", "text/plain", "UTF8_STRING"];

let offered = [];
let mine = false;
let kept;
let serving = new Map();
let given = false;

bus.signal_subscribe(NAME, SESSION, null, session, null, 0, (_bus, _name, _path, _iface, signal, args) => {
  const values = args.recursiveUnpack();
  if (signal === "SelectionOwnerChanged") {
    mine = values[0]["session-is-owner"];
    if (!mine) offered = (values[0]["mime-types"] ?? []).flat();
    if (!mine && given) loop.quit();
  } else if (signal === "SelectionTransfer") {
    const [type, serial] = values;
    const [, fds] = call("SelectionWrite", new GLib.Variant("(u)", [serial]));
    const out = new GioUnix.OutputStream({ fd: fds.steal_fds()[0], close_fd: true });
    // From a stream, which keeps the bytes for as long as the reader takes.
    const from = Gio.MemoryInputStream.new_from_bytes(serving.get(type));
    out.splice_async(from, Gio.OutputStreamSpliceFlags.CLOSE_SOURCE | Gio.OutputStreamSpliceFlags.CLOSE_TARGET, 0, null, (stream, result) => {
      let wrote = true;
      try { stream.splice_finish(result); } catch { wrote = false; }
      call("SelectionWriteDone", new GLib.Variant("(ub)", [serial, wrote]));
    });
  } else if (signal === "Closed") loop.quit();
});
call("EnableClipboard", new GLib.Variant("(a{sv})", [{}]));

function offer(formats) {
  serving = formats;
  call("SetSelection", new GLib.Variant("(a{sv})", [{ "mime-types": new GLib.Variant("as", [...formats.keys()]) }]));
}

/** One format of what he copied; undefined when its program doesn't hand it over in time. */
function read(type) {
  return new Promise(resolve => {
    let fds;
    // Its program can be gone, or offer what it doesn't have.
    try { [, fds] = call("SelectionRead", new GLib.Variant("(s)", [type])); } catch { return resolve(undefined); }
    const stop = new Gio.Cancellable();
    const timer = GLib.timeout_add(0, 3000, () => { stop.cancel(); return GLib.SOURCE_REMOVE; });
    const all = Gio.MemoryOutputStream.new_resizable();
    all.splice_async(new GioUnix.InputStream({ fd: fds.steal_fds()[0], close_fd: true }), 3, 0, stop, (stream, result) => {
      if (!stop.is_cancelled()) GLib.source_remove(timer);
      try { stream.splice_finish(result); resolve(stream.steal_as_bytes()); } catch { resolve(undefined); }
    });
  });
}

/** Keeps every format of what he copied, or none: what can't be kept can't be given back, unless he said to discard it. */
async function keep() {
  const all = new Map();
  for (const type of offered) {
    const bytes = await read(type);
    if (bytes) all.set(type, bytes);
    else if (ARGV[0] !== "replace") return;
  }
  kept = all;
}

function giveBack() {
  // Something else was copied meanwhile: that stays.
  if (!kept || !mine) return loop.quit();
  given = true;
  if (kept.size) return offer(kept);
  serving = new Map();
  loop.quit();
}

const input = new Gio.DataInputStream({ base_stream: new GioUnix.InputStream({ fd: 0, close_fd: false }) });
function next() {
  input.read_line_async(0, null, async (stream, result) => {
    const [line] = stream.read_line_finish_utf8(result);
    if (line === null) return given ? undefined : giveBack();
    const { text, back, expected } = JSON.parse(line);
    if (back) giveBack();
    else if (expected) {
      // Copy of our own card exposes the two IDs hidden by the displayed reference.
      // Leave any other clipboard owner alone. Only the comparison result leaves GJS.
      const type = TEXT.find(t => offered.includes(t));
      const copied = !mine && type && await read(type);
      if (!copied || new TextDecoder().decode(copied.get_data()).trimEnd() !== expected) {
        print("different");
        next();
        return;
      }
      offer(serving);
    } else {
      // Something else was copied after an earlier piece: that stays.
      if (kept && !mine) {
        print("taken");
        next();
        return;
      }
      if (!kept) await keep();
      if (!kept) {
        print("unread");
        next();
        return;
      }
      const bytes = new GLib.Bytes(new TextEncoder().encode(text));
      offer(new Map(TEXT.map(type => [type, bytes])));
    }
    print("ok");
    next();
  });
}
// The first owner is told right after the clipboard is enabled.
GLib.timeout_add(0, 150, () => { next(); return GLib.SOURCE_REMOVE; });
loop.run();
