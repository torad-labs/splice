package splice.core.turn

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import splice.core.util.JsonWire

class ToolSurfacePolicyTest {
    private val codec = ToolSurfacePolicyCodec

    @Test
    fun `empty allowlist closes the surface while missing and null do not`() {
        val unrestricted = valid("{}")
        assertEquals(unrestricted, valid("""{"allow_tools":null}"""))
        assertTrue(unrestricted.isToolAllowed("Read"))
        val empty = valid("""{"allow_tools":[]}""")
        assertFalse(empty.isToolAllowed("Read"))
        assertNotEquals(codec.digest(empty), codec.digest(unrestricted))
        val full = valid(
            """{"allow_tools":["Read"],"deny_tools":["Write"],"strip_disallowed_from_request":false,
               "max_tool_result_bytes":16777216,"compact_tool_results":true,
               "disallowed_call_mode":"return_tool_error"}""",
        )
        val expected = ToolSurfacePolicy(
            allowTools = listOf("Read"),
            denyTools = listOf("Write"),
            stripDisallowedFromRequest = false,
            maxToolResultBytes = 16_777_216,
            compactToolResults = true,
            disallowedCallMode = DisallowedToolCallMode.RETURN_TOOL_ERROR,
        )
        assertEquals(expected, full)
        assertEquals(full, valid(JsonWire.string(codec.toJsonObject(full))))
    }

    @Test
    fun `policy grammar rejects ambiguous JSON types names bounds and oversized lists`() {
        val invalid = listOf(
            "[]", "null", """{"allowTools":[]}""", """{"deny_tools":[],"deny_tools":[]}""",
            """{"disallowed_call_mode":"allow"}""", """{"allow_tools":[null]}""", """{"deny_tools":null}""",
            """{"allow_tools":["  "]}""", """{"deny_tools":["a\n"]}""", """{"allow_tools":[true]}""",
            """{"deny_tools":["${"a".repeat(257)}"]}""", """{"allow_tools":"Read"}""",
            """{"strip_disallowed_from_request":"true"}""", """{"compact_tool_results":1}""",
            """{"deny_tools":[${List(513) { "\"x\"" }.joinToString()}]}""",
        )
        val caps = listOf("0", "16777217", "-1", "1.5", "null", "\"1\"", "1e2", "true")
        for (text in invalid + caps.map { """{"max_tool_result_bytes":$it}""" }) {
            assertInstanceOf(ToolPolicyParseResult.Invalid::class.java, codec.parse(text), text)
        }
        assertEquals(1, valid("""{"max_tool_result_bytes":1}""").maxToolResultBytes)
    }

    @Test
    fun `digest binds every policy but ignores order and duplicates within each list`() {
        val a = ToolSurfacePolicy(listOf("Read", "Read", "Write"), listOf("x", "y"))
        val b = ToolSurfacePolicy(listOf("Write", "Read"), listOf("y", "x", "x"))
        assertTrue(Regex("[0-9a-f]{64}").matches(codec.digest(a)))
        assertEquals(codec.digest(a), codec.digest(b))
        for (changed in listOf(
            b.copy(allowTools = listOf("Read")),
            b.copy(denyTools = emptyList()),
            b.copy(stripDisallowedFromRequest = false),
            b.copy(maxToolResultBytes = 1),
            b.copy(compactToolResults = true),
            b.copy(disallowedCallMode = DisallowedToolCallMode.RETURN_TOOL_ERROR),
        )) assertNotEquals(codec.digest(a), codec.digest(changed), changed.toString())
    }

    @Test
    fun `wildcards are anchored literal except for question and star and denials win`() {
        val policy = ToolSurfacePolicy(listOf("R**?ad", "mcp__*__find", "[x].+"), listOf("Rea?", "*bad*"))
        assertFalse(policy.isToolAllowed("Read"))
        assertTrue(policy.isToolAllowed("Road"))
        assertTrue(policy.isToolAllowed("R___oad"))
        assertFalse(policy.isToolAllowed("Rad"))
        assertFalse(policy.isToolAllowed("xRoad"))
        assertTrue(policy.isToolAllowed("[x].+"))
        assertFalse(policy.isToolAllowed("mcp__bad__find"))
        assertFalse(ToolSurfacePolicy(listOf("*a".repeat(100) + "b")).isToolAllowed("a".repeat(10_000)))
    }

    @Test
    fun `stars retry overlapping runs without consuming the anchored suffix`() {
        val policy = ToolSurfacePolicy(listOf("a**a?b*cd", "??", "z**"))
        assertTrue(policy.isToolAllowed("aaaabcd"))
        assertTrue(policy.isToolAllowed("aaXbcd"))
        assertFalse(policy.isToolAllowed("aXbcd"))
        assertFalse(policy.isToolAllowed("aaXbcde"))
        assertTrue(policy.isToolAllowed("🍎"))
        assertTrue(policy.isToolAllowed("z"))
        assertFalse(policy.isToolAllowed(""))
        assertTrue(ToolSurfacePolicy(listOf("*")).isToolAllowed(""))
    }

    @Test
    fun `MCP considers raw and client-qualified names but never grants bare tool access`() {
        val policy = ToolSurfacePolicy(listOf("Read", "mcp__good_org__find_*", "mcp__raw.org__a.b"))
        assertFalse(policy.isMcpToolAllowed("untrusted", "Read"))
        assertFalse(policy.isMcpToolAllowed("other", "find.info"))
        assertTrue(policy.isMcpToolAllowed("good.org", "find.info"))
        assertTrue(policy.isMcpToolAllowed("raw.org", "a.b"))
        val denied = policy.copy(denyTools = listOf("mcp__raw_org__a_b", "mcp__good.org__*"))
        assertFalse(denied.isMcpToolAllowed("raw.org", "a.b"))
        assertFalse(denied.isMcpToolAllowed("good.org", "find.info"))
        val cloud = ToolSurfacePolicy(listOf("mcp__claude_ai_test__x"))
        assertTrue(cloud.isMcpToolAllowed("claude.ai  test!", "x"))
    }

    @Test
    fun `intersection combines predicates not pattern strings and retains the stricter settings`() {
        val a = ToolSurfacePolicy(
            listOf("*ad"),
            listOf("Bad"),
            false,
            100,
            true,
            DisallowedToolCallMode.RETURN_TOOL_ERROR,
        )
        val b = ToolSurfacePolicy(listOf("R*", "B*"), maxToolResultBytes = 10)
        val joint = codec.intersect(a, b)
        assertTrue(joint.isToolAllowed("Read"))
        assertFalse(joint.isToolAllowed("Bad"))
        assertFalse(joint.isToolAllowed("Run"))
        assertFalse(joint.isToolAllowed("Sad"))
        assertTrue(joint.stripDisallowedFromRequest)
        assertTrue(joint.compactToolResults)
        assertEquals(10, joint.maxToolResultBytes)
        assertEquals(DisallowedToolCallMode.REFUSE, joint.disallowedCallMode)
        assertFalse(codec.intersect(a, ToolSurfacePolicy(emptyList())).isToolAllowed("Read"))
    }

    private fun valid(text: String): ToolSurfacePolicy =
        assertInstanceOf(ToolPolicyParseResult.Valid::class.java, codec.parse(text)).policy
}
