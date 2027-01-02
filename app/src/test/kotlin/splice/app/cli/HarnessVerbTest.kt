// `splice harness` as a person runs it, in a child process under a home and a PATH of its own: what it lists on a
// machine that has one of the three harnesses, what it says about one by name, and what it answers to a name it does
// not know.
package splice.app.cli

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class HarnessVerbTest {

    @Test
    fun `the list names every harness, which is installed, the API it speaks and its config file`(@TempDir tmp: Path) {
        val splice = SpliceVerb(tmp, mapOf("PATH" to binWith(tmp, "opencode").toString()))

        val ran = splice.run("harness")

        assertEquals(0, ran.exit, ran.output)
        val rows = ran.output.lines().map(String::trim)
        val opencode = rows.single { it.startsWith("opencode ") }
        assertTrue(Regex("""OpenCode\s+installed\s+OpenAI Chat Completions""").containsMatchIn(opencode), ran.output)
        assertTrue(opencode.endsWith(splice.home.resolve(".config/opencode/opencode.json").toString()), ran.output)
        val pi = rows.single { it.startsWith("pi ") }
        assertTrue(Regex("""Pi\s+not installed\s+OpenAI Chat Completions""").containsMatchIn(pi), ran.output)
        assertTrue(pi.endsWith(splice.home.resolve(".pi/agent/models.json").toString()), ran.output)
        val codex = rows.single { it.startsWith("codex ") }
        assertTrue(Regex("""Codex CLI\s+not installed\s+OpenAI Responses""").containsMatchIn(codex), ran.output)
        assertTrue(codex.endsWith(splice.home.resolve(".codex/config.toml").toString()), ran.output)
        assertTrue("/gateway/v1" in rows.first(), ran.output)
    }

    @Test
    fun `one harness by name says where its config is, how it names a gateway and what does not work`(
        @TempDir tmp: Path,
    ) {
        val moved = Files.createDirectories(tmp.resolve("codex-home"))
        val splice = SpliceVerb(tmp, mapOf("PATH" to binWith(tmp, "codex").toString(), "CODEX_HOME" to "$moved"))

        val before = splice.run("harness", "codex")
        Files.writeString(moved.resolve("config.toml"), "model = \"mine\"\n")
        val after = splice.run("harness", "codex")

        assertEquals(0, before.exit, before.output)
        assertTrue("${moved.resolve("config.toml")} (not there yet)" in before.output, before.output)
        assertTrue("${moved.resolve("config.toml")}" in after.output, after.output)
        assertFalse("not there yet" in after.output, after.output)
        assertTrue("${tmp.resolve("bin/codex")}" in after.output, after.output)
        assertTrue("/gateway/v1/responses" in after.output, after.output)
        assertTrue("[model_providers.<id>]" in after.output, after.output)
        assertTrue("It speaks OpenAI Responses only" in after.output, after.output)
        assertEquals("model = \"mine\"\n", Files.readString(moved.resolve("config.toml")), "it reads only")
    }

    @Test
    fun `the list as JSON carries the same facts for a script`(@TempDir tmp: Path) {
        val splice = SpliceVerb(tmp, mapOf("PATH" to binWith(tmp, "pi").toString()))

        val ran = splice.run("harness", "--json")

        assertEquals(0, ran.exit, ran.output)
        val said = Json.parseToJsonElement(ran.output.trim()).jsonObject
        val harnesses = said.getValue("harnesses").jsonArray.map { it.jsonObject }
        assertEquals(listOf("opencode", "pi", "codex"), harnesses.map { it.text("id") })
        val pi = harnesses.single { it.text("id") == "pi" }
        assertEquals("${tmp.resolve("bin/pi")}", pi.text("installed"))
        assertEquals("chat-completions", pi.text("api"))
        assertEquals(said.text("gateway") + "/chat/completions", pi.text("endpoint"))
        assertEquals("${splice.home.resolve(".pi/agent/models.json")}", pi.text("config"))
        assertFalse("installed" in harnesses.single { it.text("id") == "codex" }, ran.output)
        assertTrue(harnesses.all { it.getValue("limits").jsonArray.isNotEmpty() }, ran.output)
    }

    @Test
    fun `a name splice does not know and a line it cannot read are refused with what to type`(@TempDir tmp: Path) {
        val splice = SpliceVerb(tmp)

        val unknown = splice.run("harness", "emacs")
        val extra = splice.run("harness", "codex", "please")

        assertEquals(2, unknown.exit, unknown.output)
        assertTrue("no harness is named `emacs`" in unknown.output, unknown.output)
        assertTrue("`splice harness` lists the ones it knows" in unknown.output, unknown.output)
        assertEquals(2, extra.exit, extra.output)
        assertTrue("usage: splice harness [--json] | <name>" in extra.output, extra.output)
    }

    private fun JsonObject.text(key: String): String = getValue(key).jsonPrimitive.content

    /** A folder holding one program named [name], to stand as the whole PATH. */
    private fun binWith(tmp: Path, name: String): Path {
        val bin = Files.createDirectories(tmp.resolve("bin"))
        val program = Files.writeString(bin.resolve(name), "#!/bin/sh\nexit 0\n")
        Files.setPosixFilePermissions(program, PosixFilePermissions.fromString("rwxr-xr-x"))
        return bin
    }
}
