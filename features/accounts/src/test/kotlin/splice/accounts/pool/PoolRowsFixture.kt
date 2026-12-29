// The /api/accounts rows of one ChatGPT head's pool, by label; every login is synthetic.
package splice.accounts.pool

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import splice.accounts.AccountHead
import splice.accounts.signin.HeadRestart
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider

/** [described] is each login's own description, by label. */
internal suspend fun poolRows(
    accounts: List<HeadAccountView>,
    described: Map<String, AuthDescription>,
    nowSeconds: Long,
): Map<String, JsonObject> {
    val head = AccountHead(
        key = "claudex",
        auth = object : AuthProvider {
            override suspend fun credentials() = null
            override suspend fun describe() = AuthDescription(true, "chatgpt-oauth", emptyMap())
        },
        restart = HeadRestart {},
        pool = HeadAccountPoolSource { HeadAccountPoolView("primary", accounts, null) },
        accountAuth = HeadAccountAuthSource { described },
    )
    val body = Json.parseToJsonElement(AccountsRoute(mapOf(head.key to head)).accountsJson(nowSeconds)).jsonObject
    return body.getValue("accounts").jsonArray.map { it.jsonObject }
        .associateBy { it.getValue("label").jsonPrimitive.content }
}
