// NEW: gpt-speed (docs/specs/gpt-speed.md, decisions 2 and 3) — `POST /hooks/speed/{head}`, the receiving end of the
// UserPromptSubmit hook a head signed in with ChatGPT carries (SpeedHook). The body is the hook JSON Claude Code pipes to
// the script: `session_id` and `prompt`. A /fast or /ultrafast sets that session's speed (SessionSpeeds) and is
// answered with a decision that stops the prompt, its reason the reply the person reads; any other prompt is answered
// `{}` and goes on to the model untouched.
//
// AS CODEX DOES (codex-rs tui chatwidget/service_tiers.rs, rust-v0.169.0): bare, a command turns its tier on, or back to
// standard when that tier is already on; `on` and `off` set it whatever it was, and `off` always means standard. Fast
// and Ultrafast replace each other. A tier the session's model does not offer is refused, naming the model and the
// tiers it does offer, and nothing changes. The session's model is its last turn's, or the head's pinned model before
// one.
//
// ALWAYS 200: a hook that errors would let the command through to the model as words. A refusal is a decision too.
package splice.launch.speed

import io.ktor.http.ContentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.client.speed.SpeedCommand
import splice.client.speed.SpeedCommands
import splice.core.json.SpliceJson
import splice.core.speed.Speed
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.JsonScalars
import splice.core.util.JsonWire
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.launch.LaunchHeads
import splice.launch.LaunchModelSelection
import splice.launch.recipe.LaunchSpeeds

/** The same shape the resume hook admits as a session id. */
private val SESSION_ID_SHAPE = Regex("[A-Za-z0-9_-]{1,128}")

// why: the reply to a command that puts a fast session back at standard speed.
private const val BACK_TO_STANDARD = "This session is back at standard speed."

public class SpeedHookRoute(
    private val heads: LaunchHeads,
    private val speeds: LaunchSpeeds,
    private val log: LogSink,
) {
    private val json = SpliceJson.ignoreUnknown

    /** Held from reading a session's speed to setting it, so of two toggles sent together the second undoes the first. */
    private val switching = Any()
    private val doorResolve = DoorSpeedResolve(heads, speeds)

    public suspend fun speed(call: ApplicationCall) {
        val key = call.parameters["head"].orEmpty()
        val body = call.receiveText()
        val answer = Cancellables.runCatchingCancellable { decide(key, body) }
            .getOrElse { failure ->
                HandledFailures.record("speed_hook.decide", failure, log)
                blocked("splice could not confirm this session's speed. Use on or off to set it explicitly.")
            }
        call.respondText(JsonWire.string(answer), ContentType.Application.Json)
    }

    /** The hook's answer to [body] on head [key]: `{}` for a prompt that is not a speed command, else a decision that
     *  stops it. Internal so the decision is tested without a socket. */
    internal fun decide(key: String, body: String): JsonObject {
        val input = Cancellables.runCatchingBestEffort { json.parseToJsonElement(body) as? JsonObject }
            .onFailure { HandledFailures.record("speed_hook.parse_body", it) }
            .getOrNull()
        val read = input?.get("speed_after_no_reply") as? JsonObject
        val hook = read ?: input
        val command = hook?.let { JsonScalars.str(it, "prompt") }?.let(SpeedCommands::parse)
            ?: return JsonObject(emptyMap())
        val session = JsonScalars.str(hook, "session_id").orEmpty()
        return synchronized(switching) { applyCommand(key, session, command, read != null) }
    }

    private fun applyCommand(key: String, session: String, command: SpeedCommand, reading: Boolean): JsonObject {
        val target = heads.byKey(key)
        val head = target?.spec
        val unchanged = "so nothing changed."
        return when {
            !SESSION_ID_SHAPE.matches(session) -> blocked("${command.name} found no session to set, $unchanged")
            reading -> observed(key, session, command, head != null)
            head != null -> {
                val model = speeds.sessions.lastModel(session)
                    ?: LaunchModelSelection.pinned(head.models.pinnedModel, target.catalog?.live())
                blocked(switched(key, session, model, command))
            }
            doorResolve.isDoor(key) -> decideDoor(session, command, unchanged)
            else -> blocked("${command.name} works on a head splice serves; this one is not, $unchanged")
        }
    }

    private fun observed(key: String, session: String, command: SpeedCommand, known: Boolean): JsonObject {
        val onDoor = doorResolve.isDoor(key)
        val match = if (onDoor) doorResolve.match(session, command, "speed unconfirmed.") else null
        return when {
            match == DoorSpeedMatch.PassThrough -> JsonObject(emptyMap())
            known || match is DoorSpeedMatch.Matched ->
                blocked("The reply was lost. This session currently runs at ${speeds.sessions.speedOf(session).title}.")
            else -> blocked("The original target is unavailable. This session's speed is unconfirmed.")
        }
    }

    private fun decideDoor(session: String, command: SpeedCommand, unchanged: String): JsonObject =
        when (val resolution = doorResolve.match(session, command, unchanged)) {
            is DoorSpeedMatch.Matched -> blocked(switched(resolution.catalogKey, session, resolution.model, command))
            DoorSpeedMatch.PassThrough -> JsonObject(emptyMap())
            is DoorSpeedMatch.Refused -> blocked(resolution.reason)
        }

    /** What [command] does to [session], whose model is [model], said as the person reads it. */
    private fun switched(key: String, session: String, model: String?, command: SpeedCommand): String {
        val now = speeds.sessions.speedOf(session)
        val wanted = wanted(command, now)
        return when {
            wanted == null -> {
                "${command.name} takes on, off or nothing: bare turns ${command.speed.title} on, or back to " +
                    "standard when it is on; on sets it; off is standard speed. " +
                    "This session's speed is unchanged (${now.title})."
            }
            wanted == Speed.STANDARD -> {
                set(key, session, Speed.STANDARD)
                if (now == Speed.STANDARD) "This session runs at standard speed." else BACK_TO_STANDARD
            }
            model == null ->
                "${LaunchModelSelection.PINNED_MODEL_UNAVAILABLE}; this session's speed is unchanged (${now.title})."
            else -> sped(key, session, model, command, now)
        }
    }

    private fun sped(key: String, session: String, model: String, command: SpeedCommand, now: Speed): String {
        val wanted = command.speed
        val tier = speeds.catalog.tierFor(key, model, wanted) ?: return refusal(key, model, wanted, now)
        set(key, session, wanted)
        return "This session now runs at ${SpeedCommands.costOf(wanted, tier)} " +
            "${command.name} again, or ${command.name} off, goes back to standard speed."
    }

    /** The speed [command] asks for when the session runs at [now], as Codex's commands toggle; null for an argument
     *  that is not on or off. */
    private fun wanted(command: SpeedCommand, now: Speed): Speed? = when (command.ask) {
        SpeedCommand.Ask.UNKNOWN -> null
        SpeedCommand.Ask.OFF -> Speed.STANDARD
        SpeedCommand.Ask.ON -> command.speed
        SpeedCommand.Ask.TOGGLE -> if (now == command.speed) Speed.STANDARD else command.speed
    }

    private fun refusal(key: String, model: String, wanted: Speed, now: Speed): String {
        val offered = speeds.catalog.tiersOf(key, model).mapNotNull { it.speed?.title }.distinct()
        val offers = if (offered.isEmpty()) "no speed but standard" else offered.joinToString(" and ")
        return "$model does not offer ${wanted.title}; it offers $offers. " +
            "This session's speed is unchanged (${now.title})."
    }

    private fun set(key: String, session: String, speed: Speed) {
        if (speeds.sessions.speedOf(session) == speed) return
        speeds.sessions.set(session, speed)
        log("[speed] ${LogSafe.str(key)}: session ${LogSafe.str(session)} now runs at ${LogSafe.str(speed.word)}\n")
    }

    private fun blocked(reason: String): JsonObject = buildJsonObject {
        put("decision", "block")
        put("reason", reason)
    }
}
