package splice.usage.statusline

import splice.usage.UsageHead

/** Builds the renderer for a head whose cached one no longer matches — the miss branch of
 *  [RendererCache.get], named for that role rather than its `() -> StatuslineRenderer` shape. */
internal fun interface BuildRenderer {
    operator fun invoke(): StatuslineRenderer
}

/** Per-head renderer cache for the statusline route. A cached renderer is reused while the inputs
 *  captured at its construction still hold; a change rebuilds it. Thread-safe: ticks for many
 *  heads land concurrently on Ktor dispatcher threads. */
internal class RendererCache {
    // Everything the renderer captures at construction is part of the match (DR-22a): what is left out
    // here stays stale on the line, for the daemon's life, once the head is renamed or replaced.
    private class Entry(
        private val roots: List<String>,
        private val head: UsageHead,
        val renderer: StatuslineRenderer,
    ) {
        fun matches(roots: List<String>, head: UsageHead): Boolean = listOf(
            this.roots == roots,
            this.head.label == head.label,
            this.head.anthropicUpstream == head.anthropicUpstream,
            this.head.statusline.catalog === head.statusline.catalog,
            this.head.statusline.clientWindows === head.statusline.clientWindows,
            this.head.sinks.accountPool === head.sinks.accountPool,
            this.head.sinks.perf === head.sinks.perf,
        ).all { it }
    }

    private val entries = HashMap<String, Entry>()

    fun get(head: UsageHead, roots: List<String>, create: BuildRenderer): StatuslineRenderer = synchronized(entries) {
        val cached = entries[head.key]
        if (cached != null && cached.matches(roots, head)) {
            cached.renderer
        } else {
            create().also { entries[head.key] = Entry(roots.toList(), head, it) }
        }
    }
}
