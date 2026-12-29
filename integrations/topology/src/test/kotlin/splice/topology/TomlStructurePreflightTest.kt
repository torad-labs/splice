// PORT-OF: app/src/test/kotlin/splice/app/ExampleConfigTest.kt (the three DR-96 arms) — direct
// calls that never read the shipped example, so they moved with the preflight to its own module.
package splice.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class TomlStructurePreflightTest {
    /** The one problem in [text], as a person reads it. */
    private fun said(text: String): String = TomlStructurePreflight.failures(text).single().message.orEmpty()

    @Test
    fun `a legal header-first config still passes preflight`() {
        val text = "[daemon]\ncontrol_port = 4400\n\n[providers.x]\ndialect = \"openai-chat\"\n"
        assertEquals(emptyList<IllegalArgumentException>(), TomlStructurePreflight.failures(text))

        val folders = "[projects.\"/aa\"]\nsystem_prompt = \"x\"\n[projects.\"/bb\"]\nsystem_prompt = \"y\"\n"
        assertEquals(emptyList<IllegalArgumentException>(), TomlStructurePreflight.failures(folders))
    }

    // The finding reaches the refusal and the daemon log, so it names a table and a line and never a value. A
    // preamble line is a bare key and value the operator wrote, an unquoted API key among them.
    @Test
    fun `a duplicate models key in the preamble names the preamble and the second line and no key above it`() {
        val secret = "sk-live-9f8e7d6c5b4a"
        val doctored = "api_key = $secret\nmodels = [{ id = \"a\" }]\nmodels = [{ id = \"b\" }]\n\n" +
            "[daemon]\ncontrol_port = 4400\n"

        val said = said(doctored)

        assertTrue("the preamble (line 3)" in said, said)
        assertTrue(secret !in said && "api_key" !in said, said)
    }

    @Test
    fun `a reopened table is named with the line where it was reopened`() {
        val doctored = "[daemon]\ncontrol_port = 4400\n\n[daemon]\ncontrol_port = 4401\n"

        val said = said(doctored)

        assertTrue("table [daemon] (line 4) is defined twice" in said, said)

        val folder = "[projects.\"/aa\"]\nsystem_prompt = \"x\"\n[projects.'/aa'] # again\n"
        assertTrue("table [projects.'/aa'] (line 3) is defined twice" in said(folder), said(folder))
    }
}
