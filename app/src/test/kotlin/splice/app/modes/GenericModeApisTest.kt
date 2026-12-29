package splice.app.modes

import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.path
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.turn.DisallowedToolCallMode
import splice.core.turn.NativePrincipal
import splice.core.turn.ObservedUsage
import splice.core.turn.ToolShapeOutcome
import splice.core.turn.ToolSurfaceEventSink
import splice.core.turn.ToolSurfaceEventTee
import splice.core.turn.ToolSurfacePolicy
import splice.core.turn.ToolSurfacePolicyCodec
import splice.core.turn.ToolSurfaceTurnMetrics
import splice.core.turn.TurnLifecycleDecision
import splice.core.turn.TurnLifecycleIdentity
import splice.core.turn.TurnLifecycleKind
import splice.core.turn.TurnLifecycleOutcome
import splice.core.turn.TurnLifecycleStart
import splice.core.turn.TurnTransport
import splice.core.util.LogSink
import splice.launch.LaunchModSettings
import splice.launch.LaunchNotice
import splice.launch.ModsOff
import splice.modes.api.FoundMode
import splice.modes.api.Mode
import splice.modes.api.ModeCaller
import splice.modes.api.ModeCatalog
import splice.modes.api.ModeHost
import splice.modes.api.ModeKind
import splice.modes.api.ModeLaunchClaims
import splice.modes.api.ModeLaunchInfo
import splice.modes.api.ModeLaunchRequest
import splice.modes.api.ModeManifest
import splice.modes.api.ModeNativeKeyVerdict
import splice.modes.api.ModeNativePrincipal
import splice.modes.api.ModeOffer
import splice.modes.api.ModeRawRequest
import splice.modes.api.ModeRawResponse
import splice.modes.api.ModeRawRoute
import splice.modes.api.ModeStore
import splice.modes.api.ModeStream
import splice.modes.api.ModeSurfaceRequest
import splice.modes.api.ModeToolSurface
import splice.modes.api.ModeToolSurfaceProvider
import splice.modes.api.ModeTurnDecision
import splice.modes.api.ModeTurnListener
import splice.modes.api.ModeTurnObserver
import splice.modes.api.ModeTurnRequest
import splice.modes.api.ModeTurnSettle
import splice.modes.api.ModeUpstreamAttempt
import splice.modeshost.DaemonModes
import splice.modeshost.ModeHostServices
import splice.modeshost.ModeLaunchClaimer
import splice.modeshost.ModeLaunchLookup
import splice.modeshost.ModeLifecycleSource
import splice.modeshost.ModePolicyResolver
import splice.modeshost.ModeRawRouteCall
import splice.modeshost.ModesNow
import splice.mods.sessions.InstalledModNames
import splice.mods.sessions.ModLaunches
import java.net.ConnectException
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList

class GenericModeApisTest {
    @TempDir lateinit var root: Path

    private class MemoryStore : ModeStore {
        private val values = HashMap<String, String>()

        override fun read(session: String): String? = values[session]

        override fun write(session: String, text: String) {
            values[session] = text
        }
    }

    private class FakeHost(private val launch: ModeLaunchInfo? = null) : ModeHost {
        override suspend fun verifyNativeKey(secret: String, command: String): ModeNativeKeyVerdict =
            ModeNativeKeyVerdict.Eligible("key-id", "person@example.invalid", command)

        override val nativeChatAvailable: Boolean = true

        override suspend fun allowedNative(principal: ModeNativePrincipal): Boolean = true

        override fun launch(owner: String): ModeLaunchInfo? = launch?.takeIf { it.owner == owner }
    }

    private fun found(
        name: String,
        handler: Mode,
        on: Boolean = true,
        only: List<String> = emptyList(),
        callersOff: List<ModeCaller> = emptyList(),
    ): FoundMode = FoundMode(
        ModeManifest(
            name,
            "A generic fixture.",
            name,
            handler.javaClass.name,
            emptyList(),
            ModeKind.DOOR,
            ModeOffer(on, only, emptyList(), callersOff),
        ),
        emptyList(),
        emptyList(),
        null,
        handler,
    )

    private fun modes(vararg found: FoundMode): DaemonModes {
        val list = found.toList()
        return DaemonModes(ModeCatalog(list, emptyList(), list.map { it.name }), emptyMap(), listOf("team"), root)
    }

    private fun rawRoute(
        route: ModeRawRoute,
        store: ModeStore,
        host: ModeHost = FakeHost(),
        log: LogSink = LogSink { },
    ) = ModeRawRouteCall("demo", route, store, host, log)

    @Test
    fun `a raw route sees path and query parameters, safe headers, exact body bytes, store and host`() =
        testApplication {
            val store = MemoryStore()
            val host = FakeHost(ModeLaunchInfo("owner", 42, true, false, setOf("quiet")))
            var seen: ModeRawRequest? = null
            val served = rawRoute(
                ModeRawRoute("GET", "/api/demo/items/{name}") { request ->
                    seen = request
                    request.store.write("last", request.params.getValue("name"))
                    ModeRawResponse.Json(
                        201,
                        buildJsonObject {
                            put("stored", request.store.read("last").orEmpty())
                            put("header", request.headers["X-Probe"]?.single().orEmpty())
                            put("credentials", request.headers.keys.joinToString(","))
                            put("host", request.host.nativeChatAvailable.toString())
                            put("launch", request.host.launch("owner")?.suppresses("quiet").toString())
                        },
                        mapOf("X-Mode" to "raw"),
                    )
                },
                store,
                host,
            )
            application {
                routing {
                    route("/api/{modePath...}") { handle { served.answer(call) } }
                }
            }
            val response = client.get("/api/demo/items/alpha?owner=ada&owner=grace") {
                header("X-Probe", "yes")
                header("Authorization", "Bearer hidden")
                header("Proxy-Authorization", "hidden")
                header("Cookie", "secret=1")
                header("Set-Cookie", "secret=1")
                header("X-Api-Key", "hidden")
            }
            assertEquals(HttpStatusCode.Created, response.status)
            assertEquals("raw", response.headers["X-Mode"])
            assertRawEcho(response.bodyAsText(), seen, store, host)
        }

    private fun assertRawEcho(text: String, seen: ModeRawRequest?, store: ModeStore, host: FakeHost) {
        val body = Json.parseToJsonElement(text).jsonObject
        assertEquals("alpha", body.getValue("stored").jsonPrimitive.content)
        assertEquals("yes", body.getValue("header").jsonPrimitive.content)
        assertEquals("true", body.getValue("host").jsonPrimitive.content)
        assertEquals("true", body.getValue("launch").jsonPrimitive.content)
        val headers = body.getValue("credentials").jsonPrimitive.content.split(",").toSet()
        listOf("authorization", "proxy-authorization", "cookie", "set-cookie", "x-api-key").forEach { name ->
            assertFalse(headers.any { it.equals(name, ignoreCase = true) }, name)
        }
        val recorded = checkNotNull(seen)
        assertEquals("GET", recorded.method)
        assertEquals("/api/demo/items/alpha", recorded.path)
        assertEquals(mapOf("name" to "alpha"), recorded.params)
        assertEquals(mapOf("owner" to "ada"), recorded.query)
        assertNull(recorded.body)
        assertEquals(store, recorded.store)
        assertEquals(host, recorded.host)
    }

    @Test
    fun `a raw route echoes exact bytes, bounds the body and answers a failure`() =
        testApplication {
            val store = MemoryStore()
            val echo = rawRoute(
                ModeRawRoute("POST", "/api/demo/echo", maxRequestBytes = 4) { request ->
                    ModeRawResponse.Bytes(200, checkNotNull(request.body), "application/octet-stream")
                },
                store,
            )
            val failing = rawRoute(ModeRawRoute("GET", "/api/demo/fail") { _ -> error("not shown") }, store)
            application {
                routing {
                    route("/api/{modePath...}") {
                        handle {
                            if (call.request.path() == "/api/demo/echo") echo.answer(call) else failing.answer(call)
                        }
                    }
                }
            }
            val bytes = byteArrayOf(0, 1, 2, 3)
            val echoed = client.post("/api/demo/echo") { setBody(bytes) }
            assertEquals(HttpStatusCode.OK, echoed.status)
            assertArrayEquals(bytes, echoed.bodyAsBytes())
            assertEquals("application/octet-stream", echoed.headers["Content-Type"])

            val tooLarge = client.post("/api/demo/echo") { setBody(byteArrayOf(0, 1, 2, 3, 4)) }
            assertEquals(HttpStatusCode.PayloadTooLarge, tooLarge.status)
            assertTrue("request body too large" in tooLarge.bodyAsText())

            val failed = client.get("/api/demo/fail")
            assertEquals(HttpStatusCode.InternalServerError, failed.status)
            val error = Json.parseToJsonElement(failed.bodyAsText()).jsonObject.getValue("error").jsonPrimitive.content
            assertEquals("mode demo failed: IllegalStateException", error)
        }

    @Test
    fun `a raw route streams chunks with its status, content type and headers`() = testApplication {
        val streamed = rawRoute(
            ModeRawRoute("GET", "/api/demo/stream") { _ ->
                ModeRawResponse.Stream(
                    202,
                    "text/plain",
                    ModeStream { sink, _ ->
                        sink.write("first\n".toByteArray())
                        sink.flush()
                        sink.write("second\n".toByteArray())
                        sink.close()
                    },
                    mapOf("X-Stream" to "yes"),
                )
            },
            MemoryStore(),
        )
        application {
            routing {
                route("/api/{modePath...}") { handle { streamed.answer(call) } }
            }
        }
        val stream = client.get("/api/demo/stream")
        assertEquals(HttpStatusCode.Accepted, stream.status)
        assertEquals("text/plain", stream.headers["Content-Type"])
        assertEquals("yes", stream.headers["X-Stream"])
        assertEquals("first\nsecond\n", stream.bodyAsText())
    }

    @Test
    fun `a mode's stream that fails is logged by its exception's name and never its words`() = testApplication {
        val thrown = mapOf(
            "file" to NoSuchFileException("plumcat9-file"),
            "network" to ConnectException("plumcat9 network"),
            "interrupt" to InterruptedException("plumcat9 interrupt"),
        )
        val logged = CopyOnWriteArrayList<String>()
        val interrupted = CopyOnWriteArrayList<String>()
        val log = LogSink { line ->
            logged += line
            // Reads the flag of the thread that served the stream, and clears it for the pool's next work.
            if (Thread.interrupted()) interrupted += line
        }
        val failing = rawRoute(
            ModeRawRoute("GET", "/api/demo/{kind}") { request ->
                val failure = thrown.getValue(request.params.getValue("kind"))
                ModeRawResponse.Stream(200, "text/plain", ModeStream { _, _ -> throw failure })
            },
            MemoryStore(),
            log = log,
        )
        application {
            routing {
                route("/api/{modePath...}") { handle { failing.answer(call) } }
            }
        }
        for (kind in thrown.keys) client.get("/api/demo/$kind").bodyAsText()

        val said = logged.joinToString("\n")
        assertFalse("plumcat9" in said, said)
        assertTrue("modes.route.stream_closed: NoSuchFileException at " in said, said)
        assertTrue("modes.route.stream_closed: ConnectException at " in said, said)
        assertTrue("modes.route.stream_failed: InterruptedException at " in said, said)
        assertTrue(interrupted.single().contains("InterruptedException"), "the thread stays interrupted: $interrupted")
    }

    private class LaunchMode(private val result: (ModeLaunchRequest) -> String?) : Mode, ModeLaunchClaims {
        val seen = mutableListOf<ModeLaunchRequest>()

        override fun claimLaunch(request: ModeLaunchRequest): String? {
            seen += request
            return result(request)
        }
    }

    @Test
    fun `launch claims run in catalog order and pass the proof along unless a mode declines or throws`() {
        val first = LaunchMode { request ->
            assertEquals("owner", request.owner)
            assertEquals(17L, request.pid)
            assertTrue(request.alive)
            assertFalse(request.modsOff)
            assertEquals(setOf("quiet"), request.modsOffNames)
            assertTrue(request.suppresses("quiet"))
            assertFalse(request.suppresses("other"))
            assertEquals("/work", request.cwd)
            assertEquals("original", request.existingProof)
            "claimed"
        }
        val second = LaunchMode { request ->
            assertEquals("claimed", request.existingProof)
            "second"
        }
        val throwing = LaunchMode { error("boom") }
        val off = LaunchMode { "never" }
        val held = modes(
            found("first", first),
            found("second", second),
            found("throwing", throwing),
            found("off", off, on = false),
        )
        val logs = mutableListOf<String>()
        val claimer = ModeLaunchClaimer(ModesNow { held }, LogSink { logs += it })
        val launch = LaunchNotice("owner", 17, "/work", LaunchModSettings(modsOff = ModsOff(names = setOf("quiet"))))
        assertEquals("second", claimer.claim(launch, "original", alive = true))
        assertNull(first.seen.single().store.read("probe"))
        assertTrue(off.seen.isEmpty())
        assertTrue(logs.single().contains("mode throwing failed: IllegalStateException"))
    }

    private class ObservingMode(
        private val onBegin: (ModeTurnRequest) -> ModeTurnListener?,
    ) : Mode, ModeTurnObserver {
        override fun begin(request: ModeTurnRequest): ModeTurnListener? = onBegin(request)
    }

    private fun observationListener(events: MutableList<String>): ModeTurnListener =
        object : ModeTurnListener {
            override fun attempt(attempt: ModeUpstreamAttempt) {
                events += "attempt ${attempt.transport.wire} ${attempt.status} ${attempt.elapsedMs}"
            }

            override fun settle(settle: ModeTurnSettle) {
                events += "settle ${settle.outcome.wire} ${settle.usage}"
            }

            override fun onToolSurfaceApplied(metrics: ToolSurfaceTurnMetrics) {
                events += "applied ${metrics.declaredToolsCount}/${metrics.filteredToolsCount}"
            }

            override fun onDisallowedToolCall(mode: DisallowedToolCallMode) {
                events += "denied ${mode.name}"
            }
        }

    @Test
    fun `turn observation reports identity, attempts, settled usage and tool-surface events only when on`() {
        val events = mutableListOf<String>()
        val listener = observationListener(events)
        val observed = ObservingMode { request ->
            events += "begin ${request.sessionId} ${request.launchOwner} ${request.head} ${request.caller?.wire}"
            events += "kind ${request.kind.name}"
            events += "headers ${request.headers.keys.sorted()}"
            events += "native ${request.native?.person}"
            events += "launch ${request.launch?.owner} ${request.launch?.modsOffNames}"
            listener
        }
        val other = ObservingMode { error("an off mode is not asked") }
        val held = modes(
            found("observer", observed, callersOff = listOf(ModeCaller.DESKTOP)),
            found("off", other, on = false),
        )
        val launch = ModeLaunchInfo("owner", 42, true, false, setOf("quiet"))
        val source = ModeLifecycleSource(ModesNow { held }, ModeLaunchLookup { launch })
        val principal = NativePrincipal("key-id", "person@example.invalid", "team")
        val start = TurnLifecycleStart(
            TurnLifecycleIdentity("session", "owner", "team", "door", "model"),
            TurnLifecycleKind.MESSAGES,
            mapOf(
                "x-splice-private" to listOf("one", "two"),
                "x-claude-code-session-id" to listOf("claude"),
                "authorization" to listOf("secret"),
            ),
            native = principal,
        )
        val observer = checkNotNull(source.begin(start))
        observer.upstream(TurnTransport.HTTP, 200, 12)
        observer.upstream(TurnTransport.WS, null, 3)
        observer.onToolSurfaceApplied(ToolSurfaceTurnMetrics("digest", 3, 2))
        observer.onDisallowedToolCall(DisallowedToolCallMode.REFUSE)
        observer.completed(TurnLifecycleOutcome.OK, ObservedUsage(10, 4, 2, 1))
        assertObservedEvents(events)
        assertNull(source.begin(start.copy(identity = start.identity.copy(caller = "desktop"))))
    }

    @Test
    fun `pre-dispatch admission enforces Denied 403 and 409 and aborts earlier listeners`() {
        val events = mutableListOf<String>()
        val first = ObservingMode { observationListener(events) }
        val seenHeaders = mutableListOf<Set<String>>()
        val gate = object : Mode, ModeTurnObserver {
            override val observedHeaderPrefixes: Set<String> = setOf("x-qgre-", "auth")

            override fun admit(request: ModeTurnRequest): ModeTurnDecision {
                seenHeaders += request.headers.keys
                val epoch = request.headers["x-qgre-policy-epoch"]?.singleOrNull()
                return when (epoch) {
                    "7" -> ModeTurnDecision.Admitted(observationListener(events))
                    "stale" -> ModeTurnDecision.Denied(409, "policy epoch mismatch", "pin_mismatch")
                    else -> ModeTurnDecision.Denied(403, "missing rollout pin", "pin_missing")
                }
            }
        }
        val held = modes(found("first", first), found("gate", gate))
        val source = ModeLifecycleSource(ModesNow { held }, ModeLaunchLookup { null })
        assertEquals(setOf("x-qgre-", "auth"), source.observedHeaderPrefixes())
        val base = TurnLifecycleStart(
            TurnLifecycleIdentity("session", "owner", "team", "door", "model"),
            TurnLifecycleKind.MESSAGES,
            mapOf(
                "x-splice-gym-episode-id" to listOf("ep-1"),
                "x-qgre-policy-epoch" to listOf("stale"),
                "authorization" to listOf("Bearer secret"),
                "x-api-key" to listOf("secret-key"),
            ),
        )
        val denied409 = source.admit(base) as TurnLifecycleDecision.Denied
        assertEquals(409, denied409.status)
        assertEquals("policy epoch mismatch", denied409.reason)
        assertEquals("pin_mismatch", denied409.code)
        assertEquals(setOf("x-splice-gym-episode-id", "x-qgre-policy-epoch"), seenHeaders.single())
        assertEquals(listOf("settle error null"), events)

        val missingPin = base.copy(headers = base.headers - "x-qgre-policy-epoch")
        val denied403 = source.admit(missingPin) as TurnLifecycleDecision.Denied
        assertEquals(403, denied403.status)
        assertEquals("pin_missing", denied403.code)

        val admitted = source.admit(base.copy(headers = base.headers + ("x-qgre-policy-epoch" to listOf("7"))))
        assertTrue(admitted is TurnLifecycleDecision.Admitted)
    }

    private fun assertObservedEvents(events: List<String>) {
        assertEquals(
            listOf(
                "begin session owner team door",
                "kind MESSAGES",
                "headers [x-claude-code-session-id, x-splice-private]",
                "native person@example.invalid",
                "launch owner [quiet]",
                "attempt http 200 12",
                "attempt ws null 3",
                "applied 3/2",
                "denied REFUSE",
                "settle ok ModeUsage(input=10, output=4, cacheRead=2, cacheCreation=1)",
            ),
            events,
        )
    }

    private class SurfaceMode(
        private val answer: (ModeSurfaceRequest) -> ModeToolSurface?,
    ) : Mode, ModeToolSurfaceProvider {
        val asked = mutableListOf<ModeSurfaceRequest>()

        override fun toolSurface(request: ModeSurfaceRequest): ModeToolSurface? {
            asked += request
            return answer(request)
        }
    }

    @Test
    fun `tool surface provider resolves for head, native and MCP requests and reports shaping events`() {
        val sink = object : ToolSurfaceEventSink {
            val metrics = mutableListOf<ToolSurfaceTurnMetrics>()
            val denied = mutableListOf<DisallowedToolCallMode>()

            override fun onToolSurfaceApplied(metrics: ToolSurfaceTurnMetrics) {
                this.metrics += metrics
            }

            override fun onDisallowedToolCall(mode: DisallowedToolCallMode) {
                denied += mode
            }
        }
        val policy = ToolSurfacePolicy(allowTools = listOf("read"))
        val provider = SurfaceMode { request ->
            if (request.mcpServer != "blocked") ModeToolSurface(policy, sink) else null
        }
        val held = modes(found("surface", provider, only = listOf("team")))
        val resolver = ModePolicyResolver(ModesNow { held }, head = "team", caller = ModeCaller.DOOR).forHead("team")
        val active = checkNotNull(resolver.resolve("session", "owner"))
        assertTrue(active.policy.isToolAllowed("read"))
        assertFalse(active.policy.isToolAllowed("write"))
        val shaped = active.shapeAnthropicRequest(
            Json.parseToJsonElement("""{"tools":[{"name":"read"},{"name":"write"}]}""").jsonObject,
        )
        assertTrue(shaped is ToolShapeOutcome.Shaped)
        val seen = provider.asked.single()
        assertEquals("session", seen.sessionId)
        assertEquals("owner", seen.launchOwner)
        assertEquals("team", seen.head)
        assertEquals(ModeCaller.DOOR, seen.caller)
        assertEquals(listOf(ToolSurfaceTurnMetrics(ToolSurfacePolicyCodec.digest(policy), 2, 1)), sink.metrics)
        active.events?.onDisallowedToolCall(DisallowedToolCallMode.REFUSE)
        assertEquals(listOf(DisallowedToolCallMode.REFUSE), sink.denied)

        val native = checkNotNull(resolver.resolveNative("session", "owner", "key", "person", "team"))
        assertTrue(native.policy.isToolAllowed("read"))
        assertEquals(ModeNativePrincipal("key", "person", "team"), provider.asked.last().native)
        val mcpResolver = ModePolicyResolver(ModesNow { held }, null, null)
        assertNull(mcpResolver.resolve("session", "owner", "team", "blocked"))
        val mcp = mcpResolver.resolve("session", "owner", "team", "notes")
        assertNotNull(mcp)
        assertEquals("notes", provider.asked.last().mcpServer)
        val outside = ModePolicyResolver(ModesNow { held }, head = "outside", caller = ModeCaller.DOOR)
            .forHead("outside")
        val askedBefore = provider.asked.size
        assertNull(outside.resolve("session", "owner"))
        assertEquals(askedBefore, provider.asked.size)
    }

    @Test
    fun `a tool surface provider that throws is treated as no policy`() {
        val broken = SurfaceMode { error("boom") }
        val held = modes(found("broken", broken))
        val resolver = ModePolicyResolver(ModesNow { held }, null, null)
        val logs = mutableListOf<String>()
        val logged = ModePolicyResolver(ModesNow { held }, null, null, LogSink { logs += it })
        assertNull(resolver.resolve("session", "owner"))
        assertNull(logged.resolve("session", "owner"))
        assertTrue(logs.single().contains("mode broken failed: IllegalStateException"))
    }

    @Test
    fun `event tee delivers each tool surface event to both sinks once`() {
        val first = mutableListOf<String>()
        val second = mutableListOf<String>()
        val a = object : ToolSurfaceEventSink {
            override fun onToolSurfaceApplied(metrics: ToolSurfaceTurnMetrics) {
                first += "apply"
            }

            override fun onDisallowedToolCall(mode: DisallowedToolCallMode) {
                first += "deny"
            }
        }
        val b = object : ToolSurfaceEventSink {
            override fun onToolSurfaceApplied(metrics: ToolSurfaceTurnMetrics) {
                second += "apply"
            }

            override fun onDisallowedToolCall(mode: DisallowedToolCallMode) {
                second += "deny"
            }
        }
        val tee = ToolSurfaceEventTee(a, b)
        tee.onToolSurfaceApplied(ToolSurfaceTurnMetrics("d", 1, 1))
        tee.onDisallowedToolCall(DisallowedToolCallMode.RETURN_TOOL_ERROR)
        assertEquals(listOf("apply", "deny"), first)
        assertEquals(listOf("apply", "deny"), second)
    }

    @Test
    fun `host services expose live launch state and refuse native checks without server mode`() {
        val launches = ModLaunches(
            root.resolve("mods"),
            LogSink {},
            object : InstalledModNames {
                override fun names(): Set<String> = emptySet()
            },
        )
        val host = ModeHostServices(launches)
        val owner = "11111111-1111-1111-1111-111111111111"
        val pid = ProcessHandle.current().pid()
        launches.launched(
            LaunchNotice(
                owner,
                pid,
                root.toString(),
                LaunchModSettings(modsOff = ModsOff(names = setOf("alpha"))),
            ),
        )
        val launch = checkNotNull(host.launch(owner))
        assertTrue(launch.alive)
        assertEquals(pid, launch.pid)
        assertFalse(launch.modsOff)
        assertEquals(setOf("alpha"), launch.modsOffNames)
        assertTrue(launch.suppresses("alpha"))
        assertNull(host.launch("missing"))
        assertFalse(host.nativeChatAvailable)
        val principal = ModeNativePrincipal("key", "person@example.invalid", "team")
        runBlocking {
            assertEquals(ModeNativeKeyVerdict.Refused("server_unavailable"), host.verifyNativeKey("secret", "team"))
            assertFalse(host.allowedNative(principal))
        }
        launches.stop()
    }
}
