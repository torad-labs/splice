package splice.server

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.ServerForwardAuth
import splice.server.keys.KeyImport
import splice.server.profile.BROWSER_SOURCE
import splice.server.profile.KeyRequest
import splice.server.profile.KeyVerdict
import splice.server.profile.SIGNIN_SOURCE
import splice.server.profile.ServerKeys
import splice.server.profile.ServerMode
import splice.server.routes.ServerAnswer
import java.io.IOException
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path

internal class ServerKeyLifecycleTest {
    @TempDir lateinit var folder: Path

    private val clock = SetClock()

    @Test
    fun `verifying a replacement leaves both keys live until inference consumes it`(): Unit = runBlocking {
        val keys = store()
        val old = keys.mint(signin())
        val newer = keys.mint(signin())
        val another = keys.mint(signin("second"))
        val events = checkNotNull(keys.revocations.subscribe())
        events.use {
            assertInstanceOf(KeyVerdict.Admitted::class.java, keys.verify(newer.reveal()))
            assertInstanceOf(KeyVerdict.Admitted::class.java, keys.verify(old.reveal()))
            assertNull(keys.list(PERSON).first { it.prefix == newer.row.prefix }.lastUsedAt)
            assertNull(events.changes.tryReceive().getOrNull())
            assertInstanceOf(KeyVerdict.Admitted::class.java, keys.admit(newer.reveal()))
            assertEquals(PERSON, withTimeout(1_000) { events.changes.receive() }.person)
            val reopened = store()
            assertInstanceOf(KeyVerdict.Revoked::class.java, reopened.verify(old.reveal()))
            assertInstanceOf(KeyVerdict.Admitted::class.java, reopened.verify(another.reveal()))
            assertNotNull(reopened.list(PERSON).first { it.prefix == newer.row.prefix }.lastUsedAt)
        }
    }

    @Test
    fun `old flat key rows still round trip with their persisted field names`(): Unit = runBlocking {
        val file = folder.resolve("keys.json")
        val now = clock.millis()
        val flat = """
            {"keys":[{"prefix":"fixture","hash":"${"a".repeat(64)}","person":"$PERSON",
            "name":"Laptop","source":"signin","device":"station","created_at":$now,"expires_at":${now + 1_000}}]}
        """.trimIndent()
        Files.writeString(file, flat)
        val keys = store()
        val before = keys.list(PERSON).single()
        assertEquals("Laptop", before.name)
        assertEquals("station", before.device)
        assertEquals(now + 1_000, before.expiresAt)
        assertNotNull(before.generation)
        keys.revoke("fixture")

        val persisted = Json.parseToJsonElement(Files.readString(file)).jsonObject
            .getValue("keys").jsonArray.single().jsonObject
        assertEquals(
            setOf(
                "prefix", "hash", "person", "name", "source", "device",
                "created_at", "expires_at", "last_used_at", "revoked_at", "superseded_by", "generation", "service",
            ),
            persisted.keys,
        )
        assertEquals(now, store().list(PERSON).single().revokedAt)
    }

    @Test
    fun `revocation updates active generation and survives reopening`(): Unit = runBlocking {
        val keys = store()
        val first = keys.mint(KeyRequest(PERSON))
        val before = keys.status(PERSON)
        val second = keys.mint(KeyRequest(PERSON))
        val events = checkNotNull(keys.revocations.subscribe())
        events.use {
            assertTrue(before.live)
            assertNotEquals(before.activeGeneration, keys.status(PERSON).activeGeneration)
            keys.revoke(second.row.prefix)
            val change = withTimeout(1_000) { events.changes.receive() }
            assertEquals(PERSON, change.person)
            assertEquals(before.activeGeneration, store().status(PERSON).activeGeneration)
            keys.revoke(second.row.prefix)
            assertNull(events.changes.tryReceive().getOrNull())
            assertEquals(1, keys.revokePerson(PERSON))
            assertEquals(PERSON, withTimeout(1_000) { events.changes.receive() }.person)
            assertEquals(0, keys.revokePerson(PERSON))
            assertNull(events.changes.tryReceive().getOrNull())
        }
        val reopened = store()
        assertFalse(reopened.status(PERSON).live)
        assertNull(reopened.status(PERSON).activeGeneration)
        assertNotNull(reopened.status(PERSON).revokedAt)
        assertInstanceOf(KeyVerdict.Revoked::class.java, reopened.verify(first.reveal()))
        assertFalse(reopened.status("unknown").live)
    }

    @Test
    fun `imported historical revocations appear in status without publishing a live event`(): Unit = runBlocking {
        val keys = store()
        val wasRevoked = clock.millis() - 1_000
        val archived = KeyImport(PERSON, "fixture_old", "a".repeat(64), revokedAt = wasRevoked)
        checkNotNull(keys.revocations.subscribe()).use { events ->
            assertNotNull(keys.importKey(archived))
            assertNull(keys.importKey(archived))
            assertFalse(keys.status(PERSON).live)
            assertEquals(wasRevoked, store().status(PERSON).revokedAt)
            assertNull(events.changes.tryReceive().getOrNull())
        }
    }

    @Test
    fun `a subscriber that cannot keep up is disconnected rather than blocking key revocation`(): Unit = runBlocking {
        val keys = store()
        checkNotNull(keys.revocations.subscribe()).use { slow ->
            repeat(17) {
                val key = keys.mint(KeyRequest(PERSON))
                keys.revoke(key.row.prefix)
            }
            assertFalse(store().status(PERSON).live)
            assertTrue(withTimeout(1_000) { slow.changes.receiveCatching() }.isClosed)
        }
        checkNotNull(keys.revocations.subscribe()).close()
    }

    @Test
    fun `failed revocation neither invalidates the key nor tells subscribers it was revoked`() {
        val keys = store()
        val key = runBlocking { keys.mint(KeyRequest(PERSON)) }
        val file = folder.resolve("keys.json")
        Files.move(file, folder.resolve("before.json"))
        Files.createDirectory(file)
        Files.writeString(file.resolve("fixture"), "cannot atomically replace this directory")
        checkNotNull(keys.revocations.subscribe()).use { events ->
            assertThrows(IOException::class.java) {
                runBlocking { keys.revoke(key.row.prefix) }
            }
            assertTrue(keys.status(PERSON).live)
            assertNull(events.changes.tryReceive().getOrNull())
        }
    }

    @Test
    fun `the sealed writer cannot overwrite revocations committed by its successor`(): Unit = runBlocking {
        val before = store()
        val key = before.mint(KeyRequest(PERSON))
        val subscribed = checkNotNull(before.revocations.subscribe())
        subscribed.use {
            before.sealForHandover()
            assertTrue(withTimeout(1_000) { subscribed.changes.receiveCatching() }.isClosed)
            assertNull(before.revocations.subscribe())
            val successor = store()
            successor.revoke(key.row.prefix)
            assertEquals(KeyVerdict.Unknown, before.admit(key.reveal()))
            before.keepUse(0)
            assertInstanceOf(KeyVerdict.Revoked::class.java, store().verify(key.reveal()))
        }
    }

    @Test
    fun `expiry and dashboard sessions do not count as live inference keys`(): Unit = runBlocking {
        val keys = store()
        val short = keys.mint(KeyRequest(PERSON, lifetimeMs = 1_000))
        val browser = keys.mint(KeyRequest(PERSON, source = BROWSER_SOURCE))
        assertEquals(KeyVerdict.Unknown, keys.verify(browser.reveal()))
        assertTrue(keys.status(PERSON).live)
        clock.pass(1)
        assertInstanceOf(KeyVerdict.Expired::class.java, keys.verify(short.reveal()))
        assertFalse(keys.status(PERSON).live)
        assertNull(keys.status(PERSON).revokedAt)
    }

    @Test
    fun `read-only forward auth checks both carriers without completing rotation`() {
        val rig = ServerRig(clock = clock)
        val config = rig.config.copy(forwardAuth = ServerForwardAuth(allow = listOf(PERSON), recordKeyUse = false))
        val mode = rig.open(folder, emptyList(), config)
        try {
            val old = runBlocking { signedIn(mode) }
            val newer = runBlocking { signedIn(mode) }
            val response = forward(rig, "GET", "Authorization" to "Bearer $newer")
            assertEquals(200, response.statusCode())
            assertEquals(PERSON, response.headers().firstValue("X-Splice-Person").orElseThrow())
            assertEquals(200, forward(rig, "HEAD", "Cookie" to "splice_forward_auth=$newer").statusCode())
            assertEquals(200, forward(rig, "GET", "x-api-key" to old).statusCode())
            assertEquals(200, forward(rig, "GET", "x-api-key" to newer, "/").statusCode())
            assertEquals(401, forward(rig, "GET", "x-api-key" to old).statusCode())
        } finally {
            rig.close()
        }
    }

    private fun store(): ServerKeys = ServerKeys(folder.resolve("keys.json"), Dispatchers.IO, clock)

    private fun signin(device: String = "first"): KeyRequest =
        KeyRequest(PERSON, source = SIGNIN_SOURCE, device = device)

    private suspend fun signedIn(mode: ServerMode): String {
        val issued = assertInstanceOf(ServerAnswer.Done::class.java, mode.keyApi.signedIn(PERSON, "fixture", 30))
        return issued.body.getValue("key").jsonPrimitive.content
    }

    private fun forward(
        rig: ServerRig,
        method: String,
        header: Pair<String, String>,
        path: String = "/server/forward-auth",
    ): HttpResponse<String> {
        val request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:${rig.port}$path"))
            .method(method, HttpRequest.BodyPublishers.noBody())
            .header(header.first, header.second)
            .build()
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())
    }
}

private const val PERSON = "owner@team.example"
