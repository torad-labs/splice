// NEW: restart and upgrade ask only about parts the daemon has not already left out.
package splice.lifecycle.restart

import splice.core.topology.SwitchedOff

public object RestartParts {
    /** An unknown or retired setting had no effect, so leaving it out costs the person nothing. */
    public fun newlyOff(next: List<SwitchedOff>, alreadyOff: List<SwitchedOff>): List<SwitchedOff> {
        val previous = alreadyOff.filterNot { it.inert }.map { it.part }.toSet()
        return next.filterNot { it.inert || it.part in previous }
    }
}
