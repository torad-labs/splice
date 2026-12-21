// NEW: LAN share (docs/specs/lan-share.md). The heads this machine offers its other machines, as the share listener
// reads them at each request. app implements it over its running heads; the listener never sees ManagedHead.
package splice.core.server

/** One head this machine offers: every head that serves only on logins it holds itself. */
public interface SharedHead {
    /** Its topology key. */
    public val key: String

    /** The command the person runs it as here, which its address on the LAN names. */
    public val command: String

    /** Its port on this machine's loopback, where the listener relays a turn. */
    public val port: Int

    /** Whether its door takes a caller's own Claude login and refuses this machine's keys. A turn relayed to it then
     *  carries the node's word in place of the turn key, and the head's pool sends one of the logins it holds. */
    public val forwardsClientAuth: Boolean get() = false

    public fun running(): Boolean

    /** Only the launch data a remote client may see, filtered by the requested login and models. */
    public fun launch(auth: String? = null, models: String? = null): SharedLaunchRead

    /** Every model its launch offers, in that order, with the context window this head declares for each now; empty
     *  for a head that launches nothing. What a server's profile tells a laptop (server mode, F7). */
    public fun windows(): Map<String, Long>

    /** Its logins, by label: what a server's profile tells a laptop it serves. */
    public fun logins(): List<String>

    /** The most a turn's body may hold, as this head reads it itself. */
    public fun maxRequestBytes(): Int

    /** How long this head waits for a turn's body to arrive whole, as it reads it itself. */
    public fun requestReadTimeoutMs(): Long
}

/** What this machine offers, read at each request. */
public interface SharedHeads {
    /** This machine's name, as its other machines are told it. */
    public val machine: String

    public fun offered(): List<SharedHead>
}
