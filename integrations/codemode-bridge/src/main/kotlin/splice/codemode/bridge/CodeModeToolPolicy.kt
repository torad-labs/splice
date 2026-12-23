package splice.codemode.bridge

import splice.codemode.bridge.catalog.CodeModePresentation

/** Current step policy travels with dispatch, including model-owned image capability. */
public data class CodeModeToolPolicy(
    val deferredNames: Set<String> = emptySet(),
    val toolDescriptionFirst: Boolean = true,
    val supportsOriginal: Boolean = false,
    val showCellOverhead: Boolean = false,
    val inputSchemaMaxBytes: Int? = null,
    val presentation: CodeModePresentation = CodeModePresentation(),
) {
    val defaultExecYieldTimeMs: Long get() = presentation.defaultExecYieldTimeMs
    val modelMessages: kotlinx.serialization.json.JsonObject? get() = presentation.modelMessages
    val imageDetailVisible: Boolean get() = presentation.imageDetailVisible
}
