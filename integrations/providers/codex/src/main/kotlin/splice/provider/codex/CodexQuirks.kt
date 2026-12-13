package splice.provider.codex

import splice.dialect.responses.ResponsesBackendQuirks
import splice.dialect.responses.ResponsesLiteQuirks
import splice.dialect.responses.ResponsesOutputSchemaPolicy
import splice.dialect.responses.ResponsesQuirks
import splice.dialect.responses.ResponsesReasoningQuirks
import splice.dialect.responses.ResponsesRequestControlQuirks
import splice.dialect.responses.ResponsesRoundTripQuirks
import splice.dialect.responses.ResponsesServiceTierSupport
import splice.dialect.responses.ResponsesToolChanges
import splice.dialect.responses.ResponsesToolQuirks
import splice.provider.openai.output.OpenAiStrictOutput

/** Source compatibility for consumers of the original Codex refresh result. */
public typealias RefreshedTokens = splice.upstream.credentials.RefreshedTokens

/** ChatGPT backend policy for Codex turns. */
public class CodexQuirks {
    /** The codex quirk profile — injectable so the TOML [providers.*.quirks] table is REAL. */
    public fun defaultQuirks(): ResponsesQuirks = ResponsesQuirks(
        providerTag = "claudex",
        lite = ResponsesLiteQuirks(
            // ChatGPT-internal lite marker: only this provider declares the pair. A dialect default
            // would send x-openai-internal-codex-responses-lite to every openai-responses endpoint.
            responsesLiteModelRegex = Regex("gpt-5\\.6|gpt-6", RegexOption.IGNORE_CASE),
            responsesLiteHeader = "x-openai-internal-codex-responses-lite",
            // codex-rs 14a477ea8 codex-api/src/common.rs:286-287,341-342 omits empty lite instructions.
            emitEmptyLiteInstructions = false,
            // codex-cli 0.145.0 sends text.verbosity=low on lite turns. Byte-identical to the old
            // dialect default; only this profile carries it.
            liteTextVerbosity = "low",
        ),
        reasoning = ResponsesReasoningQuirks(
            // Codex Spark drops reasoning.summary (openai/codex#31846). Byte-identical to the old
            // dialect default; only this profile carries it.
            summaryRejectModelRegex = Regex("spark", RegexOption.IGNORE_CASE),
            // gpt-5.4-mini's ceiling is xhigh — the ChatGPT backend 400s effort=max (observed
            // 2026-07-19). Bare substring mini is a quality residual, not a leak: an operator who
            // repoints this head's base_url at another backend inherits the clamp. Byte-identity
            // keeps the pattern; anchoring it would stop clamping non gpt-prefixed mini ids.
            effortMaxRejectModelRegex = Regex("mini", RegexOption.IGNORE_CASE),
            // richer titled reasoning sections from the ChatGPT backend (probed 2026-07-19)
            summaryDelivery = "sequential_cutoff",
        ),
        roundTrip = ResponsesRoundTripQuirks(
            // The frozen Codex continuation contract keeps replayed partial prose phase-less.
            reanchorProsePhase = null,
        ),
        tools = ResponsesToolQuirks(
            // codex-rs parity: hard-sets strict:false on every function tool (responses_api.rs:29-32);
            // OpenCode does the same, marked "Codex parity". Omitting it lets the backend attempt
            // strict auto-normalisation of ~87 MCP schemas and silently report whatever it settled on.
            // forceStrictFalse, NOT emitStrict: emitStrict preserves a standard provider's source
            // strictness, while this is Codex's explicit policy regardless of the source declaration.
            forceStrictFalse = true,
            // codex parity (tools byte-parity 2026-08-26): the codex CLI never sends a client schema
            // verbatim — every tool's input_schema is sanitized/pruned/compacted/keyword-subset before
            // riding the wire (json_schema.rs parse_tool_input_schema), so gpt-5.6 only ever trains
            // its expectations against normalized shapes. Splice mirrors that on this head only.
            normalizeToolSchemas = true,
            // The ChatGPT backend reads a tool change where the conversation made it: codex-rs itself declares tools
            // with the `additional_tools` input item, so a tool Claude Code adds or loads rides that item and the tool
            // list, the head of this head's prompt cache, stays as the client first sent it.
            toolChanges = ResponsesToolChanges.INLINE,
            outputSchema = ResponsesOutputSchemaPolicy.StrictWithin(OpenAiStrictOutput.subset()),
        ),
        request = ResponsesRequestControlQuirks(
            serviceTier = ResponsesServiceTierSupport.UNSUPPORTED,
            // Preserve this endpoint's existing non-enforcement of positive source caps.
            emitMaxOutputTokens = false,
            // Preserve this endpoint's existing attribution bytes independently of the public API.
            emitSafetyIdentifier = false,
        ),
        backend = ResponsesBackendQuirks(
            // client_metadata identifies splice on lite turns (session_id, thread_id). Byte-identical
            // to the old dialect default; only this profile carries it.
            sendClientMetadata = true,
            // Native Codex sends a no-generation prefill on its code-mode WebSocket path. The
            // Its explicit WebSocket policy admits only additional-tools prefixes; WS stays opt-in.
            webSocketPrefill = true,
        ),
    )
}
