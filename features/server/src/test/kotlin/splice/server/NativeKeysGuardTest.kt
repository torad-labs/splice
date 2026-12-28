package splice.server

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.turn.NativePrincipal
import splice.core.turn.ObservedUsage
import splice.core.turn.TurnLifecycleDecision
import splice.core.turn.TurnLifecycleObserver
import splice.core.turn.TurnLifecycleOutcome
import splice.core.turn.TurnLifecycleSource
import splice.core.turn.TurnLifecycleStart
import splice.core.turn.TurnTransport
import splice.server.caller.NativeKeyVerdict
import splice.server.caller.NativeKeys
import splice.server.keys.ServiceGrant
import splice.server.profile.BROWSER_SOURCE
import splice.server.profile.KeyRequest
import splice.server.profile.SIGNIN_SOURCE
import splice.server.profile.ServerKeys
import splice.server.relay.ChatServer
import splice.server.relay.HeadUpstreams
import splice.server.routes.ServerAnswer
import java.nio.file.Path
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.ConcurrentHashMap

private const val COMMAND = "claude-team"
private const val MEMBER = "member@example.invalid"
private const val EMAIL_ADMIN = "owner@example.invalid"
private const val ID_ADMIN = "ops-bot"

internal class NativeKeysGuardTest {
    @TempDir lateinit var state: Path

    private val box = ScriptedBox("box")
    private val observed = ConcurrentHashMap.newKeySet<NativePrincipal>()
    private var opened: OpenAiRig? = null

    private fun serve(cidrs: List<String> = emptyList()): OpenAiRig {
        val upstreams = object : HeadUpstreams {
            override fun chat(head: String): ChatServer? = BoxServer(box.base).takeIf { head == "team" }
        }
        val rig = OpenAiRig(state, upstreams, configured = {
            it.copy(
                commands = listOf(COMMAND, "other"),
                admins = listOf(EMAIL_ADMIN.uppercase(), ID_ADMIN.uppercase()),
                adminCidrs = cidrs,
            )
        })
        opened = rig
        rig.mode.nativeChat.lifecycleSource = TurnLifecycleSource { start: TurnLifecycleStart ->
            start.native?.let(observed::add)
            NoneObserver
        }
        return rig
    }

    @AfterEach
    fun stop() {
        opened?.close()
        box.stop()
    }

    @Test
    fun `normalized email and plain ID admins retain admin and inference access without observation`() {
        val rig = serve()
        val keys = checkNotNull(rig.mode.nativeKeys)
        for (person in listOf(EMAIL_ADMIN, ID_ADMIN)) {
            val key = rig.keyFor(person)
            assertEquals(200, rig.ask("/server/api/keys", key).statusCode())
            assertAdminExcluded(rig, keys, key, person)
        }
    }

    @Test
    fun `an admin outside the admin CIDRs still cannot opt into native observation`() {
        val rig = serve(listOf("203.0.113.0/24"))
        val key = rig.keyFor(EMAIL_ADMIN)
        assertEquals(403, rig.ask("/server/api/keys", key).statusCode())
        assertAdminExcluded(rig, checkNotNull(rig.mode.nativeKeys), key, EMAIL_ADMIN)
    }

    private fun assertAdminExcluded(
        rig: OpenAiRig,
        keys: NativeKeys,
        key: String,
        person: String,
    ) = runBlocking {
        val binding = NativePrincipal(key.substringBeforeLast('_'), person, COMMAND)
        assertEquals(NativeKeyVerdict.Refused("admin_key_forbidden"), keys.verifyKey(key, COMMAND))
        assertFalse(keys.allowed(binding))
        assertEquals(200, rig.chat(key, CHAT).statusCode())
        assertTrue(observed.isEmpty())
    }

    @Test
    fun `browser and service keys are not ordinary and revocation or expiry wins over key kind`() = runBlocking {
        val keys = ServerKeys(state.resolve("server/keys.json"), Dispatchers.IO)
        val browser = keys.mint(KeyRequest(MEMBER, source = BROWSER_SOURCE))
        val service = keys.mint(KeyRequest(MEMBER, service = ServiceGrant(setOf("target"))))
        val revoked = keys.mint(KeyRequest(MEMBER))
        val expired = keys.mint(KeyRequest(MEMBER, lifetimeMs = 0))
        val retired = keys.mint(KeyRequest(MEMBER, source = BROWSER_SOURCE))
        keys.revoke(revoked.row.prefix)
        keys.revoke(retired.row.prefix)
        val rig = serve()
        val guard = checkNotNull(rig.mode.nativeKeys)
        for (key in listOf(browser, service, revoked, expired, retired)) {
            val reason = if (key == browser || key == service) "non_ordinary_key" else "invalid_or_inactive_key"
            assertEquals(NativeKeyVerdict.Refused(reason), guard.verifyKey(key.reveal(), COMMAND))
            assertFalse(guard.allowed(NativePrincipal(key.row.prefix, MEMBER, COMMAND)))
            assertEquals(401, rig.chat(key.reveal(), CHAT).statusCode())
        }
    }

    @Test
    fun `preflight leaves both device keys unused until inference rotates the older sign-in`() = runBlocking {
        val keys = ServerKeys(state.resolve("server/keys.json"), Dispatchers.IO)
        val request = KeyRequest(MEMBER, source = SIGNIN_SOURCE, device = "workstation")
        val old = keys.mint(request)
        val newer = keys.mint(request)
        val rig = serve()
        val guard = checkNotNull(rig.mode.nativeKeys)
        val before = rig.mode.keyApi.list(MEMBER)
        val binding = NativePrincipal(newer.row.prefix, MEMBER, COMMAND)
        val eligible = NativeKeyVerdict.Eligible(newer.row.prefix, MEMBER, COMMAND)
        assertEquals(eligible, guard.verifyKey(newer.reveal(), COMMAND))
        assertTrue(guard.allowed(binding))
        assertEquals(before, rig.mode.keyApi.list(MEMBER))
        assertEquals(200, rig.chat(old.reveal(), CHAT).statusCode())
        assertEquals(200, rig.chat(newer.reveal(), CHAT).statusCode())
        assertTrue(binding in observed)
        assertEquals(401, rig.chat(old.reveal(), CHAT).statusCode())
        assertEquals(NativeKeyVerdict.Refused("invalid_or_inactive_key"), guard.verifyKey(old.reveal(), COMMAND))
    }

    @Test
    fun `imported secrets use the stored public ID and the same command access as enrollment`() = runBlocking {
        val rig = serve()
        val guard = checkNotNull(rig.mode.nativeKeys)
        val secret = "foreign.token.without.the.public.id"
        val binding = NativePrincipal("public-id", MEMBER, COMMAND)
        rig.importKey(MEMBER, binding.keyId, digest(secret))
        assertEquals(NativeKeyVerdict.Eligible(binding.keyId, MEMBER, COMMAND), guard.verifyKey(secret, COMMAND))
        assertTrue(guard.allowed(binding))
        assertEquals(200, rig.chat(secret, CHAT).statusCode())
        assertTrue(binding in observed)
        val commands = buildJsonObject { put("commands", buildJsonArray { add("other") }) }
        assertInstanceOf(ServerAnswer.Done::class.java, rig.mode.personApi.set(MEMBER, commands))
        assertFalse(guard.allowed(binding))
        assertEquals(NativeKeyVerdict.Refused("command_unavailable"), guard.verifyKey(secret, COMMAND))
        assertEquals(403, rig.chat(secret, CHAT).statusCode())
    }

    @Test
    fun `an imported key misconfigured as its own public ID cannot be returned by preflight`() = runBlocking {
        val rig = serve()
        val guard = checkNotNull(rig.mode.nativeKeys)
        val secret = "misconfigured-public-label"
        rig.importKey(MEMBER, secret, digest(secret))
        assertEquals(NativeKeyVerdict.Refused("invalid_or_inactive_key"), guard.verifyKey(secret, COMMAND))
    }

    @Test
    fun `pre-dispatch mode denial returns 403 or 409 with x-should-retry false and never reaches upstream`() {
        val rig = serve()
        val key = rig.keyFor(MEMBER)
        val seenHeaders = mutableListOf<Map<String, List<String>>>()
        rig.mode.nativeChat.lifecycleSource = object : TurnLifecycleSource {
            override fun begin(start: TurnLifecycleStart): TurnLifecycleObserver? = null

            override fun observedHeaderPrefixes(): Set<String> = setOf("x-qgre-")

            override fun admit(start: TurnLifecycleStart): TurnLifecycleDecision {
                seenHeaders += start.headers
                return when (start.headers["x-qgre-policy-epoch"]?.singleOrNull()) {
                    "7" -> TurnLifecycleDecision.Admitted(NoneObserver)
                    "stale" -> TurnLifecycleDecision.Denied(409, "stale rollout epoch", "pin_mismatch")
                    else -> TurnLifecycleDecision.Denied(403, "missing rollout epoch", "pin_missing")
                }
            }
        }
        val denied403 = rig.chat(key, CHAT)
        assertEquals(403, denied403.statusCode())
        assertEquals("false", denied403.headers().firstValue("x-should-retry").orElse(null))
        assertTrue(denied403.body().contains("missing rollout epoch"))
        assertTrue(box.asked.isEmpty(), "denied 403 call must never reach upstream serving")

        val denied409 = rig.chat(key, CHAT, extra = listOf("x-qgre-policy-epoch" to "stale"))
        assertEquals(409, denied409.statusCode())
        assertEquals("false", denied409.headers().firstValue("x-should-retry").orElse(null))
        assertTrue(denied409.body().contains("stale rollout epoch"))
        assertTrue(box.asked.isEmpty(), "denied 409 call must never reach upstream serving")
        assertFalse(seenHeaders.last().keys.any { it.equals("authorization", ignoreCase = true) })

        val admitted = rig.chat(key, CHAT, extra = listOf("x-qgre-policy-epoch" to "7"))
        assertEquals(200, admitted.statusCode())
        assertEquals(1, box.asked.size)
    }

    private fun digest(secret: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(secret.toByteArray()))

    private object NoneObserver : TurnLifecycleObserver {
        override fun upstream(transport: TurnTransport, status: Int?, elapsedMs: Long) = Unit

        override fun completed(outcome: TurnLifecycleOutcome, usage: ObservedUsage?) = Unit
    }
}
