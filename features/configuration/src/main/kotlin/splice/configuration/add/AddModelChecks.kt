// The advertised model and window checks of splice add (failure-handling slice 8).
package splice.configuration.add

import splice.core.model.ModelEntry

// why: an unlisted-model diagnostic shows at most ten advertised alternatives so large catalogs do not flood the CLI.
private const val LISTED_SHOWN = 10

/** The single name used for model-list checks on the CLI and console. */
internal const val MODELS_CHECK = "models"

// why: said in place of a model count and a window check on a head that lists no model of its own.
private const val OWN_MODELS = "Claude Code's own: splice forwards whichever model it asks for"

internal object AddModelChecks {
    /** Runs [checks]'s optional live turn using the first declared or discovered model (or `"claude"` for
     *  client-auth providers), or returns a clean failing check when no model is known yet. */
    fun liveCheck(
        checks: AddChecks,
        c: AddCandidate,
        listed: ListedModels,
        env: splice.core.util.EnvReader,
    ): AddCheck {
        val model = c.models.firstOrNull()
            ?: (listed as? ListedModels.Listed)?.ids?.firstOrNull()
            ?: "claude".takeIf { c.resolved.policy.clientRoster }
        return model?.let { checks.liveTurn(c.provider, c.key, it, env) }
            ?: AddCheck("live turn", false, "no model discovered from '${c.key}' yet for a live turn")
    }

    /** The model lines of an add's report: the [listed] and [windows] checks, or, where the client shows its own
     *  models ([own]) and the head names none, one line saying so. Such an add read "4 model(s) as entered" and
     *  named four rows as unchecked, for a head that lists no model (Nov 11, 2026). */
    fun rows(own: Boolean, listed: AddCheck, windows: AddCheck): List<AddCheck> =
        if (own) listOf(AddCheck(MODELS_CHECK, true, OWN_MODELS)) else listOf(listed, windows)

    /** [authoritative] false is a server that answers any model id: its list still has to ANSWER
     *  (an unreadable one fails as before), but an unlisted row is trusted and said to be. */
    fun listed(models: List<String>, listed: ListedModels, authoritative: Boolean = true): AddCheck =
        when (listed) {
            // V4-267: in the user's terms, not the dialect's: where the rows came from and why nothing checked them.
            ListedModels.Absent -> unverifiedModels(
                models,
                "from splice's catalog; this provider publishes no list to check them against",
            )
            ListedModels.NoCredential -> unverifiedModels(
                models,
                "as entered; this provider forwards your own login, " +
                    "so splice holds no credential to read its model list with",
            )
            is ListedModels.Unreadable -> listed.asCheck()
            is ListedModels.Listed -> checkedListed(models, listed, authoritative)
        }

    private fun unverifiedModels(models: List<String>, suffix: String): AddCheck {
        val detail = if (models.isEmpty()) {
            "models are discovered from the endpoint once signed in"
        } else {
            val count = if (models.size == 1) "1 model" else "${models.size} models"
            "$count $suffix"
        }
        return AddCheck(MODELS_CHECK, true, detail)
    }

    private fun checkedListed(models: List<String>, listed: ListedModels.Listed, authoritative: Boolean): AddCheck {
        val missing = models.filterNot(listed::lists)
        val shown = listed.ids.take(LISTED_SHOWN)
        return when {
            models.isEmpty() ->
                AddCheck(MODELS_CHECK, true, "discovered ${listed.ids.size} model(s) from the endpoint")
            missing.isEmpty() ->
                AddCheck(MODELS_CHECK, true, "all ${models.size} row(s) listed by the endpoint")
            authoritative -> AddCheck(
                MODELS_CHECK,
                false,
                "not listed by the endpoint: $missing (it lists $shown)",
                AddFinding(AddCause.NOT_LISTED),
            )
            else ->
                AddCheck(MODELS_CHECK, true, "$missing trusted: the server answers any model id (lists $shown)")
        }
    }

    /** Check advertised limits and name every declared row whose limit could not be checked: by the local runtime's
     *  [unchecked] reason when it never answered, never as the provider listing no size. A row is refused only above
     *  the largest window the provider accepts for it (Listed.ceiling), as discovery refuses it. */
    fun windows(models: List<ModelEntry>, listed: ListedModels, unchecked: String? = null): AddCheck {
        val known = listed as? ListedModels.Listed
        val oversized = models.any { row -> known?.ceiling(row.id)?.let { row.contextWindow > it } == true }
        // The rows no size could be checked for share one reason, so it is said once, after their names: four Claude
        // rows said "unchecked: provider lists no window size" four times on one line (Nov 11, 2026).
        val blind = models.filter { known?.window(it.id) == null }.map { it.id }
        val why = unchecked ?: "provider lists no window size"
        val detail = models.mapNotNull { row ->
            val served = known?.window(row.id)
            if (served == null) {
                "${blind.joinToString(", ")} unchecked: $why".takeIf { row.id == blind.first() }
            } else {
                line(row, served, known.ceiling(row.id) ?: served)
            }
        }.joinToString("; ").ifEmpty { "no declared model windows to check" }
        return AddCheck("windows", !oversized, detail)
    }

    /** A listed row's window line: whether it fits what the provider [served] by default, or up to the [ceiling] it
     *  accepts where the row names one above that. */
    private fun line(row: ModelEntry, served: Long, ceiling: Long): String {
        val accepts = if (ceiling > served) " and accepts up to $ceiling" else ""
        val fits = if (row.contextWindow > ceiling) "" else "fits: "
        return "${row.id} ${fits}declares ${row.contextWindow}, provider serves $served$accepts"
    }
}
