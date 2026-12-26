// Run by gjs, not in Electron. Act only on the matching accessible document, never by screen position.
const { Atspi: A, GLib, GioUnix } = imports.gi;
const [pid, session, action] = ARGV;
A.init();
const desktop = A.get_desktop(0);
const uri = "app://localhost/cowork/" + session;
const state = (node, flag) => node.get_state_set().contains(flag);
const documentUri = node => node.get_document_iface()?.get_document_attribute_value("URI");
function children(node) {
  const nodes = [];
  for (let i = 0; i < node.get_child_count(); i++) {
    const child = node.get_child_at_index(i);
    if (child) nodes.push(child);
  }
  return nodes;
}

function find(node, matches) {
  if (matches(node)) return [node];
  if (node.get_role_name() === "document web" && documentUri(node) !== uri) return [];
  return children(node).flatMap(child => find(child, matches));
}

function composer(app) {
  const entries = find(app, node => node.get_role_name() === "entry" &&
    node.get_attributes().class?.split(" ").includes("ProseMirror") &&
    state(node, A.StateType.SHOWING) && documentUri(node) === uri);
  if (entries.length !== 1) return null;
  const send = find(app, node => node.get_role_name() === "button" && node.get_name() === "Send message" &&
    state(node, A.StateType.SHOWING) && documentUri(node) === uri);
  return send.length === 1 ? { entry: entries[0], send: send[0] } : null;
}

function value(entry) {
  return children(entry).map(node => A.Text.prototype.get_text.call(node, 0, -1)).join("\n");
}

function click(node) {
  if (!state(node, A.StateType.ENABLED) || !node.do_action(0)) throw Error("Desktop did not accept the action");
}

function perform(app, editor, text) {
  const { entry, send } = editor;
  const current = value(entry);
  if (action === "submit") {
    if (current !== text || !state(send, A.StateType.ENABLED)) return false;
    if (documentUri(send) !== uri || value(entry) !== text) throw Error("The conversation or draft changed");
    click(send);
    return true;
  }
  if ((current !== "\n" && current !== "") || state(send, A.StateType.ENABLED)) {
    throw Error("This chat has a draft. Finish or save it first; nothing was sent.");
  }
  if (action === "ready") return true;
  if (action === "menu") {
    if (!entry.grab_focus()) throw Error("Could not focus the reply box");
    const menu = Array.from({length: entry.get_n_actions()}, (_, i) => i)
      .find(i => entry.get_action_name(i) === "showContextMenu");
    if (menu === undefined || !entry.do_action(menu)) throw Error("Could not open the reply menu");
    return true;
  }
  if (action !== "paste") throw Error("Unknown action");
  const choices = find(app, node => node.get_role_name() === "menu item" && /^Paste( |$)/.test(node.get_name()));
  if (choices.length !== 1) return false;
  click(choices[0]);
  return true;
}

function main() {
  let text = "";
  if (action === "submit") {
    const input = new GioUnix.InputStream({fd: 0});
    const decoder = new TextDecoder();
    const chunks = [];
    for (let part = input.read_bytes(65536, null); part.get_size(); part = input.read_bytes(65536, null)) {
      chunks.push(part.get_data());
    }
    const data = new Uint8Array(chunks.reduce((size, chunk) => size + chunk.length, 0));
    let offset = 0;
    for (const chunk of chunks) { data.set(chunk, offset); offset += chunk.length; }
    text = decoder.decode(data);
  }
  const loop = new GLib.MainLoop(null, false);
  let failure;
  function check() {
    const app = children(desktop).find(node => node.get_process_id() === Number(pid));
    const editor = app && composer(app);
    if (!editor || !perform(app, editor, text)) return false;
    loop.quit();
    return true;
  }
  let scheduled = false;
  const events = A.EventListener.new(() => {
    if (scheduled) return;
    scheduled = true;
    GLib.idle_add(GLib.PRIORITY_DEFAULT_IDLE, () => {
      scheduled = false;
      try { check(); } catch (err) { failure = err; loop.quit(); }
      return GLib.SOURCE_REMOVE;
    });
  });
  const watched = ["object:children-changed", "object:state-changed", "object:text-changed"];
  for (const event of watched) events.register(event);
  GLib.timeout_add(GLib.PRIORITY_DEFAULT, 8000, () => {
    failure = Error(action === "submit" ? "Check the draft in Desktop; it did not match the requested text." :
      "No matching reply box. Open Claude (Splice) with --force-renderer-accessibility and try again.");
    loop.quit();
    return GLib.SOURCE_REMOVE;
  });
  try { if (!check()) loop.run(); } finally {
    for (const event of watched) events.deregister(event);
  }
  if (failure) throw failure;
}
try { main(); } catch (err) { printerr(err.message); imports.system.exit(1); }
