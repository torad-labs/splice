// NEW: Nov 13, 2026: a Claude login's limit resets, read and spent by splice when a person asks for one.
//
// Anthropic gives some Claude plans a few resets to spend. A Fable reset gives back the week's Fable usage and refills
// the 5-hour limit, a weekly reset refills the week, a full reset refills every limit, a 5-hour reset the 5-hour one.
// Claude Code offers them with /limit-reset. One evening every login on a machine ran out of Fable,
// and the turns held for it could only wait for Sunday or for a person to call a reset on each login by
// hand.
//
// This reads a login's resets the way Claude Code 2.1.325 reads them, beside its usage, and spends one the way it does,
// on the same grant: the first of that kind that can be used now. It spends one only when a person asks for that kind
// on that login, because a reset cannot be undone. A request whose answer did not confirm the spend is asked again with
// the same request id, also after a restart (UnconfirmedSpends), so asking twice never spends two.
package splice.auth.claude

import io.ktor.client.plugins.timeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import splice.accounts.pool.LoginResetKind
import splice.accounts.pool.LoginResetSpend
import splice.accounts.pool.LoginResets
import splice.accounts.pool.RESET_UNCONFIRMED
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.util.WallClock
import splice.oauth.AuthHttpClientFactory
import splice.usage.quota.CLAUDE_OAUTH_BETA
import splice.usage.quota.ClientUserAgent
import java.util.UUID

// why: Claude Code reads a login's resets beside its usage, at the usage address with these two switches.
private const val CLAUDE_RESETS_URL = "https://api.anthropic.com/api/oauth/usage?cedar_ember=1&skip_spend=1"

// why: Claude Code spends a reset at this address, under the organization the login's profile names.
private const val CLAUDE_RESET_ORGS_URL = "https://api.anthropic.com/api/organizations/"

// why: the last part of that address.
private const val CLAUDE_RESET_SPEND_PATH = "/reset_rate_limits"

// why: the program name Claude Code sends with every spend, the same word that names the block in the usage reply.
private const val CLAUDE_RESET_PROGRAM = "cedar_ember"

// why: Anthropic offers a login's resets to Claude Code in a terminal. A read that names another client, as Claude
// Desktop's sessions do (`local-agent`), is answered "surface" with no grants, whatever the login holds (Nov 21, 2026:
// every login read "no limit resets now (surface)" once Desktop's sessions were the newest client splice had seen).
private const val TERMINAL_CLIENT = "(external, cli)"

// why: Claude Code gives a spend 25 seconds before it calls the answer unconfirmed.
private const val CLAUDE_RESET_TIMEOUT_MS = 25_000L

// why: what an unconfirmed spend tells the person, since a second ask is safe.
private const val ASK_AGAIN = "Asking again sends the same request, so it is never spent twice."

// why: what a spend says when the login's profile names no organization to spend the reset under.
private const val NO_ORGANIZATION = "Anthropic's profile of this login names no organization."

// why: what a spend says when its request id cannot be kept: a reset sent without it could be spent twice.
private const val CANNOT_KEEP =
    "splice could not keep a record of this reset on this computer, so it asked for none. Run splice doctor."

// why: the sentence for a login whose token Anthropic refused, said wherever a read or a spend meets it.
private const val TOKEN_REFUSED = "Anthropic refused this login's token; sign it in again."

/** One login's resets as Anthropic answered, or the sentence that says why they could not be read. */
private sealed class ResetRead {
    data class Read(val block: ResetsBlock) : ResetRead()

    data class Refused(val outcome: String, val said: String) : ResetRead()
}

/** Reads and spends a Claude login's limit resets with that login's own OAuth token. Never logs or keeps a token. */
public class ClaudeLimitResets(
    private val userAgent: ClientUserAgent,
    private val log: LogSink,
    // The spend whose answer has not confirmed it, by login and kind, held from before its request is sent: the next
    // ask for that login and kind sends the same grant and id, so Anthropic counts the two as one request (Claude Code
    // keeps its id the same way), even when the usage read no longer lists that grant as usable because it was spent.
    private val unconfirmed: UnconfirmedSpends,
    private val client: AuthClient = AuthClient(AuthHttpClientFactory()::create),
    private val clock: WallClock = WallClock(System::currentTimeMillis),
) {
    private val json = Json
    private val answered = setOf("reset", "already_used", "not_limited", "cooldown", "ineligible", "unavailable")

    // One spend at a time: two overlapping asks would each draw a request id, and Anthropic would count two resets.
    private val spending = Mutex()

    /** The resets [token]'s login holds, one row per kind it has, for [label]. */
    public suspend fun read(label: String, token: String): LoginResets = when (val read = fetch(token)) {
        is ResetRead.Refused -> LoginResets(label, refusal = read.said)
        is ResetRead.Read -> rows(label, read.block)
    }

    /** Spends one reset of [kind] on [token]'s login, when it has one it can use now. */
    public suspend fun spend(label: String, token: String, kind: String): LoginResetSpend = spending.withLock {
        Cancellables.runCatchingCleanup { spendNow(label, token, kind) }.getOrElse { failure ->
            HandledFailures.record("auth.claude_limit_resets.keep_spend", failure, log)
            LoginResetSpend(label, kind, "failed", CANNOT_KEEP)
        }
    }

    private suspend fun spendNow(label: String, token: String, kind: String): LoginResetSpend {
        val asked = LoginResetSpend(label, kind, RESET_UNCONFIRMED, "")
        val pending = pending("$label:$kind", token)
        return when {
            pending != null -> claim(asked, token, pending)
            else -> when (val read = fetch(token)) {
                is ResetRead.Refused -> LoginResetSpend(label, kind, read.outcome, read.said)
                is ResetRead.Read -> spendFrom(asked, token, read.block)
            }
        }
    }

    /** The unconfirmed spend under [key], while [token] is still its holder's. A label can pass to another account,
     *  which can neither spend that grant nor settle it, so that account starts afresh. A holder that cannot be read
     *  now keeps the spend: dropping it could spend a second reset. */
    private suspend fun pending(key: String, token: String): PendingSpend? {
        val sent = unconfirmed[key] ?: return null
        val holder = holder(token)
        if (holder == null || holder == sent.holder) return sent
        unconfirmed.settle(key)
        return null
    }

    private suspend fun spendFrom(asked: LoginResetSpend, token: String, block: ResetsBlock): LoginResetSpend {
        val (label, kind) = asked
        val grants = block.grants.filter { it.offered && it.kind == kind }
        val target = grants.firstOrNull { it.usable(clock()) }
        val holder = if (block.eligible && target != null) holder(token) else null
        return when {
            !block.eligible -> LoginResetSpend(label, kind, "ineligible", ResetWords.notOffered(block.ineligibleReason))
            target == null ->
                LoginResetSpend(label, kind, "not_now", ResetWords.notNow(kind, grants, block.cooldownUntil, clock()))
            holder == null -> LoginResetSpend(label, kind, "refused", NO_ORGANIZATION)
            else -> claim(asked, token, PendingSpend(holder, target.id, UUID.randomUUID().toString()))
        }
    }

    private fun rows(label: String, block: ResetsBlock): LoginResets {
        if (!block.eligible) {
            return LoginResets(label, offered = false, notOffered = ResetWords.notOffered(block.ineligibleReason))
        }
        val now = clock()
        val kinds = block.grants.filter(ResetGrant::offered).groupBy(ResetGrant::kind).map { (kind, grants) ->
            val usable = grants.firstOrNull { it.usable(now) }
            LoginResetKind(
                kind = kind,
                name = ResetKinds.name(kind),
                left = grants.sumOf(ResetGrant::resetsLeft),
                total = grants.sumOf(ResetGrant::resetsTotal),
                usableNow = usable != null,
                notNow = if (usable == null) ResetWords.notNow(kind, grants, block.cooldownUntil, now) else null,
                endsAt = usable?.endsAt,
            )
        }
        return LoginResets(label, kinds = kinds.sortedBy { ResetKinds.all.indexOf(it.kind) })
    }

    private suspend fun fetch(token: String): ResetRead = Cancellables.runCatchingCancellable {
        client.open().use { http ->
            val response = http.get(CLAUDE_RESETS_URL) { signed(this, token, beta = true) }
            when (response.status) {
                HttpStatusCode.OK ->
                    json.decodeFromString<ResetsDocument>(response.bodyAsText()).resets
                        ?.let { ResetRead.Read(it) }
                        ?: ResetRead.Refused("not_offered", "Anthropic's usage reply for this login lists no resets.")
                else -> refusedRead(response.status)
            }
        }
    }.getOrElse { failure ->
        log("[resets] reading a login's resets failed (${failure::class.simpleName})\n")
        ResetRead.Refused("failed", "Anthropic could not be reached for this login's resets.")
    }

    private fun refusedRead(status: HttpStatusCode): ResetRead.Refused = when (status) {
        HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden -> ResetRead.Refused("refused", TOKEN_REFUSED)
        HttpStatusCode.TooManyRequests ->
            ResetRead.Refused("rate_limited", "Anthropic asked splice to read this login less often; try in a minute.")
        else -> ResetRead.Refused("failed", "Anthropic answered HTTP ${status.value} when its resets were read.")
    }

    private suspend fun holder(token: String): ResetHolder? = Cancellables.runCatchingCancellable {
        client.open().use { http ->
            val response = http.get(CLAUDE_PROFILE_URL) { signed(this, token, beta = false) }
            if (response.status != HttpStatusCode.OK) return@use null
            val profile = json.decodeFromString<OrgProfile>(response.bodyAsText())
            profile.organization?.uuid?.takeIf(String::isNotBlank)?.let { ResetHolder(profile.account?.uuid, it) }
        }
    }.getOrElse { failure ->
        log("[resets] reading a login's organization failed (${failure::class.simpleName})\n")
        null
    }

    /** Spends [pending] for the login and kind [asked] names, held as unconfirmed until an answer confirms it. */
    private suspend fun claim(asked: LoginResetSpend, token: String, pending: PendingSpend): LoginResetSpend {
        val key = "${asked.label}:${asked.kind}"
        val askedBefore = unconfirmed[key] != null
        unconfirmed.keep(key, pending)
        val body = buildJsonObject {
            put("program", CLAUDE_RESET_PROGRAM)
            put("grant_id", pending.grant)
            put("request_id", pending.requestId)
        }.toString()
        val answer = Cancellables.runCatchingCancellable {
            client.open().use { http ->
                val response = http.post(CLAUDE_RESET_ORGS_URL + pending.holder.org + CLAUDE_RESET_SPEND_PATH) {
                    signed(this, token, beta = true)
                    contentType(ContentType.Application.Json)
                    setBody(body)
                    timeout { requestTimeoutMillis = CLAUDE_RESET_TIMEOUT_MS }
                }
                ResetClaim(response.status, response.bodyAsText())
            }
        }.getOrElse { failure ->
            // A spend whose answer never came may have been spent: said as unconfirmed, and asked again with this id.
            log("[resets] a spend request got no answer (${failure::class.simpleName})\n")
            null
        }
        val spend = spent(asked, answer)
        // A refusal to take this ask (401, 403, 429) settles nothing about an earlier send of it that got no answer:
        // that one may have been spent, so its id is kept until Anthropic says what became of it.
        val settled = spend.outcome in answered || (!askedBefore && spend.outcome != RESET_UNCONFIRMED)
        if (settled) {
            // One that cannot be cleared is asked under its old id next time, which spends nothing.
            HandledFailures.recordResult(
                Cancellables.runCatchingCleanup { unconfirmed.settle(key) },
                "auth.claude_limit_resets.settle_spend",
                log,
            )
        }
        return spend
    }

    private fun spent(asked: LoginResetSpend, claim: ResetClaim?): LoginResetSpend {
        if (claim == null) return asked.copy(said = "Anthropic's answer did not arrive. $ASK_AGAIN")
        return when (claim.status) {
            HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden ->
                asked.copy(outcome = "refused", said = TOKEN_REFUSED)
            HttpStatusCode.TooManyRequests ->
                asked.copy(outcome = "rate_limited", said = "Anthropic asked to wait before another reset request.")
            HttpStatusCode.OK -> answeredSpend(asked, claim.body)
            else -> asked.copy(said = "Anthropic answered HTTP ${claim.status.value}. $ASK_AGAIN")
        }
    }

    /** Anthropic's answer to a spend, read field by field as Claude Code reads it: a field of a shape it did not expect
     *  reads as absent and never unreads the rest. Claude Code reads `reason` as one word that may be null and lets any
     *  field fall back; splice read `reason` as a list and failed the whole answer on any field it did not expect,
     *  and on Nov 14, 2026 a reset Anthropic spent was said to be unconfirmed. A body that is not a JSON object reads
     *  as no result, and so as unconfirmed. */
    private fun spendAnswer(body: String): SpendAnswer {
        val answer = try {
            json.parseToJsonElement(body) as? JsonObject
        } catch (failure: SerializationException) {
            HandledFailures.record("auth.claude_limit_resets.parse_spend", failure, log)
            null
        } ?: return SpendAnswer()
        val text = { element: JsonElement? -> (element as? JsonPrimitive)?.takeIf(JsonPrimitive::isString)?.content }
        val word = { key: String -> text(answer[key]) }
        val words = { key: String -> (answer[key] as? JsonArray).orEmpty().mapNotNull(text) }
        return SpendAnswer(
            result = word("result"),
            reason = word("reason") ?: words("reason").firstOrNull(),
            resetsLeft = (answer["resets_left"] as? JsonPrimitive)?.intOrNull?.takeIf { it >= 0 },
            cleared = words("cleared"),
            cooldownUntil = word("cooldown_until"),
        )
    }

    private fun answeredSpend(asked: LoginResetSpend, body: String): LoginResetSpend {
        val answer = spendAnswer(body)
        val name = ResetKinds.name(asked.kind)
        val result = answer.result?.takeIf { it in answered } ?: RESET_UNCONFIRMED
        if (result == RESET_UNCONFIRMED) {
            log("[resets] a spend's answer named no result splice knows: ${LogSafe.str(answer.result ?: "none")}\n")
        }
        val said = said(name, result, answer)
        return asked.copy(outcome = result, said = said, left = answer.resetsLeft, cleared = answer.cleared)
    }

    /** What a person reads of a spend Anthropic answered with [result]. */
    private fun said(name: String, result: String, answer: SpendAnswer): String = when (result) {
        "reset" -> "Spent a $name." + answer.resetsLeft?.let { " $it left." }.orEmpty()
        "already_used" -> "Anthropic says that $name was already used."
        "not_limited" -> "Anthropic did not spend it: this login is not at a limit a $name clears."
        "cooldown" ->
            "Anthropic did not spend it: resets are cooling down" + ResetWords.until(answer.cooldownUntil) + "."
        "ineligible" ->
            "Anthropic did not spend it. " + ResetWords.notOffered(answer.reason)
        "unavailable" -> "Anthropic did not spend it: resets are unavailable for this login now."
        else -> "Anthropic did not confirm the reset. $ASK_AGAIN"
    }

    private fun signed(request: HttpRequestBuilder, token: String, beta: Boolean) {
        request.header("Authorization", "Bearer $token")
        if (beta) request.header("anthropic-beta", CLAUDE_OAUTH_BETA)
        request.header("Accept", "application/json")
        userAgent.latest()?.let { request.header("User-Agent", terminal(it)) }
    }

    /** [agent] with Claude Code's terminal named as its client: `claude-cli/2.1.328 (external, cli)`. */
    private fun terminal(agent: String): String = "${agent.substringBefore('(').trim()} $TERMINAL_CLIENT"

    private data class ResetClaim(val status: HttpStatusCode, val body: String)
}
