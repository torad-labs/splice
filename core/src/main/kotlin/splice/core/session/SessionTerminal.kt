// NEW: Oct 10, 2026 — the ONE contract for a session's terminal, so the console can start a session, send a
// message, answer a permission, stop a turn, end it, and tell the person how to open it (TMUX.md).
//
// WHY A CONTRACT AND NOT tmux CALLS. Splice should not depend on another product, however
// universal. tmux is the FIRST IMPLEMENTATION, not the design. Everything above this file speaks these six
// acts and never a tmux word, so when a dedicated session host carries all six the tmux implementation is one
// module deleted, with nothing else to change. A `tmux` string anywhere outside that module is the defect
// this file exists to prevent.
//
// WHY THESE FIVE ACTS. They are the table in TMUX.md, each written as what the PERSON does, never as how a
// terminal does it: [open] a session, [send] them a message, [press] the key that answers what is on the
// screen, [screen] to read the choices this Claude Code version is actually showing, and [close] it. Reading the screen is an act of its own because
// the choices belong to the client's version, never to a list splice keeps.
//
// A RELAUNCH STAYS WHERE IT RAN (Oct 26, 2026). A relaunch brought each session back in a new terminal, which its
// starter and the person could not find. Now its pane is held ([hold]) before its client leaves, the session is
// started again in that same pane ([restart]), and the pane is given back its own end ([release]).
//
// SPLICE DRIVES ONLY WHAT IT OPENED. A [SessionPane] is handed out by [open] or by registering a pane
// splice launched, and every other act takes one. There is no act that takes a name, so a pane splice does
// not know cannot be typed into — the rule is kept by the shape, not by a check somebody has to remember.
package splice.core.session

/** One session's live terminal, as splice knows it. Opaque on purpose: what is inside is the implementation's
 *  business, and a caller that could read it would start depending on which implementation is running. */
public data class SessionPane(val id: String)

/** What the person's terminal can be asked to do, for a session splice opened. One implementation at a time
 *  (tmux today, a dedicated session host next); no caller names which. */
public interface SessionTerminal {
    /** Start [command] in a new terminal for this session, in [directory], and answer its pane. With [beside], it
     *  opens where that pane lives (its server and so its environment), as a session that goes on after its own
     *  terminal closed belongs with the terminals it ran among; without, where the person opens terminals. */
    public fun open(
        sessionId: String,
        command: List<String>,
        directory: String,
        beside: SessionPane? = null,
    ): SessionPane

    /** Give the session [text] as the person would: whole, line breaks intact, then submit it. The client
     *  takes it at once when idle and queues it mid-turn, which is its behaviour and not splice's to change. */
    public fun send(pane: SessionPane, text: String)

    /** Press one [key] — the answer to a permission, or the stop that ends a turn. Named keys only, so a
     *  caller never spells a terminal's escape sequence. */
    public fun press(pane: SessionPane, key: SessionKey)

    /** What the session is showing right now, so a caller reads the choices this client version offers
     *  instead of a list splice would have to keep in step with it. A screen that cannot be read throws: it is
     *  never answered as an empty one, which a caller would take for an empty prompt. */
    public fun screen(pane: SessionPane): String

    /** End the session: let the client exit on its own, and close the terminal if it does not. */
    public fun close(pane: SessionPane)

    /** Whether [pane] is still live. A pane the person closed is gone, and acting on it is a no-op. A pane [open]
     *  answered is live only while the process it started there is still the pane's own: a terminal that has
     *  since come to carry its name (a restarted server numbering its panes again) is not that pane. */
    public fun isOpen(pane: SessionPane): Boolean

    /** Whether [pane] carries the process [open] started in it, so [isOpen] can tell it from a stranger that came to
     *  hold its number. A pane that carries none (one [recorded] answered, or one remembered by an earlier build) is
     *  never trusted on its number alone: the caller checks it with [hosts] against the session's own process. */
    public fun owned(pane: SessionPane): Boolean

    /** The pane a session's own launch recorded ([LaunchTerminal][splice.storage.process.LaunchTerminal]: the pane it
     *  ran in and the server holding it), as this terminal's pane, or null when it names none this terminal has. */
    public fun recorded(pane: String, server: String): SessionPane?

    /** Whether the client in front of [pane] right now is process [pid]: the pane still holds it and nothing else
     *  has taken the foreground. A pane whose session exited, or was put in the background, holds another client,
     *  and nothing is typed into it on that session's behalf. */
    public fun hosts(pane: SessionPane, pid: Long): Boolean

    /** Keep [pane] in its place once the program in it ends, so a session relaunched there comes back in the same
     *  terminal, window and pane its starter and the person find it by (Oct 26, 2026). True when it now stays; false
     *  when there is no such pane, and then nothing changed. [release] gives it back what it did before. */
    public fun hold(pane: SessionPane): Boolean

    /** Start [command] in [pane], in [directory], in place of the program that ended there, and answer the pane as
     *  it is now, carrying the process [command] became. Null while a program still runs there, such as the shell a
     *  session was started from: nothing is ended to make room. Throws when the pane is gone or the terminal refused. */
    public fun restart(pane: SessionPane, command: List<String>, directory: String): SessionPane?

    /** Give [pane] back the end it had before [hold]: one [hold] changed closes with its program again, and one it
     *  did not change is left as it is. */
    public fun release(pane: SessionPane)
}

/** The keys the console sends, named for what they DO. A terminal's actual bytes are the implementation's. */
public enum class SessionKey {
    /** Stop the turn that is running. */
    STOP,

    /** Accept what is highlighted. */
    ACCEPT,

    /** Move the highlight down a choice, and [PREVIOUS] up one. */
    NEXT,
    PREVIOUS,

    /** Answer a numbered choice, 1 to 9, as the screen lists them. */
    CHOICE_1,
    CHOICE_2,
    CHOICE_3,
    CHOICE_4,
    CHOICE_5,
    CHOICE_6,
    CHOICE_7,
    CHOICE_8,
    CHOICE_9,

    /** Empty what the prompt holds, on the person's say-so: never as part of sending a message. */
    CLEAR,

    /** Interrupt the program in front of a shell: a move that did not come back is stopped where it was typed. */
    INTERRUPT,
}

/** Where splice remembers which pane belongs to which session, so the console can find a session's terminal
 *  after a restart, and so a session launched outside splice stays readable but undriveable (TMUX.md's first
 *  known limit) until it is resumed through a splice command. */
public interface SessionPanes {
    /** The pane splice opened or registered for [sessionId], or null when it knows none. */
    public fun paneFor(sessionId: String): SessionPane?

    /** Remember that [pane] carries [sessionId]. Called by the launch that started it. */
    public fun remember(sessionId: String, pane: SessionPane)

    /** Forget [sessionId]'s pane, once its session has ended. */
    public fun forget(sessionId: String)
}
