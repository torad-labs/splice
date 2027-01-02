// NEW: Jan 2, 2027. What a mod's manifest says beyond its names: `hooks` (each event's limits), a tool's own settings,
// the worker that answers in place of code, and `config`, the settings an administrator fills. Read and checked here,
// and listed by the catalog; the docs say which of them this version acts on.
package splice.mods

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import splice.core.util.JsonScalars

internal const val MOD_HOOK_SETTINGS_FIELD: String = "hooks"
internal const val MOD_CONFIG_FIELD: String = "config"
private const val CONFIG_SECRET = "secret"
private const val TIMEOUT_S = "timeout_s"
private const val WORKER = "worker"

/** The timeout that ends a call before the provider's cached copy of the conversation goes cold. */
private const val CACHE_TIMEOUT = "cache"

private val hookEvents = setOf(
    "mod.start", "mod.stop", "session.start", "session.end", "launch.prepare", "sessions.list", "turn.start",
    "request.send", "request.tagged", "stream.event", "tool.call", "response.receive", "turn.complete", "ui.render",
    "command.run", "http.request",
)
private val spliceToolKeys = setOf("shown", "flow", TIMEOUT_S, "on_timeout", "keep_warm", "progress", WORKER)
private val configTypes = listOf("string", "number", "boolean", CONFIG_SECRET)
private val configName = Regex("[a-z][a-z0-9_]{0,39}")
private val configReference = Regex("""\$\{config\.([^}]*)}""")

/** Checks the settings in [manifest], adding a finding for each one that is not as the contract says. */
internal class ModSettingsRead(private val manifest: JsonObject, private val faults: ModFaults) {
    private val config = (manifest[MOD_CONFIG_FIELD] as? JsonObject).orEmpty()

    fun check() {
        val top = ModKeys(manifest, faults, "mod.json")
        top.named(MOD_CONFIG_FIELD).forEach(::setting)
        top.named(MOD_HOOK_SETTINGS_FIELD).forEach(::hook)
        val listed = mutableSetOf<String>()
        (manifest[MOD_TOOLS_FIELD] as? JsonArray).orEmpty().forEachIndexed { index, entry ->
            val name = JsonScalars.strIfString((entry as? JsonObject)?.get("name") ?: entry)
            val repeated = !listed.add(name)
            if (entry is JsonObject) {
                if (repeated) faults.add("$MOD_TOOLS_FIELD lists $name twice")
                tool("$MOD_TOOLS_FIELD entry ${index + 1}", entry)
            }
        }
    }

    private fun hook(event: String, settings: JsonObject) {
        if (event !in hookEvents) {
            val known = hookEvents.sorted().joinToString(", ")
            faults.add("$MOD_HOOK_SETTINGS_FIELD has $event, which is none of $known")
        }
        val where = "$MOD_HOOK_SETTINGS_FIELD's $event"
        val read = ModKeys(settings, faults, where)
        read.unknown(setOf(TIMEOUT_S, "on_failure", "order", WORKER))
        read.optionalWhole(TIMEOUT_S, least = 1)
        read.choice("on_failure", listOf("open", "closed"))
        read.optionalWhole("order")
        worker(where, settings)
    }

    private fun tool(where: String, tool: JsonObject) {
        val read = ModKeys(tool, faults, where)
        read.unknown(spliceToolKeys + setOf("name", MOD_ANSWERED_BY))
        val answered = read.choice(MOD_ANSWERED_BY, listOf(MOD_ANSWERED_BY_SPLICE, "harness"))
        if (answered != MOD_ANSWERED_BY_SPLICE) {
            val unused = tool.keys.intersect(spliceToolKeys)
            if (unused.isNotEmpty()) {
                val needed = "\"$MOD_ANSWERED_BY\": \"$MOD_ANSWERED_BY_SPLICE\""
                faults.add("$where sets ${unused.joinToString(", ")}, which needs $needed")
            }
        }
        read.choice("shown", listOf("named", "unnamed"))
        read.choice("flow", listOf("pause", "background", "return"))
        if (tool[TIMEOUT_S] != JsonPrimitive(CACHE_TIMEOUT)) read.optionalWhole(TIMEOUT_S, least = 1)
        read.choice("on_timeout", listOf("fail", "refuse", "background"))
        val warm = tool["keep_warm"]
        if (warm is JsonObject) warmth("$where's keep_warm", warm) else read.optionalBoolean("keep_warm")
        read.optionalBoolean("progress")
        worker(where, tool)
    }

    private fun warmth(where: String, warm: JsonObject) = with(ModKeys(warm, faults, where)) {
        unknown(setOf("before_s", "max"))
        optionalWhole("before_s", least = 1)
        optionalWhole("max", least = 1)
    }

    private fun worker(parent: String, owner: JsonObject) {
        val value = owner[WORKER] ?: return
        val where = "$parent's $WORKER"
        val worker = value as? JsonObject ?: return faults.add("$where is not an object")
        val read = ModKeys(worker, faults, where)
        when (read.string("kind")) {
            "http" -> {
                read.unknown(setOf("kind", "url", "auth"))
                read.string("url")?.let { address(where, it) }
                read.optionalString("auth")?.let { auth(where, it) }
            }
            "mcp" -> {
                read.unknown(setOf("kind", "server", "tool"))
                read.string("server")
                read.string("tool")
            }
            null -> Unit
            else -> faults.add("$where's kind is not http or mcp")
        }
    }

    private fun address(where: String, url: String) {
        val reachable = listOf("http://", "https://", "\${config.").any(url::startsWith)
        if (!reachable) faults.add("$where's url is not an http or https address")
        referred(where, url)
    }

    /** A key in a manifest would travel with the mod, so `auth` names a secret setting and never holds a value. */
    private fun auth(where: String, auth: String) {
        val name = configReference.matchEntire(auth)?.groupValues?.get(1)
        val type = (config[name] as? JsonObject)?.get("type")
        if (type != JsonPrimitive(CONFIG_SECRET)) {
            faults.add("$where's auth is not \${config.<name>} naming a secret that $MOD_CONFIG_FIELD lists")
        }
    }

    private fun referred(where: String, text: String) = configReference.findAll(text).map { it.groupValues[1] }
        .filterNot(config::containsKey)
        .forEach { faults.add("$where names the setting $it, which $MOD_CONFIG_FIELD does not list") }

    private fun setting(name: String, setting: JsonObject) {
        val where = "$MOD_CONFIG_FIELD's $name"
        if (!configName.matches(name)) {
            faults.add("$where is not named with a-z, 0-9 and _, starting with a letter, at most 40 characters")
        }
        val read = ModKeys(setting, faults, where)
        read.unknown(setOf("type", "description", "default"))
        if ("type" !in setting) faults.add("$where has no type")
        val type = read.choice("type", configTypes)
        read.optionalString("description")
        val default = setting["default"] ?: return
        when {
            type == CONFIG_SECRET -> faults.add("$where is a secret, so it takes no default")
            type in configTypes && !fits(type, default) -> faults.add("$where's default is not a $type")
        }
    }

    private fun fits(type: String?, value: JsonElement): Boolean = value is JsonPrimitive && when (type) {
        "string" -> value.isString
        "number" -> !value.isString && value.doubleOrNull != null
        else -> !value.isString && value.booleanOrNull != null
    }
}
