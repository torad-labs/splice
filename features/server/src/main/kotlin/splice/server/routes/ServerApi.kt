// NEW: server mode (docs/specs/server-mode.md, F1, F3 and F4). The server's own operations on its keys, as
// each of its three doors asks them: the CLI through the control plane, the control plane itself, and an admin's key
// on the listener. One class per noun (a person's settings are PersonApi, a team's TeamApi), so a key is validated,
// minted, listed and revoked the same way whichever door asked, and each door only says the answer in its own shape.
package splice.server.routes

import io.ktor.http.HttpStatusCode
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.topology.ServerDurations
import splice.core.topology.identity.ServerOwnerIds
import splice.core.util.JsonScalars
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.server.audit.AuditActor
import splice.server.audit.CONTROL_ACTOR
import splice.server.audit.ServerAudit
import splice.server.caller.AdminAccess
import splice.server.keys.GrantRequest
import splice.server.keys.KeyImport
import splice.server.keys.KeyImportReader
import splice.server.keys.ServiceGrantReader
import splice.server.profile.DEVICE_SOURCE
import splice.server.profile.KeyIssue
import splice.server.profile.KeyRequest
import splice.server.profile.SIGNIN_SOURCE
import splice.server.profile.ServerKey
import splice.server.profile.ServerKeys
import splice.server.profile.ServerPeople
import splice.server.state.ServerStateWrite
import java.time.Duration
import java.time.Instant

/** What an operation answers: the JSON to send, or why it is refused. */
public sealed class ServerAnswer {
    public data class Done(val status: HttpStatusCode, val body: JsonObject) : ServerAnswer()

    public data class Refused(val status: HttpStatusCode, val why: String) : ServerAnswer()

    /** A body that is no JSON, such as a CSV report, of [contentType]. */
    public data class Text(val status: HttpStatusCode, val contentType: String, val text: String) : ServerAnswer()
}

public class KeyApi(
    private val keys: ServerKeys,
    private val log: LogSink,
    private val audit: ServerAudit? = null,
    private val people: ServerPeople? = null,
) {
    private val nameShape = Regex("""^[^\p{Cntrl}]{1,$NAME_MAX}$""")
    private val deviceShape = Regex("""^[a-z0-9][a-z0-9-]{0,${DEVICE_LABEL_MAX - 1}}$""")
    private val invalidOwner = refused("person must be an email or a plain owner ID such as docs-bot")

    /** Every key, or only [person]'s when one is named: `{"keys": [...]}`, no secret in it. */
    public fun list(person: String?): ServerAnswer {
        val who = person?.let { ServerOwnerIds.read(it) ?: return invalidOwner }
        val rows = keys.list(who)
        return done(buildJsonObject { put("keys", buildJsonArray { rows.forEach { add(row(it)) } }) })
    }

    /** Mints a key from `{"person": owner_id, "name"?: text, "expires"?: "30d", "device"?: name}` and answers it with
     *  the key, once. With `device` the key is for that machine of the person's own (DEVICE_SOURCE), which only this
     *  entry, the loopback control plane's, may issue. */
    public suspend fun create(body: JsonObject?, actor: String = CONTROL_ACTOR): ServerAnswer =
        create(body, AuditActor.Control(actor), ownMachine = true)

    internal suspend fun create(body: JsonObject?, actor: AuditActor, ownMachine: Boolean = false): ServerAnswer {
        val device = JsonScalars.str(body, DEVICE_FIELD)?.trim()
        return if (device == null) member(body, actor) else ownDevice(body, device, actor.takeIf { ownMachine })
    }

    /** A key for [device], a machine of the person's own. [actor] is null when the ask did not come from the gateway's
     *  own machine. */
    private suspend fun ownDevice(body: JsonObject?, device: String, actor: AuditActor?): ServerAnswer {
        val person = JsonScalars.str(body, PERSON)?.let(ServerOwnerIds::read)
        val expires = JsonScalars.str(body, "expires")
        val lifetime = expires?.let(ServerDurations::read)
        return when {
            actor == null -> refused(
                "a device key is issued on the gateway's own machine: run " +
                    "`splice server key create --person <owner-id> --device <name>` there",
            )
            person == null -> invalidOwner
            !deviceShape.matches(device) -> refused(
                "device must be 1 to $DEVICE_LABEL_MAX lowercase letters, digits or hyphens, " +
                    "starting with a letter or digit",
            )
            expires != null && lifetime == null -> refused("expires must be a duration such as 12h, 30d or 8w")
            ServiceGrantReader.read(body) != GrantRequest.Valid(null) -> refused("a device key is not a service key")
            else -> minted(
                KeyRequest(person, "device $device", lifetime, DEVICE_SOURCE, device),
                HttpStatusCode.Created,
                actor,
            )
        }
    }

    private suspend fun member(body: JsonObject?, actor: AuditActor): ServerAnswer {
        val person = JsonScalars.str(body, PERSON)?.let(ServerOwnerIds::read)
        val name = JsonScalars.str(body, "name")?.trim()?.takeIf(String::isNotEmpty)
        val expires = JsonScalars.str(body, "expires")
        val lifetime = expires?.let(ServerDurations::read)
        val scope = ServiceGrantReader.read(body)
        return when {
            person == null -> invalidOwner
            expires != null && lifetime == null -> refused("expires must be a duration such as 12h, 30d or 8w")
            name != null && !nameShape.matches(name) -> refused("name must be one line of at most $NAME_MAX characters")
            scope !is GrantRequest.Valid ->
                refused("service keys require kind = service and 1–32 distinct canonical allowed_targets")
            else -> minted(KeyRequest(person, name, lifetime, service = scope.grant), HttpStatusCode.Created, actor)
        }
    }

    /** Imports a hash from the local control plane. Identity mapping is listener-admin only. */
    public suspend fun importKey(body: JsonObject?, actor: String = CONTROL_ACTOR): ServerAnswer =
        importKey(body, AuditActor.Control(actor), admin = null)

    /** The listener supplies the same authority that admitted the authenticated administrator. */
    internal suspend fun importKey(body: JsonObject?, actor: AuditActor, admin: AdminAccess?): ServerAnswer {
        val asked = KeyImportReader.read(body) ?: return refused(
            "send a person (email or plain owner ID), a key prefix (4-64 ASCII letters, digits, _ or -) and its " +
                "SHA-256 hex hash; expires_at and revoked_at may be UTC times, and team, device and name " +
                "may be single-line labels; map_to_person is an optional owner ID",
        )
        val refusal = when {
            asked.mappedFrom == null -> null
            admin == null || admin.names(asked.person) -> ServerAnswer.Refused(
                HttpStatusCode.Forbidden,
                "map_to_person cannot name this owner",
            )
            people?.configured(asked.person) != true -> refused("map_to_person must name a configured person")
            asked.team != null -> refused("map_to_person uses the target's team; omit team")
            else -> null
        }
        return refusal ?: keepImport(asked, actor)
    }

    /** Keeps [asked]'s key, with its person on the team it names: the team is set first, so an import that sets no
     *  team keeps no key. One refused as held already, or by a worker that has retired, changes nothing. */
    private suspend fun keepImport(asked: KeyImport, actor: AuditActor): ServerAnswer {
        val held = ServerAnswer.Refused(HttpStatusCode.Conflict, "that key hash or prefix already exists")
        val refused = when {
            keys.retired -> ServerStateWrite.retired
            keys.holds(asked) -> held
            !teamSet(asked) -> ServerStateWrite.retired
            else -> null
        }
        if (refused != null) return refused
        val row = keys.importKey(asked) ?: return held
        return imported(row, asked, actor)
    }

    /** Records that [row] was imported as [asked], and answers it. */
    private suspend fun imported(row: ServerKey, asked: KeyImport, actor: AuditActor): ServerAnswer {
        audit?.record(
            actor,
            "key.import",
            row.person,
            buildJsonObject {
                put(KEY_PREFIX_FIELD, row.prefix)
                asked.mappedFrom?.let { put("mapped_from", it) }
                row.device?.let { put("device", it) }
                asked.team?.let { put("team", it) }
            },
        )
        val answer = buildJsonObject {
            row(row).forEach { (field, value) -> put(field, value) }
            asked.team?.let { put("team", it) }
        }
        return ServerAnswer.Done(HttpStatusCode.Created, answer)
    }

    /** Puts [asked]'s person on the team it names, when it names one; false when this worker has retired. */
    private suspend fun teamSet(asked: KeyImport): Boolean {
        val team = asked.team ?: return true
        return people == null || people.set(asked.person) { it.copy(team = team) } != null
    }

    /** [person]'s own key after their sign-in (F2): minted for [device] with the source `signin`, living [days],
     *  and answered with the key, once. */
    internal suspend fun signedIn(person: String, device: String, days: Int): ServerAnswer {
        val lifetime = Duration.ofDays(days.toLong()).toMillis()
        val request = KeyRequest(person, lifetimeMs = lifetime, source = SIGNIN_SOURCE, device = device)
        return minted(request, HttpStatusCode.OK, AuditActor.User(person))
    }

    private fun deviceConflict(held: ServerKey): ServerAnswer = ServerAnswer.Refused(
        HttpStatusCode.Conflict,
        "${held.person} already holds a live key for the device ${held.device} (${held.prefix}); " +
            "`splice server key revoke ${held.prefix}` retires it",
    )

    private suspend fun minted(request: KeyRequest, status: HttpStatusCode, actor: AuditActor): ServerAnswer {
        val minted = when (val issue = keys.issue(request)) {
            is KeyIssue.Created -> issue.key
            is KeyIssue.Held -> return deviceConflict(issue.row)
        }
        val how = request.device?.let {
            if (request.source == DEVICE_SOURCE) {
                " for their own device ${LogSafe.str(it)}"
            } else {
                " by a sign-in on the device ${LogSafe.str(it)}"
            }
        }.orEmpty()
        log("[server] key ${minted.row.prefix} issued to ${LogSafe.str(request.person)}$how\n")
        audit?.record(
            actor,
            "key.create",
            request.person,
            buildJsonObject {
                put(KEY_PREFIX_FIELD, minted.row.prefix)
                request.name?.let { put("name", it) }
                put("source", minted.row.source)
                minted.row.service?.describe(this)
            },
        )
        val answer = buildJsonObject {
            put("key", minted.reveal())
            row(minted.row).forEach { (field, value) -> put(field, value) }
        }
        return ServerAnswer.Done(status, answer)
    }

    /** Revokes the key [prefix] names; 404 when no key has that prefix. */
    public suspend fun revoke(prefix: String, actor: String = CONTROL_ACTOR): ServerAnswer =
        revoke(prefix, AuditActor.Control(actor))

    internal suspend fun revoke(prefix: String, actor: AuditActor): ServerAnswer {
        val key = keys.revoke(prefix)
            ?: return ServerAnswer.Refused(HttpStatusCode.NotFound, "no key has the prefix ${LogSafe.str(prefix)}")
        log("[server] key ${key.prefix} of ${LogSafe.str(key.person)} revoked\n")
        audit?.record(actor, "key.revoke", key.person, buildJsonObject { put(KEY_PREFIX_FIELD, key.prefix) })
        return done(row(key))
    }

    /** Offboarding: revokes every live key of [person] and answers how many, `{"person", "revoked": N}`. */
    public suspend fun revokePerson(person: String, actor: String = CONTROL_ACTOR): ServerAnswer {
        val who = ServerOwnerIds.read(person) ?: return invalidOwner
        val count = keys.revokePerson(who)
        log("[server] $count keys of ${LogSafe.str(who)} revoked\n")
        audit?.record(actor, "key.revoke_person", who, buildJsonObject { put("revoked", count) })
        return done(
            buildJsonObject {
                put(PERSON, who)
                put("revoked", count)
            },
        )
    }

    private fun row(key: ServerKey): JsonObject = buildJsonObject {
        put(KEY_PREFIX_FIELD, key.prefix)
        put(PERSON, key.person)
        put("name", key.name)
        put("source", key.source)
        put("device", key.device)
        put("created_at", Instant.ofEpochMilli(key.createdAt).toString())
        put("expires_at", key.expiresAt?.let(Instant::ofEpochMilli)?.toString())
        put("last_used_at", key.lastUsedAt?.let(Instant::ofEpochMilli)?.toString())
        put("revoked_at", key.revokedAt?.let(Instant::ofEpochMilli)?.toString())
        put("superseded_by", key.supersededBy)
        key.service?.describe(this)
    }

    private fun done(body: JsonObject): ServerAnswer = ServerAnswer.Done(HttpStatusCode.OK, body)

    private fun refused(why: String): ServerAnswer = ServerAnswer.Refused(HttpStatusCode.BadRequest, why)
}

// why: a key's name is a label an operator reads in a list ("laptop", "ci"); 64 characters hold any such label.
private const val NAME_MAX = 64

// why: a device's name is shown beside its sessions on the owner's other machines, as a host name is; 63 is a DNS
// label's length.
private const val DEVICE_LABEL_MAX = 63
private const val DEVICE_FIELD = "device"

private const val KEY_PREFIX_FIELD = "prefix"

internal const val PERSON = "person"
