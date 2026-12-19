package splice.codemode.bridge.stream.batch

import splice.codemode.bridge.CodeModeBody
import splice.codemode.bridge.CodeModeRunContext
import splice.codemode.bridge.CodexCodeModeWire
import splice.upstream.RoundBody

/** Later items need parsed placement data, not the original multi-megabyte request text. */
internal class CodeModeAdmissionBodies(private val wire: CodexCodeModeWire) {
    fun compact(context: CodeModeRunContext, body: CodeModeBody): CodeModeBody {
        context.link.client = context.client?.let(::tree)
        context.recovery?.compact(wire)
        return tree(body)
    }
    private fun tree(
        body: CodeModeBody,
    ): CodeModeBody = body.request?.first?.let { wire.body(RoundBody.Tree(it)) } ?: body
}
