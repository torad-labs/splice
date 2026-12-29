package splice.launch.recipe

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.accept
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.ClaudeConfigMaterializer
import splice.client.wrap.ClaudeToRun
import splice.client.wrap.WrapStateRead
import splice.http.JsonBody
import splice.launch.LaunchAudit
import splice.launch.launchHeadsOf
import java.nio.file.Path

class LaunchLabelsTest(@param:TempDir private val home: Path) {
    /** The recipe of `claude` on the door, launched with [labels] and one mod switched off. */
    private suspend fun recipe(labels: List<String>): List<String> {
        val service = LaunchService(
            ClaudeConfigMaterializer(home),
            wrapState = WrapStateRead { ClaudeToRun.ThroughPath },
            plugins = LaunchPlugins(
                door = object : ClaudeDoor {
                    override suspend fun launch() = DoorLaunchSpec(emptyMap(), emptyList(), "{}", 200_000)
                    override fun onDoor() = true
                },
            ),
        )
        val audit = object : LaunchAudit {
            override fun launched(key: String, argv: List<String>) = Unit
            override fun warned(message: String) = Unit
            override fun refused(key: String, reason: String) = Unit
        }
        val route = LaunchRoutes(launchHeadsOf(), service, audit, JsonBody())
        val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            routing { post("/launch/{head}") { route.launch(call) } }
        }.start()
        val form = Parameters.build {
            labels.forEach { append("label", it) }
            append("modsOff", "missing-mod")
        }
        try {
            val port = server.engine.resolvedConnectors().single().port
            return HttpClient(CIO).use { client ->
                val response = client.submitForm("http://127.0.0.1:$port/launch/claude", form) {
                    accept(ContentType.parse(LaunchRecipeLines.RECIPE_MEDIA_TYPE))
                }
                assertEquals(HttpStatusCode.OK, response.status)
                response.bodyAsText().lines()
            }
        } finally {
            server.stop()
        }
    }

    /** The one warning of [recipe], which names each of [rejected] once and quotes no label's value. */
    private fun assertRejected(recipe: List<String>, rejected: List<String>) {
        val warning = recipe.filter { it.startsWith("W ") }.joinToString("\n")
        rejected.forEach { key ->
            assertEquals(1, Regex("SPLICE_LABEL_$key\\b").findAll(warning).count(), "$key: $warning")
        }
        assertEquals(rejected.size, Regex("ignoring ").findAll(warning).count(), warning)
        listOf("secret", "ENG-412", "é").forEach { assertTrue(recipe.none { line -> it in line }, "$it: $recipe") }
    }

    @Test
    fun `the launch carries its own owner and names each label past the sixteenth without its value`() = runTest {
        val sixteen = listOf("TICKET=ENG-412", "EMPTY=", "FULL=${"é".repeat(128)}") + List(13) { "TAG_$it=value" }

        val recipe = recipe(sixteen + listOf("TOO_MANY=secret", "ALSO=secret"))

        val owner = recipe.single { it.startsWith("E SPLICE_FOREGROUND_OWNER=") }.substringAfter('=')
        val headers = recipe.single { it.startsWith("E ANTHROPIC_CUSTOM_HEADERS=") }
        assertEquals("E ANTHROPIC_CUSTOM_HEADERS=x-splice-launch-owner: $owner", headers)
        assertRejected(recipe, listOf("TOO_MANY", "ALSO"))
        assertTrue(recipe.any { "missing-mod" in it }, "$recipe")
    }

    @Test
    fun `a malformed label is named without its value while there is room for more`() = runTest {
        val malformed = listOf("WITH_TAB=a\tsecret", "TOO_LONG=${"é".repeat(129)}", "1BAD=secret", "badCase=secret")

        assertRejected(recipe(malformed + "TICKET=ENG-412"), listOf("WITH_TAB", "TOO_LONG", "1BAD", "badCase"))
    }
}
