// NEW: whole-source and streamed admission use the same durable no-rerun record identity.
package splice.codemode.bridge.stream

import splice.codemode.bridge.CODE_MODE_METADATA_VERSION
import splice.codemode.bridge.CodeModeBaseline
import splice.codemode.bridge.CodeModeBody
import splice.codemode.bridge.CodeModeBridgeConfig
import splice.codemode.bridge.CodeModeClientStart
import splice.codemode.bridge.CodeModeContinuity
import splice.codemode.bridge.CodeModeInputBoundary
import splice.codemode.bridge.CodeModeNativeContinuity
import splice.codemode.bridge.CodeModeOrigin
import splice.codemode.bridge.CodeModePhase
import splice.codemode.bridge.CodeModeProgress
import splice.codemode.bridge.CodeModeRecord
import splice.codemode.bridge.CodeModeRecordState
import splice.codemode.bridge.CodeModeRunContext
import splice.codemode.bridge.CodexCodeModeWire
import splice.codemode.bridge.state.CodeModeNativeChain
import splice.codemode.bridge.state.CodeModeTurnIdentity
import splice.core.client.AgentConversationKey
import splice.core.turn.GatewayCustomCall
import splice.core.turn.TurnOutcome
import splice.core.turn.noRequestUsage
import java.util.UUID

internal fun interface CodeModeStreamAdmission {
    fun admit(call: GatewayCustomCall): CodeModeRecord
}

internal class CodeModeRecordFactory(private val config: CodeModeBridgeConfig, private val wire: CodexCodeModeWire) {
    /** Stream admission reserves the same record identity before any source or response usage is complete. */
    fun pending(
        context: CodeModeRunContext,
        outer: GatewayCustomCall,
        body: CodeModeBody,
        client: CodeModeClientStart?,
    ): CodeModeRecord = checkNotNull(
        create(context, outer, body, TurnOutcome.Success(false, false, noRequestUsage), client),
    )
        .also { it.update { copy(sourceState = CodeModeSourceState()) } }

    fun create(
        context: CodeModeRunContext,
        outer: GatewayCustomCall,
        body: CodeModeBody,
        outcome: TurnOutcome.Success,
        client: CodeModeClientStart?,
    ): CodeModeRecord? {
        val recovery = context.recovery
        val upstream = recovery?.upstream(context.completed) ?: context.completed
        val postedBoundary = wire.anchoredBoundary(body, upstream) ?: return null
        val boundary = if (recovery == null) {
            postedBoundary
        } else {
            recovery.clientBoundary(context.completed, wire) ?: return null
        }
        val rawContinuity = wire.continuity(outcome)
        val continuity = recovery?.continuity(outcome, wire) ?: rawContinuity
        val native = CodeModeNativeChain.capture(boundary.nativeSegments, context.completed.lastOrNull())
        return record(context, outer, boundary, native, continuity).also {
            val conversation = CodeModeTurnIdentity().conversationId(context.turn)
            it.update {
                copy(
                    replayAnchors = boundary.replayAnchors?.copy(client = client),
                    sessionId = context.turn.sessionId,
                    conversationId = conversation,
                    nativeBaseId = native.parent?.id,
                )
            }
            it.live.subagent = AgentConversationKey.subagent(context.turn.conversationKey)
            it.live.nativeParent = native.parent
            recovery?.remember(
                it,
                postedBoundary,
                CodeModeNativeChain.capture(postedBoundary.nativeSegments, upstream.lastOrNull()),
                rawContinuity,
                outcome.text.bodyText.takeIf { outcome.text.emittedText }.orEmpty(),
            )
        }
    }

    private fun record(
        context: CodeModeRunContext,
        outer: GatewayCustomCall,
        boundary: CodeModeInputBoundary,
        native: CodeModeNativeChain.Capture,
        continuity: CodeModeContinuity,
    ): CodeModeRecord = CodeModeRecordState(
        id = UUID.randomUUID().toString(),
        key = context.key,
        phase = CodeModePhase.LOST,
        origin = CodeModeOrigin(
            outer = outer.raw,
            outerCallId = outer.callId,
            source = outer.input,
            baseline = CodeModeBaseline(
                inputCount = boundary.fullCount,
                inputDigest = boundary.fullDigest,
                logicalCount = boundary.logicalCount,
                logicalDigest = boundary.logicalDigest,
                metadataVersion = CODE_MODE_METADATA_VERSION,
            ),
        ),
        progress = CodeModeProgress(updatedAt = config.clock.millis(), lastDigest = context.digest),
        carry = CodeModeNativeContinuity(
            native.segments,
            continuity.logicalItems,
            continuity.replayItems,
            continuity.nativeAfterExec,
        ),
    ).live()
}
