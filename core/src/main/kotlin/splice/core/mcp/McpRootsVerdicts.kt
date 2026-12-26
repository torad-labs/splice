// NEW: v0.4.0 FEATURES.md §8 (8c) — which launch tuples asked their client for roots, remembered across restarts.
package splice.core.mcp

/** The launch tuples seen asking their client for roots. */
public interface McpRootsVerdicts {
    /** Did [spec]'s launch tuple ever ask its client for roots? */
    public fun asked(spec: McpServerSpec): Boolean

    /** [spec]'s launch tuple asked for roots: remember it. */
    public fun record(spec: McpServerSpec)
}
