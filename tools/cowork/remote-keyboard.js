// Fallback keyboard lender for GNOME Wayland when ai.torad.KeyboardLender is not loaded.
// Uses org.gnome.Mutter.RemoteDesktop to switch focus to Claude Desktop (verifying ACTIVE via AT-SPI),
// holds until stdin receives "back" or closes, then returns focus to the previous window and stops the session.
// Releases every held key on error, EOF, SIGTERM, or SIGINT so modifiers never stay down.
import A from "gi://Atspi?version=2.0";
import GLib from "gi://GLib";
import GLibUnix from "gi://GLibUnix";
import Gio from "gi://Gio";
import GioUnix from "gi://GioUnix";
import System from "system";

const [mode, pidArg, fallbackArg] = ARGV;
const targetPid = Number(pidArg);
const claudePid = Number(fallbackArg);
const ALT_L = 0xffe9;
const TAB = 0xff09;
const MAX_HOPS = 12;

const bus = Gio.DBus.session;

function isScreenLocked() {
  try {
    const res = bus.call_sync(
      "org.gnome.ScreenSaver",
      "/org/gnome/ScreenSaver",
      "org.gnome.ScreenSaver",
      "GetActive",
      null,
      null,
      Gio.DBusCallFlags.NONE,
      2000,
      null,
    );
    return res.deepUnpack()[0] === true;
  } catch (err) {
    // Not the same as unlocked: a desktop without this service goes on, and says why nothing is known.
    printerr("Cannot tell whether the screen is locked: " + err.message);
    return false;
  }
}

function remoteDesktopAvailable() {
  try {
    bus.call_sync(
      "org.gnome.Mutter.RemoteDesktop",
      "/org/gnome/Mutter/RemoteDesktop",
      "org.freedesktop.DBus.Peer",
      "Ping",
      null,
      null,
      Gio.DBusCallFlags.NONE,
      2000,
      null,
    );
    return true;
  } catch {
    return false;
  }
}

A.init();
const desktop = A.get_desktop(0);

function children(node) {
  const out = [];
  const count = node.get_child_count();
  for (let i = 0; i < count; i++) {
    const child = node.get_child_at_index(i);
    if (child) out.push(child);
  }
  return out;
}

function activeWindowPid() {
  for (const app of children(desktop)) {
    try {
      const pid = app.get_process_id();
      if (pid <= 0) continue;
      if (children(app).some(n => n.get_role() === A.Role.FRAME && n.get_state_set().contains(A.StateType.ACTIVE))) {
        return pid;
      }
    } catch (err) {
      if (!(err instanceof GLib.Error)) throw err;
    }
  }
  return 0;
}

function isPidActive(pid) {
  for (const app of children(desktop)) {
    try {
      if (app.get_process_id() !== pid) continue;
      if (children(app).some(n => n.get_role() === A.Role.FRAME && n.get_state_set().contains(A.StateType.ACTIVE))) {
        return true;
      }
    } catch (err) {
      if (!(err instanceof GLib.Error)) throw err;
    }
  }
  return false;
}

function waitForActive(pid, timeoutMs) {
  const deadline = GLib.get_monotonic_time() + timeoutMs * 1000;
  while (GLib.get_monotonic_time() < deadline) {
    if (isPidActive(pid)) return true;
    GLib.usleep(15_000);
  }
  return isPidActive(pid);
}

if (mode === "active") {
  print(isScreenLocked() ? "locked" : String(activeWindowPid()));
  System.exit(0);
}

if (mode === "check") {
  if (isScreenLocked()) {
    print("locked");
  } else if (isPidActive(targetPid)) {
    print("active");
  } else if (remoteDesktopAvailable()) {
    print("elsewhere");
  } else {
    print("unavailable");
  }
  System.exit(0);
}

if (mode !== "lend" && mode !== "restore" && mode !== "guard-restore") {
  printerr("unknown mode: " + mode);
  System.exit(2);
}

if (isScreenLocked()) {
  print("locked");
  System.exit(0);
}

if (mode === "lend" && (targetPid <= 0 || isPidActive(targetPid))) {
  print("active");
  System.exit(0);
}

if (mode === "restore") {
  if (targetPid > 0 && isPidActive(targetPid)) {
    print("active");
    System.exit(0);
  }
  if (targetPid <= 0 && (!(claudePid > 0) || !isPidActive(claudePid))) {
    print("active");
    System.exit(0);
  }
}

if (mode === "guard-restore") {
  if (!(claudePid > 0)) {
    print("active");
    System.exit(0);
  }
  const watchMs = Number(ARGV[3]) || 4000;
  const deadline = GLib.get_monotonic_time() + watchMs * 1000;
  let raised = false;
  while (GLib.get_monotonic_time() < deadline) {
    if (isScreenLocked()) {
      print("locked");
      System.exit(0);
    }
    if (isPidActive(claudePid)) {
      raised = true;
      break;
    }
    GLib.usleep(15_000);
  }
  if (!raised) {
    print("active");
    System.exit(0);
  }
}

let sessPath = null;
const heldKeys = new Set();
let lent = false;
let returned = false;
let cleaned = false;
let activeWatchId = 0;
let activeWatchSub = 0;

function stopActiveWatch() {
  if (activeWatchSub) {
    bus.signal_unsubscribe(activeWatchSub);
    activeWatchSub = 0;
  }
  if (activeWatchId) {
    const id = activeWatchId;
    activeWatchId = 0;
    try {
      bus.call_sync(
        "org.gnome.Mutter.IdleMonitor",
        "/org/gnome/Mutter/IdleMonitor/Core",
        "org.gnome.Mutter.IdleMonitor",
        "RemoveWatch",
        new GLib.Variant("(u)", [id]),
        null,
        Gio.DBusCallFlags.NONE,
        1000,
        null,
      );
    } catch (err) {
      if (!(err instanceof GLib.Error)) throw err;
    }
  }
}

function startActiveWatch(onActive) {
  try {
    const [id] = bus.call_sync(
      "org.gnome.Mutter.IdleMonitor",
      "/org/gnome/Mutter/IdleMonitor/Core",
      "org.gnome.Mutter.IdleMonitor",
      "AddUserActiveWatch",
      null,
      null,
      Gio.DBusCallFlags.NONE,
      1000,
      null,
    ).deepUnpack();
    activeWatchId = id;
    activeWatchSub = bus.signal_subscribe(
      "org.gnome.Mutter.IdleMonitor",
      "org.gnome.Mutter.IdleMonitor",
      "WatchFired",
      "/org/gnome/Mutter/IdleMonitor/Core",
      null,
      Gio.DBusSignalFlags.NONE,
      (_conn, _sender, _path, _iface, _signal, params) => {
        if (params.deepUnpack()[0] === activeWatchId) onActive();
      },
    );
  } catch (err) {
    if (!(err instanceof GLib.Error)) throw err;
  }
}

function rdCall(path, iface, method, params = null) {
  return bus.call_sync(
    "org.gnome.Mutter.RemoteDesktop",
    path,
    iface,
    method,
    params,
    null,
    Gio.DBusCallFlags.NONE,
    5000,
    null,
  );
}

function keyDown(sym) {
  heldKeys.add(sym);
  rdCall(sessPath, "org.gnome.Mutter.RemoteDesktop.Session", "NotifyKeyboardKeysym", new GLib.Variant("(ub)", [sym, true]));
}

function keyUp(sym) {
  try {
    rdCall(sessPath, "org.gnome.Mutter.RemoteDesktop.Session", "NotifyKeyboardKeysym", new GLib.Variant("(ub)", [sym, false]));
  } finally {
    heldKeys.delete(sym);
  }
}

function releaseAllHeldKeys() {
  if (!sessPath) return;
  for (const sym of [...heldKeys]) {
    try {
      rdCall(sessPath, "org.gnome.Mutter.RemoteDesktop.Session", "NotifyKeyboardKeysym", new GLib.Variant("(ub)", [sym, false]));
    } catch (err) {
      if (!(err instanceof GLib.Error)) throw err;
    }
    heldKeys.delete(sym);
  }
}

function altTab(count) {
  keyDown(ALT_L);
  GLib.usleep(30_000);
  for (let i = 0; i < count; i++) {
    keyDown(TAB);
    GLib.usleep(20_000);
    keyUp(TAB);
    GLib.usleep(30_000);
  }
  keyUp(ALT_L);
}

function cleanup() {
  if (cleaned) return;
  cleaned = true;
  stopActiveWatch();
  releaseAllHeldKeys();
  if (sessPath && lent && !returned) {
    returned = true;
    try {
      if (!isScreenLocked()) {
        altTab(1);
        GLib.usleep(40_000);
      }
    } catch (err) {
      releaseAllHeldKeys();
      if (!(err instanceof GLib.Error)) throw err;
    }
  }
  if (sessPath) {
    const p = sessPath;
    sessPath = null;
    try {
      rdCall(p, "org.gnome.Mutter.RemoteDesktop.Session", "Stop");
    } catch (err) {
      if (!(err instanceof GLib.Error)) throw err;
    }
  }
}

const loop = new GLib.MainLoop(null, false);
GLibUnix.signal_add(GLib.PRIORITY_HIGH, 15, () => { cleanup(); loop.quit(); return GLib.SOURCE_REMOVE; });
GLibUnix.signal_add(GLib.PRIORITY_HIGH, 2, () => { cleanup(); loop.quit(); return GLib.SOURCE_REMOVE; });

try {
  [sessPath] = rdCall("/org/gnome/Mutter/RemoteDesktop", "org.gnome.Mutter.RemoteDesktop", "CreateSession").deepUnpack();
  rdCall(sessPath, "org.gnome.Mutter.RemoteDesktop.Session", "Start");

  if ((mode === "restore" || mode === "guard-restore") && targetPid <= 0) {
    altTab(1);
    GLib.usleep(40_000);
    cleanup();
    print("returned " + Date.now());
    System.exit(0);
  }

  let found = false;
  for (let hop = 1; hop <= MAX_HOPS; hop++) {
    if (isScreenLocked()) {
      cleanup();
      print("locked");
      System.exit(0);
    }
    altTab(hop);
    if (waitForActive(targetPid, 250)) {
      found = true;
      lent = mode === "lend";
      break;
    }
    // Restore the original focused window to MRU position 0 before trying the next hop.
    altTab(1);
    GLib.usleep(80_000);
  }

  if (!found) {
    cleanup();
    print("not_found");
    System.exit(1);
  }

  // Let Mutter's IdleMonitor settle past our own Alt+Tab key-up so callers only treat later input as the person's.
  GLib.usleep(20_000);
  if (mode === "restore" || mode === "guard-restore") {
    cleanup();
    print("returned " + Date.now());
    System.exit(0);
  }
  if (fallbackArg !== "held") {
    startActiveWatch(() => {
      cleanup();
      print("returned " + Date.now());
      loop.quit();
    });
  }
  print("lent " + Date.now());
  const stdin = new Gio.DataInputStream({ base_stream: new GioUnix.InputStream({ fd: 0, close_fd: false }) });
  stdin.read_line_async(GLib.PRIORITY_DEFAULT, null, (_src, res) => {
    try { stdin.read_line_finish_utf8(res); } catch (err) { if (!(err instanceof GLib.Error)) throw err; }
    cleanup();
    print("returned " + Date.now());
    loop.quit();
  });
  // Hard safety ceiling so focus is always returned even if the caller hangs.
  GLib.timeout_add(GLib.PRIORITY_DEFAULT, 3000, () => {
    cleanup();
    loop.quit();
    return GLib.SOURCE_REMOVE;
  });
  loop.run();
} catch (err) {
  cleanup();
  printerr(String(err));
  System.exit(1);
}
