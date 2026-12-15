package splice.app.gym.supervisor

import splice.lifecycle.gym.GymChildExit

internal data class GymSupervisorResult(
    val abortReason: String?,
    val childExit: GymChildExit? = null,
    val completedEpisodes: Set<String> = emptySet(),
    val unsupportedEpisodes: Set<String> = emptySet(),
    val incompleteEpisodes: Map<String, String> = emptyMap(),
    val revokedEpisodes: Set<String> = emptySet(),
) {
    val aborted: Boolean get() = abortReason != null
    val exitCode: Int
        get() {
            val clean = !aborted && childExit == GymChildExit.Exited(0)
            val covered = incompleteEpisodes.isEmpty() && revokedEpisodes.isEmpty()
            return if (clean && covered) 0 else 1
        }
}
