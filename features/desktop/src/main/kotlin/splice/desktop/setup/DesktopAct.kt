package splice.desktop.setup

/** What one of the switch's acts ended in. */
public sealed class DesktopAct {
    /** Done: [said] is what changed, in words, and [default] which model a session starts on and why it is that one. */
    public data class Done(public val said: String, public val default: String? = null) : DesktopAct()

    /** Refused with nothing changed: [status], [reason] (which [why] says with that), and optional structured
     *  [code] and [remediation] for API callers. */
    public data class Refused(
        public val status: Int,
        public val reason: String,
        public val code: String? = null,
        public val remediation: String? = null,
    ) : DesktopAct() {
        public val why: String get() = "$reason; nothing was changed"
    }
}
