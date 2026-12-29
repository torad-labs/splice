package splice.app.control

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.control.mount.UsageReadWarmup
import splice.core.auth.AuthDescription
import splice.core.auth.AuthProvider
import splice.core.head.Head
import splice.core.head.HeadHealth
import splice.core.perf.PerfKeys
import splice.diagnostics.logs.HeadLogSource
import splice.head.compact.CompactView
import splice.head.compact.HeadCompactSource
import splice.storage.config.ConfigService
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.upstream.Ticker
import splice.usage.economics.EconomicsBytes
import splice.usage.economics.EconomicsCost
import splice.usage.economics.EconomicsRead
import splice.usage.economics.EconomicsRow
import splice.usage.economics.EconomicsTokens
import splice.usage.economics.EconomicsTools
import splice.usage.economics.EconomicsTurnCounts
import splice.usage.economics.HeadEconomicsSource
import splice.usage.perf.PerfProjectionRead
import splice.usage.perf.PerfRow
import splice.usage.perf.PerfRowsProjection
import splice.usage.perf.PerfRowsSource
import splice.usage.perf.PerfRowsWindow
import splice.usage.perf.PerfTurnFacts
import splice.usage.perf.ProjectedPerfRowsSource
import splice.usage.quota.HeadUsageSource
import splice.usage.quota.UsageView
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

private const val PENDING_HEADER = "x-splice-read-pending"

// Shorter than the 10 s a held scan waits for its release, so an answer that never comes is named by the test itself.
private const val FIRST_ANSWER_MS = 5_000L

class ColdUsageReadRouteTest {
    @Test
    fun `a cold hourly read answers pending before its scan can finish`(@TempDir dir: Path) = runBlocking<Unit> {
        val fixture = Fixture(dir)
        fixture.withServer {
            val request = async { fixture.get("/api/economics", pending = true) }
            fixture.entered.await()
            val first = withTimeoutOrNull(FIRST_ANSWER_MS) { request.await() }
            fixture.release.countDown()
            request.await()
            assertNotNull(first, "the real first response must arrive while the cold scan is still held")
            val loading = first!!.head()
            assertEquals(true, loading["read_pending"]?.jsonPrimitive?.booleanOrNull)
            assertTrue(loading.getValue("buckets").jsonArray.isEmpty())
            val finished = fixture.untilReady("/api/economics")
            val legacy = fixture.get("/api/economics", pending = false)
            assertEquals(legacy.head(), finished.head(), "the same synchronous reader owns the final hourly totals")
            val bucket = finished.head().getValue("buckets").jsonArray.single().jsonObject
            assertEquals(5L, bucket.getValue("turns").jsonPrimitive.content.toLong())
        }
    }

    @Test
    fun `a cold request window answers pending and retains its complete totals after release`(@TempDir dir: Path) =
        runBlocking<Unit> {
            val fixture = Fixture(dir)
            fixture.withServer {
                val path = fixture.requestsPath()
                val request = async { fixture.get(path, pending = true) }
                fixture.entered.await()
                val first = withTimeoutOrNull(FIRST_ANSWER_MS) { request.await() }
                fixture.release.countDown()
                request.await()
                assertNotNull(first, "request-window reads must not wait on the cold source monitor")
                assertEquals(true, first!!.head()["read_pending"]?.jsonPrimitive?.booleanOrNull)
                assertTrue(!first.head().containsKey("count"), "unknown is not an invented zero request count")
                assertTrue(!first.head().containsKey("usage"), "no partial usage is presented as a complete total")
                val finished = fixture.untilReady(path)
                assertEquals(fixture.get(path, pending = false), finished)
                assertEquals(2L, finished.head().getValue("count").jsonPrimitive.content.toLong())
            }
        }

    @Test
    fun `daemon startup begins preparation without an economics or request route call`(@TempDir dir: Path) =
        runBlocking<Unit> {
            val fixture = Fixture(dir)
            fixture.withServer {
                val began = withTimeoutOrNull(FIRST_ANSWER_MS) {
                    fixture.entered.await()
                    true
                }
                fixture.release.countDown()
                assertEquals(true, began, "startup, not the first Usage route, owns the preparation trigger")
                fixture.untilReady("/api/economics")
            }
        }

    @Test
    fun `a legacy console waits for its original complete answer instead of receiving a pending body`(
        @TempDir dir: Path,
    ) =
        runBlocking<Unit> {
            val fixture = Fixture(dir)
            fixture.withServer {
                val request = async { fixture.get("/api/economics", pending = false) }
                fixture.entered.await()
                val early = withTimeoutOrNull(100) { request.await() }
                fixture.release.countDown()
                val complete = request.await()
                assertEquals(null, early)
                assertTrue(!complete.head().containsKey("read_pending"))
                val bucket = complete.head().getValue("buckets").jsonArray.single().jsonObject
                assertEquals(5L, bucket.getValue("turns").jsonPrimitive.content.toLong())
            }
        }

    @Test
    fun `startup warms a projected source through its projection and a read during the warm waits, then agrees`(
        @TempDir dir: Path,
    ) = runBlocking<Unit> {
        val fixture = Fixture(dir, projected = true)
        fixture.withServer {
            val path = fixture.requestsPath()
            val request = async { fixture.get(path, pending = true) }
            fixture.entered.await()
            val first = withTimeoutOrNull(FIRST_ANSWER_MS) { request.await() }
            fixture.release.countDown()
            request.await()
            assertNotNull(first, "a read during the warm must not wait on the scan")
            assertEquals(true, first!!.head()["read_pending"]?.jsonPrimitive?.booleanOrNull)
            val finished = fixture.untilReady(path)
            val direct = fixture.get(path, pending = false)
            assertEquals(direct, finished, "the read after the warm has the counts of a direct one")
            assertEquals(2L, finished.head().getValue("count").jsonPrimitive.content.toLong())
            assertTrue(fixture.projectedScans.get() >= 1, "the warm reads the window the way the turns route will")
        }
    }

    @Test
    fun `cancelling preparation during economics prevents the next request scan`(@TempDir dir: Path) =
        runBlocking<Unit> {
            val fixture = Fixture(dir)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                UsageReadWarmup(
                    scope,
                    UsageHeadAdapter.providers(providerBooks(mapOf("synthetic" to fixture.managed()))),
                    Dispatchers.IO,
                ).start()
                withTimeout(5_000) { fixture.entered.await() }
                scope.cancel()
                fixture.release.countDown()
                withTimeout(5_000) { scope.coroutineContext.job.join() }
                assertEquals(
                    0,
                    fixture.perfScans.get(),
                    "a cancelled owner may finish its current read, never start another",
                )
            } finally {
                scope.cancel()
                fixture.release.countDown()
                fixture.closeUnstarted()
            }
        }

    @Test
    fun `a prepared head's hourly totals are read again on a tick, so the first open after hours finds them held`(
        @TempDir dir: Path,
    ) = runBlocking<Unit> {
        val fixture = Fixture(dir)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val heads = UsageHeadAdapter.providers(providerBooks(mapOf("synthetic" to fixture.managed())))
        val tick = CompletableDeferred<Unit>()
        val ticks = AtomicInteger()
        try {
            fixture.release.countDown()
            val warmup = UsageReadWarmup(
                scope,
                heads,
                Dispatchers.IO,
                ticker = Ticker {
                    tick.await()
                    ticks.incrementAndGet() == 1
                },
            )
            warmup.start()
            withTimeout(5_000) { while (!warmup.economicsReady(heads.all().single())) kotlinx.coroutines.yield() }
            val before = fixture.economicsReads.get()
            tick.complete(Unit)
            withTimeout(5_000) { while (fixture.economicsReads.get() == before) kotlinx.coroutines.yield() }
        } finally {
            scope.cancel()
            fixture.closeUnstarted()
        }
    }

    @Test
    fun `hourly totals are ready before the request window finishes warming, so the first open is not held`(
        @TempDir dir: Path,
    ) = runBlocking<Unit> {
        val fixture = Fixture(dir, holdWindow = true)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val heads = UsageHeadAdapter.providers(providerBooks(mapOf("synthetic" to fixture.managed())))
        try {
            fixture.release.countDown()
            val warmup = UsageReadWarmup(scope, heads, Dispatchers.IO)
            warmup.start()
            val head = heads.all().single()
            withTimeout(5_000) { while (!warmup.economicsReady(head)) kotlinx.coroutines.yield() }
            val since = System.currentTimeMillis() - 60_000
            assertEquals(false, warmup.requestsReady(head, since), "the window is still held")
        } finally {
            fixture.windowGate.countDown()
            scope.cancel()
            fixture.closeUnstarted()
        }
    }

    @Test
    fun `a request window that cannot be read leaves the hourly totals readable and is told to the requests`(
        @TempDir dir: Path,
    ) = runBlocking<Unit> {
        val fixture = Fixture(dir)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val broken = PerfRowsSource { throw java.io.IOException("the archive cannot be read") }
        val managed = fixture.managed().let { it.copy(sources = it.sources.copy(perfRows = broken)) }
        val head = UsageHeadAdapter.providers(providerBooks(mapOf("synthetic" to managed)))
        try {
            fixture.release.countDown()
            val warmup = UsageReadWarmup(scope, head, Dispatchers.IO)
            warmup.start()
            val since = System.currentTimeMillis() - 60_000
            val told = withTimeout(5_000) {
                var failure: Throwable? = null
                while (failure == null) {
                    // the totals are asked first each time, as a page that opens Usage does
                    warmup.economicsReady(head.all().single())
                    failure = runCatching { warmup.requestsReady(head.all().single(), since) }.exceptionOrNull()
                    kotlinx.coroutines.yield()
                }
                failure
            }
            assertEquals("the archive cannot be read", told.message)
        } finally {
            scope.cancel()
            fixture.closeUnstarted()
        }
    }

    private class Fixture(dir: Path, private val projected: Boolean = false, holdWindow: Boolean = false) {
        val windowGate = CountDownLatch(if (holdWindow) 1 else 0)
        val entered = CompletableDeferred<Unit>()
        val release = CountDownLatch(1)
        val perfScans = AtomicInteger()
        val economicsReads = AtomicInteger()
        val projectedScans = AtomicInteger()
        private val now = System.currentTimeMillis()
        private val paths = StatePaths(baseOverride = dir)
        private val mgmt = MgmtKey(paths)
        private val key = mgmt.get()
        private val client = HttpClient(CIO)
        private val server = controlServerFor(
            0,
            mapOf("synthetic" to managed()),
            ConfigService(paths),
            ControlAuth(mgmt, {}),
        )

        suspend fun <T> withServer(action: suspend kotlinx.coroutines.CoroutineScope.() -> T): T {
            server.start()
            return try {
                withTimeout(15_000) { coroutineScope(action) }
            } finally {
                release.countDown()
                server.stop()
                client.close()
            }
        }

        suspend fun get(path: String, pending: Boolean): JsonObject {
            val response = client.get("http://127.0.0.1:${server.listeningPort}$path") {
                header("Authorization", "Bearer $key")
                if (pending) header(PENDING_HEADER, "1")
            }
            assertEquals(200, response.status.value)
            return Json.parseToJsonElement(response.bodyAsText()).jsonObject
        }

        suspend fun untilReady(path: String): JsonObject = withTimeout(5_000) {
            var response = get(path, pending = true)
            while (response.head()["read_pending"]?.jsonPrimitive?.booleanOrNull == true) {
                kotlinx.coroutines.yield()
                response = get(path, pending = true)
            }
            response
        }

        fun requestsPath(): String =
            "/api/perf/turns?head=synthetic&n=1&since=${now - 60_000}&until=${now + 1}&local=0"

        fun closeUnstarted() { client.close() }

        fun managed(): ManagedHead = ManagedHead(
            head = object : Head {
                override val key = "synthetic"
                override val label = "Synthetic"
                override val port = 0
                override suspend fun start() = Unit
                override suspend fun stop() = Unit
                override fun healthSnapshot() = HeadHealth(true, true, 0, "synthetic")
            },
            auth = object : AuthProvider {
                override suspend fun credentials() = null
                override suspend fun describe() = AuthDescription(true, "synthetic", emptyMap())
            },
            sources = HeadSources(
                usage = HeadUsageSource { UsageView(0, 0, null) },
                compact = object : HeadCompactSource {
                    override fun summary(tailN: Int) = CompactView(0, emptyMap(), emptyList())
                },
                logs = object : HeadLogSource {
                    override fun tail(lines: Int) = ""
                    override fun path() = ""
                },
                economics = economicsSource(),
                perfRows = perfSource(),
            ),
            usageWarning = UsageWarningSource { UsageWarning(warnPct = 80, warnTokens5h = 0) },
        )

        private fun economicsSource(): HeadEconomicsSource = HeadEconomicsSource {
            economicsReads.incrementAndGet()
            entered.complete(Unit)
            check(release.await(10, TimeUnit.SECONDS)) { "the synthetic scan was not released" }
            EconomicsRead.Rows(
                listOf(
                    EconomicsRow(
                        hour = now / 3_600_000 * 3_600_000,
                        counts = EconomicsTurnCounts(turns = 5),
                        tokens = EconomicsTokens(
                            inTokens = 100,
                            cachedTokens = 30,
                            cacheWriteTokens = 10,
                            outTokens = 7,
                        ),
                        bytes = EconomicsBytes(reqBytes = 20, upstreamBytes = 18),
                        tools = EconomicsTools(toolsEager = 3, toolsDeferred = 1, deferralTurns = 1),
                        rateLimited = 0,
                        cost = EconomicsCost(costUsd = 1.25, unpricedTurns = 0),
                    ),
                ),
            )
        }

        private fun perfSource(): PerfRowsSource = if (projected) ProjectedSynthetic() else PerfRowsSource { counted() }

        /** A source that keeps a projection, as the file source does, and counts which of its two reads was asked. */
        private inner class ProjectedSynthetic : PerfRowsSource, ProjectedPerfRowsSource {
            override fun window(sinceMs: Long): PerfRowsWindow = counted()

            override fun <T> projected(sinceMs: Long, read: PerfProjectionRead<T>): T {
                projectedScans.incrementAndGet()
                val held = scan()
                return read(
                    object : PerfRowsProjection {
                        override val window: PerfRowsWindow = held
                        override fun complete(rows: List<PerfRow>): List<PerfRow> = rows
                    },
                )
            }
        }

        private fun counted(): PerfRowsWindow {
            perfScans.incrementAndGet()
            return scan()
        }

        private fun scan(): PerfRowsWindow {
            entered.complete(Unit)
            check(release.await(10, TimeUnit.SECONDS)) { "the synthetic scan was not released" }
            check(windowGate.await(10, TimeUnit.SECONDS)) { "the synthetic request window was not released" }
            return PerfRowsWindow(
                listOf(1L, 2L).map { index ->
                    PerfRow(
                        ts = now - index,
                        outcome = "ok",
                        fields = mapOf(
                            PerfKeys.IN_TOKENS to 100,
                            PerfKeys.OUT_TOKENS to 7,
                            PerfKeys.CACHED_TOKENS to 30,
                            PerfKeys.CACHE_WRITE_TOKENS to 10,
                        ),
                        facts = PerfTurnFacts(model = "synthetic", account = "synthetic", compact = false),
                    )
                },
            )
        }
    }
}

private fun JsonObject.head(): JsonObject = getValue("heads").jsonArray.single().jsonObject
