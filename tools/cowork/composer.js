// Run by gjs -m, not in Electron. Act only on the matching accessible document, never by screen position.
import A from "gi://Atspi?version=2.0";
import GLib from "gi://GLib";
import GioUnix from "gi://GioUnix";
import Gio from "gi://Gio";
import System from "system";
import { ink, openRequests, over, rowsOf } from "./log.js";

const [pid, session, action, id, since, pause] = ARGV;
// What this step is given on stdin. `text`: the words the box holds, or is to hold. `act`: what the request is tied to.
// `log`: the file and offset its later rows are read from. `at`: the address, where it isn't the chat's own.
const given = readInput();
const { text = "", over: draft, act, log, at = "app://localhost/cowork/" + session } = given;
/** A working turn takes only background actions. At rest signed answers can open their own chat. */
const background = pause === "background";
const own = pause !== "wake" && pause !== "guarded";
/** The person said to send it whatever stands there. */
const atOnce = pause === "now";
const INTERRUPTED = 75, HERE = 10, EDITED = 11, OVER = 13, NOT_SHOWN = 14, WAITS = 15, REFERENCE = 16, PENDING = 17;
const STEADY_MS = 700;
const TYPING_GAP_MS = 500;
let outcome = 0;
A.init();
const desktop = A.get_desktop(0);
const state = (node, flag) => node.get_state_set().contains(flag);
const showing = node => state(node, A.StateType.SHOWING);
const enabled = node => state(node, A.StateType.ENABLED);
const nameOf = node => node.get_name() ?? "";
const documentUri = node => node.get_document_iface()?.get_document_attribute_value("URI");
const isButton = node => node.get_role() === A.Role.PUSH_BUTTON;
const textOf = node => A.Text.prototype.get_text.call(node, 0, -1);

function readInput() {
  const input = new GioUnix.InputStream({ fd: 0 });
  const all = Gio.MemoryOutputStream.new_resizable();
  all.splice(input, Gio.OutputStreamSpliceFlags.CLOSE_TARGET, null);
  return JSON.parse(new TextDecoder().decode(all.steal_as_bytes().get_data()) || "{}");
}

function children(node) {
  const nodes = [];
  for (let i = 0; i < node.get_child_count(); i++) {
    const child = node.get_child_at_index(i);
    if (child) nodes.push(child);
  }
  return nodes;
}

/** Whether a page is the one asked for. A project's page adds what else is open on it to its address. */
function isHere(uri) {
  if (uri === at) return true;
  const [path, thread] = at.split("?");
  if (!path.includes("/epitaxy/project/") || uri?.split("?")[0] !== path) return false;
  return !thread || uri.split(/[?&]/).includes(thread);
}

function find(node, matches) {
  if (matches(node)) return [node];
  if (node.get_role_name() === "document web" && documentUri(node)?.startsWith("app://localhost/") && !isHere(documentUri(node))) return [];
  return children(node).flatMap(child => find(child, matches));
}
const inPage = (app, matches) => find(app, node => matches(node) && showing(node) && isHere(documentUri(node)));

const isComposer = node => node.get_role_name() === "entry" && node.get_attributes().class?.split(" ").includes("ProseMirror");

/** A project and its thread share a URI and both have a composer. Only the thread tab contains this feed. */
function threadTab(app) {
  const feed = only(inPage(app, node => nameOf(node) === "Thread messages"));
  for (let node = feed; node; node = node.get_parent()) {
    if (node.get_attributes()["xml-roles"] === "tabpanel") return node;
    if (node.get_role_name() === "document web") break;
  }
}

/** The reply box, and its Send, which stands there only once the box holds words while Claude responds. */
function composer(app) {
  if (at.includes("?thread=")) {
    app = threadTab(app);
    if (!app) return null;
  }
  const entries = inPage(app, isComposer);
  if (entries.length !== 1) return null;
  const label = at.includes("?thread=") ? "Send" : "Send message";
  const send = inPage(app, node => isButton(node) && nameOf(node) === label);
  return send.length > 1 ? null : { entry: entries[0], send: send[0] };
}

/** A line's words. A link stands as a node of its own, which the line's text only marks. */
function words(node) {
  const inside = children(node).filter(child => child.get_role_name() !== "static");
  return textOf(node).replace(/\ufffc/g, mark => inside.length ? words(inside.shift()) : mark);
}
/** The lines of the box that are laid out: all of them, or the last ones of long text. */
const lines = entry => children(entry).map(words).map(line => line === "\n" ? "" : line);
const isEmpty = entry => { const [first = "", ...more] = lines(entry); return !first && !more.length; };
/**
 * Whether the box holds `expected`. Desktop keeps some spaces and invisible characters its own way, so those aren't
 * compared. Of over 100 lines only the last ones are laid out, and each piece is checked as it goes in.
 */
function holds(entry, expected) {
  if (!expected) return isEmpty(entry);
  const seen = lines(entry), wanted = expected.split("\n").map(ink);
  return wanted.length > 100 && seen.length < wanted.length ? wanted.join("").endsWith(ink(seen.join(""))) && ink(seen.join("")) !== "" : ink(seen.join("")) === wanted.join("");
}

// In a project thread Desktop may replace the final card ID with a single inline
// reference. Its visible label doesn't identify the card. Check the literal body
// here and compare the copied reference with the signed ID before allowing Send.
function cardReference(entry) {
  if (act?.kind !== "reply" || !act.card || !at.includes("?thread=")) return false;
  const suffix = "\nCard: " + act.card;
  if (!text.endsWith(suffix)) return false;
  const rows = children(entry);
  const last = rows.pop();
  return !!last && /^Card: \ufffc ?$/.test(textOf(last)) &&
    rows.map(words).map(line => line === "\n" ? "" : line).join("\n") === text.slice(0, -suffix.length);
}

let copying = "open";
function copyReference(app) {
  const editor = composer(app);
  if (!editor || !cardReference(editor.entry) || hasFile(app) || dialogs(app) || input() || isOver()) {
    outcome = PENDING;
    return true;
  }
  if (copying === "open" || copying === "selected") {
    contextMenu(editor.entry, copying === "open");
    copying = copying === "open" ? "select" : "copy";
    later(60);
    return false;
  }
  const item = only(menuItem(app, copying === "select" ? "Select" : "Copy").filter(enabled));
  if (!item) return false;
  if (input()) { outcome = PENDING; return true; }
  click(item);
  if (copying === "copy") return true;
  copying = "selected";
  later(80);
  return false;
}

function click(node) {
  if (!enabled(node) || !node.do_action(0)) throw Error("Desktop did not accept the action");
}

function blurEntry(entry) {
  // Move focus off the ProseMirror editor so a stray Enter while Desktop is foregrounded cannot submit.
  let cur = entry.get_parent();
  while (cur) {
    if (cur.get_role_name() === "document web") {
      try { cur.grab_focus(); } catch (err) { if (!(err instanceof GLib.Error)) throw err; }
      return;
    }
    cur = cur.get_parent();
  }
}

function contextMenu(entry, focus) {
  if (focus && !entry.grab_focus()) throw Error("Could not focus the reply box");
  // The menu opens in the middle of its node, and the middle of long text is out of sight: this is the part in view.
  // In the separate thread tab that wrapper is outside the editable area.
  const target = at.includes("?thread=") ? entry : entry.get_parent().get_parent();
  const menu = Array.from({ length: target.get_n_actions() }, (_, i) => i).find(i => target.get_action_name(i) === "showContextMenu");
  if (menu === undefined || !target.do_action(menu)) throw Error("Could not open the reply menu");
}
/** Where Paste puts it: the menu selects a misspelled word it opens on, and Paste would take that word's place. */
function caretAtEnd(entry) {
  const last = children(entry).at(-1);
  if (last && !isEmpty(entry)) A.Text.prototype.set_caret_offset.call(last, A.Text.prototype.get_character_count.call(last));
}
const menuItem = (app, name) => find(app, node => node.get_role() === A.Role.MENU_ITEM && showing(node) && nameOf(node).split(" ")[0] === name);

const input = () => idleMillis() <= Date.now() - Number(since);
const activity = () => !own && input();

/** A dialog holds back other sessions' mail, and a press, since what is pressed can't be reached behind one. */
const dialogHolds = app => atOnce || (own && !act) ? "" : dialogs(app);

// The whole application, not just the page: a native permission sheet can be a sibling window of the chat.
function dialogs(node) {
  if (node.get_role() === A.Role.PARAGRAPH || node.get_role() === A.Role.STATIC) return "";
  // Notices stand in a corner, over nothing.
  if (nameOf(node) === "Notifications" && node.get_role() === A.Role.LANDMARK) return "";
  if (showing(node) && (node.get_role() === A.Role.DIALOG || node.get_role() === A.Role.FILE_CHOOSER || state(node, A.StateType.MODAL) ||
      node.get_attributes()["xml-roles"]?.includes("dialog"))) return "Desktop has an open dialog";
  for (const child of children(node)) {
    const reason = dialogs(child);
    if (reason) return reason;
  }
  return "";
}

const isPermission = node => nameOf(node).startsWith("Permission request:");
const isField = node => node.get_attributes().class?.includes("cds-question-field");
const askedHere = app => inPage(app, node => isPermission(node) || isField(node));

/** What stands in the way of words in this chat. Words sent while it asks something would answer it. */
function inTheWay(app) {
  const reason = dialogHolds(app);
  if (reason) return reason;
  const asked = askedHere(app);
  if (!asked.length || (act?.kind === "reply" && !asked.some(isPermission))) return "";
  return asked.some(isPermission) ? "Desktop is asking for permission or an answer" : "Desktop is asking a question, and words sent now would be the answer";
}

/** Whether he left an answer half given on the page he is on: leaving would lose it. A draft is kept. */
const halfAnswered = app => find(app, node => showing(node) && node.get_attributes().class?.includes("cds-question-row") &&
  (state(node, A.StateType.CHECKED) || state(node, A.StateType.PRESSED))).length > 0 || find(app, node => showing(node) && isField(node) && textOf(node).trim()).length > 0;

function idleMillis() {
  const argv = GLib.getenv("WAYLAND_DISPLAY") ?
    ["busctl", "--user", "call", "org.gnome.Mutter.IdleMonitor", "/org/gnome/Mutter/IdleMonitor/Core",
      "org.gnome.Mutter.IdleMonitor", "GetIdletime"] : ["xprintidle"];
  const [, out, err, status] = GLib.spawn_sync(null, argv, null, GLib.SpawnFlags.SEARCH_PATH, null);
  const elapsed = Number(new TextDecoder().decode(out).trim().replace(/^t /, ""));
  if (status || !Number.isFinite(elapsed)) throw Error("Cannot measure desktop activity: " + new TextDecoder().decode(err));
  return elapsed;
}

function threshold(app) {
  if (own) return atOnce ? 0 : TYPING_GAP_MS;
  if (pause === "guarded") return TYPING_GAP_MS;
  // Mutter exposes the seat idle time, not a reliable foreground window.
  if (GLib.getenv("WAYLAND_DISPLAY")) return 60000;
  const active = node => children(node).some(n => n.get_role() === A.Role.FRAME && state(n, A.StateType.ACTIVE));
  if (active(app)) return 60000;
  return children(desktop).some(other => other.get_process_id() !== Number(pid) && active(other)) ? 5000 : 60000;
}

/** What Desktop logged since this began, up to this moment. */
function logged() {
  const file = Gio.File.new_for_path(log.path).read(null);
  file.seek(log.from, GLib.SeekType.SET, null);
  const all = Gio.MemoryOutputStream.new_resizable();
  all.splice(file, 3, null);
  return rowsOf(new TextDecoder().decode(all.steal_as_bytes().get_data() ?? new Uint8Array()));
}
const isOver = () => Boolean(act) && over(act, logged());

let pieceStep = "menu";

function perform(app, editor) {
  const { entry, send } = editor;
  if (action === "submit" || action === "submit-reference") {
    const matches = () => action === "submit-reference" ? !input() && cardReference(entry) : holds(entry, text);
    if (!matches()) {
      if (own) { outcome = PENDING; return true; }
      if (input()) { blurEntry(entry); outcome = EDITED; return true; }
      return false;
    }
    if (!send || !enabled(send)) return false;
    // A question is in the log before it is on screen, and words sent then would answer it.
    if (inTheWay(app) || activity() || (!act?.request && openRequests(logged()).length)) { outcome = INTERRUPTED; return true; }
    if (isOver()) { outcome = OVER; return true; }
    if (!isHere(documentUri(entry)) || !isHere(documentUri(send)) || hasFile(app) || !matches()) { outcome = EDITED; return true; }
    click(send);
    return true;
  }
  if (action === "ready") return true;
  const replacing = !own && action === "wake-resume";
  if (action === "paste-piece" || replacing) {
    if (replacing && (!draft || lines(entry).join("\n") !== draft || hasFile(app))) { outcome = EDITED; return true; }
    if (pieceStep === "menu" || pieceStep === "selected") {
      if (!draft && !isEmpty(entry)) { outcome = EDITED; return true; }
      if (!holds(entry, draft ?? "")) { outcome = EDITED; return true; }
      if (input()) { outcome = INTERRUPTED; return true; }
      contextMenu(entry, pieceStep === "menu");
      pieceStep = replacing && pieceStep === "menu" ? "select" : "paste";
      later(60);
      return false;
    }
    const choices = menuItem(app, pieceStep === "select" ? "Select" : "Paste");
    if (choices.length !== 1) return false;
    if (input()) { blurEntry(entry); outcome = INTERRUPTED; return true; }
    if (pieceStep === "select") {
      click(choices[0]);
      pieceStep = "selected";
      later(60);
      return false;
    }
    if (!replacing) caretAtEnd(entry);
    // The keyboard loan can end in click() or during its asynchronous verification.
    // Tell the caller that an abort from here on is not proof of an empty box.
    print("paste");
    click(choices[0]);
    pasted = true;
    later(80);
    return false;
  }
  throw Error("Unknown action");
}
/** Paste was pressed. It can take seconds to land behind another window, and until it has, nothing can take it back. */
let pasted = false;

function back(app) {
  if (dialogs(app) || activity()) return;
  if (given.restoreDraft) {
    // Back from a thread can land on its project index. Return by exact link instead,
    // but only when the person hasn't already moved on to a different document.
    if (only(inPage(app, node => node.get_role_name() === "document web"))) outcome = HERE;
    return;
  }
  const buttons = inPage(app, node => isButton(node) && nameOf(node) === "Back").filter(enabled);
  if (buttons[0] && !activity()) click(buttons[0]);
}

// ---- Presses. Each looks for the one thing it is tied to, waits until it has stood still, and asks the log again right before it presses.

const plain = label => label.replace(/\s*\(recommended\)\s*$/i, "");
/** The rows of a question's options, when they are the ones he was shown, in their order. */
function optionRows(panel, options) {
  const rows = find(panel, node => ["toggle button", "check box"].includes(node.get_role_name()) && node.get_attributes().class?.includes("cds-question-row"));
  return rows.length === options.length && rows.every((row, i) => nameOf(row).includes(plain(options[i]))) ? rows : undefined;
}

const picked = new Set();
/** The next press that `act` asks for: the node, or null once all are done; undefined while it isn't shown. */
function nextPress(app) {
  if (act.kind === "stop") return only(inPage(app, node => isButton(node) && nameOf(node) === "Stop response"));
  if (act.kind === "permission") {
    const panel = only(inPage(app, isPermission));
    return panel && only(find(panel, node => isButton(node) && nameOf(node) === (act.choice === "once" ? "Allow once" : "Decline")));
  }
  if (act.kind === "card") {
    const card = only(find(app, node => node.get_attributes().id?.endsWith(act.card)));
    if (!card) return earlier(app);
    const row = optionRows(card, act.options)?.[act.option];
    if (row && !showing(row)) { row.scroll_to(A.ScrollType.ANYWHERE); return undefined; }
    return row;
  }
  // A question tool's own prompt, which can ask several in turn.
  const panel = only(inPage(app, node => node.get_role() === A.Role.PANEL && / Choose one (or more )?of \d+ options?\./.test(nameOf(node))));
  if (!panel) return picked.size === act.answers.length ? null : undefined;
  const at = act.answers.findIndex(({ question }) => nameOf(panel).startsWith(question + " Choose"));
  const answer = act.answers[at];
  const rows = answer && optionRows(panel, answer.options);
  if (!rows) return undefined;
  if (!answer.many) return picked.has(at) ? sendAll(app) : Object.assign(rows[answer.chosen[0]], { done: () => picked.add(at) });
  const wrong = rows.find((row, i) => state(row, A.StateType.CHECKED) !== answer.chosen.includes(i));
  if (wrong) return wrong;
  picked.add(at);
  return sendAll(app) ?? only(inPage(app, node => isButton(node) && nameOf(node) === "Next question").filter(enabled));
}
const only = nodes => nodes.length === 1 ? nodes[0] : undefined;
const sendAll = app => picked.size === act.answers.length ? only(inPage(app, node => isButton(node) && ["Send", "Send all"].includes(nameOf(node))).filter(enabled)) : undefined;

/** Only the last messages of a chat are laid out; bringing its first one into view lays out those before it. */
let brought = "";
function earlier(app) {
  const feed = find(app, node => nameOf(node) === (at.includes("thread=") ? "Thread messages" : "Chat messages") && showing(node))[0];
  const first = feed && find(feed, node => node.get_role_name() === "article")[0];
  if (first && nameOf(first) !== brought) {
    brought = nameOf(first);
    extend();
    first.scroll_to(A.ScrollType.TOP_EDGE);
  }
  return undefined;
}

// After a cold start a thread link can land on the project index. Follow only the
// exact thread URL there, never a similarly named chat or card on another page.
let followed = false;
function openThread(app) {
  const project = at.split("?")[0];
  if (background || followed || project === at) return;
  const links = [];
  function collect(node) {
    if (node.get_role_name() === "link" && showing(node) && documentUri(node) === project &&
        node.get_hyperlink()?.get_uri(0) === at) links.push(node);
    children(node).forEach(collect);
  }
  collect(app);
  if (!links.length) return;
  followed = true;
  click(links[0]);
  extend();
}

let steady = { key: "", from: 0 };
function press(app) {
  if (isOver()) { outcome = pressedAny ? 0 : OVER; return true; }
  if (!background && dialogs(app)) { outcome = pressedAny ? PENDING : INTERRUPTED; return true; }
  const node = nextPress(app);
  if (node === undefined) { openThread(app); return false; }
  if (node === null) return true;
  const key = nameOf(node) + picked.size;
  if (steady.key !== key) { steady = { key, from: Date.now() }; later(STEADY_MS); return false; }
  if (Date.now() - steady.from < STEADY_MS) return false;
  if (!enabled(node) || !showing(node) || !isHere(documentUri(node))) return false;
  if (isOver()) { outcome = pressedAny ? 0 : OVER; return true; }
  pressedAny = true;
  click(node);
  node.done?.();
  extend();
  steady = { key: "", from: 0 };
  if (act.kind !== "question") return true;
  // A single choice is sent by its own press.
  if (picked.size === act.answers.length && (act.answers.length === 1 && !act.answers[0].many)) return true;
  if (["Send", "Send all"].includes(nameOf(node))) return true;
  later(300);
  return false;
}
let pressedAny = false;

// ---- One step.

const loop = new GLib.MainLoop(null, false);
let failure;
let waiting = "";
let idleTimer = 0;
let expiry = 0;
let scheduled = false;
let undo = "open";
let opened = 0;

/** Says what it waits for, and goes on once that is over. */
function waitFor(reason) {
  if (expiry) { GLib.source_remove(expiry); expiry = 0; }
  if (waiting !== reason && action !== "look") print(JSON.stringify({ session, id, status: "waiting", reason }));
  waiting = reason;
  return false;
}
/** The same, but a step that has his window for it ends, and frees it meanwhile. */
function hold(reason) {
  waitFor(reason);
  if (action !== "ready" && action !== "look") return false;
  outcome = WAITS;
  return true;
}

const hasFile = app => inPage(app, node => isButton(node) && node.get_attributes().class?.includes("cds-attachment-corner")).length > 0;

/** Undoes what was pasted, piece by piece, while the box holds nothing but that, up to the draft that stood there. */
function withdraw(app) {
  const reason = dialogs(app);
  if (reason) return hold(reason);
  const editor = composer(app);
  if (!editor) return false;
  if (isEmpty(editor.entry) || lines(editor.entry).join("\n") === draft) return true;
  // Enter, deletion and edits are indistinguishable here. Reconcile the original audit offset instead of treating a
  // missing paste as undone.
  const now = lines(editor.entry).join("\n");
  if (!text.startsWith(now) || hasFile(app) || input()) { outcome = EDITED; return true; }
  if (undo === "open") {
    if (!state(editor.entry, A.StateType.FOCUSED) || find(app, n => n.get_role() === A.Role.MENU_ITEM && showing(n)).length)
      return hold("Waiting for the pasted draft to regain focus");
    opened = Date.now();
    contextMenu(editor.entry, false);
    undo = "menu";
  }
  if (undo === "menu") {
    const items = menuItem(app, "Undo");
    if (items.length !== 1) return false;
    if (!isHere(documentUri(editor.entry)) || (!own && idleMillis() <= Date.now() - opened)) { outcome = EDITED; return true; }
    click(items[0]);
    undo = now;
    later(400);
    return false;
  }
  if (undo !== now) { undo = "open"; later(50); }
  return false;
}

// A direct accessibility action is scoped to one already displayed document. Do not use
// ACTIVE as proof of foreground on Wayland, or infer keyboard ownership from seat idle time.
let inserted = false;
function phone(app) {
  if (isOver()) { outcome = pressedAny || inserted ? 0 : OVER; return true; }
  const page = app && only(find(app, node => node.get_role_name() === "document web" &&
    showing(node) && isHere(documentUri(node))));
  if (!page) return blocked("Waiting for this chat to be open in Desktop without switching windows");
  const dialog = dialogs(app);
  if (dialog) return blocked(dialog);
  if (act && act.kind !== "reply") {
    if (action !== "ready") return press(page);
    const node = nextPress(page);
    return (node && showing(node) && enabled(node)) || blocked("Waiting for the matching control in the open chat");
  }

  const reason = inTheWay(page);
  if (reason || (!act?.request && openRequests(logged()).length)) return blocked(reason || "Waiting for the open prompt");
  const editor = composer(page);
  if (!editor) return blocked("Waiting for this chat's reply box");
  const { entry, send } = editor;
  if (hasFile(page)) return blocked("This chat has a draft with a file");
  if (state(entry, A.StateType.FOCUSED)) return blocked("Waiting while the reply box has focus");
  // Never replace existing text, even when it looks like this reply or --now was requested.
  const value = () => entry.get_child_count() ? lines(entry).join("\n") : textOf(entry);
  if (!inserted) {
    if (value() || (send && enabled(send))) return blocked("This chat has a draft");
    const editable = entry.get_editable_text_iface();
    if (!editable) return blocked(act ? "Desktop has no background text entry for this answer" :
      "Waiting for a running turn; Desktop has no background text entry");
    if (action === "ready") return true;
    if (!isHere(documentUri(entry)) || value()) return blocked("The reply box changed");
    if (isOver()) { outcome = OVER; return true; }
    inserted = editable.insert_text(0, text, new TextEncoder().encode(text).length);
    if (!inserted) return blocked("Desktop did not accept background text entry");
    later(80);
    return false;
  }
  // An empty box could mean the person pressed Enter. Never put the text back or cut a concurrent edit.
  if (value() !== text || !send || !enabled(send)) return false;
  if (isOver() || !isHere(documentUri(send)) || !isHere(documentUri(entry)) || value() !== text) {
    outcome = PENDING;
    return true;
  }
  click(send);
  return true;
}

function blocked(reason) {
  if (action === "ready") return hold(reason);
  // Once an action might have landed, reconcile the original audit offset instead of retrying.
  outcome = inserted || pressedAny ? PENDING : WAITS;
  return true;
}

function check() {
  if (background) return phone(children(desktop).find(node => node.get_process_id() === Number(pid)));
  if (action === "gap" || action === "gap-after" || action === "gap-press" || action === "rest") {
    if (atOnce && action !== "rest") return true;
    const idle = idleMillis();
    if (action === "gap-after" && Number(since) > 0 && idle > Date.now() - Number(since)) return true;
    const needed = action === "gap-press" ? TYPING_GAP_MS : action === "rest" ? 2000 : 10000;
    if (idle >= needed) return true;
    later(100);
    return hold(action === "gap" || action === "gap-after" ? "Waiting for a pause in desktop activity" : "Desktop is in use");
  }
  const app = children(desktop).find(node => node.get_process_id() === Number(pid));
  if (!app) return false;
  if (action === "back") { back(app); return true; }
  if (action === "press") return press(app);
  if (action === "restored") {
    const editor = composer(app);
    return !!editor && state(editor.entry, A.StateType.FOCUSED);
  }
  if (action === "copy-reference") return copyReference(app);
  if (action === "verify-paste") {
    const editor = composer(app);
    if (!editor || isEmpty(editor.entry)) return false;
    if (hasFile(app)) outcome = PENDING;
    else if (draft === text && cardReference(editor.entry)) outcome = REFERENCE;
    else if (lines(editor.entry).join("\n") !== draft) outcome = PENDING;
    return true;
  }
  if (action === "withdraw") return withdraw(app);
  if (pasted) {
    const editor = composer(app);
    if (!editor) return false;
    if (cardReference(editor.entry)) { outcome = REFERENCE; return true; }
    if (holds(editor.entry, text)) {
      blurEntry(editor.entry);
      return true;
    }
    if (own && input()) { outcome = PENDING; return true; }
    if (input() && !holds(editor.entry, draft ?? "")) {
      blurEntry(editor.entry);
      outcome = EDITED;
      return true;
    }
    return false;
  }
  if (action === "before" || action === "look") {
    const remaining = threshold(app) - idleMillis();
    if (remaining > 0) {
      if (!idleTimer && action === "before") idleTimer = GLib.timeout_add(GLib.PRIORITY_DEFAULT, remaining, () => {
        idleTimer = 0;
        schedule();
        return GLib.SOURCE_REMOVE;
      });
      return hold("Desktop is in use");
    }
    const reason = dialogHolds(app);
    if (reason) return hold(reason);
    if (!children(app).some(frame => children(frame).length)) return false;
    const pages = [];
    (function collect(node) {
      if (node.get_role_name() === "document web" && documentUri(node)?.startsWith("app://localhost/") && showing(node)) pages.push(node);
      else children(node).forEach(collect);
    })(app);
    if (pages.length !== 1) return false;
    const page = pages[0], uri = documentUri(page);
    if (action === "look" && /^app:\/\/localhost\/cowork\/local_[a-f0-9-]{36}$/.test(uri)) {
      // This can be a different chat from the requested one. Keep its address, never its text.
      const boxes = children(page).flatMap(child => find(child, node => isComposer(node) && showing(node)));
      if (boxes.some(entry => !isEmpty(entry))) {
        // A pause to think isn't the end of a burst. Do not navigate away as typing resumes.
        if (idleMillis() < 2500) return hold("Desktop is in use");
        print(JSON.stringify({ editing: uri }));
      }
    }
    if (isHere(uri)) outcome = HERE;
    else if (!atOnce && halfAnswered(pages[0])) return hold("Desktop is asking a question");
    return true;
  }
  if (action === "ready" && isOver()) { outcome = OVER; return true; }
  if (action === "ready" && at.includes("?thread=")) openThread(app);
  const reason = inTheWay(app);
  if (reason && action === "ready") return hold(reason);
  if (reason || activity()) { outcome = INTERRUPTED; return true; }
  const editor = composer(app);
  if (editor && action === "ready" && (!isEmpty(editor.entry) || (editor.send && enabled(editor.send)))) {
    // A file can't be taken out and put back, and it would go with the words.
    if (hasFile(app)) return hold("This chat has a draft with a file");
    // Only a stale record for this wake supplies an expected draft. Never accept a suffix or a person's edits.
    if (!own && draft && lines(editor.entry).join("\n") === draft) { outcome = HERE; return true; }
    return hold("This chat has a draft");
  }
  return editor ? perform(app, editor) : false;
}

function schedule() {
  if (scheduled) return;
  scheduled = true;
  GLib.idle_add(GLib.PRIORITY_DEFAULT_IDLE, () => {
    scheduled = false;
    try { if (check()) loop.quit(); } catch (err) {
      // The page went on to another while it was read.
      if (/accessible\/\d+ does not exist/.test(err.message)) later(100);
      else { failure = err; loop.quit(); }
    }
    return GLib.SOURCE_REMOVE;
  });
}
function later(ms) {
  GLib.timeout_add(GLib.PRIORITY_DEFAULT, ms, () => { schedule(); return GLib.SOURCE_REMOVE; });
}
/** Gives it another while to show: something it did moved the page on. */
function extend() {
  if (expiry) GLib.source_remove(expiry);
  const lent = GLib.getenv("WAYLAND_DISPLAY") && ["paste-piece", "wake-resume"].includes(action);
  expiry = GLib.timeout_add(GLib.PRIORITY_DEFAULT, lent ? 1500 : 8000, () => {
    expiry = 0;
    if (["verify-paste", "copy-reference", "submit-reference"].includes(action)) outcome = PENDING;
    else if (background || action === "press") outcome = inserted || pressedAny ? PENDING : NOT_SHOWN;
    else if (own && (pasted || action === "submit")) outcome = PENDING;
    else if (lent) outcome = INTERRUPTED;
    else failure = Error(["submit", "paste-piece", "wake-resume"].includes(action) ? "Check the draft in Desktop; it did not match the requested text." :
      "No matching reply box. Open Claude (Splice) with --force-renderer-accessibility and try again.");
    loop.quit();
    return GLib.SOURCE_REMOVE;
  });
}

const events = A.EventListener.new(event => {
  if (!idleTimer && event.source.get_process_id() === Number(pid)) schedule();
});
const watched = ["object:children-changed", "object:state-changed", "object:text-changed"];
for (const event of watched) events.register(event);
extend();
schedule();
loop.run();
for (const event of watched) events.deregister(event);
if (failure) { printerr(failure.message); System.exit(1); }
System.exit(outcome);
