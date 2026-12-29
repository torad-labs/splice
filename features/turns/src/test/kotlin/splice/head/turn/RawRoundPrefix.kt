package splice.head.turn

import splice.core.turn.TurnOutcome
import splice.core.turn.Usage

/** Two completed raw rounds of one turn, in order: input and cache stand at the second's 200 and 20, output adds up
 *  to 8. */
internal fun recordTwoRawRounds(drive: TurnDrive) {
    val first = Usage(inputTokens = 100, outputTokens = 3, cachedTokens = 10, reasoningTokens = 1)
    val second = Usage(inputTokens = 200, outputTokens = 5, cachedTokens = 20, reasoningTokens = 2)
    for (usage in listOf(first, second)) {
        drive.recordRawRound(TurnOutcome.Success(hasToolUse = false, incomplete = false, usage = usage))
    }
}
