package splice.dialect.responses.request

import splice.core.wire.ClaudeCodeToolChanges

/** The input and fragment builders dispatch on the client block type before decoding its target. */
internal const val SOURCE_TOOL_ADDITION = ClaudeCodeToolChanges.TOOL_ADDITION
internal const val SOURCE_TOOL_REMOVAL = ClaudeCodeToolChanges.TOOL_REMOVAL
