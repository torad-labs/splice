// What `agy` finds in the folder splice runs Claude Desktop's chats on: the person's own, but for its MCP servers.
package splice.provider.antigravity.door

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

class AgyChatFolderTest {
    @TempDir
    lateinit var tmp: Path

    @Test
    fun `a chat's agy has the person's sign-in, rules and skills, and none of its own MCP servers`() {
        val theirs = Files.createDirectories(tmp.resolve("home/.gemini"))
        val account = Files.createDirectories(theirs.resolve("antigravity-cli")).resolve("account.json")
        Files.writeString(account, "signed in")
        Files.writeString(theirs.resolve("GEMINI.md"), "rules")
        Files.createDirectories(theirs.resolve("config/skills/look"))
        Files.writeString(theirs.resolve("config/mcp_config.json"), """{"mcpServers":{"brain":{"command":"b"}}}""")

        val chats = AgyChatFolder(tmp.resolve("state/agy-chat"), tmp.resolve("home"))
        val folder = chats.lay()
        assertEquals("signed in", Files.readString(folder.resolve("antigravity-cli/account.json")))
        assertEquals("rules", Files.readString(folder.resolve("GEMINI.md")))
        assertEquals(true, Files.isDirectory(folder.resolve("config/skills/look")))
        assertFalse(Files.exists(folder.resolve("config/mcp_config.json")))

        Files.writeString(folder.resolve("antigravity-cli/account.json"), "renewed")
        assertEquals("renewed", Files.readString(account), "a renewed sign-in is the person's too")
        Files.writeString(theirs.resolve("settings.json"), "{}")
        assertEquals("{}", Files.readString(chats.lay().resolve("settings.json")), "laid again, it follows what is new")
    }
}
