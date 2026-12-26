package splice.codemode.bridge.stream.batch

import splice.codemode.bridge.CodeModeBody
import splice.codemode.bridge.CodeModeBridgeConfig
import splice.codemode.bridge.CodeModePhase
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.CodeModeRunContext
import splice.codemode.bridge.CodexCodeModeRegistry
import splice.codemode.bridge.CodexCodeModeValidation
import splice.codemode.bridge.CodexCodeModeWire
import splice.codemode.bridge.history.CodeModeUpstreamHistory
import splice.codemode.bridge.stream.CodeModeRecordFactory
import splice.codemode.bridge.stream.CodeModeSourceState
import splice.codemode.bridge.stream.CodeModeStreamAdmission
import splice.codemode.bridge.stream.source.CodeModeItemPrefix
import splice.core.turn.GatewayCustomCall
import splice.core.turn.TurnOutcome

/** Terminal-only transports still retain one complete response and independent unstarted item identities. */
internal class CodeModeBatchPreparation(
    private val config: CodeModeBridgeConfig,
    private val registry: CodexCodeModeRegistry,
    private val wire: CodexCodeModeWire,
    private val sent: CodeModeUpstreamHistory,
) {
    fun prepare(context: CodeModeRunContext, body: CodeModeBody, outcome: TurnOutcome.Success): CodeModeRecord {
        val validation = CodexCodeModeValidation(config)
        val calls = outcome.handoffs.customCalls
        check(
            calls.map(GatewayCustomCall::callId).distinct().size == calls.size,
        ) { "duplicate code-mode item identity" }
        calls.forEach { call -> check(validation.outer(call) == null) { "invalid completed code-mode item" } }
        val factory = CodeModeRecordFactory(config, wire)
        val records = mutableListOf<CodeModeRecord>()
        val admissions = CodeModeBatchAdmissions(
            registry,
            CodeModeStreamAdmission { call ->
                check(
                    config.bounds.maxRounds?.let { context.scripts < it } != false,
                ) { "code-mode round limit exceeded" }
                check(
                    context.completed.none { it.origin.outerCallId == call.callId },
                ) { "duplicate completed item identity" }
                context.scripts++
                val item = checkNotNull(CodeModeItemPrefix.of(outcome, call))
                val record = checkNotNull(factory.create(context, call, body, item, sent.clientStart(context)))
                val postId = sent.newest(context)
                record.update {
                    copy(
                        phase = CodeModePhase.STARTING,
                        sourceState = CodeModeSourceState(itemComplete = false),
                        postedOn = postId,
                    )
                }
                check(registry.add(record)) { "code-mode registry capacity reached" }
                records += record
                record
            },
        )
        calls.forEach { call ->
            val record = admissions.admit(call)
            val snapshot = checkNotNull(CodeModeItemPrefix.of(outcome, call))
            admissions.seal(record, call, wire.continuity(snapshot), snapshot)
        }
        admissions.capture(outcome)
        val owner = records.first()
        registry.changes.save(owner, wholeKey = true) {
            records.forEach {
                it.update { copy(sourceState = checkNotNull(sourceState).copy(complete = true, consumed = true)) }
            }
        }
        admissions.release()
        return owner
    }
}
