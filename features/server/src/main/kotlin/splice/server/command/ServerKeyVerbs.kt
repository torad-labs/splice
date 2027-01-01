// NEW: server mode (docs/specs/server-mode.md, F1): `splice server key create|list|revoke|revoke-person`. A key is
// printed once, by `create`, and by nothing after it: the daemon keeps its hash, and `list` shows its prefix.
package splice.server.command

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.daemonclient.command.ControlAsk
import splice.daemonclient.command.ControlRequest
import splice.daemonclient.command.JSON_SWITCH
import splice.daemonclient.command.VerbArgsParser

internal class ServerKeyVerbs(private val ask: ControlAsk) {
    private val lines = ServerLines()

    /** `key create --person <email> [--name <name> | --device <name>] [--expires <duration>] [--json]` */
    fun create(args: List<String>): Int? {
        val flags = setOf(PERSON_FLAG, NAME_FLAG, EXPIRES_FLAG, DEVICE_FLAG)
        val parsed = VerbArgsParser(flags, setOf(JSON_SWITCH)).parse(args)
            ?.takeUnless { NAME_FLAG in it.values && DEVICE_FLAG in it.values }
            ?.takeIf { it.words.isEmpty() && PERSON_FLAG in it.values } ?: return null
        val body = buildJsonObject {
            parsed.values.forEach { (flag, value) -> put(flag.removePrefix("--"), value) }
        }
        return ask.managed(ControlRequest("POST", KEYS_PATH, body), JSON_SWITCH in parsed.switches) { lines.minted(it) }
    }

    /** `key list [--person <email>] [--json]` */
    fun list(args: List<String>): Int? {
        val parsed = VerbArgsParser(setOf(PERSON_FLAG), setOf(JSON_SWITCH)).parse(args)
            ?.takeIf { it.words.isEmpty() } ?: return null
        val query = parsed.values[PERSON_FLAG]?.let { "?person=${ask.segment(it)}" }.orEmpty()
        return ask.managed(ControlRequest("GET", KEYS_PATH + query), JSON_SWITCH in parsed.switches) { lines.keys(it) }
    }

    /** `key revoke <prefix>` */
    fun revoke(args: List<String>): Int? {
        val prefix = word(args) ?: return null
        return ask.managed(ControlRequest("DELETE", "$KEYS_PATH/${ask.segment(prefix)}")) { lines.revoked(it) }
    }

    /** `key revoke-person <email>`: offboarding, every key of one person at once. */
    fun revokePerson(args: List<String>): Int? {
        val person = word(args) ?: return null
        val revoked = ControlRequest("DELETE", "$PEOPLE_PATH/${ask.segment(person)}/keys")
        return ask.managed(revoked) { lines.revokedPerson(it) }
    }

    /** The one word a verb takes after its name; null for none, more than one, or a flag. */
    private fun word(args: List<String>): String? = args.singleOrNull()?.takeUnless { it.startsWith("--") }
}

internal const val KEYS_PATH = "/api/server/keys"
internal const val PEOPLE_PATH = "/api/server/people"
internal const val PERSON_FLAG = "--person"
private const val NAME_FLAG = "--name"
private const val EXPIRES_FLAG = "--expires"
private const val DEVICE_FLAG = "--device"
