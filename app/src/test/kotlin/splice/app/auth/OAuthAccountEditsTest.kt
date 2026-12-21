package splice.app.auth

import io.ktor.client.request.patch
import io.ktor.client.request.setBody
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.patch
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.accounts.AccountEditRoutes
import splice.accounts.AccountHead
import splice.accounts.AccountHeadResolver
import splice.accounts.pool.AccountsRoute
import splice.accounts.pool.FirstAccounts
import splice.accounts.pool.HeadAccountAuthSource
import splice.accounts.pool.HeadAccountPoolSource
import splice.accounts.pool.HeadAccountPoolView
import splice.accounts.pool.HeadAccountView
import splice.accounts.signin.HeadRestart
import splice.app.control.RosterAccountNames
import splice.app.provider.ProviderLoginSpecs
import splice.auth.ConsoleAccountsImpl
import splice.auth.ConsoleAccountsTopology
import splice.auth.ConsoleLoginFlow
import splice.auth.LoginSessions
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.topology.AuthConfig
import splice.core.topology.AuthKind
import splice.core.topology.Dialect
import splice.core.topology.HeadConfig
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import splice.diagnostics.doctor.accounts.AccountRoster
import splice.oauth.OAuthAccountFiles
import splice.oauth.OAuthPrimaryAccount
import splice.usage.perf.NamedAccount
import java.nio.file.Files
import java.nio.file.Path

class OAuthAccountEditsTest {
    private val scheme = AuthKind.GrokOAuth

    private fun port(primary: Path): ConsoleAccountsImpl {
        val auth = AuthConfig(scheme.wire, file = primary.toString())
        val provider = ProviderConfig(dialect = Dialect.OPENAI_CHAT, baseUrl = "https://example.invalid", auth = auth)
        val topology = Topology(
            providers = mapOf("team" to provider),
            heads = mapOf("team" to HeadConfig("team", 3099, "team--")),
        )
        return ConsoleAccountsImpl(
            LoginSessions(flow = ConsoleLoginFlow(ProviderLoginSpecs())),
            topologies = ConsoleAccountsTopology { topology },
        )
    }

    private fun head(paths: Map<String, Path>): AccountHead {
        val accounts = paths.keys.map { HeadAccountView(it, it == "primary", it == "work", true, null) }
        return AccountHead(
            key = "team",
            auth = object : AuthProvider {
                override suspend fun credentials() = null
                override suspend fun describe() = AuthDescription(true, scheme.wire)
            },
            restart = HeadRestart {},
            pool = HeadAccountPoolSource { HeadAccountPoolView("work", accounts, null, pinnedLabel = "work") },
            accountAuth = HeadAccountAuthSource {
                paths.mapValues { AuthDescription(true, scheme.wire, mapOf("auth_path" to it.value.toString())) }
            },
        )
    }

    private fun roster(head: AccountHead): AccountsRoute = AccountsRoute(
        mapOf(head.key to head),
        object : FirstAccounts {
            private val names = OAuthPrimaryAccount()
            override fun name(kind: String, path: String) = names.name(scheme, Path.of(path))
            override fun addedName(kind: String, path: String, label: String) = names.name(scheme, Path.of(path), label)
            override fun shared(kind: String, path: String) = names.shared(scheme, Path.of(path))
        },
    )

    @Test
    fun `display edits on ref-less slots agree on reload and in request attribution without changing selectors`(
        @TempDir dir: Path,
    ) = testApplication {
        val primary = Files.writeString(dir.resolve("vendor.json"), "{}")
        val work = OAuthAccountFiles().writeLabeled(scheme, primary, "work", JsonObject(emptyMap()))
        val credential = Files.readString(work)
        val head = head(mapOf("primary" to primary, "work" to work))
        val edits = AccountEditRoutes(AccountHeadResolver { _, _ -> head }, { port(primary) })
        routing { patch("/api/auth/{head}/accounts/{label}") { edits.relabelAccount(call) } }
        suspend fun edit(slot: String, body: String) =
            client.patch("/api/auth/team/accounts/$slot") { setBody(body) }.status

        val display = "Back Up 東京".padEnd(48, 'x')
        assertEquals(HttpStatusCode.OK, edit("primary", """{"name":"  Work Team  "}"""))
        assertEquals(HttpStatusCode.OK, edit("work", """{"name":"  $display  "}"""))
        val refused = listOf(
            """{"name":" "}""",
            """{"name":"${display}x"}""",
            """{"name":"../other"}""",
            """{"name":false}""",
            """{"name":"Other","label":null}""",
            """{"name":null,"label":"move"}""",
        )
        for (bad in refused) {
            assertEquals(HttpStatusCode.BadRequest, edit("work", bad))
        }
        val ambiguous = "work?target_kind=pool&target_kind=native&target_id=work"
        assertEquals(HttpStatusCode.BadRequest, edit(ambiguous, """{"name":"Wrong target"}"""))
        val reloaded = roster(head)
        val rows = Json.parseToJsonElement(reloaded.accountsJson()).jsonObject.getValue("accounts").jsonArray
            .map { it.jsonObject }.associateBy { it.getValue("label").jsonPrimitive.content }
        assertEquals("Work Team", rows.getValue("primary").getValue("display_name").jsonPrimitive.content)
        assertEquals(display, rows.getValue("work").getValue("display_name").jsonPrimitive.content)
        assertEquals("team", rows.getValue("work").getValue("pinned_heads").jsonArray.single().jsonPrimitive.content)
        assertEquals("{}", Files.readString(primary))
        assertEquals(credential, Files.readString(work))

        val requests = RosterAccountNames(AccountRoster { roster(head).accountsJson() }, { null }).forHead("team")
        assertEquals(NamedAccount("primary", "Work Team"), requests.name("primary"))
        assertEquals(NamedAccount("work", display), requests.name("work"))
        assertNull(requests.name(display))
        assertEquals(display, reloaded.nameSnapshots.current()?.find("team", "work")?.label)
    }
}
