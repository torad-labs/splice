// NEW: the Version card's "Check" through its real routes. The one fake is the network edge: the fetch answers the
// release assets a tap asks for, and records what was asked.
package splice.lifecycle.upgrade

import io.ktor.client.request.post
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.terminal.TerminalOutput
import splice.core.util.EnvReader
import splice.core.util.WallClock
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

// Releases download from splice.torad.ai/download since Oct 31 (the release download does not belong on GitHub).
private const val LATEST_BASE = "https://splice.torad.ai/download/latest"

class UpgradeCheckRoutesTest {
    private val asked = CopyOnWriteArrayList<String>()
    private var now = 1_000_000L
    private var shim: String? = launchShim("0.4.1")
    private var sums: String? = null

    /** The release the site publishes as soon as one read has its shim. */
    private var next: String? = null
    private var hold: CountDownLatch? = null
    private var entered = CountDownLatch(1)

    private fun launchShim(version: String) = "#!/bin/sh\nSPLICE_GATEWAY_VERSION=\"$version\"\n"

    private fun sha(text: String) =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    private val fetch = UpgradeFetch { url ->
        asked += url
        entered.countDown()
        hold?.await(WAIT_S, TimeUnit.SECONDS)
        when (url.substringAfterLast('/')) {
            SUMS_ASSET -> (sums ?: shim?.let { "${sha(it)}  $SHIM_ASSET\n" })?.toByteArray()
            SHIM_ASSET -> shim?.toByteArray().also { next?.let { shim = it } }
            else -> null
        }
    }

    private val checks = UpgradeChecks(
        env = EnvReader { null },
        clock = WallClock { now },
        release = UpgradeRelease(
            TerminalOutput { },
            fetch,
            UpgradeProcess { _, _ -> UpgradeExit(NO_SUCH_COMMAND, "") },
            "java",
        ),
    )

    private fun ApplicationTestBuilder.mount(checks: UpgradeChecks = this@UpgradeCheckRoutesTest.checks) {
        val routes = UpgradeCheckRoutes({ checks }, Dispatchers.IO)
        application {
            routing {
                post("/api/upgrade/check") { routes.check(call) }
            }
        }
    }

    private fun HttpResponse.state() =
        Json.parseToJsonElement(kotlinx.coroutines.runBlocking { bodyAsText() }).jsonObject

    @Test
    fun `a tap reads the newest version from the verified release`() =
        testApplication {
            mount()
            val tap = client.post("/api/upgrade/check")
            assertEquals(HttpStatusCode.OK, tap.status)
            assertEquals("read", tap.state().getValue("state").jsonPrimitive.content)
            assertEquals("0.4.1", tap.state().getValue("latest").jsonPrimitive.content)
            assertEquals(now, tap.state().getValue("read_at_epoch_millis").jsonPrimitive.content.toLong())
            assertTrue(asked.all { it.startsWith("$LATEST_BASE/") }, "only the release assets are asked for: $asked")
        }

    @Test
    fun `a failed read after a good one answers not read and drops the older version`() = testApplication {
        mount()
        client.post("/api/upgrade/check")
        now += 60_000
        shim = null
        val failed = client.post("/api/upgrade/check").state()
        assertEquals("not_read", failed.getValue("state").jsonPrimitive.content)
        assertEquals(JsonNull, failed.getValue("latest"))
    }

    @Test
    fun `a shim that does not match the published sums is not read`() = testApplication {
        mount()
        sums = "${sha("something else")}  $SHIM_ASSET\n"
        val tap = client.post("/api/upgrade/check").state()
        assertEquals("not_read", tap.getValue("state").jsonPrimitive.content)
        assertEquals(JsonNull, tap.getValue("latest"))
        assertTrue(tap.getValue("reason").jsonPrimitive.content.contains("sha256 verification FAILED"))
    }

    /** RED before: a version line that is not a version was published as the newest release. */
    @Test
    fun `a shim whose version line is no version is not read`() = testApplication {
        mount()
        shim = launchShim("1.2.3bad")
        val tap = client.post("/api/upgrade/check").state()
        assertEquals("not_read", tap.getValue("state").jsonPrimitive.content)
        assertEquals(JsonNull, tap.getValue("latest"))
    }

    @Test
    fun `a beta tap names the newest release even when its tag carries build metadata`() {
        val list = """
            [{"draft":false,"prerelease":false,"tag_name":"v0.4.1+build.7"},
             {"draft":false,"prerelease":true,"tag_name":"v0.4.1-beta.2"}]
        """.trimIndent()
        val beta = AutoUpdateSettings { AutoUpdatePolicy(enabled = true, beta = true) }
        val onBeta = UpgradeChecks(
            env = EnvReader { null },
            clock = WallClock { now },
            settings = beta,
            channel = ReleaseChannel(EnvReader { null }, UpgradeFetch { list.toByteArray() }),
        )
        val read = (onBeta.check() as UpgradeCheckOutcome.Done).snapshot
        assertEquals("0.4.1+build.7", read.latest)
    }

    @Test
    fun `a beta tap reads the release list splice torad ai publishes, not GitHub's`() {
        val list = """[{"draft":false,"prerelease":true,"tag_name":"v0.4.1-beta.2"}]"""
        val lists = mutableListOf<String>()
        val beta = AutoUpdateSettings { AutoUpdatePolicy(enabled = true, beta = true) }
        val onBeta = UpgradeChecks(
            env = EnvReader { null },
            clock = WallClock { now },
            settings = beta,
            channel = ReleaseChannel(EnvReader { null }, UpgradeFetch { url -> lists += url; list.toByteArray() }),
        )
        val read = (onBeta.check() as UpgradeCheckOutcome.Done).snapshot
        assertEquals("0.4.1-beta.2", read.latest)
        assertEquals(listOf("https://splice.torad.ai/download/releases.json"), lists)
    }

    /** RED before: the beta channel read the process environment while the stable one read the daemon's, so a daemon
     *  given another release site (SPLICE_RELEASE_URL) asked the public one on beta. */
    @Test
    fun `a beta tap reads the release site the daemon was given`() =
        LocalReleaseSite("""[{"draft":false,"prerelease":true,"tag_name":"v7.7.7-beta.1"}]""").use { site ->
            val onBeta = UpgradeChecks(
                env = EnvReader { if (it == "SPLICE_RELEASE_URL") site.url else null },
                clock = WallClock { now },
                settings = { AutoUpdatePolicy(enabled = true, beta = true) },
            )
            testApplication {
                mount(onBeta)
                val tap = client.post("/api/upgrade/check").state()
                assertEquals("read", tap.getValue("state").jsonPrimitive.content)
                assertEquals("7.7.7-beta.1", tap.getValue("latest").jsonPrimitive.content)
            }
        }

    @Test
    fun `a second tap within ten seconds reuses the measured version`() = testApplication {
        mount()
        client.post("/api/upgrade/check")
        val fetches = asked.size
        shim = launchShim("0.4.2")
        now += 4_000
        val again = client.post("/api/upgrade/check")
        assertEquals(HttpStatusCode.OK, again.status)
        assertEquals("0.4.1", again.state().getValue("latest").jsonPrimitive.content)
        assertEquals(fetches, asked.size)
        now += 6_000
        assertEquals("0.4.2", client.post("/api/upgrade/check").state().getValue("latest").jsonPrimitive.content)
    }

    @Test
    fun `a tap while a read is running shares its answer`() = testApplication {
        mount()
        hold = CountDownLatch(1)
        next = launchShim("0.4.2")
        coroutineScope {
            val first = async(Dispatchers.IO) { client.post("/api/upgrade/check") }
            assertTrue(entered.await(WAIT_S, TimeUnit.SECONDS), "the first read started")
            val second = async(Dispatchers.IO) { client.post("/api/upgrade/check") }
            hold?.countDown()
            val joined = second.await()
            assertEquals(HttpStatusCode.OK, joined.status)
            assertEquals("0.4.1", joined.state().getValue("latest").jsonPrimitive.content)
            val done = first.await()
            assertEquals(HttpStatusCode.OK, done.status)
            assertEquals("0.4.1", done.state().getValue("latest").jsonPrimitive.content)
        }
    }

    @Test
    fun `the upgrade status reports the version a tap read as measured, and the older guess never`() {
        val status = ConsoleUpgradeStatus(EnvReader { null }, checks)
        val before = Json.parseToJsonElement(status.json()).jsonObject
        assertEquals(JsonNull, before.getValue("latest"))
        checks.check()
        val after = Json.parseToJsonElement(status.json()).jsonObject
        assertEquals("0.4.1", after.getValue("latest").jsonPrimitive.content)
        assertEquals(JsonNull, after.getValue("latest_unavailable_reason"))
        assertEquals(now, after.getValue("checked_at_epoch_millis").jsonPrimitive.content.toLong())
    }

    private companion object {
        const val WAIT_S = 10L
    }
}
