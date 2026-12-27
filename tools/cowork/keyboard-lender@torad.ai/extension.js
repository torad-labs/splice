import Clutter from "gi://Clutter";
import Gio from "gi://Gio";
import GLib from "gi://GLib";

const NAME = "ai.torad.KeyboardLender";
const IFACE = `<node><interface name="${NAME}">
  <method name="Elsewhere"><arg type="u" direction="in" name="pid"/><arg type="b" direction="out" name="elsewhere"/></method>
  <method name="Lend"><arg type="u" direction="in" name="pid"/><arg type="b" direction="out" name="lent"/></method>
  <method name="Back"><arg type="u" direction="in" name="pid"/><arg type="b" direction="out" name="stood"/></method>
</interface></node>`;

const has = pid => global.display.focus_window?.get_pid() === pid;
const claude = pid => global.get_window_actors().map(actor => actor.meta_window)
  .find(window => window.get_pid() === pid && window.get_wm_class()?.toLowerCase().includes("claude"));

/**
 * Lends Claude Desktop the keyboard for as long as a paste takes, since its Paste does nothing without it. Its window
 * isn't raised or moved. The window that had the keyboard gets it back after that, or at the person's first key, before
 * that key goes anywhere.
 */
export default class KeyboardLender {
  enable() {
    this.object = Gio.DBusExportedObject.wrapJSObject(IFACE, this);
    this.object.export(Gio.DBus.session, "/ai/torad/KeyboardLender");
    this.name = Gio.bus_own_name_on_connection(Gio.DBus.session, NAME, Gio.BusNameOwnerFlags.NONE, null, null);
  }

  disable() {
    this.giveBack();
    Gio.bus_unown_name(this.name);
    this.object.unexport();
  }

  /** Whether Claude Desktop is open and another window has the keyboard. */
  Elsewhere(pid) {
    return Boolean(claude(pid)) && !has(pid);
  }

  Lend(pid) {
    this.giveBack();
    const window = claude(pid), had = global.display.focus_window;
    if (!window) return false;
    window.focus(global.get_current_time());
    this.lent = { pid, had };
    this.watchKeys();
    // Never longer than this, whatever became of the one that asked.
    this.timer = GLib.timeout_add(GLib.PRIORITY_DEFAULT, 3000, () => { this.timer = 0; this.giveBack(); return GLib.SOURCE_REMOVE; });
    return true;
  }

  Back() {
    return this.giveBack();
  }

  /** A move of the mouse ends nothing. */
  watchKeys() {
    this.watch = global.backend.get_core_idle_monitor().add_user_active_watch(() => {
      const type = Clutter.get_current_event()?.type();
      if (type === undefined || type === Clutter.EventType.KEY_PRESS) this.giveBack();
      else this.watchKeys();
    });
  }

  /** Whether there was still something to give back. */
  giveBack() {
    if (!this.lent) return false;
    const { pid, had } = this.lent;
    this.lent = undefined;
    if (this.timer) GLib.source_remove(this.timer);
    this.timer = 0;
    global.backend.get_core_idle_monitor().remove_watch(this.watch);
    // Where the person went elsewhere meanwhile, that stays. An open menu of Claude's is a window of its own.
    if (had?.get_compositor_private() && has(pid)) had.focus(global.get_current_time());
    return true;
  }
}
