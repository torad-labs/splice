// NEW: what the daemon reads at boot before its lock, split out of Main: splice.toml with every finding beside the
// file's own (what a local runtime that is up refuses, a retired knob splice's environment or saved settings still
// set) and the modes this jar carries (modes/README.md), whose catalog is read once here and kept for the daemon's life.
package splice.app.daemon

import splice.app.control.engine.ControlRouteClaims
import splice.core.util.EnvReader
import splice.diagnostics.probe.LocalRowBootFindings
import splice.lifecycle.restart.RestartChecks
import splice.modeshost.ModeBoot
import splice.topology.BootSettings
import splice.topology.LocalRowFindings

internal class BootRead(private val env: EnvReader) {
    /** The one catalog of the modes this jar carries. */
    val modes: ModeBoot = ModeBoot(claimsFactory = ::ControlRouteClaims)

    /** What each local runtime that is up refuses of splice.toml's rows. */
    fun runtimes(): LocalRowFindings = LocalRowBootFindings(env)

    /** What boot reads beside the file: the retired knobs still set, and the modes' findings and names. */
    fun beside(): BootSettings = modes.beside(env)

    /** A restart or a cold launch must reject the same declaration before stopping any listener. */
    fun restartChecks(): RestartChecks = RestartChecks(beside(), runtimes())
}
