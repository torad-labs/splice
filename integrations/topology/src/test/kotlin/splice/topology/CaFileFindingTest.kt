package splice.topology
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.AuthConfig
import splice.core.topology.Dialect
import splice.core.topology.ProviderConfig
import splice.core.topology.Topology
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

/** cp-schema: a `ca_file` that holds no certificate is a finding at providers.<key>.ca_file, listed with every other
 *  finding, whatever the file holds instead, never a failure that stops boot. */
class CaFileFindingTest {
    @TempDir
    lateinit var dir: Path

    private fun caFileFindings(content: String): List<String> {
        val file = dir.resolve("bad.pem")
        Files.writeString(file, content)
        val provider = ProviderConfig(
            dialect = Dialect.OPENAI_CHAT,
            baseUrl = "https://ai.acme.example/v1",
            auth = AuthConfig(kind = "api-key"),
            caFile = file.toString(),
        )
        return CustomProviderChecks(Topology(providers = mapOf("acme" to provider)), dir).findings()
            .map { it.path }
            .filter { it.endsWith("ca_file") }
    }

    @Test
    fun `a ca_file holding a PEM block whose body is not base64 is a finding`() {
        val pem = "-----BEGIN CERTIFICATE-----\n!!!! not base64 ????\n-----END CERTIFICATE-----\n"
        assertEquals(listOf("providers.acme.ca_file"), caFileFindings(pem))

        val closed = Files.createDirectories(dir.resolve("closed"))
        Files.writeString(closed.resolve("ca.pem"), pem)
        Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("---------"))
        try {
            val problem = ProviderCaFile("closed/ca.pem", dir).problem()
            assertEquals("names a file splice cannot read", problem, "a file behind a closed folder is not absent")
        } finally {
            Files.setPosixFilePermissions(closed, PosixFilePermissions.fromString("rwx------"))
        }
    }
}
