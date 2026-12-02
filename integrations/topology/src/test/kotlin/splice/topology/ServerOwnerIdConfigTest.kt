package splice.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

internal class ServerOwnerIdConfigTest {
    @TempDir lateinit var directory: Path

    @Test
    fun `admin configuration accepts plain owner IDs and email owners together`() {
        assertInstanceOf(ConfigRead.Ready::class.java, read(""""CI", "Docs-Bot", "Ops@Team.example""""))
    }

    @Test
    fun `admin configuration refuses path components and whitespace in plain owner IDs`() {
        for (invalid in listOf("ci/ops", "..", "ci ops", " ci")) {
            val refused = assertInstanceOf(ConfigRead.Refused::class.java, read(""""$invalid""""))
            assertEquals(listOf("server.admins"), refused.findings.map { it.path })
        }
    }

    private fun read(admins: String): ConfigRead = ConfigFindings.read(
        """
        [providers.box]
        dialect = "openai-chat"
        base_url = "http://127.0.0.1:8080/v1"
        auth = { kind = "api-key", env = "SPLICE_FIXTURE_KEY" }
        [[providers.box.models]]
        id = "team-model"
        label = "team-model"
        context_window = 131072

        [server]
        listen = "127.0.0.1:3443"
        commands = ["box"]
        admins = [$admins]
        """.trimIndent(),
        directory,
        configDir = directory,
    )
}
