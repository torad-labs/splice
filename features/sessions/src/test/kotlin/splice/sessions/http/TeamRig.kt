// NEW: LAYOUT-01 — the sessions feature's shared fixed fixture for team and project projections.
package splice.sessions.http

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import splice.core.model.ModelCatalog
import splice.core.model.ModelEntry
import splice.core.model.ModelRates
import splice.core.session.transcript.SentTexts
import splice.core.session.transcript.SessionTranscripts
import splice.core.session.transcript.TranscriptLookup
import splice.core.util.WallClock
import splice.sessions.activity.ActivityStores
import splice.sessions.projects.SessionHead
import splice.sessions.projects.SessionPerfRow
import splice.sessions.projects.SessionPerfSource
import splice.sessions.projects.SessionPerfWindow
import splice.sessions.registry.SessionRegistry
import splice.sessions.teams.Team
import splice.sessions.teams.TeamStore
import splice.sessions.testing.AtlasFixture
import java.nio.file.Files
import java.nio.file.Path

/** 2026-09-18T10:00:00Z, inside the UTC day that starts at [DAY_START]. */
const val AT: Long = AtlasFixture.AT
const val DAY_START: Long = 1_789_689_600_000L
const val LEAD: String = AtlasFixture.LEAD
const val BUILDER: String = AtlasFixture.BUILDER
const val OUTSIDER: String = AtlasFixture.OUTSIDER

/** The builder's slot held this session before [BUILDER]; it is in the history, not the registry. */
const val OLD_BUILDER: String = AtlasFixture.OLD_BUILDER

class TeamRig(val tmp: Path, retentionDays: Int = 90) {
    val repo: Path = Files.createDirectories(tmp.resolve("repo"))
    val store: TeamStore = TeamStore(tmp.resolve("state/teams.json"), WallClock { AT })

    /** The activity stores' clock, [AT] until a test moves it across a UTC midnight (V4-285): a store
     *  writes each row into the day file its clock names, so a pinned clock puts every row in one. */
    var now: Long = AT
    val stores: ActivityStores = ActivityStores(tmp.resolve("activity"), retentionDays, "*", WallClock { now })
    val registry: SessionRegistry = AtlasFixture.registry(tmp, repo)

    /** The team: a lead on claude and a builder on codex whose slot was rebound once. */
    fun team(): Team = AtlasFixture.team(store, repo)

    /** The lead's client rewrites its registration's status, as Claude Code does when its state changes: "busy" in a
     *  turn, "shell" idle at its prompt with background shells running (2.1.310, which counts it as working in its own
     *  session list), and none, null, idle. */
    fun leadIs(status: String?) {
        val file = tmp.resolve("sessions/1.json")
        val row = json(Files.readString(file)) - "status"
        val written = status?.let { row + ("status" to JsonPrimitive(it)) } ?: row
        Files.writeString(file, JsonObject(written).toString())
    }

    fun json(body: String): JsonObject = AtlasFixture.json(body)

    /** [field] of every object in [array] of [body], as text. */
    fun column(body: JsonObject, array: String, field: String): List<String> =
        body.getValue(array).jsonArray.map { it.jsonObject.getValue(field).jsonPrimitive.content }

    /** The object in [array] of [body] whose [field] is [value]. */
    fun find(body: JsonObject, array: String, field: String, value: String): JsonObject =
        AtlasFixture.find(body, array, field, value)

    /** A perf row as the daemon stores it: the session tag, never the whole id. */
    fun row(ts: Long, session: String?, input: Long, cached: Long = 0L, out: Long = 10L): SessionPerfRow =
        SessionPerfRow(
            ts = ts,
            outcome = "ok",
            fields = mapOf(
                "in_tokens" to input,
                "cached_tokens" to cached,
                "out_tokens" to out,
                "cache_write_tokens" to 0L,
            ),
            model = "m",
            session = session?.take(8),
        )

    fun head(
        key: String,
        rows: List<SessionPerfRow>,
        rates: ModelRates? = ModelRates(1.0, 0.1, 2.0),
        own: Path? = null,
    ): SessionHead = SessionHead(
        transcriptRoot = own,
        perfRows = SessionPerfSource { since ->
            SessionPerfWindow(rows.filter { it.ts >= since }, oldestHeldTs = rows.minOfOrNull { it.ts })
        },
        catalog = ModelCatalog(
            discoveryPrefix = "claude-$key--",
            models = listOf(ModelEntry("m", "M", contextWindow = 1_000, rates = rates)),
            defaultContextWindow = 1_000,
        ),
    )
}

internal class TestTranscripts(
    private val pages: (String, List<Path>, String?, Int) -> TranscriptLookup = { _, roots, _, _ ->
        TranscriptLookup.Missing
    },
    private val sends: (String, List<Path>, Set<String>) -> SentTexts = { _, roots, ids ->
        SentTexts(null, emptyMap(), ids, roots.map { it.resolve("projects").toString() })
    },
) : SessionTranscripts {
    override fun page(
        sessionId: String,
        roots: List<Path>,
        cursor: String?,
        limit: Int,
        cwd: String?,
    ): TranscriptLookup =
        pages(sessionId, roots, cursor, limit)

    override fun sentTexts(sessionId: String, roots: List<Path>, ids: Set<String>): SentTexts =
        sends(sessionId, roots, ids)
}
