// Oct 27, 2026: a console login must add an account and never replace one, and must not refuse to start because
// sessions are running. The goal, as the person at the console sees it: Sign in and Sign in
// again on a Claude Code login card, like + Add account, end with one more account the command can use. The login the
// command's running sessions use stays exactly as it was and stays the selected one, nothing refuses because sessions
// run, an account the command already holds answers Already added, and an attempt leaves no credential behind once it
// ends, however it ends.
//
// Everything runs as the daemon wires it (ClaudeLoginWiring, the control server's own routes) on a temporary home. Two
// things stand in for what cannot run here: `claude auth login`, a script that never reaches Anthropic and signs in the
// account its plan names, and the provider's profile call, which proves which account a token belongs to.
@file:OptIn(ExperimentalCoroutinesApi::class)

package splice.app.auth.claude

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.contentType
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.accounts.claude.ClaudeAccountIdentity
import splice.accounts.signin.LoginStatus
import splice.app.ModelsWiring
import splice.app.control.ControlAuth
import splice.app.control.ControlServer
import splice.app.control.HeadSources
import splice.app.control.ManagedHead
import splice.app.control.UsageWarning
import splice.app.control.UsageWarningSource
import splice.app.control.controlServerServing
import splice.app.control.fixture
import splice.app.provider.ProviderLoginSpecs
import splice.app.provider.ServedTarget
import splice.app.provider.ServedTargets
import splice.auth.ConsoleAccountsImpl
import splice.auth.ConsoleAccountsTopology
import splice.auth.ConsoleLoginFlow
import splice.auth.LoginSessions
import splice.auth.claude.ClaudeAccount
import splice.auth.claude.ClaudeAccountFolders
import splice.auth.claude.ClaudeAccountsArm
import splice.auth.claude.ClaudeAccountsSource
import splice.auth.claude.ClaudeCredentialProfiles
import splice.auth.claude.ClaudeIdentityRefresh
import splice.auth.claude.ClaudeLoginArm
import splice.auth.claude.ClaudeLoginLocations
import splice.auth.claude.ClaudeLoginWiring
import splice.auth.claude.ClaudeProfileCall
import splice.client.ClaudeLogins
import splice.client.wrap.ClaudeToRun
import splice.client.wrap.WrapStateRead
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.auth.CredentialKey
import splice.core.config.UserHome
import splice.core.head.Head
import splice.core.head.HeadHealth
import splice.diagnostics.logs.HeadLogSource
import splice.head.compact.CompactView
import splice.head.compact.HeadCompactSource
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.process.LaunchOwners
import splice.topology.TopologyLoader
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.RateLimitView
import splice.usage.quota.UsageView
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.LockSupport
import kotlin.time.Duration.Companion.minutes

private const val HEAD = "claude"
private const val HEAD_PORT = 3104
private const val WAIT_MS = 20_000L
private const val POLL_MS = 20L
private val ENDED = setOf("signed_in", "live_after_restart", "failed")

// The stand-in for `claude auth login --claudeai`. It prints the browser address Claude Code prints, then does what the
// plan file beside it says: "ok <account>" signs that account in at once, as the browser finishing does; "paste" signs in
// the account whose code is pasted; "fail <account>" writes a sign-in and exits as a failed login does; "wait <account>"
// writes a sign-in and never finishes. It writes where Claude Code writes: CLAUDE_CONFIG_DIR, else $HOME/.claude.
private val FAKE_CLAUDE = """
    #!/bin/sh
    set -- ¤(cat "¤(dirname "¤0")/plan")
    step="¤1"; account="¤2"
    dir="¤{CLAUDE_CONFIG_DIR:-¤HOME/.claude}"
    if [ "¤step" != paste ]; then
      mkdir -p "¤dir"
      printf '{"claudeAiOauth":{"accessToken":"synthetic.%s.%s","refreshToken":"r","expiresAt":4000000000000}}' "¤account" "¤¤" > "¤dir/.credentials.json"
      printf '{"oauthAccount":{"accountUuid":"%s","emailAddress":"%s@example.invalid"}}' "¤account" "¤account" > "¤dir/.claude.json"
    fi
    echo "Opening your browser to sign in."
    echo "https://claude.com/cai/oauth/authorize?code=true&fixture=1"
    if [ "¤step" = paste ]; then
      IFS= read -r account || exit 1
      mkdir -p "¤dir"
      printf '{"claudeAiOauth":{"accessToken":"synthetic.%s.%s","refreshToken":"r","expiresAt":4000000000000}}' "¤account" "¤¤" > "¤dir/.credentials.json"
      printf '{"oauthAccount":{"accountUuid":"%s","emailAddress":"%s@example.invalid"}}' "¤account" "¤account" > "¤dir/.claude.json"
    fi
    if [ "¤step" = fail ]; then exit 1; fi
    if [ "¤step" = wait ]; then exec sleep 120; fi
    exit 0
""".trimIndent().replace('¤', '$') + "\n"

private val TOPOLOGY = """
    [providers.native]
    dialect = "anthropic-passthrough"
    base_url = "https://api.anthropic.com"
    [providers.native.auth]
    kind = "client"
    [heads.$HEAD]
    provider = "native"
    port = $HEAD_PORT
    discovery_prefix = "synthetic--"
""".trimIndent() + "\n"

class ClaudeConsoleSignInAddsTest {
    @TempDir
    lateinit var root: Path

    private lateinit var rig: Rig

    @BeforeEach
    fun up() {
        rig = Rig(root)
    }

    @AfterEach
    fun down() {
        rig.close()
    }

    @Test
    fun `Sign in on the Claude Code login card adds an account while sessions on the head, unknown and direct run`() {
        rig.close()
        val place = root.resolve("registry")
        // The daemon finds a session's launch record under the process's own home, so the whole test runs on this one.
        UserHome.within(place.resolve("home")) {
            rig = Rig(place)
            rig.sessions("head", "unknown", "direct")

            rig.plan("paste")
            val first = rig.signIn("claude", code = "uuid-first")
            rig.plan("ok uuid-second")
            val second = rig.signIn("claude")

            assertEquals("signed_in", first.state, "the card's Sign in: $first")
            assertEquals("signed_in", second.state, "the card's Sign in again: $second")
            assertEquals(setOf("uuid-first", "uuid-second"), rig.accountUuids(), "both are the command's accounts now")
        }
    }

    @Test
    fun `the login running sessions use is untouched byte for byte, and the login it has selected stays selected`() {
        rig.login(rig.nativeDir, rig.nativeDir.resolve(".claude.json"), "uuid-live")
        val before = rig.live()
        val saved = Files.createDirectories(rig.paths.stateDir.resolve("claude-logins"))
        Files.copy(rig.nativeDir.resolve(".credentials.json"), saved.resolve("work.credentials.json"))
        Files.writeString(saved.resolve("selected"), "work")
        val store = ClaudeLogins(saved)
        assertEquals("work", store.selected(), "an earlier splice saved the live login and selected it")

        rig.plan("ok uuid-new")
        val added = rig.signIn("claude")

        assertEquals("signed_in", added.state, added.toString())
        assertEquals(before, rig.live(), "the live login did not change")
        assertEquals("work", store.selected(), "the selected login is still the one sessions use")
        assertEquals(setOf("uuid-new"), rig.accountUuids())
    }

    @Test
    fun `an account the command already holds answers Already added, and nothing changes`() {
        rig.plan("ok uuid-added")
        assertEquals("signed_in", rig.signIn("claude").state)
        rig.login(rig.nativeDir, rig.home.resolve(".claude.json"), "uuid-own")
        val accounts = rig.accounts()
        val before = rig.live()

        rig.plan("ok uuid-added")
        val again = rig.signIn("claude")
        rig.plan("ok uuid-own")
        val own = rig.signIn("claude")

        assertEquals(Triple("failed", "already_added", accounts.single().label), again.outcome(), "$again")
        assertEquals(Triple("failed", "already_added", "claude"), own.outcome(), "the claude login holds it: $own")
        assertEquals(accounts.map { it.label to it.identity }, rig.accounts().map { it.label to it.identity })
        assertEquals(before, rig.live())
        assertEquals(emptyList<String>(), rig.pendingLeft())
    }

    @Test
    fun `an account whose own login was removed from splice is added by signing it in`() {
        rig.login(rig.nativeDir, rig.home.resolve(".claude.json"), "uuid-own")
        val before = rig.live()
        rig.removeOwnLogin()

        rig.plan("ok uuid-own")
        val own = rig.add()

        assertEquals("signed_in", own.state, "the removed login no longer holds it: $own")
        assertEquals(setOf<String?>("uuid-own"), rig.accountUuids(), "it is the command's account now")
        assertEquals(before, rig.live(), "Claude Code's own login did not change")
    }

    @Test
    fun `a completed sign-in leaves no scratch folder and no credential behind`() {
        val before = rig.live()
        rig.plan("ok uuid-card")
        val card = rig.signIn("claude")
        rig.plan("ok uuid-tile")
        val tile = rig.add()

        assertEquals(listOf("signed_in", "signed_in"), listOf(card.state, tile.state), "$card / $tile")
        assertEquals(emptyList<String>(), rig.pendingLeft())
        assertEquals(before, rig.live())
    }

    @Test
    fun `a failed sign-in leaves no scratch folder and no credential behind`() {
        val before = rig.live()
        rig.plan("fail uuid-gone")

        val card = rig.signIn("claude")
        val tile = rig.add()

        assertEquals(listOf("not_completed", "not_completed"), listOf(card.kind, tile.kind), "$card / $tile")
        assertEquals(emptyList<String>(), rig.pendingLeft())
        assertEquals(before, rig.live())
        assertEquals(emptySet<String>(), rig.accountUuids())
    }

    @Test
    fun `an expired sign-in leaves no scratch folder and no credential behind`() {
        val before = rig.live()
        rig.plan("wait uuid-late")
        val card = rig.startCard("claude")
        val tile = rig.startTile()
        rig.awaitCard(card) { it.state == "waiting" }
        rig.awaitTile(tile) { it.state == "waiting" }

        rig.scheduler.advanceTimeBy(10.minutes.inWholeMilliseconds + 1_000L)

        val cardEnd = rig.awaitCard(card) { it.state in ENDED }
        val tileEnd = rig.awaitTile(tile) { it.state in ENDED }
        assertEquals(listOf("expired", "expired"), listOf(cardEnd.kind, tileEnd.kind), "$cardEnd / $tileEnd")
        assertEquals(emptyList<String>(), rig.pendingLeft())
        assertEquals(before, rig.live())
    }

    @Test
    fun `a cancelled sign-in leaves no scratch folder and no credential behind`() {
        val before = rig.live()
        rig.plan("wait uuid-stopped")
        val card = rig.startCard("claude")
        val tile = rig.startTile()
        rig.awaitCard(card) { it.state == "waiting" }
        rig.awaitTile(tile) { it.state == "waiting" }

        rig.stopDaemon()

        val cardEnd = rig.awaitCard(card) { it.state in ENDED }
        val tileEnd = rig.awaitTile(tile) { it.state in ENDED }
        assertEquals(listOf("cancelled", "cancelled"), listOf(cardEnd.kind, tileEnd.kind), "$cardEnd / $tileEnd")
        assertEquals(emptyList<String>(), rig.pendingLeft())
        assertEquals(before, rig.live())
    }

    @Test
    fun `only an explicit Claude head or provider can break a tie between client providers`() {
        val second = FIRST_PARTY.replace("providers.$PROVIDER", "providers.second")
        val explicit = FIRST_PARTY.replace("providers.$PROVIDER", "providers.claude")
        val head = """
            [heads.claude]
            provider = "$PROVIDER"
            port = $HEAD_PORT
            discovery_prefix = "synthetic--"
        """.trimIndent()

        fun cards(name: String, config: String): List<JsonObject> = Rig(root.resolve(name), config).use { setup ->
            setup.login(setup.nativeDir, setup.home.resolve(".claude.json"), "uuid-own")
            setup.cards()
        }

        assertTrue(cards("ambiguous", FIRST_PARTY + second).isEmpty())
        val provider = cards("explicit", FIRST_PARTY + explicit).single()
        assertEquals(HEAD, provider.getValue("provider").jsonPrimitive.content)
        val legacy = cards("legacy", FIRST_PARTY + explicit + head).single()
        assertEquals(PROVIDER, legacy.getValue("provider").jsonPrimitive.content)
        assertEquals(HEAD, legacy.getValue("heads").jsonArray.single().jsonPrimitive.content)
        val proxy = PROVIDER_TOPOLOGY.replace("providers.$PROVIDER", "providers.claude")
        assertTrue(cards("reserved", FIRST_PARTY + proxy).isEmpty())
    }

    @Test
    fun `a provider-only native card adds a different account and edits each login by its own stable target`() {
        rig.close()
        val target = ServedTarget(providerTarget(), "providers.$PROVIDER", command = HEAD)
        rig = Rig(root.resolve("first-party"), FIRST_PARTY, ServedTargets { listOf(target) })
        rig.login(rig.nativeDir, rig.home.resolve(".claude.json"), "uuid-own")
        val before = rig.live()
        val saved = Files.createDirectories(rig.paths.stateDir.resolve("claude-logins/native"))
        Files.copy(rig.nativeDir.resolve(".credentials.json"), saved.resolve("work.credentials.json"))

        val card = rig.cards().single()
        assertEquals(PROVIDER, card.getValue("provider").jsonPrimitive.content)
        assertEquals("native", card.getValue("edit_target").jsonObject.getValue("kind").jsonPrimitive.content)
        assertEquals("work", card.getValue("display_name").jsonPrimitive.content)
        rig.plan("paste")
        val same = rig.signInByKey(PROVIDER, "uuid-own")
        assertEquals(Triple("failed", "already_added", HEAD), same.outcome())
        assertTrue(rig.accountsOf(PROVIDER).isEmpty())

        rig.plan("ok uuid-spare")
        val added = rig.signIn(HEAD)
        assertEquals("signed_in", added.state, added.toString())
        val id = requireNotNull(added.label)
        assertEquals("uuid-spare", rig.accountsOf(PROVIDER).single().identity?.uuid)
        assertEquals(200, rig.rename(PROVIDER, id, "pool", "office"))
        assertEquals("office", rig.accountsOf(PROVIDER).single().displayName)
        rig.login(rig.nativeDir, rig.home.resolve(".claude.json"), "uuid-spare")
        assertTrue(rig.cards().isEmpty(), "the existing managed account has no second native card")
        rig.login(rig.nativeDir, rig.home.resolve(".claude.json"), "uuid-own")
        assertEquals(409, rig.removeByKey(PROVIDER, HEAD, kind = null).first)
        assertEquals(200, rig.rename(PROVIDER, HEAD, "native", "home"))
        assertEquals("home", rig.cards().single().getValue("display_name").jsonPrimitive.content)
        assertEquals(200, rig.removeByKey(PROVIDER, HEAD, kind = "native").first)
        assertTrue(rig.cards().isEmpty())
        assertEquals(id, rig.accountsOf(PROVIDER).single().label)
        assertEquals(200, rig.removeByKey(PROVIDER, id).first)

        rig.plan("paste")
        val replacement = rig.signInByKey(PROVIDER, "uuid-own")
        assertEquals("signed_in", replacement.state, replacement.toString())
        assertEquals("uuid-own", rig.accountsOf(PROVIDER).single().identity?.uuid)
        assertEquals(before, rig.live(), "neither account edit may change Claude Code's own files")
    }

    @Test
    fun `a custom client can add its own account without claiming Claude Code's account`() {
        rig.close()
        val target = ServedTarget(providerTarget(), "providers.$PROVIDER", command = HEAD)
        rig = Rig(root.resolve("proxy"), PROVIDER_TOPOLOGY, ServedTargets { listOf(target) })
        rig.login(rig.nativeDir, rig.home.resolve(".claude.json"), "uuid-own")
        val before = rig.live()
        assertTrue(rig.cards().isEmpty())
        rig.plan("paste")
        val added = rig.signInByKey(PROVIDER, "uuid-own")
        assertEquals("signed_in", added.state, added.toString())
        assertEquals("uuid-own", rig.accountsOf(PROVIDER).single().identity?.uuid)
        assertEquals(409, rig.removeByKey(PROVIDER, HEAD, kind = "native").first)
        assertEquals(before, rig.live())
    }

    // With no head the console names the provider. Its key is also where the provider's turns read added logins.
    @Test
    fun `a provider served with no head adds an account by its key, and removes it by its key`() {
        rig.close()
        val target = ServedTarget(providerTarget(), "providers.$PROVIDER")
        rig = Rig(root.resolve("provider"), PROVIDER_TOPOLOGY, ServedTargets { listOf(target) })
        rig.plan("paste")

        val added = rig.signInByKey(PROVIDER, code = "uuid-provider")

        assertEquals("signed_in", added.state, added.toString())
        val account = rig.accountsOf(PROVIDER).single()
        assertEquals("uuid-provider", account.identity?.uuid, "filed under the provider's key, where its turns read it")
        val (status, body) = rig.removeByKey(PROVIDER, account.label)
        assertEquals(200, status, body)
        assertEquals(emptyList<ClaudeAccount>(), rig.accountsOf(PROVIDER), "removed by the provider's key")
        assertEquals(404, rig.removeByKey("nobody", account.label).first, "a name nothing serves is unknown")
    }

    // The console names Claude's card `claude` when its list carries no Claude provider, and its Sign out sends no
    // target for a login with no native place. On a provider with no head the sign-in answered 404 and Sign out 409,
    // saying the label named a native login place it never named.
    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `on a provider with no head, Sign in on claude adds an account, and Sign out with no target removes it`() {
        rig.close()
        val target = ServedTarget(providerTarget(), "providers.$PROVIDER", command = HEAD)
        rig = Rig(root.resolve("provider-claude"), PROVIDER_TOPOLOGY, ServedTargets { listOf(target) })
        rig.plan("paste")

        val added = rig.signInByKey(HEAD, code = "uuid-by-command")

        assertEquals("signed_in", added.state, added.toString())
        val account = rig.accountsOf(PROVIDER).single()
        assertEquals("uuid-by-command", account.identity?.uuid, "filed under the provider's key")
        val (status, body) = rig.removeByKey(HEAD, account.label, kind = null)
        assertEquals(200, status, body)
        assertEquals(emptyList<ClaudeAccount>(), rig.accountsOf(PROVIDER), "signed out with no target")
    }

    @Test
    fun `Cancel ends the sign-in, and Sign in again on the same card starts a new one`() {
        rig.plan("wait uuid-stopped")
        val stopped = rig.startCard("claude")
        rig.awaitCard(stopped) { it.state == "waiting" }

        val cancelled = rig.cancelCard(stopped)

        assertEquals("failed" to "cancelled", cancelled.state to cancelled.kind, "$cancelled")
        assertEquals(cancelled, rig.awaitCard(stopped) { it.state in ENDED }, "the card reads the same end")
        assertEquals(emptyList<String>(), rig.pendingLeft())
        rig.plan("ok uuid-again")
        val again = rig.signIn("claude")
        assertEquals("signed_in", again.state, again.toString())
        assertEquals(setOf<String?>("uuid-again"), rig.accountUuids())
    }

    @Test
    fun `Sign in again on a card whose sign-in is still open starts a new sign-in instead of refusing`() {
        rig.plan("wait uuid-walked-away")
        val walkedAway = rig.startCard("claude")
        rig.awaitCard(walkedAway) { it.state == "waiting" }

        rig.plan("ok uuid-again")
        val again = rig.signIn("claude")

        assertEquals("signed_in", again.state, again.toString())
        assertTrue("uuid-again" in rig.accountUuids(), rig.accountUuids().toString())
    }
}

/** One status a sign-in answered: through the route the console polls, or the add tile's port. */
private data class Seen(
    val id: String?,
    val state: String?,
    val kind: String?,
    val reason: String?,
    val label: String?,
) {
    fun outcome() = Triple(state, kind, label)

    companion object {
        fun of(body: String): Seen {
            val json = Json.parseToJsonElement(body).jsonObject
            val field = { name: String -> (json[name] as? JsonPrimitive)?.contentOrNull }
            val reason = field("failure_reason") ?: field("error")
            return Seen(field("id"), field("state"), field("failure_kind"), reason, field("label"))
        }

        fun of(status: LoginStatus) =
            Seen(status.id, status.state.wire, status.failureKind?.wire, status.failureReason, status.label)
    }
}

/** A daemon's Claude login machinery on a temporary home, wired as the daemon wires it, behind its own control server. */
private class Rig(
    root: Path,
    topologyText: String = TOPOLOGY,
    served: ServedTargets = ServedTargets { emptyList() },
) : AutoCloseable {
    val home: Path = root.resolve("home")
    val paths = StatePaths(baseOverride = home.resolve(".splice").resolve("state"), homeDir = home)
    val nativeDir: Path = home.resolve(".claude")

    // The daemon's own scope runs on virtual time, so a sign-in's ten minutes can pass in a moment.
    val scheduler = TestCoroutineScheduler()
    private val daemon = CoroutineScope(SupervisorJob() + StandardTestDispatcher(scheduler))
    private val probes = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bin: Path = root.resolve("bin")
    private val arm: ClaudeLoginArm
    private val control: ControlServer
    private val key: String
    private val client = HttpClient(CIO) { expectSuccess = false }
    private val running = mutableListOf<Process>()

    init {
        Files.createDirectories(bin)
        val claude = bin.resolve("claude")
        Files.writeString(claude, FAKE_CLAUDE)
        Files.setPosixFilePermissions(claude, PosixFilePermissions.fromString("rwx------"))
        plan("ok uuid-unused")
        val topology = root.resolve("splice.toml")
        Files.writeString(topology, topologyText)
        val refresh = ClaudeIdentityRefresh(
            probes,
            Dispatchers.IO,
            ClaudeCredentialProfiles(paths.stateDir, {}),
            ClaudeProfileCall { token ->
                token.split('.').getOrNull(1)?.let { ClaudeAccountIdentity(it, "$it@example.invalid") }
            },
            {},
        )
        val parsed = TopologyLoader.parse(topologyText)
        arm = ClaudeLoginWiring(
            paths,
            daemon,
            WrapStateRead { ClaudeToRun.Wrapped(claude.toString()) },
            {},
            identityRefresh = refresh,
        ).create(ClaudeLoginLocations(paths).read(parsed))
        val mgmt = MgmtKey(paths)
        key = mgmt.get()
        control = controlServerServing(served, ConfigService(paths), ControlAuth(mgmt, log = {}))
        control.fixture.claudeLogins = arm.owner
        control.fixture.declaredHeads = ModelsWiring.declaredHeads(parsed)
        // the accounts port as ControlPlane wraps it: a Claude login's add and remove go to the arm
        control.fixture.accounts = ClaudeAccountsArm(
            ConsoleAccountsImpl(
                LoginSessions(flow = ConsoleLoginFlow(ProviderLoginSpecs())),
                topologies = ConsoleAccountsTopology { parsed },
            ),
            ClaudeAccountsSource { arm.accounts },
        )
        runBlocking { control.start() }
    }

    fun plan(plan: String) {
        Files.writeString(bin.resolve("plan"), plan + "\n")
    }

    /** Sessions of Claude Code running as the registry lists them: on this head by its launch, launched by splice with
     *  no record of which head ("unknown"), and started outside splice ("direct"). */
    fun sessions(vararg routes: String) {
        val registry = home.resolve(".claude").resolve("sessions")
        Files.createDirectories(registry)
        for (route in routes) {
            val builder = ProcessBuilder("sleep", "120")
            builder.environment().remove("SPLICE")
            if (route == "unknown") builder.environment()["SPLICE"] = "1"
            val process = builder.start()
            running += process
            if (route == "head") {
                LaunchOwners(StatePaths().stateDir)
                    .write(process.pid(), HEAD, "http://127.0.0.1:$HEAD_PORT", "session", "other")
            }
            Files.writeString(
                registry.resolve("${process.pid()}.json"),
                """{"pid":${process.pid()},"sessionId":"session-$route","status":"busy",""" +
                    """"updatedAt":${System.currentTimeMillis()}}""",
            )
        }
    }

    /** A Claude Code login already in [dir], proved to be [account] as the profile call would prove it. */
    fun login(dir: Path, accountFile: Path, account: String) {
        Files.createDirectories(dir)
        val token = "synthetic.$account.live"
        Files.writeString(
            dir.resolve(".credentials.json"),
            """{"claudeAiOauth":{"accessToken":"$token","refreshToken":"r","expiresAt":4000000000000}}""",
        )
        Files.writeString(
            accountFile,
            """{"oauthAccount":{"accountUuid":"$account","emailAddress":"$account@example.invalid"}}""",
        )
        val digest = requireNotNull(CredentialKey.fromHeaders(mapOf("Authorization" to "Bearer $token")))
        ClaudeCredentialProfiles(paths.stateDir, {}).observed(digest, ClaudeAccountIdentity(account, null))
    }

    /** The live login files, as they read now. */
    fun live(): Map<String, String?> = listOf(
        nativeDir.resolve(".credentials.json"),
        nativeDir.resolve(".claude.json"),
        home.resolve(".claude.json"),
    ).associate { it.toString() to if (Files.exists(it)) Files.readString(it) else null }

    fun accounts(): List<ClaudeAccount> = ClaudeAccountFolders(paths.stateDir).accounts(HEAD)

    fun accountUuids(): Set<String?> = accounts().map { it.identity?.uuid }.toSet()

    /** Whatever a sign-in left in its scratch folders: each attempt's own folder under the head, and what is in it. */
    fun pendingLeft(): List<String> {
        val head = paths.stateDir.resolve("claude-accounts-pending").resolve(HEAD)
        if (!Files.exists(head)) return emptyList()
        return Files.walk(head).use { found ->
            found.filter { it != head }.map { head.relativize(it).toString() }.toList()
        }
    }

    /** The card's Sign in, as the console runs it: start, paste [code] when given, and poll to its end. */
    fun signIn(place: String, code: String? = null): Seen {
        val started = startCard(place)
        if (started.state in ENDED) return started
        if (code != null) {
            val asked = awaitCard(started) { it.state != "starting" }
            if (asked.state == "waiting") post("/api/auth/$HEAD/login/${started.id}/code", """{"code":"$code"}""")
        }
        return awaitCard(started) { it.state in ENDED }
    }

    /** + Add account on a provider's card, addressed by the provider's key: start, paste [code], poll to its end. */
    fun signInByKey(provider: String, code: String): Seen {
        val started = Seen.of(post("/api/auth/$provider/login", """{"label":null}"""))
        require(started.id != null) { "the sign-in did not start: $started" }
        val poll = { Seen.of(get("/api/auth/$provider/login/${started.id}")) }
        val asked = pump(poll) { it.state != "starting" }
        if (asked.state == "waiting") post("/api/auth/$provider/login/${started.id}/code", """{"code":"$code"}""")
        return pump(poll) { it.state in ENDED }
    }

    fun accountsOf(head: String): List<ClaudeAccount> = ClaudeAccountFolders(paths.stateDir).accounts(head)

    fun cards(): List<JsonObject> =
        Json.parseToJsonElement(get("/api/accounts")).jsonObject.getValue("accounts").jsonArray.map { it.jsonObject }

    fun rename(provider: String, label: String, kind: String, name: String): Int = runBlocking {
        val path = "/api/auth/$provider/accounts/$label?target_kind=$kind&target_id=$label"
        client.patch("http://127.0.0.1:${control.listeningPort}$path") {
            header("Authorization", "Bearer $key")
            contentType(ContentType.Application.Json)
            setBody("""{"name":"$name"}""")
        }.status.value
    }

    /** Sign out on a login with no native place can also send no target. */
    fun removeByKey(provider: String, label: String, kind: String? = "pool"): Pair<Int, String> = runBlocking {
        val target = kind?.let { "?target_kind=$it&target_id=$label" }.orEmpty()
        val path = "/api/auth/$provider/accounts/$label$target"
        val response = client.delete("http://127.0.0.1:${control.listeningPort}$path") {
            header("Authorization", "Bearer $key")
        }
        response.status.value to response.bodyAsText()
    }

    fun startCard(place: String): Seen = Seen.of(post("/api/claude-logins/$place/login", """{"label":null}"""))
        .also { require(it.id != null) { "the card's sign-in did not start: $it" } }

    fun awaitCard(started: Seen, done: (Seen) -> Boolean): Seen =
        if (started.state in ENDED) started else pump({ Seen.of(get("/api/auth/$HEAD/login/${started.id}")) }, done)

    /** The card's Cancel. Its route answers once the sign-in has let go, which takes the daemon's coroutines: they run
     *  on this thread while the request waits on another. */
    fun cancelCard(started: Seen): Seen {
        val answer = probes.async {
            client.delete("http://127.0.0.1:${control.listeningPort}/api/auth/$HEAD/login/${started.id}") {
                header("Authorization", "Bearer $key")
            }.bodyAsText()
        }
        return pump({ if (answer.isCompleted) Seen.of(runBlocking { answer.await() }) else started }) { it !== started }
    }

    /** + Add account: the port its route hands a Claude command's add to. */
    fun add(): Seen = startTile().let { started -> awaitTile(started) { it.state in ENDED } }

    fun startTile(): Seen = Seen.of(arm.accounts.signIn.start(HEAD, null))

    /** Remove on the command's own Claude Code login card. */
    fun removeOwnLogin() {
        runBlocking { arm.owner.remove(splice.accounts.claude.ClaudeLoginPlaceId.NATIVE) }
    }

    fun awaitTile(started: Seen, done: (Seen) -> Boolean): Seen =
        pump({ arm.accounts.signIn.poll(started.id!!)?.let(Seen::of) ?: started }, done)

    /** The daemon stopping: every sign-in it runs is cancelled. */
    fun stopDaemon() = daemon.cancel()

    /** Runs the daemon's coroutines until [done] holds for what [read] answers, with a deadline, never a sleep for a
     *  duration (kt-tests-no-wall-clock): the sign-in child is a real process, so its output and exit arrive when they
     *  arrive. */
    private fun pump(read: () -> Seen, done: (Seen) -> Boolean): Seen {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(WAIT_MS)
        while (true) {
            scheduler.runCurrent()
            val seen = read()
            if (done(seen)) return seen
            check(System.nanoTime() < deadline) { "the sign-in never got past $seen" }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(POLL_MS))
        }
    }

    private fun get(path: String): String = runBlocking {
        client.get("http://127.0.0.1:${control.listeningPort}$path") { header("Authorization", "Bearer $key") }
            .bodyAsText()
    }

    private fun post(path: String, body: String): String = runBlocking {
        client.post("http://127.0.0.1:${control.listeningPort}$path") {
            header("Authorization", "Bearer $key")
            contentType(ContentType.Application.Json)
            setBody(body)
        }.bodyAsText()
    }

    override fun close() {
        daemon.cancel()
        probes.cancel()
        running.forEach { it.destroyForcibly() }
        control.stop()
        client.close()
    }
}

// control-acts-by-provider (Nov 30, 2026): a Claude provider the gateway serves with no head, the 0.7.0 shape.
private const val PROVIDER = "anthropic"

private val PROVIDER_TOPOLOGY = """
    [providers.$PROVIDER]
    dialect = "anthropic-passthrough"
    base_url = "http://127.0.0.1:9"
    [providers.$PROVIDER.auth]
    kind = "client"
""".trimIndent() + "\n"

private val FIRST_PARTY = PROVIDER_TOPOLOGY.replace("http://127.0.0.1:9", "https://api.anthropic.com")

/** What the control plane acts on for [PROVIDER]: the record ServedProviderAssembly builds for its runtime, here with
 *  nothing behind it but its key and the credential kind its accounts are edited by. */
private fun providerTarget(): ManagedHead = ManagedHead(
    head = object : Head {
        override val key: String = PROVIDER
        override val label: String = PROVIDER
        override val port: Int = 0
        override suspend fun start() = Unit
        override suspend fun stop() = Unit
        override fun healthSnapshot(): HeadHealth = HeadHealth(true, true, port, "test")
    },
    auth = object : AuthProvider {
        override suspend fun credentials() = null
        override suspend fun describe() = AuthDescription(true, "client", emptyMap())
    },
    sources = HeadSources(
        usage = HeadUsageSource { UsageView(0, 0, RateLimitView(null, null, null)) },
        compact = object : HeadCompactSource {
            override fun summary(tailN: Int): CompactView = CompactView(0, emptyMap(), emptyList())
        },
        logs = object : HeadLogSource {
            override fun tail(lines: Int): String = ""
            override fun path(): String = ""
        },
    ),
    usageWarning = UsageWarningSource { UsageWarning(warnPct = 80, warnTokens5h = 0) },
)
