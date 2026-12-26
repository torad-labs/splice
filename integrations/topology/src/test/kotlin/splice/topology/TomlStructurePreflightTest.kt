// PORT-OF: app/src/test/kotlin/splice/app/ExampleConfigTest.kt (the three DR-96 arms) — direct
// calls that never read the shipped example, so they moved with the preflight to its own module.
package splice.topology

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

internal class TomlStructurePreflightTest {
    /** The one problem in [text], as a person reads it. */
    private fun said(text: String): String = TomlStructurePreflight.failures(text).single().message.orEmpty()

    // DR-96 (sweep-2): the reopen guard never REGISTERED the first table of a header-first file —
    // bounds[0]==0 keeps sectionStart 0 through the first real section, and the preamble-skip
    // gate (sectionStart > 0) swallowed the registration, so ONE exact reopen of the first table
    // passed preflight and ktoml merged both bodies (the DR-44-redo scar, resurrected for the
    // offset-0 table). Direct calls: the loader call site is pinned by the DR-44 arm.
    @Test
    fun `reopening the FIRST table of a header-first config is a finding`() {
        val doctored = "[daemon]\ncontrol_port = 4400\n\n[providers.x]\ndialect = \"openai-chat\"\n\n" +
            "[daemon]\ncontrol_port = 4401\n"
        val said = said(doctored)
        assertTrue(said.contains("defined twice"), said)
        assertTrue(said.contains("[daemon]"), said)
    }

    @Test
    fun `a legal header-first config still passes preflight`() {
        val text = "[daemon]\ncontrol_port = 4400\n\n[providers.x]\ndialect = \"openai-chat\"\n"
        assertEquals(emptyList<IllegalArgumentException>(), TomlStructurePreflight.failures(text))
    }

    @Test
    fun `a preamble config still rejects a reopened non-first table`() {
        val doctored = "# preamble comment\ntitle = \"x\"\n\n[daemon]\ncontrol_port = 4400\n\n" +
            "[providers.x]\ndialect = \"openai-chat\"\n\n[daemon]\ncontrol_port = 4401\n"
        val said = said(doctored)
        assertTrue(said.contains("defined twice"), said)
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
    }
}
