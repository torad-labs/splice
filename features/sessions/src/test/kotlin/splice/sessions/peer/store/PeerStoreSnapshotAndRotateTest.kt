package splice.sessions.peer.store

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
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
import splice.core.mcp.McpHarness
import splice.sessions.peer.codex.CodexBinding
import splice.sessions.peer.codex.CodexRequest
import splice.sessions.peer.codex.NativeProcess
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.HexFormat
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

class PeerStoreSnapshotAndRotateTest {
    private val fixedClock: Clock = Clock.fixed(Instant.parse("2026-12-19T06:00:00Z"), ZoneOffset.UTC)
    private val owner = checkNotNull(PeerOwnerProcesses().capture(ProcessHandle.current().pid()))

    @Test
    fun `single generation snapshot remains internally consistent under concurrent mutations`(@TempDir dir: Path) =
        runBlocking {
            val settings = dir.resolve("settings")
            val store = PeerStore(settings, clock = fixedClock)
            val done = AtomicBoolean(false)
            val violations = java.util.concurrent.ConcurrentLinkedQueue<String>()
            val readerTasks = List(3) {
                async(Dispatchers.Default) {
                    while (!done.get()) {
                        checkSnapshotInvariants(store.snapshot, violations)
                        // The writer that ends this loop may have no other worker to run on.
                        yield()
                    }
                    checkSnapshotInvariants(store.snapshot, violations)
                }
            }
            val writer = async(Dispatchers.Default) {
                try {
                    repeat(40) { round ->
                        val nativeMode = round % 2 == 0
                        val req = PeerRequest(
                            name = "alpha",
                            cwd = dir.toString(),
                            sendTo = if (nativeMode) listOf("*") else listOf("beta"),
                            owner = owner,
                            nativeInbox = nativeMode,
                            harness = if (nativeMode) "claude-code" else null,
                            label = PeerLabel(displayName = "alpha-label", seat = "seat-alpha"),
                        )
                        assertInstanceOf(PeerRegistration.Registered::class.java, store.register(req, emptySet()))
                        assertNotNull(store.rotate("alpha"))
                        if (round % 4 == 3) {
                            assertTrue(store.revoke("alpha"))
                        }
                    }
                } finally {
                    done.set(true)
                }
            }
            (readerTasks + writer).awaitAll()
            assertTrue(violations.isEmpty(), violations.joinToString("\n"))
        }

    @Test
    fun `boot rejects missing, mismatched, malformed, and inactive peers while loading unrelated valid peers`(
        @TempDir dir: Path,
    ) = runBlocking {
        val settings = dir.resolve("settings")
        val store = PeerStore(settings, clock = fixedClock)
        val keys = mutableMapOf<String, String>()
        val names = listOf(
            "valid-peer",
            "missing-key",
            "wrong-key",
            "bad-prefix",
            "rotating-peer",
            "revoked-peer",
            "bad-gen",
        )
        for (name in names) {
            val reg = registered(store.register(PeerRequest(name, dir.toString(), listOf("*"), owner), emptySet()))
            keys[name] = Files.readString(reg.keyFile).trim()
        }

        Files.deleteIfExists(store.keyFile("missing-key"))
        Files.writeString(store.keyFile("wrong-key"), "splp_wrongkeyvalue000000000000000000000000000\n")
        Files.writeString(store.keyFile("bad-prefix"), "not-a-peer-key\n")
        val rotating = checkNotNull(store.folder.read("rotating-peer"))
        store.folder.write(rotating.copy(keyState = PeerKeyState.ROTATING))
        val revoked = checkNotNull(store.folder.read("revoked-peer"))
        store.folder.write(revoked.copy(key = revoked.key.copy(sha256 = ""), keyState = PeerKeyState.REVOKED))
        val badGen = checkNotNull(store.folder.read("bad-gen"))
        store.folder.write(badGen.copy(generation = 0L))

        val reloaded = PeerStore(settings, clock = fixedClock)
        assertNull(reloaded.loadFailure)
        assertEquals(listOf("valid-peer"), reloaded.list().map { it.name })
        assertEquals("valid-peer", reloaded.principal("Bearer ${keys["valid-peer"]}")?.name)
        for (bad in names.filterNot { it == "valid-peer" }) {
            assertNull(reloaded.get(bad), "$bad should fail closed on boot")
            assertNull(reloaded.principal("Bearer ${keys[bad]}"), "$bad key must not authenticate")
            assertFalse(bad in reloaded.nativeOwners, "$bad owner should not load")
        }
    }

    @Test
    fun `legacy v1 peer json loads when key matches and fails closed when key mismatches`(@TempDir dir: Path) {
        val settings = dir.resolve("settings")
        val okKey = "splp_legacyvalidkey00000000000000000000000000"
        val badKey = "splp_legacywrongkey00000000000000000000000000"
        writeLegacyPeer(settings, "legacy-ok", okKey, okKey, dir)
        writeLegacyPeer(settings, "legacy-bad", okKey, badKey, dir)

        val reloaded = PeerStore(settings, clock = fixedClock)
        assertEquals(listOf("legacy-ok"), reloaded.list().map { it.name })
        val principal = checkNotNull(reloaded.principal("Bearer $okKey"))
        assertEquals("legacy-ok", principal.name)
        assertEquals(1L, principal.generation)
        assertNull(reloaded.get("legacy-bad"))
        assertNull(reloaded.principal("Bearer $badKey"))
    }

    /** The peer `alpha`, registered in a store of its own, and the key it was given. */
    private inner class Alpha(val settings: Path, val store: PeerStore, val registration: PeerRegistration.Registered) {
        val firstKey: String = key()

        /** What its key file holds now. */
        fun key(): String = Files.readString(registration.keyFile).trim()

        /** The store as a restart reads it. */
        fun reloaded(): PeerStore = PeerStore(settings, clock = fixedClock)
    }

    private suspend fun alpha(dir: Path): Alpha {
        val settings = dir.resolve("settings")
        val store = PeerStore(settings, clock = fixedClock)
        val request = PeerRequest("alpha", dir.toString(), listOf("*"), owner)
        return Alpha(settings, store, registered(store.register(request, emptySet())))
    }

    @Test
    fun `rotate failure before pending metadata write leaves old key intact in memory and across reload`(
        @TempDir dir: Path,
    ) = runBlocking {
        val alpha = alpha(dir)
        val store = alpha.store
        val oldKey = alpha.firstKey
        store.folder.ioGuard = PeerIoGuard { step, _ ->
            if (step == PeerIoStep.WRITE_METADATA) throw IOException("pending write failed")
        }

        assertThrows(IOException::class.java) { runBlocking { store.rotate("alpha") } }
        assertEquals("alpha", store.principal("Bearer $oldKey")?.name)
        assertEquals("alpha", alpha.reloaded().principal("Bearer $oldKey")?.name)
    }

    @Test
    fun `rotate failure after pending metadata write fails closed in memory and across reload`(
        @TempDir dir: Path,
    ) = runBlocking {
        val alpha = alpha(dir)
        val store = alpha.store
        val oldKey = alpha.firstKey
        store.folder.ioGuard = PeerIoGuard { step, _ ->
            if (step == PeerIoStep.WRITE_KEY) throw IOException("key write failed")
        }

        assertThrows(IOException::class.java) { runBlocking { store.rotate("alpha") } }
        assertNull(store.get("alpha"))
        assertNull(store.principal("Bearer $oldKey"))

        val reloaded = alpha.reloaded()
        assertNull(reloaded.get("alpha"))
        assertNull(reloaded.principal("Bearer $oldKey"))
        assertNull(reloaded.ownedKeys.read("alpha", alpha.registration.config.sessionId, owner))
        assertTrue(reloaded.revoke("alpha"))
        assertFalse(Files.exists(reloaded.dir("alpha")))
    }

    @Test
    fun `rotate failure after key write fails closed without resurrecting old or uncommitted new key`(
        @TempDir dir: Path,
    ) = runBlocking {
        val alpha = alpha(dir)
        val store = alpha.store
        val oldKey = alpha.firstKey
        val metadataWrites = AtomicInteger(0)
        store.folder.ioGuard = PeerIoGuard { step, _ ->
            if (step == PeerIoStep.WRITE_METADATA && metadataWrites.incrementAndGet() == 2) {
                throw IOException("commit metadata write failed")
            }
        }

        assertThrows(IOException::class.java) { runBlocking { store.rotate("alpha") } }
        val newKey = alpha.key()
        assertNotEquals(oldKey, newKey)
        assertNull(store.get("alpha"))
        assertNull(store.principal("Bearer $oldKey"))
        assertNull(store.principal("Bearer $newKey"))
        assertNull(store.ownedKeys.read("alpha", alpha.registration.config.sessionId, owner))

        val reloaded = alpha.reloaded()
        assertNull(reloaded.get("alpha"))
        assertNull(reloaded.principal("Bearer $oldKey"))
        assertNull(reloaded.principal("Bearer $newKey"))
        assertNull(reloaded.ownedKeys.read("alpha", alpha.registration.config.sessionId, owner))
        assertNull(reloaded.setWebhook("alpha", "https://example.com/hook", null))
        assertFalse(reloaded.clearWebhook("alpha"))
        assertNull(reloaded.rotate("alpha"))
    }

    @Test
    fun `revoke fails closed immediately and across reload when key-file deletion fails`(@TempDir dir: Path) =
        runBlocking {
            val settings = dir.resolve("settings")
            val store = PeerStore(settings, clock = fixedClock)
            val req = PeerRequest(
                name = "agy-live",
                cwd = dir.toString(),
                sendTo = listOf("*"),
                owner = owner,
                nativeInbox = true,
                harness = McpHarness.AGY.definition.wire,
            )
            val reg = registered(store.register(req, emptySet()))
            val oldKey = Files.readString(reg.keyFile).trim()
            assertTrue(store.inboxRouting.usesReturnHelper("agy-live"))

            store.folder.ioGuard = PeerIoGuard { step, _ ->
                if (step == PeerIoStep.DELETE_TREE) throw IOException("delete blocked")
            }
            assertThrows(IOException::class.java) { runBlocking { store.revoke("agy-live") } }
            assertTrue(Files.exists(reg.keyFile), "simulated delete failure left peer.key on disk")
            assertNull(store.get("agy-live"))
            assertNull(store.principal("Bearer $oldKey"))
            assertFalse(store.inboxRouting.usesReturnHelper("agy-live"))
            assertFalse("agy-live" in store.nativeInboxes)
            assertFalse("agy-live" in store.harnesses)

            val rawJson = Json.parseToJsonElement(Files.readString(store.dir("agy-live").resolve(PEER_JSON))).jsonObject
            assertEquals("REVOKED", rawJson["keyState"]?.jsonPrimitive?.content)
            assertEquals("", rawJson["key"]?.jsonObject?.get("sha256")?.jsonPrimitive?.content)

            val reloaded = PeerStore(settings, clock = fixedClock)
            assertNull(reloaded.get("agy-live"))
            assertNull(reloaded.principal("Bearer $oldKey"))
            assertFalse(reloaded.inboxRouting.usesReturnHelper("agy-live"))
            assertNull(reloaded.ownedKeys.read("agy-live", reg.config.sessionId, owner))
            assertInstanceOf(PeerRegistration.Refused::class.java, reloaded.register(req, emptySet()))
            val codexReq = CodexRequest(
                CodexBinding("019a2f6c-4b1e-7c3d-9e8f-0a1b2c3d4e5f", dir.toString(), owner),
                dir.toString(),
                "agy-live",
            )
            assertInstanceOf(CodexAttach.Refused::class.java, reloaded.attachCodex(codexReq))

            assertTrue(reloaded.revoke("agy-live"))
            assertFalse(Files.exists(reloaded.dir("agy-live")))
        }

    @Test
    fun `registration generation and keyId mismatch reject stale principals`(@TempDir dir: Path) = runBlocking {
        val settings = dir.resolve("settings")
        val store = PeerStore(settings, clock = fixedClock)
        val deadOwner = NativeProcess(owner.pid, owner.procStart + "0", owner.pidDomain)

        val first = registered(store.register(PeerRequest("alpha", dir.toString(), listOf("*"), deadOwner), emptySet()))
        val firstKey = Files.readString(first.keyFile).trim()
        val firstPrincipal = checkNotNull(store.principal("Bearer $firstKey"))
        assertEquals(1L, firstPrincipal.generation)
        assertNotNull(store.get(firstPrincipal))

        // Dead-owner handoff keeps sessionId and key but advances registration generation.
        val taken = registered(store.register(PeerRequest("alpha", dir.toString(), listOf("*"), owner), emptySet()))
        assertEquals(first.config.sessionId, taken.config.sessionId)
        assertNull(store.get(firstPrincipal))
        assertNull(store.ownedKeys.read("alpha", first.config.sessionId, owner, generation = 1L))
        assertEquals(firstKey, store.ownedKeys.read("alpha", first.config.sessionId, owner, generation = 2L))
        val secondPrincipal = checkNotNull(store.principal("Bearer $firstKey"))
        assertEquals(2L, secondPrincipal.generation)
        assertNotNull(store.get(secondPrincipal))

        // Rotation keeps sessionId and generation but advances keyId.
        assertNotNull(store.rotate("alpha"))
        val rotatedKey = Files.readString(first.keyFile).trim()
        val rotatedPrincipal = checkNotNull(store.principal("Bearer $rotatedKey"))
        assertEquals(2L, rotatedPrincipal.generation)
        assertNotEquals(secondPrincipal.keyId, rotatedPrincipal.keyId)
        assertNull(store.get(secondPrincipal))
        assertNotNull(store.get(rotatedPrincipal))

        // Revoke + re-register with the same name mints a new sessionId.
        assertTrue(store.revoke("alpha"))
        val reregistered =
            registered(store.register(PeerRequest("alpha", dir.toString(), listOf("*"), owner), emptySet()))
        assertNotEquals(first.config.sessionId, reregistered.config.sessionId)
        assertNull(store.get(rotatedPrincipal))
        val finalKey = Files.readString(reregistered.keyFile).trim()
        assertNotNull(store.get(checkNotNull(store.principal("Bearer $finalKey"))))
    }

    @Test
    fun `boot fails closed on duplicate key hashes while keeping unrelated valid peers`(@TempDir dir: Path) =
        runBlocking {
            val settings = dir.resolve("settings")
            val store = PeerStore(settings, clock = fixedClock)
            val req = PeerRequest("valid-peer", dir.toString(), listOf("*"), owner)
            val valid = registered(store.register(req, emptySet()))
            val validKey = Files.readString(valid.keyFile).trim()
            val sharedKey = "splp_sharedduplicatekey0000000000000000000000"
            writeLegacyPeer(settings, "dup-a", sharedKey, sharedKey, dir)
            writeLegacyPeer(settings, "dup-b", sharedKey, sharedKey, dir)

            val reloaded = PeerStore(settings, clock = fixedClock)
            assertEquals(listOf("valid-peer"), reloaded.list().map { it.name })
            assertEquals("valid-peer", reloaded.principal("Bearer $validKey")?.name)
            assertNull(reloaded.principal("Bearer $sharedKey"))
            assertNull(reloaded.get("dup-a"))
            assertNull(reloaded.get("dup-b"))
        }

    @Test
    fun `attachCodex refuses to overwrite an active peer whose peer json became unreadable`(@TempDir dir: Path) =
        runBlocking {
            val settings = dir.resolve("settings")
            val store = PeerStore(settings, clock = fixedClock)
            val codexReq = CodexRequest(
                CodexBinding("019a2f6c-4b1e-7c3d-9e8f-0a1b2c3d4e5f", dir.toString(), owner),
                dir.toString(),
            )
            val attached = assertInstanceOf(CodexAttach.Attached::class.java, store.attachCodex(codexReq))
            val key = Files.readString(attached.keyFile).trim()
            Files.deleteIfExists(store.dir(attached.config.name).resolve(PEER_JSON))

            val refused = store.attachCodex(codexReq)
            assertInstanceOf(CodexAttach.Refused::class.java, refused)
            assertEquals(attached.config.name, store.principal("Bearer $key")?.name)
        }

    @Test
    fun `write label failure during dead-owner handoff keeps snapshot aligned with committed peer json`(
        @TempDir dir: Path,
    ) = runBlocking {
        val settings = dir.resolve("settings")
        val store = PeerStore(settings, clock = fixedClock)
        val deadOwner = NativeProcess(owner.pid, owner.procStart + "0", owner.pidDomain)
        val oldLabel = PeerLabel("old-display", "old-seat")
        val firstReq = PeerRequest("alpha", dir.toString(), listOf("*"), deadOwner, label = oldLabel)
        val first = registered(store.register(firstReq, emptySet()))
        val firstKey = Files.readString(first.keyFile).trim()
        val firstPrincipal = checkNotNull(store.principal("Bearer $firstKey"))

        store.folder.ioGuard = PeerIoGuard { step, _ ->
            if (step == PeerIoStep.WRITE_LABEL) throw IOException("label write failed")
        }
        val handoff = PeerRequest("alpha", dir.toString(), listOf("*"), owner, label = PeerLabel("new-display", "new"))
        assertThrows(IOException::class.java) { runBlocking { store.register(handoff, emptySet()) } }

        assertNull(store.get(firstPrincipal))
        val secondPrincipal = checkNotNull(store.principal("Bearer $firstKey"))
        assertEquals(2L, secondPrincipal.generation)
        assertNotNull(store.get(secondPrincipal))
        assertEquals(owner, store.nativeOwners["alpha"])
        assertEquals(oldLabel, store.labels["alpha"])
        assertNull(store.ownedKeys.read("alpha", first.config.sessionId, owner, generation = 1L))
        assertEquals(firstKey, store.ownedKeys.read("alpha", first.config.sessionId, owner, generation = 2L))

        val reloaded = PeerStore(settings, clock = fixedClock)
        assertNull(reloaded.get(firstPrincipal))
        assertEquals(secondPrincipal, reloaded.principal("Bearer $firstKey"))
        assertEquals(owner, reloaded.nativeOwners["alpha"])
        assertEquals(oldLabel, reloaded.labels["alpha"])
    }

    @Test
    fun `write label failure during fresh register rolls back both snapshot and disk peer`(@TempDir dir: Path) =
        runBlocking {
            val settings = dir.resolve("settings")
            val store = PeerStore(settings, clock = fixedClock)
            store.folder.ioGuard = PeerIoGuard { step, _ ->
                if (step == PeerIoStep.WRITE_LABEL) throw IOException("label write failed")
            }
            val req = PeerRequest("beta", dir.toString(), listOf("*"), owner, label = PeerLabel("beta-name", "beta"))
            assertThrows(IOException::class.java) { runBlocking { store.register(req, emptySet()) } }

            assertNull(store.get("beta"))
            assertFalse(Files.exists(store.dir("beta")))
            assertNull(PeerStore(settings, clock = fixedClock).get("beta"))
        }

    private fun checkSnapshotInvariants(snap: PeerSnapshot, violations: MutableCollection<String>) {
        val principalNames = snap.byKeyHash.values.map { it.name }.toSet()
        if (snap.peers.keys != principalNames) {
            violations += "peers=${snap.peers.keys} principalNames=$principalNames"
        }
        checkByKeyHash(snap, violations)
        val metaKeys = snap.codexes.keys + snap.nativeOwners.keys + snap.nativeInboxes +
            snap.harnesses.keys + snap.labels.keys
        if (!snap.peers.keys.containsAll(metaKeys)) {
            violations += "dangling metadata map entry in $snap"
        }
        if ("alpha" in snap.peers) checkAlphaView(snap, violations)
    }

    private fun checkByKeyHash(snap: PeerSnapshot, violations: MutableCollection<String>) {
        for ((hash, principal) in snap.byKeyHash) {
            val peer = snap.peers[principal.name]
            val matches = peer != null &&
                listOf(peer.keySha256, peer.sessionId, peer.keyId) ==
                listOf(hash, principal.sessionId, principal.keyId)
            if (!matches) {
                violations += "byKeyHash entry $principal out of sync with $peer"
            }
        }
    }

    private fun checkAlphaView(snap: PeerSnapshot, violations: MutableCollection<String>) {
        val isNative = "alpha" in snap.nativeInboxes
        val hasClaude = snap.harnesses["alpha"] == "claude-code"
        val sendAll = snap.peers["alpha"]?.sendTo == listOf("*")
        val hasLabel = snap.labels["alpha"]?.seat == "seat-alpha"
        val modeMatches = isNative == hasClaude && isNative == sendAll
        if (!modeMatches || !hasLabel) {
            violations += "torn alpha view: native=$isNative harness=${snap.harnesses["alpha"]} " +
                "sendTo=${snap.peers["alpha"]?.sendTo} label=${snap.labels["alpha"]}"
        }
    }

    private fun writeLegacyPeer(settings: Path, name: String, jsonKey: String, fileKey: String, cwd: Path) {
        val dir = Files.createDirectories(settings.resolve("peers").resolve(name))
        val hash = HexFormat.of().formatHex(
            MessageDigest.getInstance("SHA-256").digest(jsonKey.toByteArray(Charsets.UTF_8)),
        )
        val legacyJson = """
            {"v":1,"name":"$name","sessionId":"sid-$name","createdAt":1000,"cwd":"$cwd",
             "key":{"id":"k1","sha256":"$hash","rotatedAt":1000},
             "scope":{"sendTo":["*"]},"webhook":null,"owner":null}
        """.trimIndent()
        Files.writeString(dir.resolve(PEER_JSON), legacyJson + "\n")
        Files.writeString(dir.resolve("peer.key"), fileKey + "\n")
    }

    private fun registered(answer: PeerRegistration): PeerRegistration.Registered =
        assertInstanceOf(PeerRegistration.Registered::class.java, answer)
}
