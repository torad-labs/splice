// NEW: V4-132 — GET /api/accounts (FEATURES.md §6, §4.5 "All accounts, one screen"). Direct unit
// tests of the join, one level below the HTTP rig AuthAndAccountsRoutesTest uses for the routes
// around it: two heads sharing a credential path fold into one row with both head keys, an
// api-key command reports credential presence without invented quota, and a head with no pool still
// appears, `single_login: true`, from its /api/auth view alone.
package splice.accounts.pool

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.accounts.AccountHead
import splice.accounts.HeadAccountAnswerSource
import splice.accounts.HeadQuotaSource
import splice.accounts.signin.HeadRestart
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.head.ProviderAnswer
import splice.core.usage.QuotaReadFailure
import splice.core.usage.QuotaReadFailures
import splice.core.usage.QuotaReadReason
import splice.core.usage.QuotaView
import splice.core.usage.QuotaWindowView

class AccountsRouteTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `two heads sharing one credential path join into one row with both head keys`() = runBlocking {
        val poolAccount = HeadAccountView(
            "backup",
            false,
            true,
            true,
            "plus",
            HeadAccountQuota(
                fiveHour = HeadAccountWindow(10.0, 100L, 18_000L),
                sevenDay = HeadAccountWindow(5.0, 200L, 604_800L),
                observedAtEpochSeconds = 1_699_999_000L,
            ),
        )
        val pool = HeadAccountPoolView(selectedLabel = "backup", accounts = listOf(poolAccount), lastSwitch = null)
        val authPath = "/shared/backup.json"
        val heads = mapOf(
            "head-a" to oauthHead("head-a", pool, authPath),
            "head-b" to oauthHead("head-b", pool, authPath),
        )

        val body = json.parseToJsonElement(AccountsRoute(heads).accountsJson()).jsonObject
        val accounts = body["accounts"]!!.jsonArray
        assertEquals(1, accounts.size, "one credential path must be one row, not one per head")
        val row = accounts.single().jsonObject
        val riders = row["heads"]!!.jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("head-a", "head-b"), riders)
        assertEquals(18_000L, row["five_hour_window_seconds"]!!.jsonPrimitive.content.toLong())
        assertEquals(604_800L, row["seven_day_window_seconds"]!!.jsonPrimitive.content.toLong())
        assertEquals(1_699_999_000L, row["observed_at_epoch_seconds"]!!.jsonPrimitive.content.toLong())
    }

    @Test
    fun `a credential two heads share is pinned only on the head that pins it`() = runBlocking {
        val account = HeadAccountView(
            "backup",
            false,
            true,
            true,
            "plus",
            HeadAccountQuota(HeadAccountWindow(10.0, 100L, 18_000L), HeadAccountWindow(5.0, 200L, 604_800L), 1L),
        )
        val pinned = HeadAccountPoolView(
            selectedLabel = "backup",
            accounts = listOf(account),
            lastSwitch = null,
            pinnedLabel = "backup",
        )
        val free = HeadAccountPoolView(selectedLabel = "backup", accounts = listOf(account), lastSwitch = null)
        val path = "/shared/backup.json"
        // The first head to reach the row is the one that does NOT pin: its flag used to speak for both.
        val heads = mapOf("head-a" to oauthHead("head-a", free, path), "head-b" to oauthHead("head-b", pinned, path))

        val accounts = json.parseToJsonElement(AccountsRoute(heads).accountsJson()).jsonObject["accounts"]!!
        val row = accounts.jsonArray.single().jsonObject

        assertEquals(listOf("head-b"), row["pinned_heads"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    @Test
    fun `a joined credential uses each head's own account label and its newest answer`() = runBlocking<Unit> {
        for ((firstLabel, secondLabel) in listOf("one" to "two", "two" to "one")) {
            val account = HeadAccountView(firstLabel, true, true, true, null)
            val firstPool = HeadAccountPoolView(firstLabel, listOf(account), null)
            val secondPool = HeadAccountPoolView(secondLabel, listOf(account.copy(label = secondLabel)), null)
            var secondAnswer = ProviderAnswer(403, 200L)
            val heads = mapOf(
                "first" to oauthHead("first", firstPool, "/synthetic/shared.json").copy(
                    answers = HeadAccountAnswerSource { label ->
                        assertEquals(firstLabel, label)
                        ProviderAnswer(200, 100L)
                    },
                ),
                "second" to oauthHead("second", secondPool, "/synthetic/shared.json").copy(
                    answers = HeadAccountAnswerSource { label ->
                        assertEquals(secondLabel, label, "credential-path joining does not rename a head's account")
                        secondAnswer
                    },
                ),
            )
            val route = AccountsRoute(heads)
            val refusedBody = json.parseToJsonElement(route.accountsJson()).jsonObject
            val refused = refusedBody.getValue("accounts").jsonArray.single().jsonObject
            assertEquals("403", refused["last_refusal"]!!.jsonObject["status"]!!.jsonPrimitive.content)
            secondAnswer = ProviderAnswer(200, 300L)
            val acceptedBody = json.parseToJsonElement(route.accountsJson()).jsonObject
            val accepted = acceptedBody.getValue("accounts").jsonArray.single().jsonObject
            assertEquals(JsonNull, accepted["last_refusal"], "the newest answer clears the joined row's old refusal")
        }
    }

    @Test
    fun `api-key commands appear with credential presence and no invented plan windows`() = runBlocking {
        val heads = mapOf("keyed" to apiKeyHead("keyed"))

        val body = json.parseToJsonElement(AccountsRoute(heads).accountsJson()).jsonObject
        val row = body["accounts"]!!.jsonArray.single().jsonObject

        assertEquals("api-key", row["kind"]!!.jsonPrimitive.content)
        assertEquals("false", row.getValue("can_rename").jsonPrimitive.content)
        assertEquals("false", row.getValue("can_remove").jsonPrimitive.content)
        assertEquals(true, row["credential_present"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(listOf("keyed"), row["heads"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(JsonNull, row["five_hour_used_percent"])
        assertEquals(JsonNull, row["seven_day_used_percent"])
    }

    @Test
    fun `without a credential path a gateway row can only name a proved ref and cannot remove a file`() = runBlocking {
        val accounts = listOf("primary", "work").map { HeadAccountView(it, it == "primary", false, true, null) }
        val gateway = GatewayRoster(
            provider = "provider",
            pool = HeadAccountPoolView(null, accounts, null),
            descriptions = mapOf(
                "primary" to AuthDescription(true, "grok-oauth"),
                "work" to AuthDescription(true, "grok-oauth", mapOf(splice.core.auth.ACCOUNT_REF_FIELD to "deadbeef")),
            ),
            singleLogin = false,
        )
        val body = AccountsRoute(emptyMap()).accountsJson(
            emptyMap(),
            emptyList(),
            emptyMap(),
            gateway = listOf(gateway),
        )
        val rows = json.parseToJsonElement(body).jsonObject.getValue("accounts").jsonArray.map { it.jsonObject }
        assertEquals(listOf("false", "true"), rows.map { it.getValue("can_rename").jsonPrimitive.content })
        rows.forEach {
            assertEquals("false", it.getValue("can_remove").jsonPrimitive.content)
            assertEquals(JsonNull, it["edit_target"])
        }
    }

    @Test
    fun `a gateway login needs one provider and a real selector for edits without a head`() = runBlocking {
        val work = HeadAccountView("work", false, false, true, null)
        val auth = AuthDescription(true, "grok-oauth", mapOf("auth_path" to "/pool/work.json"))
        val roster = GatewayRoster(
            provider = "first",
            pool = HeadAccountPoolView(null, listOf(work), null),
            descriptions = mapOf("work" to auth),
            singleLogin = false,
        )
        suspend fun row(vararg sources: GatewayRoster): JsonObject {
            val body = AccountsRoute(emptyMap()).accountsJson(
                emptyMap(),
                emptyList(),
                emptyMap(),
                gateway = sources.toList(),
            )
            return json.parseToJsonElement(body).jsonObject.getValue("accounts").jsonArray.single().jsonObject
        }
        val unique = row(roster)
        assertEquals("work", unique.getValue("edit_target").jsonObject.getValue("id").jsonPrimitive.content)
        assertEquals("true", unique.getValue("can_remove").jsonPrimitive.content)
        val claude = roster.copy(descriptions = mapOf("work" to auth.copy(kind = "claude-account")))
        assertEquals("true", row(claude).getValue("can_remove").jsonPrimitive.content)
        assertEquals(JsonNull, row(claude, claude.copy(provider = "second"))["edit_target"])
        val ambiguous = row(roster, roster.copy(provider = "second"))
        assertEquals(JsonNull, ambiguous.getValue("edit_target"))
        assertEquals("false", ambiguous.getValue("can_remove").jsonPrimitive.content)
    }

    @Test
    fun `a head with no pool still appears, single_login true, read from its auth view`() = runBlocking {
        val heads = mapOf("solo" to oauthHeadNoPool("solo"))

        val body = json.parseToJsonElement(AccountsRoute(heads).accountsJson()).jsonObject
        val row = body["accounts"]!!.jsonArray.single().jsonObject

        assertEquals("true", row["single_login"]!!.jsonPrimitive.content)
        assertEquals("true", row["primary"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, row["label"])
        assertEquals(listOf("solo"), row["heads"]!!.jsonArray.map { it.jsonPrimitive.content })
    }

    // Oct 10, 2026: a command's first OAuth account is renamed like the accounts added after it, and removed when its
    // file is splice's own; a file the config shares with the vendor's CLI keeps its refusal.
    @Test
    fun `a first OAuth account offers rename, and remove only when its file is splice's own`() = runBlocking {
        val firsts = object : FirstAccounts {
            override fun name(kind: String, path: String) = "work".takeIf { path == "/own/codex.json" }
            override fun shared(kind: String, path: String) = path != "/own/codex.json"
        }
        fun head(key: String, path: String, present: Boolean = true) = base(key, "chatgpt-oauth").copy(
            auth = object : AuthProvider {
                override suspend fun credentials() = null
                override suspend fun describe() = AuthDescription(present, "chatgpt-oauth", mapOf("auth_path" to path))
            },
        )
        val heads = mapOf(
            "own" to head("own", "/own/codex.json"),
            "shared" to head("shared", "/home/.codex/auth.json"),
            "empty" to head("empty", "/own/empty.json", present = false),
        )

        val rows = json.parseToJsonElement(AccountsRoute(heads, firsts).accountsJson()).jsonObject["accounts"]!!
            .jsonArray.associateBy { it.jsonObject["heads"]!!.jsonArray.single().jsonPrimitive.content }
        val own = rows.getValue("own").jsonObject
        assertEquals("work", own["display_name"]!!.jsonPrimitive.content)
        assertEquals("true", own["can_rename"]!!.jsonPrimitive.content)
        assertEquals("true", own["can_remove"]!!.jsonPrimitive.content)
        assertEquals("primary", own["edit_target"]!!.jsonObject["id"]!!.jsonPrimitive.content)
        val shared = rows.getValue("shared").jsonObject
        // Labels only (Oct 12): an unnamed login reads splice's default, never "Primary", and is offered its one naming.
        assertEquals("Account", shared["display_name"]!!.jsonPrimitive.content)
        assertEquals("true", shared["label_default"]!!.jsonPrimitive.content)
        assertEquals("false", own["label_default"]!!.jsonPrimitive.content)
        assertEquals("true", shared["can_rename"]!!.jsonPrimitive.content)
        assertEquals("false", shared["can_remove"]!!.jsonPrimitive.content)
        val empty = rows.getValue("empty").jsonObject
        assertEquals("false", empty.getValue("can_rename").jsonPrimitive.content)
        assertEquals("false", empty.getValue("can_remove").jsonPrimitive.content)
    }

    // console live evidence, 2026-09-24: claudex/claude-grok/claude-kimi/claude-muse all read
    // five_hour_*/seven_day_*/plan null on /api/accounts while /api/usage carried real numbers for
    // the same heads — foldSingleLogin hard-coded the windows instead of reading the head's quota.
    @Test
    fun `a single-login head with a quota snapshot carries its plan, windows and observed_at`() = runBlocking {
        val quota = QuotaView(
            fiveHour = QuotaWindowView(usedPct = 42, resetsAt = 1_700_000_000L, observedAt = 1_699_999_000L),
            sevenDay = QuotaWindowView(usedPct = 50, resetsAt = 1_700_500_000L, observedAt = 1_699_999_000L),
            plan = "pro",
        )
        val heads = mapOf("solo" to oauthHeadNoPool("solo", quota))

        val body = json.parseToJsonElement(AccountsRoute(heads).accountsJson()).jsonObject
        val row = body["accounts"]!!.jsonArray.single().jsonObject

        assertEquals("pro", row["plan"]!!.jsonPrimitive.content)
        assertEquals(42.0, row["five_hour_used_percent"]!!.jsonPrimitive.content.toDouble())
        assertEquals(1_700_000_000L, row["five_hour_reset_epoch_seconds"]!!.jsonPrimitive.content.toLong())
        assertEquals(50.0, row["seven_day_used_percent"]!!.jsonPrimitive.content.toDouble())
        assertEquals(1_700_500_000L, row["seven_day_reset_epoch_seconds"]!!.jsonPrimitive.content.toLong())
        assertEquals(1_699_999_000L, row["observed_at_epoch_seconds"]!!.jsonPrimitive.content.toLong())
        // A quota the provider gave no length for says none: the console must not read a week into it.
        assertEquals(JsonNull, row["five_hour_window_seconds"])
        assertEquals(JsonNull, row["seven_day_window_seconds"])
    }

    // Operator report, 2026-09-29: a single login's long window printed 7 days whatever the provider said, because
    // the head's own QuotaView dropped the length the tracker had read and the console filled the gap with a week.
    @Test
    fun `a single-login head carries the window lengths its provider reported`() = runBlocking {
        val quota = QuotaView(
            fiveHour = QuotaWindowView(
                usedPct = 42,
                resetsAt = 1_700_000_000L,
                observedAt = 1_699_999_000L,
                windowSeconds = 18_000L,
            ),
            sevenDay = QuotaWindowView(
                usedPct = 9,
                resetsAt = 1_702_000_000L,
                observedAt = 1_699_999_000L,
                windowSeconds = 2_592_000L,
            ),
            plan = null,
        )
        val heads = mapOf("solo" to oauthHeadNoPool("solo", quota))

        val body = json.parseToJsonElement(AccountsRoute(heads).accountsJson()).jsonObject
        val row = body["accounts"]!!.jsonArray.single().jsonObject

        assertEquals(18_000L, row["five_hour_window_seconds"]!!.jsonPrimitive.content.toLong())
        assertEquals(2_592_000L, row["seven_day_window_seconds"]!!.jsonPrimitive.content.toLong())
    }

    @Test
    fun `a single-login head with no quota snapshot keeps every window and plan null`() = runBlocking {
        val heads = mapOf("solo" to oauthHeadNoPool("solo"))

        val body = json.parseToJsonElement(AccountsRoute(heads).accountsJson()).jsonObject
        val row = body["accounts"]!!.jsonArray.single().jsonObject

        assertEquals(JsonNull, row["plan"])
        assertEquals(JsonNull, row["five_hour_used_percent"])
        assertEquals(JsonNull, row["seven_day_used_percent"])
        assertEquals(JsonNull, row["observed_at_epoch_seconds"])
    }

    // Oct 12, 2026: Accounts names why a login reads "Not read". The reason and its time ride each row, a single-login
    // head's and a pooled login's alike, and a read that answers clears it.
    @Test
    fun `a login whose last limits read failed carries the reason and when, until a read answers`() = runBlocking {
        val account = HeadAccountView("backup", false, true, true, "plus", HeadAccountQuota())
        val pool = HeadAccountPoolView(selectedLabel = "backup", accounts = listOf(account), lastSwitch = null)
        val heads = mapOf("codex" to oauthHeadNoPool("codex"), "kimi" to oauthHead("kimi", pool, "/kimi/backup.json"))
        val failures = QuotaReadFailures()
        failures.outcome("codex", null).read(QuotaReadFailure(QuotaReadReason.NOT_ANSWERING, 1_700L))
        failures.outcome("kimi", "backup").read(QuotaReadFailure(QuotaReadReason.SIGNED_OUT, 1_800L))
        val route = AccountsRoute(heads, readFailures = failures)

        suspend fun failure(head: String) = json.parseToJsonElement(route.accountsJson()).jsonObject
            .getValue("accounts").jsonArray.map { it.jsonObject }
            .single { row -> row.getValue("heads").jsonArray.any { it.jsonPrimitive.content == head } }
            .getValue("last_read_failure")

        assertEquals("""{"reason":"not_answering","at_epoch_seconds":1700}""", failure("codex").toString())
        assertEquals("""{"reason":"signed_out","at_epoch_seconds":1800}""", failure("kimi").toString())
        failures.outcome("kimi", "backup").read(null)
        assertEquals(JsonNull, failure("kimi"))
    }

    private fun oauthHead(key: String, pool: HeadAccountPoolView, authPath: String): AccountHead =
        base(key, "chatgpt-oauth").copy(
            pool = HeadAccountPoolSource { pool },
            accountAuth = HeadAccountAuthSource {
                mapOf(
                    pool.accounts.single().label to AuthDescription(
                        true,
                        "chatgpt-oauth",
                        mapOf("auth_path" to authPath),
                    ),
                )
            },
        )

    private fun oauthHeadNoPool(key: String, quota: QuotaView? = null): AccountHead =
        base(key, "chatgpt-oauth").copy(quota = quota?.let { q -> HeadQuotaSource { q } })

    private fun apiKeyHead(key: String): AccountHead = base(key, "api-key")

    private fun base(key: String, authKind: String): AccountHead = AccountHead(
        key = key,
        auth = object : AuthProvider {
            override suspend fun credentials() = null
            override suspend fun describe() = AuthDescription(true, authKind, emptyMap())
        },
        restart = HeadRestart {},
    )
}
