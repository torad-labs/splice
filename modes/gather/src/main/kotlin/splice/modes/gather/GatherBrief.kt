// Renders a deterministic workspace orientation brief from a WorkspaceScan and enforces the strict UTF-8 byte budget.
package splice.modes.gather

private const val BRIEF_HEADER = "[Workspace context gathered by splice gather mode]"
private const val TRUNCATION_NOTE = "[... truncated to fit budget]"

/** Formats [WorkspaceScan] into a compact, UTF-8 byte-bounded orientation brief. */
internal class GatherBrief {
    fun render(scan: WorkspaceScan, maxBytes: Int = MAX_BRIEF_BYTES): String {
        val raw = buildSections(scan).joinToString("\n")
        return enforceByteBudget(raw, maxBytes)
    }

    private fun buildSections(scan: WorkspaceScan): List<String> = buildList {
        add(BRIEF_HEADER)
        add("Project: ${scan.projectName}")
        scan.git?.format()?.let { add("Git: $it") }
        addSection(this, "Top-level layout:", scan.topLevel)
        addSection(this, "Project manifests:", scan.manifests.map { "${it.file}: ${it.summary}" })
        addSection(this, "Repository docs:", scan.docs.map { "${it.file}: ${it.summary}" })
        addSection(this, "Prompt-matched files:", scan.matchedPaths)
    }

    private fun addSection(out: MutableList<String>, heading: String, items: List<String>) {
        if (items.isEmpty()) return
        out.add("")
        out.add(heading)
        items.forEach { out.add("- $it") }
    }

    private fun enforceByteBudget(text: String, maxBytes: Int): String {
        if (text.toByteArray(Charsets.UTF_8).size <= maxBytes) return text
        val suffix = "\n$TRUNCATION_NOTE"
        val suffixBytes = suffix.toByteArray(Charsets.UTF_8).size
        val budget = (maxBytes - suffixBytes).coerceAtLeast(0)
        val out = StringBuilder()
        var used = 0
        for (line in text.lineSequence()) {
            val piece = if (out.isEmpty()) line else "\n$line"
            val pieceBytes = piece.toByteArray(Charsets.UTF_8).size
            if (used + pieceBytes > budget) break
            out.append(piece)
            used += pieceBytes
        }
        return if (out.isEmpty()) {
            truncateUtf8(text, maxBytes)
        } else {
            out.append(suffix).toString()
        }
    }

    private fun truncateUtf8(text: String, maxBytes: Int): String {
        val out = StringBuilder()
        var used = 0
        for (ch in text) {
            val size = ch.toString().toByteArray(Charsets.UTF_8).size
            if (used + size > maxBytes) break
            out.append(ch)
            used += size
        }
        return out.toString()
    }
}
