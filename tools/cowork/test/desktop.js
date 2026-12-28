// Private AT-SPI tree and virtual GLib clock for the command tests. No GI, display, device or bus.
import { appendFileSync, readFileSync, writeFileSync } from "node:fs";
import { basename, join } from "node:path";
import { runInNewContext } from "node:vm";
import * as audit from "../log.js";

const [, , , modulePath, ...ARGV] = process.argv;
const file = join(process.env.HOME, "screen.json");
const screen = JSON.parse(readFileSync(file, "utf8"));
const save = () => writeFileSync(file, JSON.stringify(screen));
function unsafe(action) {
  appendFileSync(join(process.env.HOME, "unsafe"), action + "\n");
  screen.focus = "Desktop";
  save();
  throw Error(action);
}
if (basename(modulePath) === "remote-keyboard.js" && screen.restore === "failed") {
  // A loan on this desktop would leave the wrong window active and the next Enter would submit there.
  screen.focus = "Desktop";
  enter();
  process.exit(1);
}
if (basename(modulePath) !== "composer.js") unsafe(basename(modulePath));
const input = await Bun.stdin.text();
const { at, log, act } = JSON.parse(input);
const uri = screen.page === "target" ? at : "app://localhost/cowork/other";
const answer = () => appendFileSync(log.path, JSON.stringify({ type: "system", subtype: "permission_response", uuid: "q" }) + "\n");
const node = (role, name, children = [], attributes = {}) => ({
  get_name: () => name, get_role_name: () => role, get_role: () => role,
  get_child_count: () => children.length, get_child_at_index: i => children[i],
  get_attributes: () => attributes, get_document_iface: () => ({ get_document_attribute_value: () => uri }),
  get_state_set: () => ({ contains: flag => ["SHOWING", "ENABLED"].includes(flag) }),
  grab_focus: () => unsafe("grab_focus"),
  do_action: () => unsafe("unexpected action " + name),
});
function enter() {
  if (screen.focus === "editor") screen.editor = "Enter";
  else screen.submitted = screen.draft;
  save();
}
const wake = ARGV[5] === "wake";
const paragraphs = wake ? screen.draft.split("\n").map(line => node("paragraph", line)) : [];
const entry = {
  ...node("entry", "", paragraphs, { class: "ProseMirror" }),
  get_editable_text_iface: () => !screen.editable ? null : {
    insert_text(offset, text, bytes) {
      if (offset !== 0 || bytes !== Buffer.byteLength(text)) throw Error("invalid insertion");
      if (screen.inserted) unsafe("repeated insertion");
      screen.inserted = text;
      screen.draft = text + screen.draft;
      if (screen.interrupt === "timeout") screen.draft = "later edit";
      if (screen.interrupt === "enter") screen.draft = "";
      enter();
      return true;
    },
  },
};
const send = {
  ...node("PUSH_BUTTON", "Send message"),
  get_state_set: () => ({ contains: flag => flag === "SHOWING" || (flag === "ENABLED" && !!screen.draft) }),
  do_action() {
    screen.submitted = screen.draft;
    screen.draft = "";
    save();
    if (act) answer();
    else {
      const sent = { type: "user", message: { content: screen.submitted }, uuid: "reply" };
      const started = { type: "command_lifecycle", state: "started", command_uuid: sent.uuid };
      appendFileSync(log.path, JSON.stringify(sent) + "\n" + JSON.stringify(started) + "\n");
    }
    return true;
  },
};
const choices = ["A", "B"].map(label => ({
  ...node("toggle button", label, [], { class: "cds-question-row" }),
  do_action() {
    screen.choice = label;
    enter();
    answer();
    return true;
  },
}));
const question = node("PANEL", "Which? Choose one of 2 options.", choices);
const page = node("document web", "", wake ? [entry, send] : [entry, send, question]);
const app = { ...node("application", "", [page]), get_process_id: () => Number(ARGV[0]) };
const flags = new Proxy({}, { get: (_, property) => property });
const A = {
  init() {}, get_desktop: () => node("desktop", "", [app]), StateType: flags, Role: flags,
  Text: class { get_text() { return this === entry ? screen.draft : paragraphs.includes(this) ? this.get_name() : ""; } },
  EventListener: { new: () => ({ register() {}, deregister() {} }) },
};

let now = 1, timer = 0;
const tasks = new Map();
function schedule(ms, run) { tasks.set(++timer, { time: now + ms, run }); return timer; }
const GLib = {
  MainLoop: class {
    quit() { this.done = true; }
    run() {
      while (!this.done) {
        const [id, task] = [...tasks].sort((a, b) => a[1].time - b[1].time)[0];
        tasks.delete(id);
        now = task.time;
        task.run();
      }
    }
  },
  timeout_add: (_, ms, run) => schedule(ms, run), idle_add: (_, run) => schedule(0, run),
  source_remove: id => tasks.delete(id), getenv: key => process.env[key], SpawnFlags: {},
  spawn_sync: () => wake ? [true, Buffer.from("360000"), null, 0] : unsafe("seat idle"),
};
const Gio = {
  File: { new_for_path: () => ({ read: () => ({ data: readFileSync(log.path), seek(n) { this.data = this.data.subarray(n); } }) }) },
  MemoryOutputStream: { new_resizable: () => ({
    splice(source) { this.data = source.data; }, steal_as_bytes() { return { get_data: () => this.data }; },
  }) },
  OutputStreamSpliceFlags: {},
};
GLib.SeekType = {};
const GioUnix = { InputStream: class { data = Buffer.from(input); } };
// Supply only GJS's platform imports; execute the actual composer and log functions.
const code = readFileSync(modulePath, "utf8").replace(/^import .*;$/gm, "");
runInNewContext(code, {
  ...audit, A, GLib, Gio, GioUnix, ARGV, Date: { now: () => now }, System: { exit: process.exit },
  TextEncoder, TextDecoder, print: console.log, printerr: console.error,
});
