package splice.core.version

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.GATEWAY_VERSION
import splice.core.client.ClientVersionParser
import splice.core.model.TestedClient
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class ClientVersionTest {
    private val parser = ClientVersionParser()

    @Test
    fun `Claude CLI user agent yields its dotted numeric version`() {
        assertEquals("2.1.257", parser.fromUserAgent("claude-cli/2.1.257")?.wire)
        assertEquals(
            "10.20.300",
            parser.fromUserAgent("other/1 claude-cli/10.20.300 (external, cli)")?.wire,
        )
        assertNull(parser.fromUserAgent("other-cli/2.1.258"))
        assertNull(parser.fromUserAgent("claude-cli/latest"))
        assertNull(parser.fromUserAgent("claude-cli/2.1.258beta"))
    }

    @Test
    fun `versions compare by numeric components and ignore trailing zero components`() {
        assertTrue(parser.parse("2.10.0")!! > parser.parse("2.9.999")!!)
        assertTrue(parser.parse("10.0.0")!! > parser.parse("2.999.999")!!)
        assertEquals(parser.parse("2.1.0"), parser.parse("2.1.0.0"))
    }

    // #791: a team server reads a version from whatever a key holder sends, so only a bounded one is a version.
    @Test
    fun `a version too long, with too large a number or too many parts is none`() {
        assertEquals("999999999999999999.0", parser.parse("999999999999999999.0")?.wire)
        assertNull(parser.parse("1.${"9".repeat(19)}"))
        assertNull(parser.parse(List(17) { "1" }.joinToString(".")))
        assertEquals(16, parser.parse(List(16) { "1" }.joinToString("."))?.wire?.split('.')?.size)
        assertNull(parser.parse("1." + "0".repeat(200)))
    }

    @Test
    fun `equal older malformed and sessionless observations stay silent`() {
        val versions = ClientVersionTracker(testedVersion = "2.1.257")
        versions.observe("equal", "claude-cli/2.1.257")
        versions.observe("older", "claude-cli/2.1.99")
        versions.observe("malformed", "claude-cli/newest")
        versions.observe(null, "claude-cli/99.0.0")
        versions.observe("", "claude-cli/99.0.0")

        assertNull(versions.aggregateWarning())
        assertNull(versions.statuslineWarning("equal"))
        assertNull(versions.statuslineWarning("older"))
    }

    @Test
    fun `newest version is retained per session and the aggregate reports the newest session`() {
        val versions = ClientVersionTracker(testedVersion = "2.1.257")
        versions.observe("a", "claude-cli/2.2.0")
        versions.observe("a", "claude-cli/2.1.300")
        versions.observe("b", "claude-cli/3.0.0")

        assertEquals(warning("3.0.0", "2.1.257"), versions.aggregateWarning())
        assertEquals(warning("2.2.0", "2.1.257"), versions.statuslineWarning("a"))
        assertEquals(warning("3.0.0", "2.1.257"), versions.statuslineWarning("b"))
    }

    @Test
    fun `concurrent observations retain the numerically newest version`() {
        val versions = ClientVersionTracker(testedVersion = "1.0.0")
        val pool = Executors.newFixedThreadPool(8)
        try {
            (1..100).map { patch ->
                pool.submit { versions.observe("shared", "claude-cli/2.0.$patch") }
            }.forEach { it.get(10, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }

        assertEquals(warning("2.0.100", "1.0.0"), versions.aggregateWarning())
    }

    @Test
    fun `a Claude Code the price table says this release passed with is not warned about`() {
        val passed = ClientVersionTracker("2.1.300", later = { TestedClient("2.1.305", GATEWAY_VERSION) })
        passed.observe("first", "claude-cli/2.1.305")
        assertNull(passed.aggregateWarning())
        passed.observe("second", "claude-cli/2.1.306")
        assertEquals(warning("2.1.306", "2.1.305"), passed.aggregateWarning())

        // One warning compares and prints one tested version, whatever the table says by then.
        assertEquals(warning("2.1.305", "2.1.300"), tableRefreshedAfterOneRead().aggregateWarning())
        assertEquals(warning("2.1.305", "2.1.300"), tableRefreshedAfterOneRead().statuslineWarning("first"))

        // A line about a release after this one says nothing of this one.
        val notThisRelease = ClientVersionTracker("2.1.300", later = { TestedClient("2.1.305", "99.0.0") })
        notThisRelease.observe("first", "claude-cli/2.1.305")
        assertEquals(warning("2.1.305", "2.1.300"), notThisRelease.aggregateWarning())
    }

    /** The first read finds no later version; a new price table names 2.1.305 before the next one. */
    private fun tableRefreshedAfterOneRead(): ClientVersionTracker {
        var reads = 0
        val versions = ClientVersionTracker(
            "2.1.300",
            later = { if (reads++ == 0) null else TestedClient("2.1.305", GATEWAY_VERSION) },
        )
        versions.observe("first", "claude-cli/2.1.305")
        return versions
    }

    private fun warning(version: String, tested: String) =
        "Claude Code $version is newer than the version splice $GATEWAY_VERSION was tested with ($tested)"
}
