package splice.accounts.pool

import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import splice.accounts.AccountHead
import splice.accounts.AccountHeadResolver
import splice.accounts.signin.HeadRestart
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider

class AccountResetTargetsTest {
    private class Allowances : HeadAccountPoolSource, HeadAccountResetSource {
        override var active = true
        private val left = linkedMapOf("native:personal" to 1, "work" to 2)

        override fun view(sessionId: String?) = HeadAccountPoolView(
            "work",
            left.keys.map { HeadAccountView(it, false, it == "work", true, null) },
            null,
        )

        override fun resetLabels() = left.keys.toList()

        override suspend fun resets(label: String) = left[label]?.let {
            LoginResets(label, listOf(LoginResetKind("weekly", "Weekly", it, 2, it > 0)))
        }

        override suspend fun reset(label: String, kind: String): LoginResetSpend? {
            val remaining = left[label] ?: return null
            left[label] = remaining - 1
            return LoginResetSpend(label, kind, RESET_SPENT, "Spent", remaining - 1)
        }
    }

    @Test
    fun `only a confirmed reset on the advertised active selector spends its allowance`() = testApplication {
        val pool = Allowances()
        val head = AccountHead(
            key = "team",
            auth = object : AuthProvider {
                override suspend fun credentials() = null
                override suspend fun describe() = AuthDescription(true, "client")
            },
            restart = HeadRestart {},
            pool = pool,
        )
        val resets = LimitResetRoutes(AccountHeadResolver { _, _ -> head })
        routing {
            get("/resets") { resets.list(call) }
            post("/reset") { resets.spend(call) }
        }
        suspend fun balances() = Json.parseToJsonElement(client.get("/resets").bodyAsText()).jsonObject
            .getValue("logins").jsonArray.associate {
                val row = it.jsonObject
                row.getValue("label").jsonPrimitive.content to
                    row.getValue("kinds").jsonArray.single().jsonObject.getValue("left").jsonPrimitive.content
            }
        suspend fun spend(label: String) = client.post("/reset") {
            setBody("""{"label":"$label","kind":"weekly"}""")
        }.status

        val roster = AccountsRoute(mapOf(head.key to head))
        val pools = Json.parseToJsonElement(roster.accountsJson()).jsonObject.getValue("head_pools").jsonObject
        val labels = pools.getValue("team").jsonObject.getValue("reset_labels").jsonArray
        assertEquals(listOf("native:personal", "work"), labels.map { it.jsonPrimitive.content })
        val before = balances()
        assertEquals(HttpStatusCode.NotFound, spend("personal"))
        pool.active = false
        assertEquals(HttpStatusCode.BadRequest, spend("work"))
        pool.active = true
        assertEquals(before, balances())
        assertEquals(HttpStatusCode.OK, spend("work"))
        assertEquals(mapOf("native:personal" to "1", "work" to "1"), balances())
    }
}
