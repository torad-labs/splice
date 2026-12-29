package splice.core.capability

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

/** A mode's manifest read whole, as the modes catalog reads it. */
class TomlTreeTest {
    @Test
    fun `a manifest reads as JSON, its tables as objects and its array of tables as a list`() {
        val text = """
            # a comment
            name = "visual"  # trailing
            tools = ["show", "read_me"]
            on = false

            [heads]
            only = []

            [[resources]]
            uri = "ui://visual/app.html"
            _meta = { ui = { csp = { connectDomains = [] } } }

            [[resources]]
            uri = "ui://visual/two.html"
        """.trimIndent()
        val expected = Json.parseToJsonElement(
            """{"name":"visual","tools":["show","read_me"],"on":false,"heads":{"only":[]},
               "resources":[{"uri":"ui://visual/app.html","_meta":{"ui":{"csp":{"connectDomains":[]}}}},
                            {"uri":"ui://visual/two.html"}]}""",
        )
        assertEquals(expected, TomlTree.read(text))
        val headers = "[\"x#y]\"] # a comment\nn = 1_000 # one\n[a.b]\n[a]\n[[c]]\n[c.d]\n[[c]]\n[c.d]\n"
        assertEquals(
            Json.parseToJsonElement("""{"x#y]":{"n":1000},"a":{"b":{}},"c":[{"d":{}},{"d":{}}]}"""),
            TomlTree.read(headers),
        )
        assertEquals(Json.parseToJsonElement("""{"a":{"":{"b":1}}}"""), TomlTree.read("a.\"\".b = 1\n"))
        assertEquals(
            Json.parseToJsonElement("""{"n":[0,-1,1.5,20.0],"s":"A"}"""),
            TomlTree.read("n = [0, -1, 1.5, 2e1]\ns = \"\\u0041\"\n"),
        )
    }

    @Test
    fun `text that is not TOML, a value it cannot read, and a key or table given twice read as null`() {
        assertNull(TomlTree.read("this is not toml\n"))
        assertNull(TomlTree.read("name = \"open\n"))
        assertNull(TomlTree.read("name = \"a\"\nname = \"b\"\n"))
        assertNull(TomlTree.read("[heads\nonly = []\n"))
        val broken = listOf(
            "[x garbage]", "[x] garbage", "[[x]", "[x]]", "name = \"x\" garbage",
            "[a]\nx = 1\n[a]\ny = 2", "[[a]]\n[a]", "a = { x = 1, x = 2 }", "s = \"\\u+041\"",
            "a = t_rue", "a = 1__2", "a = _1", "a = 1_", "a = 1f", "a = 01", "a = NaN",
            "a..b = 1", ".a = 1", "a. = 1", " = 1", "[]", "[a..b]", "[[a.]]",
        )
        assertEquals(emptyList<String>(), broken.filter { TomlTree.read("$it\n") != null })
    }
}
