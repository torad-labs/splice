// Which managed configurations leave Claude Desktop reading its local library, and why each other one does not.
package splice.client.desktop

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class DesktopManagedFileTest {
    @TempDir
    lateinit var tmp: Path

    private fun holding(content: String): String? =
        DesktopManagedFile().shadows(Files.writeString(tmp.resolve("managed-settings.json"), content))

    @Test
    fun `a file that only turns features on leaves the local configuration in use`() {
        assertNull(holding("""{"claudeCodeProcessWrapperEnabled":true}"""))
        assertNull(holding("\uFEFF{\"claudeCodeProcessWrapperEnabled\":true,\"disableAutoUpdates\":true}"))
    }

    @Test
    fun `a file that names a provider, or any other key Desktop takes over for, is named by those keys`() {
        assertEquals(
            "sets inferenceProvider, inferenceGatewayBaseUrl",
            holding(
                """{"claudeCodeProcessWrapperEnabled":true,"inferenceProvider":"gateway",""" +
                    """"inferenceGatewayBaseUrl":"https://llm.example"}""",
            ),
        )
        assertEquals("sets deploymentMode", holding("""{"deploymentMode":"1p"}"""))
    }

    @Test
    fun `a file Desktop can't use says what is wrong with it`() {
        assertEquals("is not a JSON object", holding("{"))
        assertEquals("is not a JSON object", holding("[]"))
        assertEquals("is an empty object, which Claude Desktop can't use", holding("{}"))
        val real = Files.writeString(tmp.resolve("real.json"), """{"claudeCodeProcessWrapperEnabled":true}""")
        val link = Files.createSymbolicLink(tmp.resolve("link.json"), real)
        assertEquals("is not a regular file", DesktopManagedFile().shadows(link))
    }

    @Test
    fun `the system's file is not used unless root alone can write it`() {
        val file = Files.writeString(tmp.resolve("system.json"), """{"claudeCodeProcessWrapperEnabled":true}""")

        assertEquals(
            "is not used: it and its folder must be owned by root and not group- or world-writable",
            DesktopManagedFile(system = file).shadows(file),
        )
    }
}
