// Request-lifecycle-only gather mode (modes/gather): zero tools, zero UI. On a session's first turn (session_start),
// scans the workspace safely within tight bounds and returns a compact orientation brief as HookAnswer.AddContext,
// which splice attaches once and replays byte-for-byte across subsequent turns until compaction.
package splice.modes.gather

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.core.wire.HttpStatus
import splice.modes.api.Mode
import splice.modes.api.ModeAnswer
import splice.modes.api.ModeCall
import splice.modes.api.ModeHookAnswer
import splice.modes.api.ModeHookCall
import splice.modes.api.ModeHookMoment
import splice.modes.api.ModeHooks
import splice.modes.api.ModeRequest
import splice.modes.api.ModeResponse
import splice.modes.api.ModeRoute

private const val LAST_PATH = "/api/modes/gather/last"
private const val OUTCOME_ADDED = "added"
private const val OUTCOME_PASS = "pass"

/** The first request-lifecycle-only Splice Mod: runs on `session_start` with no tools and no UI. */
internal class GatherMode : Mode, ModeHooks {
    private val policy = GatherPolicy()
    private val scanner = GatherScanner(policy)
    private val brief = GatherBrief()
    private val records = GatherRecords()

    override fun answer(call: ModeCall): ModeAnswer =
        ModeAnswer.Error("gather is a request-lifecycle mode and declares no tool ${call.tool}")

    override val routes: List<ModeRoute> = listOf(ModeRoute("GET", LAST_PATH, ::lastGather))

    override fun hook(call: ModeHookCall): ModeHookAnswer {
        if (call.moment != ModeHookMoment.SESSION_START) return ModeHookAnswer.Pass
        val root = policy.canonicalRoot(call.session.folder) ?: return ModeHookAnswer.Pass
        val scan = scanner.scan(root, firstUserText(call.body))
        return if (!scan.hasSignal()) {
            records.save(call.store, recordOf(call.session.id, scan, 0, OUTCOME_PASS))
            ModeHookAnswer.Pass
        } else {
            val text = brief.render(scan)
            val bytes = text.toByteArray(Charsets.UTF_8).size
            records.save(call.store, recordOf(call.session.id, scan, bytes, OUTCOME_ADDED))
            ModeHookAnswer.AddContext(text)
        }
    }

    /** `GET /api/modes/gather/last[?session=<id>]`: returns the last gather metadata (never secrets). */
    private fun lastGather(request: ModeRequest): ModeResponse {
        val session = request.query["session"]?.takeIf(String::isNotBlank)
        val stored = records.read(request.store, session)
        return when {
            stored != null -> ModeResponse(HttpStatus.OK, stored)
            session != null -> ModeResponse(
                HttpStatus.NOT_FOUND,
                buildJsonObject { put("error", "no gather record for session $session") },
            )
            else -> ModeResponse(HttpStatus.OK, buildJsonObject { put("last", JsonNull) })
        }
    }

    private fun recordOf(session: String, scan: WorkspaceScan, briefBytes: Int, outcome: String): GatherRecord =
        GatherRecord(
            session = session,
            project = scan.projectName,
            counts = GatherRecord.Counts(
                briefBytes = briefBytes,
                filesScanned = scan.metrics.filesScanned,
                matchedFiles = scan.matchedPaths.size,
                elapsedMs = scan.metrics.elapsedMs,
            ),
            inventory = GatherRecord.Inventory(
                manifestsFound = scan.manifests.map { it.file },
                docsFound = scan.docs.map { it.file },
            ),
            outcome = outcome,
        )

    private fun firstUserText(body: JsonObject): String {
        val messages = body["messages"] as? JsonArray
        val firstUser = messages
            ?.firstOrNull { JsonScalars.str(it as? JsonObject, "role") == "user" } as? JsonObject
        val content = firstUser?.get("content")
        return when {
            content == null -> ""
            content !is JsonArray -> JsonScalars.str(content).orEmpty()
            else -> content.mapNotNull { block ->
                (block as? JsonObject)
                    ?.takeIf { JsonScalars.str(it, "type") == "text" }
                    ?.let { JsonScalars.str(it, "text") }
            }.joinToString("\n")
        }
    }
}
