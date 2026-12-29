// NEW: v0.4.0 FEATURES.md §6 — the topology SHAPE in the doctor report — provider kinds, dialects,
// model ids and windows, quirk names, base URL host only. Two allowlists: a KEY absent here is a
// key the report does not know, and every operator-authored VALUE (provider and head names, model
// ids, prefixes, labels, effort words, MCP server names) must be TOKEN-SHAPED and secret-free to
// appear at all — prose, an e-mail, a key are not shapes the report has, so the field is omitted;
// a name in that state becomes a deterministic positional alias from a RESERVED namespace
// (<provider-2>, <head-1>, <account-3>: the angle brackets are not token characters, so no real
// name can collide), so the shape keeps every entry distinct and every reference resolves. Every
// free-text field of the report (check ids and details, log tags) is additionally SCRUBBED by
// SafeNames (SafeNames.kt) of the unsafe operator-authored values the topology holds, so
// config-injected prose cannot reach the report through a sentence that quotes it. Paths go
// through the path allowlist. Split from DoctorJsonReport.kt (2026-09-13).
package splice.diagnostics.doctor.report

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import splice.accounts.pool.HeadAccountPoolView
import splice.accounts.pool.HeadAccountView
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.core.util.JsonScalars
import splice.diagnostics.doctor.DoctorCheck
import splice.diagnostics.doctor.FixKind

private const val CONTEXT_WINDOW = "context_window"
private const val MODELS = "models"
private val CREDENTIAL_FIELDS = listOf("state", "expires_at", "error")

/** V4-127 §6: the oldest file a state-directory scan found, and how long it has been there. The
 *  MEASUREMENT is not this file's job — every shaper here takes values and returns JSON — so
 *  DoctorStateDirScan walks the directory and hands the result in. [ageMs] is an age rather than a timestamp for
 *  the same reason the perf rows report latency: an age survives being read on another machine. */
internal data class StateDirFile(val name: String, val ageMs: Long)

internal class DoctorReportShape(private val redaction: DoctorRedaction, private val names: SafeNames) {

    fun topology(t: Topology): JsonObject = buildJsonObject {
        putJsonObject("daemon") {
            put("control_port", t.daemon.controlPort)
            put("state_dir", t.daemon.stateDir?.let(redaction::text))
            put("show_reasoning", t.daemon.showReasoning?.let(names::token))
            put("effort", t.daemon.effort?.let(names::token))
            put("mcp_hosting", t.daemon.mcpHosting)
            putJsonArray("mcp_hosting_exclude") {
                t.daemon.mcpHostingExclude.orEmpty().mapNotNull(names::token).forEach { add(JsonPrimitive(it)) }
            }
        }
        putJsonObject("providers") { t.providers.forEach { (key, p) -> put(names.provider(key), provider(p)) } }
        putJsonObject("heads") { t.heads.forEach { (key, h) -> put(names.head(key), head(h)) } }
    }

    /** V4-127 §6, the state directory's own footprint: how much the daemon is holding on disk and
     *  the oldest file it is still holding. The console shows this beside the topology block because
     *  "which directory" without "how big" is the question the page was opened to ask — a state dir
     *  that has grown for months is the one thing a doctor report can see and a config dump cannot.
     *
     *  THE NAME IS REDACTED, deliberately: a state filename carries an account label on several
     *  heads, so it goes through the same scrub as a check's detail: an unsafe label becomes its alias,
     *  as it does in the accounts block, and [topology] already redacts the directory itself. */
    fun stateDirUsage(usage: StateDirUsage): JsonObject = buildJsonObject {
        put("size_bytes", usage.sizeBytes)
        put("file_count", usage.fileCount)
        // An EMPTY state dir reports nulls rather than a 1970 timestamp or a fabricated name: the
        // console renders "no files" from an explicit null, and a sentinel would render as data.
        val oldest = usage.oldest
        put("oldest_file", oldest?.let { JsonPrimitive(safe(it.name)) } ?: JsonNull)
        put("oldest_age_ms", oldest?.let { JsonPrimitive(it.ageMs) } ?: JsonNull)
        // What the walk could not read, so a partial footprint never passes for a whole one
        // (DoctorStateDirScan's header).
        put("unreadable_entries", usage.unreadable)
    }

    /** {id, status, detail, fix, fix_kind, fix_id, pending_restart}, plus optional supporting `details`, the
     *  `command` a shared check is about and a sign-in check's `cause`
     *  (schema 1): `fix` is the check's
     *  remedy, null when it has none, `fix_kind` is `command` (one line safe to paste) or `advice` (null
     *  with no fix), and `fix_id` names the daemon-run fix, null on every row whose remedy is the
     *  operator's own. V4-253: the fix rode inside the detail behind
     *  an em-dash separator, so the JSON users paste into issues carried U+2014 on every check with a
     *  remedy. An added key is not a breaking change, so the schema stays 1. A check's name, detail
     *  and fix are the doctor's own sentences, but they quote config values — so every unsafe
     *  operator-authored value is scrubbed to its alias or <omitted> before the shape pass. */
    fun checks(sections: List<Pair<String, List<DoctorCheck>>>): JsonArray =
        buildJsonArray {
            sections.forEach { (section, checks) ->
                checks.forEach { c ->
                    add(
                        buildJsonObject {
                            put("id", safe("$section/${c.name}"))
                            put("status", c.status.name.lowercase())
                            put("detail", safe(c.detail))
                            c.notes.details?.let { put("details", safe(it)) }
                            c.notes.command?.let { put("command", safe(it)) }
                            c.notes.cause?.let { put("cause", it.wire) }
                            val fix = c.fix?.let(::safe)
                            put("fix", fix)
                            put("fix_id", c.fixId?.wire)
                            put("fix_kind", kind(c, fix)?.wire)
                            put("pending_restart", c.notes.pendingRestart)
                        },
                    )
                }
            }
        }

    /** A command the redaction changed is no longer one to paste, except that the home folder may read as `~` where
     *  a shell still expands it. */
    private fun kind(check: DoctorCheck, shown: String?): FixKind? {
        val fix = check.fix ?: return check.fixKind
        if (check.fixKind != FixKind.COMMAND || shown == fix) return check.fixKind
        val same = shown == redaction.home(fix) && "'~" !in shown && "\"~" !in shown
        return if (same) FixKind.COMMAND else FixKind.ADVICE
    }

    private fun safe(text: String): String = redaction.text(names.scrub(text))

    /** The heads `splice claude` lists, by the fields it writes (LineupJson); a field it gains is absent until it is
     *  named here. The words a provider or a credential command wrote are free text. */
    fun heads(heads: List<JsonObject>): JsonArray = JsonArray(
        heads.map { head ->
            buildJsonObject {
                put("provider", JsonScalars.str(head, "provider")?.let(names::provider))
                put("listed", head["listed"] ?: JsonNull)
                text(this, head, "reason")
                (head["credential"] as? JsonObject)?.let { credential ->
                    putJsonObject("credential") {
                        CREDENTIAL_FIELDS.forEach { text(this, credential, it) }
                    }
                }
                (head["last_error"] as? JsonObject)?.let { error ->
                    putJsonObject("last_error") {
                        put("status", JsonScalars.long(error, "status"))
                        text(this, error, "at")
                        text(this, error, "message")
                    }
                }
            }
        },
    )

    private fun text(into: JsonObjectBuilder, from: JsonObject, field: String) {
        JsonScalars.str(from, field)?.let { into.put(field, safe(it)) }
    }

    /** v0.4.0 (FEATURES.md §11): per pooled head, labels, flags, plan windows and the last switch — no ids. */
    fun accounts(pools: Map<String, HeadAccountPoolView>): JsonObject = buildJsonObject {
        pools.forEach { (head, view) ->
            val labels = view.accounts.map { it.label }
            putJsonObject(names.head(head)) {
                // A selection the daemon could not report (V4-10 S3) is unknown here too, never the primary.
                val selected = if (view.selectionUnknown) null else view.selectedAccount()
                put("selected", selected?.label?.let { names.label(labels, it) })
                put("selection_unknown", view.selectionUnknown)
                putJsonArray("accounts") { view.accounts.forEach { add(account(labels, it)) } }
                view.lastSwitch?.let { s ->
                    putJsonObject("last_switch") {
                        put("from", names.label(labels, s.from))
                        put("to", names.label(labels, s.to))
                        put("reason", safe(s.reason))
                        put("at_epoch_millis", s.atEpochMillis)
                    }
                }
            }
        }
    }

    private fun account(labels: List<String>, a: HeadAccountView): JsonObject = buildJsonObject {
        put("label", names.label(labels, a.label))
        put("primary", a.primary)
        put("selected", a.selected)
        put("available", a.available)
        put("credential_present", a.credential.present)
        put("auth_excluded_until_epoch_millis", a.credential.excludedUntilEpochMillis)
        put("auth_exclusion_reason", a.credential.exclusionReason?.let(::safe))
        put("plan", a.plan?.let(names::token))
        put("five_hour_used_percent", a.quota.fiveHour.usedPercent)
        put("five_hour_reset_epoch_seconds", a.quota.fiveHour.resetEpochSeconds)
        put("seven_day_used_percent", a.quota.sevenDay.usedPercent)
        put("seven_day_reset_epoch_seconds", a.quota.sevenDay.resetEpochSeconds)
    }

    private fun provider(p: ProviderConfig): JsonObject = buildJsonObject {
        put("dialect", p.dialect.name.lowercase())
        put("auth_kind", names.token(p.auth.kind))
        put("base_url_host", redaction.host(p.baseUrl))
        put("default_context_window", p.defaultContextWindow)
        put("extra_headers", p.extraHeaders.size)
        putJsonArray(MODELS) {
            p.models.forEach { m ->
                add(
                    buildJsonObject {
                        put("id", names.token(m.id))
                        put(CONTEXT_WINDOW, m.contextWindow)
                    },
                )
            }
        }
        putJsonArray("window_rules") {
            p.windowRules.forEach { rule ->
                names.token(rule.prefix)?.let { add(JsonPrimitive("$it=${rule.contextWindow}")) }
            }
        }
        put("quirks", quirks(p))
    }

    /** The quirk knobs by name, only when set; a knob absent here is a knob the report does not know. */
    private fun quirks(p: ProviderConfig): JsonObject = buildJsonObject {
        val q = p.quirks
        put("code_mode", p.codeModeEnabled)
        q.cacheKey?.let { put("cache_key", names.token(it)) }
        put("account_id_header", q.accountIdHeader)
        listOf(
            "store" to q.store,
            "tool_choice" to q.toolChoice,
            "websocket" to q.webSocket,
            "reasoning_cache" to q.reasoningCache,
            "parallel_tool_calls" to q.parallelToolCalls,
            "zstd_request_body" to q.zstdRequestBody,
            "reasoning_effort" to q.reasoningEffort,
            "mfjs" to q.mfjs,
            "strip_cache_control" to q.stripCacheControl,
            "synthesize_signatures" to q.synthesizeSignatures,
            "map_thinking_adaptive" to q.mapThinkingAdaptive,
            "strip_sampling_params" to q.stripSamplingParams,
            "stream_usage" to q.streamUsage,
            "slot_affinity" to q.slotAffinity,
        ).forEach { (name, value) -> value?.let { put(name, it) } }
        q.toolSurface?.let { put("tool_surface", it.enabled) }
    }

    private fun head(h: HeadConfig): JsonObject = buildJsonObject {
        put("provider", names.provider(h.provider))
        put("port", h.port)
        put("discovery_prefix", names.token(h.discoveryPrefix))
        put("pinned_model", names.token(h.pinnedModel))
        put(CONTEXT_WINDOW, h.contextWindow)
        putJsonArray(MODELS) { h.models.orEmpty().mapNotNull { names.token(it.id) }.forEach { add(JsonPrimitive(it)) } }
    }
}
