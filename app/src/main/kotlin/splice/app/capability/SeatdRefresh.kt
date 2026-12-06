package splice.app.capability

import splice.app.seatd.SeatdAdvice
import splice.app.seatd.SeatdChoice
import splice.app.seatd.SeatdConsent
import splice.core.util.EnvReader
import splice.lifecycle.seatd.SeatdCompanion
import splice.lifecycle.seatd.SeatdInstaller

/**
 * Brings a seatd the person already took to this release's pin, without asking again: the one question they answered
 * ("Install seatd?") covers the same program under a newer release, or under a recut of the same version. An install
 * that is there but is not exactly the pin's archive is what `install.sh` and the new jar's aftercare meet after a
 * recut, because an updater never installs a release whose version it already has.
 *
 * Nothing is fetched unless the person opted in AND an install is there to refresh; a decline, no answer, or no install
 * is left to the offer. The installer checks the archive against the pin before it swaps anything, so a failed refresh
 * leaves the old install exactly as it was.
 */
internal class SeatdRefresh(private val env: EnvReader, private val seatd: SeatdCompanion) {
    /** Null when there is nothing to refresh; otherwise what the installer did, and a failure says what to run. */
    fun run(): SeatdInstaller.Result? {
        if (SeatdConsent(env).choice() != SeatdChoice.OPTED_IN) return null
        // current(), never installed(): a legacy or same-version-older directory still launches, so installed() says
        // yes to it, and only the archive's own identity says it is not the pin this release ships.
        if (seatd.current() || !seatd.hasInstallation()) return null
        return seatd.install(SeatdAdvice.SETUP)
    }
}
