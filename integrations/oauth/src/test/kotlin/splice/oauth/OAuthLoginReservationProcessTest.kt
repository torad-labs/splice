// A label's lease keeps every other process from starting a second sign-in under it. Two sign-ins meet in one daemon
// (the console asked twice) while a terminal's `splice login` is the other process.
package splice.oauth

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.AuthKind
import java.nio.file.Files
import java.nio.file.Path

class OAuthLoginReservationProcessTest {
    @Test
    fun `a second sign-in refused in one process leaves the label leased against every other process`(
        @TempDir dir: Path,
    ) {
        val primary = Files.writeString(dir.resolve("kimi.json"), "{}")
        val first = reserve(primary)

        assertThrows<OAuthAccountRefused> { reserve(primary) }
        assertEquals(
            "OAuth account label already has a login in progress",
            signInElsewhere(primary),
            "the first sign-in still holds the label",
        )

        first.releaseReservation()
        assertEquals("leased", signInElsewhere(primary), "a finished sign-in frees the label")
    }

    private fun reserve(primary: Path): OAuthLoginAccount =
        OAuthLoginReservation().withReservedAccount(AuthKind.KimiOAuth, primary, "work", "test.release") { it }

    private fun signInElsewhere(primary: Path): String {
        val child = ProcessBuilder(
            ProcessHandle.current().info().command().orElse("java"),
            "-cp",
            System.getProperty("java.class.path"),
            OtherSignIn::class.java.name,
            primary.toString(),
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start()
        val answer = child.inputStream.bufferedReader().readText().trim()
        assertEquals(0, child.waitFor())
        return answer
    }
}

/** The other process: one sign-in asking for the same label, which ends as soon as it has its answer. */
internal object OtherSignIn {
    @JvmStatic
    fun main(args: Array<String>) {
        val answer = try {
            val _ = OAuthLoginReservation()
                .withReservedAccount(AuthKind.KimiOAuth, Path.of(args.single()), "work", "test.release") { it }
            "leased"
        } catch (refused: OAuthAccountRefused) {
            refused.reason
        }
        print(answer)
    }
}
