// NEW: modes' door launch association adapter (modes/README.md, "Launch claims"): asks modes on for a launch, in
// catalog order, threading the proof token each returns. A throwing mode leaves the proof unchanged.
package splice.modeshost

import splice.core.util.LogSink
import splice.launch.LaunchNotice
import splice.modes.api.ModeLaunchClaims
import splice.modes.api.ModeLaunchInfo
import splice.modes.api.ModeLaunchRequest

public class ModeLaunchClaimer(private val modesNow: ModesNow, private val log: LogSink = LogSink {}) {
    public fun claim(launch: LaunchNotice, existing: String?, alive: Boolean): String? {
        val modes = modesNow.held() ?: return existing
        val off = launch.settings.modsOff
        var proof = existing
        val claimants = modes.catalog.modes.mapNotNull { mode ->
            val claimant = mode.handler as? ModeLaunchClaims ?: return@mapNotNull null
            if (!modes.everyHead(mode, null).on) return@mapNotNull null
            mode to claimant
        }
        for ((mode, claimant) in claimants) {
            val request = ModeLaunchRequest(
                launch = ModeLaunchInfo(launch.owner, launch.pid, alive, off.all, off.names),
                cwd = launch.cwd,
                existingProof = proof,
                store = modes.store(mode.name),
            )
            when (val run = ModeFailure.run(mode.name) { claimant.claimLaunch(request) }) {
                is ModeRun.Done -> run.value?.let { proof = it }
                is ModeRun.Threw -> log("[modes] ${run.said}\n")
            }
        }
        return proof
    }
}
