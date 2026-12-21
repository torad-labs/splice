package splice.hub.handshake

import splice.hub.replace.CheckpointOutcome
import splice.hub.replace.ReplacementCheckpointProposal

/** The persistence actions every holder recovery and replacement transition needs. */
internal class HolderPersistence(
    private val changed: () -> Unit,
    private val checkpoint: () -> Boolean,
    private val persistProposal: (ReplacementCheckpointProposal) -> CheckpointOutcome = {
        if (checkpoint.invoke()) CheckpointOutcome.COMMITTED else CheckpointOutcome.NOT_COMMITTED
    },
) {
    fun changed() {
        changed.invoke()
    }

    fun checkpoint(): Boolean = checkpoint.invoke()

    fun checkpointProposal(proposal: ReplacementCheckpointProposal): CheckpointOutcome =
        persistProposal.invoke(proposal)
}
