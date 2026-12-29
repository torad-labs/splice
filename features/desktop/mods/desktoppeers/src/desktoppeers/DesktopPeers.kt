package desktoppeers

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import splice.modes.api.Mode
import splice.modes.api.ModeAnswer
import splice.modes.api.ModeCall
import splice.modes.api.ModeCaller
import splice.modes.api.ModeHookAnswer
import splice.modes.api.ModeHookCall
import splice.modes.api.ModeHookMoment
import splice.modes.api.ModeHooks
import splice.modes.api.ModeSession
import java.io.IOException

/** Global door extension. Neither a project-folder grant nor a client-supplied tool argument selects the sender. */
internal class DesktopPeers(
    private val projects: Projects = Projects(),
    private val mail: Mailbox = Mailbox(PeerClient()),
) : Mode, ModeHooks {
    private val offeredName = "mcp__desktoppeers__mail"

    private fun project(session: ModeSession): Project? =
        if (session.caller == ModeCaller.DESKTOP) projects.find(session.id) else null

    override fun hook(call: ModeHookCall): ModeHookAnswer {
        if (call.moment != ModeHookMoment.REQUEST) return ModeHookAnswer.Pass
        val tools = call.body["tools"] as? JsonArray ?: return ModeHookAnswer.Pass
        val tool = tools.map { it.jsonObject }.singleOrNull { Fields.text(it, "name") == offeredName }
            ?: return ModeHookAnswer.Pass
        val project = project(call.session)
        val updated = when {
            project == null -> tools - tool
            !mail.pending(project, call.store) -> return ModeHookAnswer.Pass
            else -> {
                // A fixed signal, never sender-controlled content or an extra user turn.
                val description = "New peer mail: read inbox, then ack. " + Fields.text(tool, "description").orEmpty()
                val notice = JsonObject(tool + ("description" to JsonPrimitive(description)))
                tools.map { if (it == tool) notice else it }
            }
        }
        return ModeHookAnswer.Rewrite(JsonObject(call.body + ("tools" to JsonArray(updated))))
    }

    override fun answer(call: ModeCall): ModeAnswer {
        if (call.tool != "mail") return ModeAnswer.Error("Unknown Project tool")
        return try {
            val project = project(call.session) ?: return ModeAnswer.Error(
                "Open the Project chat in Desktop. Splice checks its live process on every request.",
            )
            ModeAnswer.Text(mail.answer(project, call.store, call.input).toString())
        } catch (failure: MailFailure) {
            ModeAnswer.Error(failure.message.orEmpty())
        } catch (failure: IOException) {
            ModeAnswer.Error("Peer I/O failed (${failure.javaClass.simpleName}). Check status before retrying a send.")
        }
    }
}
