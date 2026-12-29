// NEW: desktop-policy-console. The control plane's routes for Claude Desktop's policy, behind the management key:
//
//   GET   /api/desktop/policy   the policy as Settings draws it (DesktopPolicySettings.snapshot): each key the console
//                               sets, in its group, with splice's default, the value Desktop is given and the
//                               console's own; the keys splice holds itself; and whether Desktop has yet to read the
//                               last change, which it does only at launch
//   PATCH /api/desktop/policy   {"<key>": value | null, ...}: each value kept in the console's overrides, each null put
//                               back to the default. Name rejected keys alongside the applied ones. If none
//                               are valid, return 400 without writing or publishing anything.
//
// One change at a time: the overrides file is read, changed, written and published under one lock, off the request
// thread. No answer is kept by a cache.
package splice.app.control.api.desktop

import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.app.control.NoStoreReply
import splice.core.util.SafeFailureText
import splice.desktop.setup.DesktopOverrideRepair
import splice.desktop.setup.DesktopPolicySettings
import splice.desktop.setup.DesktopPolicyTarget
import splice.desktop.setup.PolicyOverridesRead
import splice.upstream.codemode.ProcessDispatchers
import java.io.IOException

/** The daemon's Desktop part, asked at each request; null while the daemon has not wired it. */
internal fun interface PolicyTargetSource {
    operator fun invoke(): DesktopPolicyTarget?
}

internal class DesktopPolicyRoutes(private val target: PolicyTargetSource) {
    private val settings = DesktopPolicySettings()
    private val mutation = Mutex()
    private val io = ProcessDispatchers().io()

    suspend fun read(call: ApplicationCall) {
        val desktop = target() ?: return notWired.send(call)
        val body = withContext(io) { snapshot(desktop, restart = desktop.restartPending() == true) }
        NoStoreReply(HttpStatusCode.OK, body).send(call)
    }

    suspend fun patch(call: ApplicationCall) {
        val desktop = target() ?: return notWired.send(call)
        val raw = call.receiveText()
        val repair = DesktopOverrideRepair(raw, call.request.queryParameters["repair"])
        val patch = settings.patch(raw)
            ?: return NoStoreReply(HttpStatusCode.BadRequest, refused("expected a JSON object of policy keys"))
                .send(call)
        patch.refusal()?.let { why ->
            val keys = JsonObject(patch.refused.mapValues { JsonPrimitive(it.value) })
            return NoStoreReply(HttpStatusCode.BadRequest, JsonObject(refused(why) + ("keys" to keys))).send(call)
        }
        val answer = mutation.withLock { withContext(io) { changed(desktop, patch, repair) } }
        answer.send(call)
    }

    /** [patch] kept and published, answered with the policy after it; or refused with nothing changed. */
    private suspend fun changed(
        desktop: DesktopPolicyTarget,
        patch: DesktopPolicySettings.Edits,
        repair: DesktopOverrideRepair,
    ): NoStoreReply {
        val store = desktop.policyLayers.overrides
            ?: return notWired
        val read = store.read()
        repair.conflict(store.file, (read as? PolicyOverridesRead.Unreadable)?.why)?.let {
            return NoStoreReply(HttpStatusCode.Conflict, it)
        }
        val held = (read as? PolicyOverridesRead.Held)?.values ?: JsonObject(emptyMap())
        val answer = saved(desktop, patch.applyTo(held), patch)
        return answer.copy(body = repair.report(answer.body))
    }

    /** Save and publish only the accepted changes, including explicit resets. */
    private suspend fun saved(
        desktop: DesktopPolicyTarget,
        values: JsonObject,
        patch: DesktopPolicySettings.Edits,
    ): NoStoreReply {
        try {
            desktop.policyLayers.overrides?.write(values)
        } catch (failure: IOException) {
            val why = "the Desktop policy was not saved: ${SafeFailureText.render(failure)}"
            return NoStoreReply(HttpStatusCode.InternalServerError, refused(why))
        }
        val published = try {
            desktop.publishPolicy(patch.reset)
        } catch (failure: IOException) {
            val why = "the policy is saved, but Claude Desktop was not given it: ${SafeFailureText.render(failure)}; " +
                "splice tries again the next time it publishes the configuration"
            return NoStoreReply(HttpStatusCode.InternalServerError, refused(why))
        }
        val restart = (published ?: 0) > 0 || desktop.restartPending() == true
        val count = published?.let(::JsonPrimitive) ?: JsonNull
        val result = buildJsonObject {
            put("published", count)
            put("applied", JsonArray(patch.applied.map(::JsonPrimitive)))
            if (patch.refused.isNotEmpty()) put("keys", JsonObject(patch.refused.mapValues { JsonPrimitive(it.value) }))
        }
        return NoStoreReply(HttpStatusCode.OK, JsonObject(snapshot(desktop, restart) + result))
    }

    private suspend fun snapshot(desktop: DesktopPolicyTarget, restart: Boolean): JsonObject {
        val read = desktop.policyLayers.overrides?.read() ?: PolicyOverridesRead.Held(JsonObject(emptyMap()), listOf())
        return settings.snapshot(desktop.policyLayers, read, restart, desktop.gatewayModels())
    }

    private val notWired: NoStoreReply
        get() = NoStoreReply(HttpStatusCode.ServiceUnavailable, refused(POLICY_NOT_WIRED))

    private fun refused(why: String): JsonObject = buildJsonObject { put("error", why) }
}

// What the routes answer before the daemon has wired its Desktop part.
private const val POLICY_NOT_WIRED = "splice desktop: the Desktop policy opens once the daemon's door is up"
