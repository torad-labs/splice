// NEW: 2026-09-22 (split from UpstreamRoster.kt in Wave 6-A) — pure comparison of splice.toml's declared
// model rows against a provider's published roster in both directions.
//
// THE COMPARISON IS NOT A COPY. splice's rows carry decisions the endpoint cannot supply and must
// not overwrite: catalog ORDER is the slot assignment, a `[1m]`/`[500k]` tier row is a splice
// spelling that exists upstream only as its bare id, and a window BELOW the real ceiling is a
// deliberate cap (grok-4.3 is declared 256k against a 1M ceiling). So a declared window under the
// published one is reported as CAPPED — a fact, not a fault — and only a window OVER it is red.
package splice.models.list

import splice.core.model.ListedWindows
import splice.core.model.ModelEntry
import splice.core.model.ModelTierSuffix
import splice.core.topology.ModelDiscoveryConfig

/** How one declared row stands against what the provider publishes. */
internal enum class RosterVerdict {
    /** The endpoint serves this id and agrees with (or says nothing about) its declared window. */
    SERVED,

    /** The endpoint serves it with a LARGER window than this row declares — a deliberate cap. */
    CAPPED,

    /** The declared window is ABOVE the published ceiling: the compactor will overrun it. */
    OVER_CEILING,

    /** The endpoint does not list this id under any spelling: every turn chosen on it is refused. */
    UNSERVED,

    /** The endpoint serves a model no row declares; the daemon discovers it into the picker. */
    NEW,

    /** The endpoint serves a model no row declares, and it stays out of the picker: the endpoint
     *  says it cannot run a turn, the provider's `discovery` filter excludes it, or the provider is a
     *  local runtime not opted in to discovery, whose list may name a file rather than a model. */
    EXCLUDED,
}

/** One row of the comparison. [declaredWindow] is null for a NEW model, [upstreamWindow] is null
 *  whenever the endpoint publishes no window for it. */
internal data class RosterRow(
    public val id: String,
    public val verdict: RosterVerdict,
    public val declaredWindow: Long? = null,
    public val upstreamWindow: Long? = null,
    public val note: String = "",
)

/** splice.toml's rows against the endpoint's, in both directions.
 *
 *  BOTH DIRECTIONS IS THE POINT. A comparison that only walked the declared rows could never report
 *  the model the vendor shipped this morning, which is the question that starts every one of these
 *  investigations; one that only walked the endpoint could never report the retired row that 400s. */
internal class RosterDiff {

    /** [authoritative] says the local runtime's list is one it serves from (Ollama, LM Studio, vLLM): there an unlisted
     *  row is the refused turn boot names, as on a remote provider, so splice models agrees with boot (spec §10).
     *  [local] is the provider's own `isLocal`, and it changes ONE verdict: a user-managed runtime
     *  publishes the file it loaded (llama-server lists the .gguf path) and serves THAT model
     *  whatever id the request names — measured 2026-09-22, a turn on a declared model id
     *  was answered by the listed gguf. So an unlisted id is a naming difference there, not the
     *  refused turn it would be on a remote provider, and reporting it as a fault would train the
     *  operator to ignore the one verdict that means "this row cannot work". [discovers] says the daemon asks this
     *  provider for models to pick, which a local runtime has to be opted in to. */
    public fun of(
        declared: List<ModelEntry>,
        published: List<UpstreamModel>,
        local: Boolean = false,
        discovery: ModelDiscoveryConfig = ModelDiscoveryConfig(),
        authoritative: Boolean = false,
        discovers: Boolean = !local,
    ): List<RosterRow> {
        val bySpelling = published.flatMap { model -> model.spellings.map { it to model } }.toMap()
        // An untagged id names its `:latest` tag on a local runtime (Ollama lists `qwen3:latest` and serves `qwen3`).
        val listed = { id: String -> bySpelling[id] ?: bySpelling["$id:latest"].takeIf { local } }
        val declaredRows = declared.map { entry ->
            row(entry, listed(ModelTierSuffix.strip(entry.id)), local && !authoritative)
        }
        val claimed = declared.flatMapTo(HashSet()) { entry ->
            val id = ModelTierSuffix.strip(entry.id)
            listOfNotNull(id, listed(id)?.id)
        }
        val newRows = published
            .filterNot { model -> model.spellings.any { it in claimed } }
            .map { model -> undeclared(model, discovers, discovery) }
        return declaredRows + newRows
    }

    /** A served model no row declares: discovered into the picker, or kept out and why — the same
     *  three reasons, in the same order, the daemon's discovery applies (ModelDiscovery). */
    private fun undeclared(model: UpstreamModel, discovers: Boolean, discovery: ModelDiscoveryConfig): RosterRow {
        val keptOut = when {
            !discovers -> "a local runtime lists the file it loaded; declare a row to name it"
            model.unusable != null -> "kept out of the picker: ${model.unusable}"
            !discovery.admits(model.id) -> "kept out of the picker by this provider's discovery filter"
            else -> null
        }
        return RosterRow(
            id = model.id,
            verdict = if (keptOut == null) RosterVerdict.NEW else RosterVerdict.EXCLUDED,
            upstreamWindow = model.window.context,
            // A head with a `models` list offers only what it names, so a discovered model joins the
            // pickers of the heads that have none (Topology.modelsFor).
            note = keptOut ?: "discovered: joins the picker of every head with no models list",
        )
    }

    /** Split in two on the one question that decides everything below it — did the endpoint list
     *  this row at all — because a single function carrying both halves sat exactly at detekt's
     *  cyclomatic ceiling (2026-09-22). The verdicts are unchanged; only the seam is new. */
    private fun row(entry: ModelEntry, upstream: UpstreamModel?, local: Boolean): RosterRow =
        if (upstream == null) unmatched(entry, local) else matched(entry, upstream)

    /** The endpoint lists nothing under this id, under any spelling. On a remote provider that is
     *  the refused turn; on a local runtime it is a naming difference (see [of]). */
    private fun unmatched(entry: ModelEntry, local: Boolean): RosterRow {
        val bare = ModelTierSuffix.strip(entry.id)
        val note = if (local) {
            "the runtime lists no '$bare'; it serves the model it loaded whatever id is sent"
        } else {
            "the endpoint lists no model '$bare'; turns chosen on this row are refused upstream"
        }
        return RosterRow(
            id = entry.id,
            verdict = if (local) RosterVerdict.SERVED else RosterVerdict.UNSERVED,
            declaredWindow = entry.contextWindow,
            note = note,
        )
    }

    /** The endpoint serves this row, so the verdict is entirely about the WINDOW. */
    private fun matched(entry: ModelEntry, upstream: UpstreamModel): RosterRow {
        val ceiling = upstream.window.context
            ?: return RosterRow(
                id = entry.id,
                verdict = RosterVerdict.SERVED,
                declaredWindow = entry.contextWindow,
                note = "served; the endpoint publishes no window, so this row's number is unchecked",
            )
        val aliased = aliasNote(entry.id, upstream)
        // A window between the default and the override ceiling is the vendor's sanctioned opt-in
        // (gpt-6-astra at 872000, measured served at 637k tokens on 2026-09-21), not an overrun.
        val accepted = ListedWindows.accepted(ceiling, upstream.window.maxContext)
        return when {
            entry.contextWindow > accepted -> RosterRow(
                id = entry.id,
                verdict = RosterVerdict.OVER_CEILING,
                declaredWindow = entry.contextWindow,
                upstreamWindow = accepted,
                note = "the endpoint serves $accepted$aliased; compaction runs past what it accepts",
            )
            entry.contextWindow > ceiling -> RosterRow(
                id = entry.id,
                verdict = RosterVerdict.SERVED,
                declaredWindow = entry.contextWindow,
                upstreamWindow = ceiling,
                note = "the endpoint serves $ceiling by default and accepts up to $accepted$aliased; this row opts in",
            )
            entry.contextWindow < ceiling -> RosterRow(
                id = entry.id,
                verdict = RosterVerdict.CAPPED,
                declaredWindow = entry.contextWindow,
                upstreamWindow = ceiling,
                note = "the endpoint serves $ceiling$aliased; this row caps it",
            )
            else -> RosterRow(
                id = entry.id,
                verdict = RosterVerdict.SERVED,
                declaredWindow = entry.contextWindow,
                upstreamWindow = ceiling,
                note = if (aliased.isEmpty()) "" else "served$aliased",
            )
        }
    }

    /** " (→ <upstream id>)" when the declared row reached this model through an ALIAS, else "" —
     *  which spelling answered is the difference between a row an operator can verify at the vendor
     *  and one they cannot find there at all. */
    private fun aliasNote(declared: String, upstream: UpstreamModel): String =
        if (upstream.id == ModelTierSuffix.strip(declared)) "" else " (→ ${upstream.id})"
}
