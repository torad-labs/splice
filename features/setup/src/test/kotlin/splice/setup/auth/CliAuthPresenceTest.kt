// DR-70 absence-class arms at CLI assembly (the DR-59 posture): denied access to a credential
// file is NOT logged-out — status/setup/login must treat it as present/configured and say the
// real remedy out loud, never route the operator into a redundant (and possibly destructive)
// re-login. Same law for the installed jar: unreadable is not "not installed".
package splice.setup.auth

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.util.EnvReader
import splice.daemonclient.DaemonFiles
import splice.daemonclient.MgmtKeyFile
import splice.daemonclient.MgmtKeyRead
import splice.setup.TestHost
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class CliAuthPresenceTest {

    private fun <T> withDenied(dir: Path, block: () -> T): T = try {
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("---------"))
        block()
    } finally {
        Files.setPosixFilePermissions(dir, PosixFilePermissions.fromString("rwx------"))
    }

    private fun capturingStdout(block: () -> Unit): String {
        val savedOut = System.out
        val out = ByteArrayOutputStream()
        try {
            System.setOut(PrintStream(out, true))
            block()
        } finally {
            System.setOut(savedOut)
        }
        return out.toString()
    }

    private fun oauthProvider(file: Path) = ProviderConfig(
        dialect = Dialect.OPENAI_RESPONSES,
        baseUrl = "https://example.invalid",
        auth = AuthConfig(kind = "chatgpt-oauth", file = file.toString()),
    )

    @Test
    fun `a denied credential file reads present with the remedy said`(@TempDir tmp: Path) {
        val dir = Files.createDirectories(tmp.resolve("auth"))
        val credential = dir.resolve("auth.json")
        Files.writeString(credential, """{"access_token":"tok"}""")
        var present = false
        val printed =
            capturingStdout {
                present = withDenied(
                    dir,
                ) { CredentialFile(TestHost.out).present(credential.toString()) }
            }
        assertTrue(present, "an intact credential one chmod away must not read as logged-out")
        assertTrue(printed.contains("fix access, not login"), printed)
        val absent = tmp.resolve("absent.json").toString()
        val absentPrinted = capturingStdout { present = CredentialFile(TestHost.out).present(absent) }
        assertFalse(absentPrinted.contains("unreadable"), absentPrinted)
        assertFalse(present, "proven absence is the only not-logged-in")
    }

    @Test
    fun `a denied credential file counts as configured for sign-in planning`(@TempDir tmp: Path) {
        val dir = Files.createDirectories(tmp.resolve("auth"))
        val credential = dir.resolve("auth.json")
        Files.writeString(credential, """{"access_token":"tok"}""")
        val none = EnvReader { null }
        val configured = capturingStdout {
            assertTrue(
                withDenied(dir) {
                    CliSignIn(
                        TestHost.out,
                        TestHost.err,
                        TestHost.env,
                    ).credentialConfigured("codex", oauthProvider(credential), none)
                },
                "unreadable-but-present must count as configured",
            )
        }
        assertTrue(configured.contains("fix access, not login"), configured)
        assertFalse(
            CliSignIn(
                TestHost.out,
                TestHost.err,
                TestHost.env,
            ).credentialConfigured("codex", oauthProvider(tmp.resolve("absent.json")), none),
        )
    }

    @Test
    fun `a broken credential link is an access problem rather than a missing login`(@TempDir home: Path) {
        val file = home.resolve("login")
        assertFalse(CredentialFile(TestHost.out).present(file.toString()))
        Files.createSymbolicLink(file, home.resolve("absent"))
        assertTrue(CredentialFile(TestHost.out).present(file.toString()))
        assertTrue(DaemonFiles().accessFailure(file) is NoSuchFileException)
    }

    private fun stateEnv(stateDir: Path) = EnvReader { name ->
        if (name == "CLAUDEX_STATE_DIR") stateDir.toString() else null
    }

    @Test
    fun `the three-way mgmt key read keeps absence and denial apart`(@TempDir tmp: Path) {
        val stateDir = Files.createDirectories(tmp.resolve("state"))
        val env = stateEnv(stateDir)
        assertTrue(MgmtKeyFile().read(env) is MgmtKeyRead.Absent, "an unminted key is Absent")

        Files.writeString(stateDir.resolve("mgmt-key"), "  the-real-key  ")
        assertEquals(
            "the-real-key",
            (MgmtKeyFile().read(env) as MgmtKeyRead.Present).key,
            "a readable key is Present and trimmed",
        )

        val denied = withDenied(stateDir) { MgmtKeyFile().read(env) }
        assertTrue(denied is MgmtKeyRead.Unreadable, "a key one chmod away is Unreadable, never Absent")
        // Asserted on what the reason CONTAINS, not on the key being absent from it: a filesystem
        // exception carries the path and never the file's bytes, so "the key is not in this string"
        // is a test that cannot fail. What is falsifiable — and what the caller's message needs —
        // is that the reason is a real rendered diagnostic naming the path, not an empty string.
        assertTrue(
            (denied as MgmtKeyRead.Unreadable).reason.contains("mgmt-key"),
            "the reason must name what could not be read: '${denied.reason}'",
        )

        Files.writeString(stateDir.resolve("mgmt-key"), "")
        assertTrue(
            MgmtKeyFile().read(env) is MgmtKeyRead.Absent,
            "a zero-byte key is a half-written mint, not a permissions problem",
        )
    }

    // The home through UserHome.within (V4-218); under a test JVM the
    // class resource is a file: URL, so the running jar always reaches the installed-copy branch.
    @Test
    fun `an unreadable installed jar is still the installed jar`(@TempDir tmp: Path) {
        UserHome.within(tmp) {
            val spliceDir = Files.createDirectories(tmp.resolve(".local/share/splice"))
            val jar = spliceDir.resolve("splice.jar")
            Files.writeString(jar, "not really a jar")
            var located: Path? = null
            val printed = capturingStdout { located = withDenied(spliceDir) { TestHost.jar.path() } }
            assertEquals(jar, located, "unreadable is not a dev build")
            assertTrue(printed.contains("unreadable"), printed)

            Files.delete(jar)
            assertNull(TestHost.jar.path(), "proven absence is the only dev-build fallthrough")
        }
    }
}
