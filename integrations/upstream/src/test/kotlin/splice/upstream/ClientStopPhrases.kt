package splice.upstream

/** Claude Code 2.1.257's stop phrases: words that end a persistent client's wait when they reach it. */
internal val CLIENT_STOP_PHRASES = listOf(
    "service_spend_limit_reached",
    "exceeded_limit",
    "credits_required",
    "usage credits are required",
    "extra usage is required",
    "out_of_credits",
)
