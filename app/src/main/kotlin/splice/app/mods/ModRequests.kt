package splice.app.mods

import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveText
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.app.mods.events.RequestAnnotations
import splice.app.mods.install.ModInstall
import splice.app.mods.install.ModRefusal
import splice.app.mods.install.ModSwitch
import splice.core.util.JsonScalars
import java.nio.file.InvalidPathException
import java.nio.file.Path

/** The management mutation bodies; invalid switches are refused rather than interpreted as disable or accept. */
internal object ModRequests {
    suspend fun install(call: ApplicationCall): ModInstall {
        val body = body(call, setOf("source", "link", "bunPath"))
        return ModInstall(
            source = absolute(string(body, "source") ?: throw ModRefusal("give the path to a mod folder or tarball")),
            linked = boolean(body, "link") ?: false,
            bunPath = string(body, "bunPath")?.let { absolute(it).toString() },
        )
    }

    suspend fun switch(call: ApplicationCall): ModSwitch {
        val body = body(call, setOf("enabled", "accept"))
        val enabled = boolean(body, "enabled") ?: throw ModRefusal("say whether to enable or disable the mod")
        val accept = boolean(body, "accept") ?: false
        if (accept && !enabled) throw ModRefusal("accepting changed files requires enabling the mod")
        return ModSwitch(enabled, accept)
    }

    private val opaque = Regex("[a-f0-9]{8}-[a-f0-9]{4}-4[a-f0-9]{3}-[89ab][a-f0-9]{3}-[a-f0-9]{12}")
    private val taxonomy = mapOf(
        "task" to setOf("code", "debug", "review", "test", "docs", "research", "other"),
        "phase" to setOf("plan", "implement", "verify", "revise", "other"),
        "role" to setOf("lead", "worker", "reviewer", "other"),
    )

    suspend fun annotations(call: ApplicationCall): RequestAnnotations {
        val body = body(call, taxonomy.keys + setOf("session_id", "episode_id"))
        fun id(key: String): String = string(body, key)?.takeIf(opaque::matches)
            ?: throw ModRefusal("give $key as a lowercase UUIDv4")
        val session = id("session_id")
        val episode = id("episode_id")
        if (session == episode) throw ModRefusal("use an independent episode_id")
        val tags = buildJsonObject {
            put("episode_id", episode)
            put("session_id", java.util.UUID.randomUUID().toString())
            for ((key, choices) in taxonomy) {
                val value = string(body, key)?.takeIf(choices::contains)
                    ?: throw ModRefusal("choose $key from ${choices.joinToString()}")
                put(key, value)
            }
        }
        return RequestAnnotations(session, tags)
    }

    private suspend fun body(call: ApplicationCall, fields: Set<String>): JsonObject {
        val body = JsonScalars.strictObjectOrNull(Json, call.receiveText())
            ?: throw ModRefusal("give a JSON object")
        if (!fields.containsAll(body.keys)) throw ModRefusal("this request takes only ${fields.joinToString()}")
        return body
    }

    private fun string(body: JsonObject, key: String): String? {
        val value = body[key] ?: return null
        return (value as? JsonPrimitive)?.takeIf { it.isString }?.content
            ?: throw ModRefusal("$key must be a string")
    }

    private fun boolean(body: JsonObject, key: String): Boolean? {
        val value = body[key] ?: return null
        return (value as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            ?: throw ModRefusal("$key must be true or false")
    }

    private fun absolute(raw: String): Path {
        val path = try {
            Path.of(raw)
        } catch (failure: InvalidPathException) {
            throw ModRefusal("give a valid absolute file path", cause = failure)
        }
        if (!path.isAbsolute) throw ModRefusal("give an absolute path on the daemon's machine")
        return path
    }
}
