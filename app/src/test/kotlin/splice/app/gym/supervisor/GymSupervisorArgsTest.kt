package splice.app.gym.supervisor

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.app.cli.gym.GymSuperviseArgs
import splice.core.turn.DisallowedToolCallMode
import splice.core.turn.ToolSurfacePolicy
import splice.core.util.EnvReader
import java.nio.file.Files
import java.nio.file.Path

private const val RUN_ID = "aaaaaaaa-0000-4000-a000-000000000001"
private const val FIRST = "bbbbbbbb-0000-4000-8000-000000000002"
private const val SECOND = "cccccccc-0000-4000-8000-000000000003"
private const val ORIGIN = "http://127.0.0.1:3100"
private const val LIMIT_FLAG = "--max-episodes"
private const val ALLOW = "--episode-id"

class GymSupervisorArgsTest {
    private val options = listOf(
        "--gym", "/bin/qgre-gym",
        "--server-origin", ORIGIN,
        "--command", "chat",
        "--inference-key-file", "private/key",
        "--output", "private/evidence",
        "--run-id", RUN_ID,
    )
    private val bounded = listOf(LIMIT_FLAG, "2")
    private val child = listOf("--", "run-model", "--splice-correlation", "--decision-events", "events")

    @Test
    fun `only canonical loopback origins and literal single command segments are admitted`() {
        val input = options + bounded + child
        for (origin in listOf(ORIGIN, "http://[::1]:3100", "http://127.0.0.1:65535")) {
            assertEquals(origin, GymSuperviseArgs.parse(input.map { if (it == ORIGIN) origin else it }).serverOrigin)
        }
        for (bad in listOf(
            "https://127.0.0.1:3100", "http://[::1]:0", "http://127.0.0.1:65536", "http://127.0.0.1:03100",
            "http://localhost:80", "http://127.0.0.2:3100", "HTTP://[::1]:3100", "http://name@127.0.0.1:80",
            "$ORIGIN/", "$ORIGIN/path", "$ORIGIN?x=1", "$ORIGIN#frag",
        )) reject(input.map { if (it == ORIGIN) bad else it })
        for (bad in listOf(".", "..", "a/b", "chat%", "a".repeat(129))) {
            reject(input.map { if (it == "chat") bad else it })
        }
        assertEquals("Chat_1-2.3", GymSuperviseArgs.parse(input.map { if (it == "chat") "Chat_1-2.3" else it }).command)
    }

    @Test
    fun `the child gets literal opted-in arguments, not arbitrary commands or secret values`() {
        val flags = options + bounded
        val eval = listOf("eval-model", "--splice-correlation=on", "--decision-events=path with spaces")
        val config = GymSuperviseArgs.parse(flags + "--" + eval)
        assertEquals(listOf("/bin/qgre-gym") + eval, config.child.argv)
        assertTrue(config.child.containsKey("path with spaces"))
        for (bad in listOf(
            listOf("--"),
            child.drop(1),
            child - "--decision-events",
            child - "--splice-correlation",
            child.map { it.replace("run-model", "login") },
            child + "a\u0000b",
            child.map { it.replace("--decision-events", "--decision-events-extra") },
        )) reject(flags + bad)
    }

    @Test
    fun `unknown and duplicate flags and missing or mixed bounds fail closed`() {
        for (bad in listOf(
            emptyList(),
            bounded + bounded,
            bounded + listOf("--command", "chat"),
            bounded + listOf("--unknown", "extra"),
            bounded + listOf(ALLOW, FIRST),
            listOf("--max-ordinal", "1"),
            listOf(LIMIT_FLAG, "0"),
            listOf(LIMIT_FLAG, "10001"),
            listOf(ALLOW, FIRST, ALLOW, FIRST),
            listOf(ALLOW, "$FIRST:0", ALLOW, "$SECOND:0"),
            listOf(ALLOW, "$FIRST:01"),
        )) reject(options + bad + child)
        reject(options.map { if (it == RUN_ID) RUN_ID.uppercase() else it } + bounded + child)
    }

    @Test
    fun `bounded count limits both assignments and ordinals without consuming refused ones`() {
        val defaults = GymSuperviseArgs.parse(options + bounded + child).scope
        assertFalse(defaults.admit(RUN_ID, FIRST, 3uL))
        assertFalse(defaults.admit(SECOND, FIRST, 1uL))
        assertTrue(defaults.admit(RUN_ID, FIRST, 1uL))
        assertFalse(defaults.admit(RUN_ID, FIRST, 2uL))
        assertFalse(defaults.admit(RUN_ID, SECOND, 1uL))
        assertTrue(defaults.admit(RUN_ID, SECOND, 2uL))
        assertFalse(defaults.admit(RUN_ID, RUN_ID, 0uL))
        val explicit = listOf(LIMIT_FLAG, "1", "--max-ordinal", ULong.MAX_VALUE.toString())
        val scope = GymSuperviseArgs.parse(options + explicit + child).scope
        assertTrue(scope.admit(RUN_ID, FIRST, ULong.MAX_VALUE))
        assertFalse(scope.admit(RUN_ID, SECOND, 0uL))
    }

    @Test
    fun `manifest and explicit episodes share one run and immutable ordinal pins`(@TempDir dir: Path) {
        val path = dir.resolve("scope.json")
        val args = options + listOf("--manifest", path.toString(), ALLOW, SECOND) + child
        val objectList = """{"run_id":"$RUN_ID","episodes":[{"episode_id":"$FIRST","ordinal":0}]}"""
        Files.writeString(path, objectList)
        val scope = GymSuperviseArgs.parse(args).scope
        assertFalse(scope.admit(RUN_ID, FIRST, 1uL))
        assertFalse(scope.admit(RUN_ID, RUN_ID, 0uL))
        assertTrue(scope.admit(RUN_ID, FIRST, 0uL))
        assertFalse(scope.admit(RUN_ID, SECOND, 0uL))
        assertTrue(scope.admit(RUN_ID, SECOND, 1uL))
        Files.writeString(path, """{"run_id":"$RUN_ID","episode_ids":["$FIRST"]}""")
        assertTrue(GymSuperviseArgs.parse(args).scope.admit(RUN_ID, FIRST, ULong.MAX_VALUE))
        for (bad in listOf(
            objectList.replace(RUN_ID, FIRST),
            objectList.replace(FIRST, SECOND),
            objectList.replace("\"ordinal\":0", "\"ordinal\":null"),
            objectList.replace("\"ordinal\":0", "\"ordinal\":0,\"ordinal\":1"),
            objectList.replace("\"ordinal\"", "\"other\""),
            objectList.padEnd(1_048_577),
        )) {
            Files.writeString(path, bad)
            reject(args)
        }
    }

    @Test
    fun `ambient credentials, proxies and loaders are not inherited`() {
        val ambient = mapOf(
            "PATH" to "/bin",
            "HOME" to "/home/fixture",
            "LANG" to "bad\u0000value",
            "TERM" to "sensitive",
            "HTTPS_PROXY" to "proxy",
            "LD_PRELOAD" to "lib",
            "SPLICE_SECRET" to "secret",
            "CLAUDEX_SECRET" to "secret",
            "OPENAI_API_KEY" to "secret",
            "ANTHROPIC_API_KEY" to "secret",
        )
        assertEquals(
            listOf(
                "PATH=/bin",
                "HOME=/home/fixture",
                "NO_PROXY=127.0.0.1,localhost,::1",
                "no_proxy=127.0.0.1,localhost,::1",
            ),
            GymSupervisorEnv.clean(EnvReader(ambient::get), "sensitive"),
        )
    }

    @Test
    fun `inline policy options are strict repeatable only for patterns and stay out of child arguments`() {
        val inline = listOf(
            "--allow-tool", "Read", "--allow-tool", "Scan*", "--deny-tool", "Write", "--deny-tool", "Delete",
            "--max-tool-result-bytes", "32", "--compact-tool-results", "--strip-disallowed-from-request", "false",
            "--disallowed-call-mode", "return_tool_error",
        )
        val config = GymSuperviseArgs.parse(options + bounded + inline + child)
        val expected = ToolSurfacePolicy(
            listOf("Read", "Scan*"),
            listOf("Write", "Delete"),
            false,
            32,
            true,
            DisallowedToolCallMode.RETURN_TOOL_ERROR,
        )
        assertEquals(expected, config.scope.toolPolicy(FIRST))
        assertEquals(listOf("/bin/qgre-gym") + child.drop(1), config.child.argv)
        for (bad in listOf(
            inline + "--compact-tool-results",
            listOf("--strip-disallowed-from-request", "False"),
            listOf("--disallowed-call-mode", "unknown"),
            listOf("--max-tool-result-bytes", "16777217"),
            listOf("--allow-tool", " "),
            listOf("--compact-tool-results", "yes"),
        )) reject(options + bounded + bad + child)
    }

    @Test
    fun `policy files are strict bounded and mutually exclusive with inline flags`(@TempDir dir: Path) {
        val file = dir.resolve("policy.json")
        val flags = options + bounded + listOf("--tool-policy-file", file.toString())
        val policy = """{"allow_tools":[]}"""
        Files.writeString(file, policy.padEnd(65_536))
        val scope = GymSuperviseArgs.parse(flags + child).scope
        assertEquals(ToolSurfacePolicy(emptyList()), scope.toolPolicy(FIRST))
        reject(flags + listOf("--allow-tool", "Read") + child)
        for (bad in listOf(
            policy.padEnd(65_537),
            """{"allow_tools":[],"allow_tools":null}""",
            """{"unknown":0}""",
        )) {
            Files.writeString(file, bad)
            reject(flags + child)
        }
    }

    @Test
    fun `episode policies replace the manifest default and never shadow CLI flags`(@TempDir dir: Path) {
        val file = dir.resolve("manifest.json")
        val flags = options + listOf("--manifest", file.toString())
        val body = """{"run_id":"$RUN_ID","tool_policy":{"deny_tools":["Write"]},"episodes":[
            {"episode_id":"$FIRST"},{"episode_id":"$SECOND","tool_policy":{"allow_tools":[]}}]}"""
        Files.writeString(file, body)
        val scope = GymSuperviseArgs.parse(flags + child).scope
        assertEquals(ToolSurfacePolicy(denyTools = listOf("Write")), scope.toolPolicy(FIRST))
        assertEquals(ToolSurfacePolicy(emptyList()), scope.toolPolicy(SECOND))
        reject(flags + listOf("--allow-tool", "Read") + child)
        for (bad in listOf(
            body.replace("allow_tools", "allow"),
            body.replace("deny_tools", "deny"),
            body.replace("""{"allow_tools":[]}""", "null"),
        )) {
            Files.writeString(file, bad)
            reject(flags + child)
        }
    }

    private fun reject(args: List<String>) {
        assertThrows(IllegalArgumentException::class.java) { GymSuperviseArgs.parse(args) }
    }
}
