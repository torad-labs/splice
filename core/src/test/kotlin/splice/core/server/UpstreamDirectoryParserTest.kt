package splice.core.server

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Test
import splice.core.topology.UpstreamConfig

class UpstreamDirectoryParserTest {
    @Test
    fun `parses both array and object JSON shapes with optional health_path`() {
        val array = UpstreamDirectoryParser.parse(
            """
            [
              {"name": "gpu-1", "url": "http://10.0.0.21:8080/v1"},
              {"name": "gpu-2", "url": "https://10.0.0.22:8443/v1", "health_path": "/healthz"}
            ]
            """.trimIndent(),
        )
        assertEquals(
            UpstreamDirectoryParse.Parsed(
                listOf(
                    UpstreamConfig("gpu-1", "http://10.0.0.21:8080/v1"),
                    UpstreamConfig("gpu-2", "https://10.0.0.22:8443/v1", healthPath = "/healthz"),
                ),
            ),
            array,
        )

        val wrapped = UpstreamDirectoryParser.parse(
            """{"upstreams":[{"name":"gpu-1","url":"http://10.0.0.21:8080/v1","health_path":null}]}""",
        )
        assertEquals(
            UpstreamDirectoryParse.Parsed(listOf(UpstreamConfig("gpu-1", "http://10.0.0.21:8080/v1"))),
            wrapped,
        )
    }

    @Test
    fun `empty server lists are valid in both shapes and BOM is stripped`() {
        assertEquals(UpstreamDirectoryParse.Parsed(emptyList()), UpstreamDirectoryParser.parse("\uFEFF [] "))
        assertEquals(
            UpstreamDirectoryParse.Parsed(emptyList()),
            UpstreamDirectoryParser.parse("""{"upstreams": []}"""),
        )
    }

    @Test
    fun `rejects malformed payloads, duplicates, credentials, and bad health paths without echoing source text`() {
        val secret = "SUPER_SECRET_RAW_PAYLOAD"
        val badInputs = listOf(
            "",
            "not json $secret",
            """"just a string $secret"""",
            """{"other": []}""",
            """{"upstreams": "nope"}""",
            """["not an object"]""",
            """[{"name": "", "url": "http://10.0.0.21:8080/v1"}]""",
            """[{"name": "bad name $secret", "url": "http://10.0.0.21:8080/v1"}]""",
            """[{"name": 123, "url": "http://10.0.0.21:8080/v1"}]""",
            """[{"name": "gpu-1", "url": "ftp://10.0.0.21:8080/v1"}]""",
            """[{"name": "gpu-1", "url": "http://user:$secret@10.0.0.21:8080/v1"}]""",
            """[{"name": "gpu-1", "url": "http://10.0.0.21:8080/v1?token=$secret"}]""",
            """[{"name": "gpu-1", "url": "http://10.0.0.21:8080/v1", "health_path": "no-slash"}]""",
            """[{"name": "gpu-1", "url": "http://10.0.0.21:8080/v1", "health_path": "//evil.example/h"}]""",
            """[{"name": "gpu-1", "url": "http://10.0.0.21:8080/v1"},""" +
                """{"name": "gpu-1", "url": "http://10.0.0.22:8080/v1"}]""",
        )
        for (input in badInputs) {
            val result = assertInstanceOf(
                UpstreamDirectoryParse.Failed::class.java,
                UpstreamDirectoryParser.parse(input),
            )
            assertFalse(secret in result.reason, "error diagnosis leaked raw payload: ${result.reason}")
        }
    }
}
