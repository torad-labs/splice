// NEW: failure-handling slice 2 (2026-10-26). The sentences for the leaves splice decides itself, and for why it
// refused a request before any provider saw it (final-design.md section 10, one example line per kind). How a line
// says a time, a size or a count is Spoken's; a provider's leaves are ProviderSentences', the path's PathSentences'.
//
// detekt holds a function under ten branches, so grouped leaves use small exhaustive whens: each words its own
// leaves and delegates the others. Every when names all leaves without an else, so a new leaf needs explicit coverage
// in every dispatch.
package splice.core.failure

/** why: the caller has to remove each of them, and past this many a list is no longer one a person works through. */
private const val MAX_REFUSED_FIELDS = 64

/** The leaves splice decides itself. */
internal class SpliceSentences(private val spoken: Spoken) {
    private val declines = DeclineSentences(spoken)
    private val holds = HoldSentences(spoken)

    fun said(cause: FailureCause.Splice, facts: LineFacts): Said = when (cause) {
        is FailureCause.Splice.NoLogin -> noLogin(cause, facts)
        is FailureCause.Splice.AtCapacity -> Said(
            "${facts.head} is already running ${spoken.count(cause.limit.toLong(), "turn")}, its limit",
            next = Next.Resend("Send the message again in a moment."),
        )
        is FailureCause.Splice.Declined -> declines.said(cause.why, facts)
        is FailureCause.Splice.TurnBudgetSpent -> budgetSpent(cause, facts.head)
        is FailureCause.Splice.HoldOutlasted -> holds.outlasted(cause, facts)
        is FailureCause.Splice.Stopped, is FailureCause.Splice.Protocol, is FailureCause.Splice.Internal,
        FailureCause.Splice.CompactionUnfinished,
        -> stopped(cause, facts)
    }

    /** A head with nothing to sign its turns with: a provider whose key a command supplies says why it has none
     *  (custom-provider, cp-credential), any other was never signed in. */
    private fun noLogin(cause: FailureCause.Splice.NoLogin, facts: LineFacts): Said {
        val command = cause.loginCommand ?: facts.loginCommand
        return cause.why?.let { why -> CommandKeySentences.noKey(why, command, facts) }
            ?: neverSignedIn(command, facts.head)
    }

    /** A head that was never signed in names the command that signs it in, where the head has one. */
    private fun neverSignedIn(command: String?, head: String): Said = Said(
        "$head has no login yet",
        next = Next.Then(
            command?.takeIf(String::isNotBlank)?.let { "Run $it, then send the message again." }
                ?: "Sign $head in, then send the message again.",
        ),
    )

    private fun budgetSpent(cause: FailureCause.Splice.TurnBudgetSpent, head: String): Said = Said(
        if (cause.beforeFirstAttempt) {
            "$head could not start this turn within ${spoken.span(cause.budgetMs)}"
        } else if (cause.atWall) {
            "$head reached this session's time limit"
        } else {
            "$head made no progress for ${spoken.span(cause.budgetMs)}"
        },
        next = Next.Resend(SEND_AGAIN),
    )

    /** Turns splice stopped, or that stopped inside splice. */
    private fun stopped(cause: FailureCause.Splice, facts: LineFacts): Said = when (cause) {
        is FailureCause.Splice.Stopped -> stoppedBy(cause.by, facts.head)
        is FailureCause.Splice.Protocol -> cause.storage?.let { CodeModeStorageSentences.said(it, facts.head) }
            ?: protocol(cause.fault, facts.head)
        is FailureCause.Splice.Internal ->
            Said("This turn failed because of a fault in splice", next = Next.Resend(SEND_AGAIN))
        FailureCause.Splice.CompactionUnfinished -> Said(
            // A held non-stream turn's re-send waits on an answer too (2026-11-09), and it was no summary.
            "The ${if (facts.request.compaction) "summary" else "answer"} this request was waiting on " +
                "did not finish on ${facts.head}",
            next = Next.Resend(SEND_AGAIN),
        )
        is FailureCause.Splice.NoLogin, is FailureCause.Splice.AtCapacity, is FailureCause.Splice.Declined,
        is FailureCause.Splice.TurnBudgetSpent, is FailureCause.Splice.HoldOutlasted,
        -> said(cause, facts)
    }

    private fun stoppedBy(by: StoppedBy, head: String): Said = when (by) {
        StoppedBy.RESTART -> Said("splice restarted during this turn", next = Next.Resend(SEND_AGAIN))
        StoppedBy.CONSOLE -> Said("This turn was stopped from the splice console")
        StoppedBy.HEAD_STOPPING -> Said("$head is shutting down", next = Next.Resend(SEND_AGAIN))
        StoppedBy.TOOL_HANDOVER -> toolInterrupted("The handover deadline expired before this turn finished")
        StoppedBy.TOOL_STOP -> toolInterrupted("$head stopped before this turn finished")
        StoppedBy.TOOL_UNANSWERED -> toolInterrupted("The model returned no answer after a tool call")
    }

    private fun toolInterrupted(what: String): Said =
        Said(what, next = Next.Then("A tool may have made changes, so check its status before repeating the call."))

    private fun protocol(fault: ProtocolFault, head: String): Said = when (fault) {
        ProtocolFault.CODE_MODE_START -> Said("$head's code-mode runtime did not start", next = Next.Resend(SEND_AGAIN))
        ProtocolFault.CODE_MODE_STATE -> Said("$head's code-mode run lost its state, so this turn stopped")
        ProtocolFault.DIALECT_UNSUPPORTED -> Said("$head sent something splice cannot translate, so this turn stopped")
    }
}

/** Why splice refused a request before any provider saw it. */
internal class DeclineSentences(private val spoken: Spoken) {
    fun said(why: Decline, facts: LineFacts): Said {
        val head = facts.head
        return when (why) {
            is Decline.Budget -> Said(
                "$head reached its daily budget of ${why.limit}, which resets ${spoken.at(why.resetsAt)}",
                next = Next.Then(SEND_AFTER),
            )
            is Decline.Preflight -> preflight(why, head)
            is Decline.UnknownModel -> Said("$head does not serve ${spoken.model(why.model)}")
            is Decline.ModelUnavailable -> Said(
                "No eligible upstream is available for ${spoken.model(why.model)} right now",
                next = Next.Resend(SEND_AGAIN),
            )
            is Decline.Untranslatable -> Said(untranslatable(why.what, head))
            Decline.HeapBusy, Decline.ReadTimeout, is Decline.UpstreamsFull ->
                Said(busy(why), next = Next.Resend(SEND_AGAIN))
            is Decline.BadBody, is Decline.TooLarge, is Decline.Unfit, Decline.ForeignHost, Decline.BadLocalKey,
            is Decline.SpliceKeyAsLogin, Decline.LivenessProbe, Decline.NoSharedLogin, Decline.NotLaunched,
            -> local(why, facts)
            is Decline.CapabilityRefused, is Decline.CapabilityFailed, is Decline.ModeRefused,
            is Decline.ToolPolicyDisallowed, is Decline.UnknownFields,
            -> refused(why, facts)
        }
    }

    /** The refusals splice makes when it cannot take the request right now; the client sends it again. A provider
     *  whose servers each hold all server mode lets them (#791) names them and the cap. */
    private fun busy(why: Decline): String = if (why is Decline.UpstreamsFull) {
        "Every upstream of ${why.provider} already holds ${spoken.count(why.each.toLong(), "turn")}, the most " +
            "each takes at once (inflight_per_upstream = ${why.each})"
    } else if (why == Decline.HeapBusy) {
        "splice is short of memory right now"
    } else {
        "This request took too long to reach splice"
    }

    /** A capability refused the turn or failed closed (docs/specs/harness.md, decision 6), or a mode's hook refused
     *  it (modes/README.md, "Hooks"): its name, and why. */
    private fun refused(why: Decline, facts: LineFacts): Said = when (why) {
        // The sentence ends with its own full stop, so a reason the worker ended with one does not get two.
        is Decline.ToolPolicyDisallowed -> Said(why.detail.removeSuffix("."))
        is Decline.CapabilityRefused ->
            Said("${why.name} refused this turn: ${why.reason.trimEnd().removeSuffix(".")}")
        is Decline.CapabilityFailed ->
            Said("${why.name} could not finish its work (${why.why}), so the turn was not sent")
        is Decline.UnknownFields -> unknownFields(why, facts)
        is Decline.ModeRefused ->
            Said("mode ${why.name} refused this turn: ${why.reason.trimEnd().removeSuffix(".")}")
        is Decline.TooLarge, is Decline.Budget, is Decline.Preflight, is Decline.UnknownModel,
        is Decline.ModelUnavailable,
        is Decline.Untranslatable, Decline.HeapBusy, is Decline.UpstreamsFull, Decline.ReadTimeout, is Decline.BadBody,
        is Decline.Unfit,
        Decline.ForeignHost, Decline.BadLocalKey, is Decline.SpliceKeyAsLogin, Decline.LivenessProbe,
        Decline.NoSharedLogin, Decline.NotLaunched,
        -> said(why, facts)
    }

    /** Said whole: the caller needs every field's name to remove them, and the one place that turns the setting on. A
     *  route's own table beats the shared value, and the console's value beats [defaults], so the other places would
     *  change nothing. */
    private fun unknownFields(why: Decline.UnknownFields, facts: LineFacts): Said {
        val turnOn = if (why.table == null) {
            "turn on \"Leave out unknown request fields\" in the console's Settings, or send " +
                "{\"leaveOutUnknownFields\":\"true\"} to PATCH /api/config."
        } else {
            "set leaveOutUnknownFields to \"true\" under [${why.table}] in splice.toml, then run `splice restart`."
        }
        val names = spoken.fields(why.fields, MAX_REFUSED_FIELDS)
        val one = why.fields.size == 1
        val named = if (one) "field $names or its value" else "fields $names or their values"
        val them = if (one) "it" else "them"
        return Said(
            "${facts.head} refused this turn: splice does not know the request $named, " +
                "and leaveOutUnknownFields is off",
            next = Next.Then("To send such turns without $them, $turnOn"),
            whole = true,
        )
    }

    /** The head's door: a splice key that is not this head's, or a session that proved nothing on a head holding logins
     *  (PR #247 review, Oct 29), which sent no splice key at all and must not be told its key is bad. */
    private fun door(why: Decline, head: String): Said = if (why == Decline.ForeignHost) {
        Said("splice answers only requests addressed to this machine")
    } else if (why == Decline.NotLaunched) {
        Said(
            "$head serves the logins it holds only to sessions splice started, and this session was started " +
                "another way",
            next = Next.Then("Start this session again with the head's own command, such as `$head --resume`."),
        )
    } else {
        Said("This session's splice key is not valid", next = Next.Then("Start the session again from splice."))
    }

    /** Refusals about the request itself, its arrival and its caller. */
    private fun local(why: Decline, facts: LineFacts): Said = when (why) {
        is Decline.BadBody -> Said(arrived(why))
        is Decline.TooLarge -> tooLarge(why)
        is Decline.Unfit -> Said("This request needs more memory than splice can give one request")
        Decline.ForeignHost, Decline.BadLocalKey, Decline.NotLaunched -> door(why, facts.head)
        is Decline.SpliceKeyAsLogin -> ownKey(why, facts)
        Decline.LivenessProbe -> Said("This request was a liveness probe, so no turn was started")
        Decline.NoSharedLogin -> Said(
            "${facts.head} on this machine has no free login for a turn shared from another machine, " +
                "so the turn was not sent",
        )
        is Decline.Budget, is Decline.Preflight, is Decline.UnknownModel, is Decline.ModelUnavailable,
        is Decline.Untranslatable, Decline.HeapBusy, is Decline.UpstreamsFull, Decline.ReadTimeout,
        is Decline.CapabilityRefused, is Decline.CapabilityFailed, is Decline.ModeRefused,
        is Decline.ToolPolicyDisallowed, is Decline.UnknownFields,
        -> said(why, facts)
    }

    /** Incomplete only where fewer bytes arrived than the request declared: a body that arrived whole did not parse. */
    private fun arrived(why: Decline.BadBody): String {
        val declared = why.declaredBytes
        return if (declared != null && why.readBytes < declared) {
            "This request reached splice incomplete"
        } else {
            "splice could not parse this request"
        }
    }

    /** Splice's key in the login's place: the variables that put it there are what the person unsets. */
    private fun ownKey(why: Decline.SpliceKeyAsLogin, facts: LineFacts): Said = Said(
        "This session sent splice's own key where your ${facts.providerName ?: "own"} login belongs",
        next = Next.Then(
            if (why.variables.isEmpty()) {
                "Start the session again from a shell that does not set it."
            } else {
                "Unset ${spoken.list(why.variables)} in the shell that launched it, then start the session again."
            },
        ),
    )

    /** Both sizes where the request's own is known and over the limit; the limit alone otherwise. */
    private fun tooLarge(why: Decline.TooLarge): Said {
        val limit = spoken.bytes(why.limit)
        val size = why.bytes?.takeIf { it > why.limit }?.let(spoken::bytes)?.takeIf { it != limit }
        return Said(
            size?.let { "This request is $it, more than the $limit splice accepts" }
                ?: "This request is larger than the $limit splice accepts",
        )
    }

    private fun preflight(why: Decline.Preflight, head: String): Said {
        val window = spoken.tokens(why.windowTokens)
        return why.compactionFit?.refusal("The model on $head holds $window tokens.") ?: Said(
            when (why.kind) {
                PreflightKind.COMPACTABLE -> "This prompt is too long for $head"
                PreflightKind.COMPACT_OVERFLOW -> "This conversation is too long for $head to summarize"
                PreflightKind.FIRST_EXCHANGE -> "This first message is too long for $head"
            },
            next = Next.Then("Its model holds $window tokens."),
        )
    }

    /** Output contracts and timeline semantics, with all other features delegated explicitly. */
    private fun untranslatable(what: RequestFeature, head: String): String = when (what) {
        RequestFeature.OUTPUT_FORMAT ->
            "$head cannot carry the output format this request asks for, so the turn was not sent"
        RequestFeature.STRUCTURED_OUTPUT ->
            "$head cannot carry the structured output this request asks for, so the turn was not sent"
        RequestFeature.DOCUMENT_CITATIONS ->
            "$head cannot translate the requested document citations, so the turn was not sent"
        RequestFeature.TOOL_CHOICE ->
            "$head cannot guarantee the tool choice this request asks for, so the turn was not sent"
        RequestFeature.DYNAMIC_TOOL_REMOVAL ->
            "$head cannot enforce a mid-conversation tool removal for this request, so the turn was not sent"
        RequestFeature.TOP_K, RequestFeature.STOP_SEQUENCES,
        RequestFeature.SERVICE_TIER, RequestFeature.SPEED,
        RequestFeature.CONTAINER, RequestFeature.WORKSPACE_ID,
        RequestFeature.INFERENCE_GEO, RequestFeature.USER_PROFILE_ID,
        RequestFeature.CACHE_ONLY_WARMUP, RequestFeature.TOOL_STRICTNESS,
        RequestFeature.TOOL_ALLOWED_CALLERS, RequestFeature.TOOL_TYPE,
        RequestFeature.TOOL_INPUT_EXAMPLES, RequestFeature.TOOL_EAGER_INPUT_STREAMING,
        -> untranslatableControls(what, head)
    }

    /** Sampling and request-policy controls retain their own existing sentences. */
    private fun untranslatableControls(what: RequestFeature, head: String): String = when (what) {
        RequestFeature.TOP_K ->
            "$head cannot carry top_k sampling for this request, so the turn was not sent"
        RequestFeature.STOP_SEQUENCES ->
            "$head cannot carry the stop sequences this request asks for, so the turn was not sent"
        RequestFeature.SERVICE_TIER ->
            "$head cannot carry the service tier this request asks for, so the turn was not sent"
        RequestFeature.SPEED ->
            "$head cannot carry the speed setting this request asks for, so the turn was not sent"
        RequestFeature.CACHE_ONLY_WARMUP ->
            "$head cannot carry a cache-only warmup request, so the turn was not sent"
        RequestFeature.OUTPUT_FORMAT, RequestFeature.STRUCTURED_OUTPUT,
        RequestFeature.DOCUMENT_CITATIONS, RequestFeature.TOOL_CHOICE,
        RequestFeature.CONTAINER, RequestFeature.WORKSPACE_ID,
        RequestFeature.INFERENCE_GEO, RequestFeature.USER_PROFILE_ID,
        RequestFeature.TOOL_STRICTNESS, RequestFeature.TOOL_ALLOWED_CALLERS,
        RequestFeature.TOOL_TYPE, RequestFeature.TOOL_INPUT_EXAMPLES,
        RequestFeature.TOOL_EAGER_INPUT_STREAMING, RequestFeature.DYNAMIC_TOOL_REMOVAL,
        -> untranslatableMetadata(what, head)
    }

    /** Provider-specific request metadata does not acquire a substitute or a silent default. */
    private fun untranslatableMetadata(what: RequestFeature, head: String): String = when (what) {
        RequestFeature.CONTAINER ->
            "$head cannot carry the container this request asks for, so the turn was not sent"
        RequestFeature.INFERENCE_GEO ->
            "$head cannot carry the inference region this request asks for, so the turn was not sent"
        RequestFeature.USER_PROFILE_ID ->
            "$head cannot carry the user profile this request asks for, so the turn was not sent"
        RequestFeature.WORKSPACE_ID ->
            "$head cannot carry the workspace this request asks for, so the turn was not sent"
        RequestFeature.OUTPUT_FORMAT, RequestFeature.STRUCTURED_OUTPUT,
        RequestFeature.DOCUMENT_CITATIONS, RequestFeature.TOOL_CHOICE,
        RequestFeature.TOP_K, RequestFeature.STOP_SEQUENCES,
        RequestFeature.SERVICE_TIER, RequestFeature.SPEED,
        RequestFeature.CACHE_ONLY_WARMUP, RequestFeature.DYNAMIC_TOOL_REMOVAL,
        RequestFeature.TOOL_STRICTNESS, RequestFeature.TOOL_ALLOWED_CALLERS,
        RequestFeature.TOOL_TYPE, RequestFeature.TOOL_INPUT_EXAMPLES,
        RequestFeature.TOOL_EAGER_INPUT_STREAMING,
        -> untranslatableTools(what, head)
    }

    /** Every tool feature is named explicitly, as are the leaves owned by the other groups. */
    private fun untranslatableTools(what: RequestFeature, head: String): String = when (what) {
        RequestFeature.TOOL_STRICTNESS ->
            "$head cannot guarantee strict tool calling for this request, so the turn was not sent"
        RequestFeature.TOOL_ALLOWED_CALLERS ->
            "$head cannot carry this tool's caller restriction, so the turn was not sent"
        RequestFeature.TOOL_TYPE ->
            "$head cannot carry this native tool type, so the turn was not sent"
        RequestFeature.TOOL_INPUT_EXAMPLES ->
            "$head cannot carry this tool's input examples, so the turn was not sent"
        RequestFeature.TOOL_EAGER_INPUT_STREAMING ->
            "$head cannot carry eager tool-input streaming for this request, so the turn was not sent"
        RequestFeature.OUTPUT_FORMAT, RequestFeature.STRUCTURED_OUTPUT,
        RequestFeature.DOCUMENT_CITATIONS, RequestFeature.TOOL_CHOICE,
        RequestFeature.TOP_K, RequestFeature.STOP_SEQUENCES,
        RequestFeature.SERVICE_TIER, RequestFeature.SPEED,
        RequestFeature.CONTAINER, RequestFeature.WORKSPACE_ID,
        RequestFeature.INFERENCE_GEO, RequestFeature.USER_PROFILE_ID,
        RequestFeature.CACHE_ONLY_WARMUP, RequestFeature.DYNAMIC_TOOL_REMOVAL,
        -> untranslatable(what, head)
    }
}
