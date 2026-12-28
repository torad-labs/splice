// NEW: desktop-harnesses. The control plane's routes for which program each Claude Desktop session runs on, behind
// the management key:
//
//   GET   /api/desktop/harnesses   the harness map as Settings and Accounts draw it (DesktopHarnessRouteOps.snapshot):
//                                  each family with a choice, its harness now and who chose it, every prefix's switch,
//                                  and whether the daemon must start again for a change to apply
//   PATCH /api/desktop/harnesses   {"<family>": {"harness"?: id, "enabled"?: bool} | null, ...}: each edit kept as the
//                                  console's choice, each null put back to the default, and the whole map written to
//                                  `<state>/desktop-harnesses.json` at once. An unknown family, harness or field, or a
//                                  value not of its kind, refuses the whole body with 400; a file splice can't read
//                                  offers a backed-up repair with 409 and is left as it is until approved
//
// One change at a time: the file is read, changed and written under one lock, off the request thread, and answered
// after the lock is let go. No answer is kept by a cache.
package splice.desktop.harness

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.util.JsonScalars
import splice.core.util.SafeFailureText
import splice.desktop.setup.DesktopOverrideRepair
import splice.upstream.codemode.ProcessDispatchers
import java.io.IOException

/** The daemon's harness map, asked at each request; null while the daemon has not wired it. */
public fun interface HarnessTargetSource {
    public operator fun invoke(): HarnessTarget?
}

public class DesktopHarnessRoutes(private val target: HarnessTargetSource) {
    private val ops = DesktopHarnessRouteOps()
    private val mutation = Mutex()
    private val io = ProcessDispatchers().io()

    public suspend fun read(call: ApplicationCall) {
        val desktop = target() ?: return reply(call, unwired())
        val body = withContext(io) { ops.snapshot(desktop, desktop.harnesses.file.read()) }
        reply(call, Answer(HttpStatusCode.OK, body))
    }

    public suspend fun patch(call: ApplicationCall) {
        val desktop = target() ?: return reply(call, unwired())
        val raw = call.receiveText()
        val repair = DesktopOverrideRepair(raw, call.request.queryParameters["repair"])
        val body = JsonScalars.strictObjectOrNull(Json, raw)
            ?: return reply(call, Answer(HttpStatusCode.BadRequest, refused("expected a JSON object of families")))
        val answer = when (val patch = ops.parse(body)) {
            is HarnessPatch.Refused -> {
                val families = JsonObject(patch.families.mapValues { JsonPrimitive(it.value) })
                Answer(HttpStatusCode.BadRequest, JsonObject(refused(patch.why) + ("families" to families)))
            }
            is HarnessPatch.Changes -> mutation.withLock {
                withContext(io) { changed(desktop, patch, repair) }
            }
        }
        reply(call, answer)
    }

    /** [patch] kept and the map written, answered with the map after it; or refused with nothing changed. */
    private fun changed(
        desktop: HarnessTarget,
        patch: HarnessPatch.Changes,
        repair: DesktopOverrideRepair,
    ): Answer {
        val harnesses = desktop.harnesses
        val read = harnesses.file.read()
        repair.conflict(harnesses.file.file, (read as? HarnessFileRead.Unreadable)?.why)?.let {
            return Answer(HttpStatusCode.Conflict, it)
        }
        val held = harnesses.choicesOf(read)
        val choices = ops.changed(held, harnesses.states(held), patch)
        try {
            harnesses.save(choices)
        } catch (failure: IOException) {
            val why = "the Desktop harnesses were not saved: ${SafeFailureText.render(failure)}"
            return Answer(HttpStatusCode.InternalServerError, repair.report(refused(why)))
        }
        return Answer(HttpStatusCode.OK, repair.report(ops.snapshot(desktop, harnesses.file.read())))
    }

    /** A status and the body it is answered with. */
    private data class Answer(val status: HttpStatusCode, val body: JsonObject)

    private fun refused(why: String): JsonObject = buildJsonObject { put("error", why) }

    private fun unwired(): Answer = Answer(HttpStatusCode.ServiceUnavailable, refused(HARNESSES_NOT_WIRED))

    private suspend fun reply(call: ApplicationCall, answer: Answer) {
        call.response.headers.append("Cache-Control", "no-store")
        call.respondText(answer.body.toString(), ContentType.Application.Json, answer.status)
    }
}

// What the routes answer before the daemon has wired its Desktop part.
private const val HARNESSES_NOT_WIRED = "splice desktop: the Desktop harnesses open once the daemon's door is up"
