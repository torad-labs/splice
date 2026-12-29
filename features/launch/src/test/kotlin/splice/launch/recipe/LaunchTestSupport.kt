// What the launch tests build the same way: a ChatGPT head's spec, another head's session to resume, and the --settings
// overlay a recipe hands Claude Code.
package splice.launch.recipe

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import splice.client.ClaudePolicy
import splice.launch.GatewayBearer
import splice.launch.HeadTrees
import splice.launch.LaunchGateway
import splice.launch.LaunchModels
import splice.launch.LaunchRecipe
import splice.launch.LaunchSignIn
import splice.launch.LaunchSpec
import java.nio.file.Files
import java.nio.file.Path

// why: on a Mac every launch carries splice's mark in a --settings of its own (LaunchMarker), since macOS hides a
// hardened client's environment from ps; elsewhere nothing is added. The OS decides, so the OS is asked here.
internal val launchMark: List<String> =
    if (System.getProperty("os.name").orEmpty().startsWith("Mac")) {
        listOf("--settings", """{"spliceLaunch":true}""")
    } else {
        emptyList()
    }

/** The specs of heads signed in with ChatGPT whose trees are under [home] and whose sessions hold their key as
 *  [bearer]. */
internal class CodexSpecs(private val home: Path, private val bearer: GatewayBearer) {
    operator fun invoke(
        head: String,
        pinned: String = "gpt-5.6-sol",
        available: List<String> = listOf("gpt-5.6-sol", "gpt-5.4-mini"),
        labels: Map<String, String> = available.associateWith { it },
    ) = LaunchSpec(
        trees = HeadTrees(home.resolve(".claude-$head")),
        models = LaunchModels(
            pinnedModel = pinned,
            availableModelIds = available,
            modelLabels = labels,
            contextWindow = 272000,
            modelOptionsCache = buildJsonObject { },
        ),
        signIn = LaunchSignIn(
            loginCommand = "claudex login",
            signInLabel = "Codex (ChatGPT)",
        ),
        gateway = LaunchGateway(
            statuslineCommand = "\"/bin/curl\" -s :3096/statusline",
            port = 3099,
            bearer = bearer,
            apiTimeoutMs = 960_000,
        ),
        policy = ClaudePolicy(share = emptySet(), isolate = emptySet()),
    )
}

/** A SIBLING head's projects tree under [home] holding [sessionId] under the encoded cwd `-home-x`. The head
 *  name is fixed and distinct from every calling head in these tests: seeding the CALLING head's
 *  own dir would make the adoption a no-op (HeadOwned) and pin nothing. */
internal fun seedSiblingSession(home: Path, sessionId: String): Path {
    val path = home.resolve(".claude-sibling/projects/-home-x/$sessionId.jsonl")
    Files.createDirectories(path.parent)
    Files.writeString(
        path,
        """{"type":"user","sessionId":"$sessionId","message":{"role":"user","content":"hi"}}
{"type":"assistant","sessionId":"$sessionId","message":{"id":"m1","model":"k3-256k","content":[]}}
""",
    )
    return home.resolve(".claude-sibling")
}

/** The one `--settings` overlay the recipe hands Claude Code, reading its 0600 file when a path is passed. */
internal fun overlayOf(recipe: LaunchRecipe): JsonObject {
    val optionEnd = recipe.argv.indexOf("--").takeIf { it >= 0 } ?: recipe.argv.size
    val options = recipe.argv.subList(0, optionEnd)
    val at = options.indexOf("--settings")
    assertTrue(at > 0, "the launch carries a --settings overlay: ${recipe.argv}")
    assertEquals(1, options.count { it == "--settings" }, "one overlay")
    val raw = options[at + 1]
    val text = if (raw.trimStart().startsWith("{")) raw else Files.readString(Path.of(raw))
    return Json.parseToJsonElement(text).jsonObject
}

internal fun overlayEnv(recipe: LaunchRecipe): Map<String, String> =
    overlayOf(recipe).getValue("env").jsonObject.mapValues { (_, value) -> value.jsonPrimitive.content }
