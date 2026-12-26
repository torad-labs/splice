// Who may send this machine's sessions a peer message from another machine (docs/specs/door-network.md, "7. Peers on
// the tailnet"): a source on this machine's tailnet that Tailscale names as an untagged node of this machine's own
// user. Everything else is refused with a sentence a person can act on: a LAN source, another user's node shared in,
// a tagged node, a machine where Tailscale is not running, and a CLI that is missing, hangs or answers garbage. The
// Tailscale answers here have the shape `tailscale status --json --peers=false` and `tailscale whois --json` print.
package splice.share

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import splice.share.server.AttachedPrefixes
import splice.share.server.LanAdmission
import splice.share.server.PeerCaller
import splice.share.server.SharePrefix
import splice.share.server.TailnetIdentity
import splice.share.server.TailnetOwnerCheck
import splice.share.server.TailscaleCli
import splice.share.server.TailscaleCommand
import splice.share.server.TailscaleReply
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

private const val OWNER = 4_201L
private const val STRANGER = 9_917L
private const val BUILD_BOX = "100.101.7.8"
private const val SHARED_IN = "100.101.9.9"
private const val TAGGED = "100.101.4.4"
private const val ON_THE_LAN = "192.168.1.77"

internal class TailnetOwnerCheckTest {
    private fun prefix(address: String, bits: Int, link: String) =
        SharePrefix(InetAddress.getByName(address), bits, link)

    /** This machine: a house LAN and its own tailnet address. */
    private val admission = LanAdmission(
        "laptop",
        emptyList(),
        AttachedPrefixes {
            listOf(prefix("192.168.1.50", 24, "en0"), prefix("100.101.102.103", 32, "utun4"))
        },
    )

    private fun status(state: String = "Running", user: Long = OWNER) = """
        {"BackendState":"$state","Self":{"ID":"n1","HostName":"Laptop","DNSName":"laptop.example-tailnet.ts.net.",
         "UserID":$user,"TailscaleIPs":["100.101.102.103"]},"Peer":null,"MagicDNSSuffix":"example-tailnet.ts.net"}
    """.trimIndent()

    private fun whois(name: String, user: Long, tags: String = "") = """
        {"Node":{"ID":7,"StableID":"s7","Name":"$name.example-tailnet.ts.net.","ComputedName":"$name",
         "User":$user$tags},"UserProfile":{"ID":$user,"LoginName":"someone@example.com","DisplayName":"Someone"}}
    """.trimIndent()

    /** Tailscale as this machine's tailnet answers it: the owner's build-box, a node another user shared in, and a
     *  tagged server. */
    private val tailscale = TailscaleCommand { args ->
        val json = when {
            args.first() == "status" -> status()
            args.last() == BUILD_BOX -> whois("build-box", OWNER)
            args.last() == SHARED_IN -> whois("friends-box", STRANGER)
            args.last() == TAGGED -> whois("ci-runner", OWNER, ",\"Tags\":[\"tag:ci\"]")
            else -> null
        }
        json?.let { TailscaleReply.Answered(Json.parseToJsonElement(it).jsonObject) }
            ?: TailscaleReply.Failed("no such node")
    }

    private fun check(command: TailscaleCommand = tailscale) = TailnetOwnerCheck(admission, TailnetIdentity(command))

    private fun refusal(caller: PeerCaller): String = assertInstanceOf(PeerCaller.Refused::class.java, caller).reason

    @Test
    fun `a machine of the same owner is admitted under the name Tailscale gives it`() {
        assertEquals(PeerCaller.Owner("build-box"), check().caller(BUILD_BOX))
    }

    @Test
    fun `a node another user shared into the tailnet is refused`() {
        val reason = refusal(check().caller(SHARED_IN))
        assertTrue(reason.contains("friends-box belongs to another Tailscale user"), reason)
    }

    @Test
    fun `a tagged node is refused even when its owner is this machine's`() {
        val reason = refusal(check().caller(TAGGED))
        assertTrue(reason.contains("ci-runner is a tagged Tailscale node"), reason)
    }

    @Test
    fun `a LAN source is refused, since a LAN address is not enough`() {
        val reason = refusal(check().caller(ON_THE_LAN))
        assertTrue(reason.contains("$ON_THE_LAN is not on it"), reason)
        assertTrue(reason.contains("a LAN address is not enough"), reason)
    }

    @Test
    fun `a source Tailscale cannot name is refused with Tailscale's reason`() {
        val reason = refusal(check().caller("100.101.33.33"))
        assertTrue(reason.contains("Tailscale could not say who 100.101.33.33 is: no such node"), reason)
    }

    @Test
    fun `a machine where Tailscale is not logged in admits no one`() {
        val loggedOut = TailscaleCommand { args ->
            if (args.first() == "status") {
                TailscaleReply.Answered(Json.parseToJsonElement(status(state = "NeedsLogin", user = 0)).jsonObject)
            } else {
                tailscale(args)
            }
        }
        val reason = refusal(check(loggedOut).caller(BUILD_BOX))
        assertTrue(reason.contains("not running and logged in here"), reason)
    }

    @Test
    fun `a missing CLI is refused, naming where it was looked for`() {
        val cli = TailscaleCli(EnvReader { null }, places = listOf("/nonexistent/tailscale"))
        val reason = refusal(check(cli).caller(BUILD_BOX))
        assertTrue(reason.contains("the tailscale CLI is not installed here"), reason)
    }

    @Test
    fun `a CLI that hangs is refused once its deadline passes`(@TempDir dir: Path) {
        val cli =
            TailscaleCli(EnvReader { null }, timeoutMs = HANG_DEADLINE_MS, places = listOf(script(dir, "sleep 5")))
        val reason = refusal(check(cli).caller(BUILD_BOX))
        assertTrue(reason.contains("tailscale status did not answer within"), reason)
    }

    @Test
    fun `a CLI that answers garbage is refused`(@TempDir dir: Path) {
        val cli = TailscaleCli(
            EnvReader { null },
            timeoutMs = ANSWER_DEADLINE_MS,
            places = listOf(script(dir, "echo 'Tailscale is stopped.'")),
        )
        val reason = refusal(check(cli).caller(BUILD_BOX))
        assertTrue(reason.contains("answered something that is not JSON"), reason)
    }

    @Test
    fun `a CLI that fails is refused with its exit`(@TempDir dir: Path) {
        val cli = TailscaleCli(
            EnvReader { null },
            timeoutMs = ANSWER_DEADLINE_MS,
            places = listOf(script(dir, "exit 1")),
        )
        val reason = refusal(check(cli).caller(BUILD_BOX))
        assertTrue(reason.contains("tailscale status failed (exit 1)"), reason)
    }

    @Test
    fun `the real CLI runner reads a JSON answer and passes the argv whole`(@TempDir dir: Path) {
        val answers = script(
            dir,
            """
            if [ "${'$'}1" = "status" ]; then echo '${status().replace("\n", "")}'; exit 0; fi
            if [ "${'$'}3" = "$BUILD_BOX" ]; then echo '${whois("build-box", OWNER).replace("\n", "")}'; exit 0; fi
            exit 1
            """.trimIndent(),
        )
        val cli = TailscaleCli(
            EnvReader { null },
            timeoutMs = ANSWER_DEADLINE_MS,
            places = listOf(answers),
        )
        assertEquals(PeerCaller.Owner("build-box"), check(cli).caller(BUILD_BOX))
    }

    /** An executable shell script at a place the CLI is looked for. */
    private fun script(dir: Path, body: String): String {
        val file = dir.resolve("tailscale")
        Files.writeString(file, "#!/bin/sh\n$body\n")
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwx------"))
        return file.toString()
    }
}

// A deadline short enough that the hanging script's five seconds always outlast it.
private const val HANG_DEADLINE_MS = 300L

// why: a script that answers at once can still take seconds to start on a loaded build box; a deadline this long only
// fails a runner that never answers, which the hang case above tests with its own short one.
private const val ANSWER_DEADLINE_MS = 30_000L
