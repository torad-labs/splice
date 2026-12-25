package splice.codemode.bridge.stream.source

import splice.core.turn.GatewayCustomCall

/** Source and metadata updates remain bound to the admitted item; a completed program cannot change. */
internal class CodeModeSourceItems {
    fun identity(call: GatewayCustomCall, expected: GatewayCustomCall) {
        check(call.callId == expected.callId && call.name == expected.name) { "streamed exec identity changed" }
        expected.raw["id"]?.let { item ->
            check(call.raw["id"] == item) { "streamed exec item identity changed" }
        }
    }

    fun completed(call: GatewayCustomCall, captured: GatewayCustomCall) {
        identity(call, captured)
        check(captured.input == call.input) { "terminal exec source changed its completed item" }
    }
}
