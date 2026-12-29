package splice.diagnostics.doctor

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.util.EnvReader
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/** A fix marked as a command is pasted into a shell, and the report is pasted into an issue: the first must do only
 *  what its row says, and the second must hold no secret. */
class DoctorPastedFixTest {
    @TempDir
    lateinit var tmp: Path

    private fun paste(check: DoctorCheck) {
        assertEquals(FixKind.COMMAND, check.fixKind, "$check")
        val shell = ProcessBuilder("sh", "-c", checkNotNull(check.fix)).directory(tmp.toFile())
            .redirectErrorStream(true).start()
        val said = shell.inputStream.bufferedReader().use { it.readText() }
        assertEquals(0, shell.waitFor(), said)
    }

    @Test
    fun `the command for a leftover link removes that link and runs nothing in its name`() {
        val share = Files.createDirectories(tmp.resolve("share"))
        val shim = Files.writeString(share.resolve("splice-launch"), "#!/bin/sh\n")
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val keep = Files.writeString(tmp.resolve("keep"), "mine")
        val leftover = Files.createSymbolicLink(bin.resolve("old; rm keep; echo 'x"), shim)

        paste(DoctorPathCheck(DoctorTestPorts.probes()).orphanWrappers(bin, shim, setOf("splice")).single())

        assertFalse(Files.exists(leftover, NOFOLLOW_LINKS), "the leftover is still there")
        assertTrue(Files.exists(keep), "the link's name ran as a command")
    }

    @Test
    fun `the command for a closed state folder opens that folder, spaces and all`() {
        val dir = Files.createDirectories(tmp.resolve("my state"))
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("r-x------"))
        assumeTrue(!Files.isWritable(dir), "This test needs a user subject to directory permissions.")

        paste(DoctorProbeWrite().writableProbe("state dir", dir))

        assertEquals(CheckStatus.INFO, DoctorProbeWrite().writableProbe("state dir", dir).status)
    }

    @Test
    fun `what a provider said is in the shared report without the secrets it quoted`() {
        val refusal = """refused {\"password\": \"two words\"} secret='three more words' for ops@example.com"""
        val provider = """{"provider":"team","listed":false,"reason":"$refusal","surprise":"unlisted-field-value",
            "credential":{"state":"failed","error":"$refusal","extra":"unlisted-field-value"},
            "last_error":{"status":401,"at":"2026-12-01T00:00:00Z","message":"$refusal"}}"""
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/") { exchange ->
            val body = when (exchange.requestURI.path) {
                "/health" -> """{"ok":true,"version":"0.0.1","heads":0,"readyHeads":0,"failedHeads":0}"""
                "/api/claude" -> """{"providers":[$provider]}"""
                else -> "{}"
            }.toByteArray()
            exchange.sendResponseHeaders(200, body.size.toLong())
            exchange.responseBody.use { it.write(body) }
        }
        server.start()
        val state = Files.createDirectories(tmp.resolve("state"))
        Files.writeString(state.resolve("mgmt-key"), "test-mgmt-key")
        val values = mapOf(
            "HOME" to tmp.toString(),
            "XDG_CONFIG_HOME" to Files.createDirectories(tmp.resolve("config")).toString(),
            "SPLICE_STATE_DIR" to state.toString(),
            "SPLICE_CONTROL_PORT" to server.address.port.toString(),
        )
        val report = try {
            UserHome.within(tmp) { DoctorTestPorts.doctor().reportJson(EnvReader { values[it] }) }
        } finally {
            server.stop(0)
        }

        val head = Json.parseToJsonElement(report).jsonObject.getValue("heads").jsonArray.single().jsonObject
        assertEquals("team", head.getValue("provider").jsonPrimitive.content)
        assertEquals("false", head.getValue("listed").jsonPrimitive.content)
        assertEquals("failed", head.getValue("credential").jsonObject.getValue("state").jsonPrimitive.content)
        val error = head.getValue("last_error").jsonObject
        assertEquals("401", error.getValue("status").jsonPrimitive.content)
        assertTrue(error.getValue("message").jsonPrimitive.content.startsWith("refused "), "$error")
        for (secret in listOf("two words", "words", "three more", "ops@example.com", "unlisted-field-value")) {
            assertFalse(secret in head.toString(), "$secret leaked: $head")
        }
    }
}
