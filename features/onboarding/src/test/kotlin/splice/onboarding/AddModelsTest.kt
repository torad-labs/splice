// `splice add` on a provider splice.toml already holds (Dec 25, 2026): its `--model` rows join that provider, which
// replaced `splice add-model`. Everything else about the provider stays as the person wrote it, a provider that is not
// the one the add describes is never touched, and a refused add leaves the file byte-identical.
package splice.onboarding

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.topology.ProviderConfig
import splice.core.util.EnvReader
import splice.daemonclient.BoundDaemon
import splice.topology.TopologyLoader
import java.nio.file.Files
import java.nio.file.Path

private const val OLLAMA = "http://localhost:11434/v1"
private const val STUDIO = "http://localhost:1234/v1"
private val COLOURS = Regex("\u001B\\[[0-9;]*m")

/** A provider the person wrote by hand, with another table after it, so the new rows land away from the old ones. */
private val HELD = """
    [providers.ollama]
    dialect = "openai-chat"
    base_url = "$OLLAMA"
    auth = { kind = "api-key", env = "OLLAMA_API_KEY" }
    pinned_model = "qwen3:4b"
    quirks = { stream_usage = false }
    [[providers.ollama.models]]
    id = "qwen3:4b"
    context_window = 32768

    [providers.openrouter]
    dialect = "openai-chat"
    base_url = "https://openrouter.ai/api/v1"
    auth = { kind = "api-key", env = "OPENROUTER_API_KEY" }
""".trimIndent() + "\n"

class AddModelsTest {
    private val env = EnvReader { name -> if (name == "OLLAMA_API_KEY") "real-key" else null }

    /** The key each model list was asked with. */
    private val askedWith = mutableSetOf<String?>()

    /** Every line the add printed, colours removed. */
    private val said = mutableListOf<String>()

    /** What each live turn was sent on: the provider key and the model. */
    private val liveSent = mutableListOf<Pair<String, String>>()

    /** What the local runtime refuses, by model. */
    private val refuses = mutableMapOf<String, String>()

    @Test
    fun `adding to a provider the file holds puts the new models on it and changes nothing else`(@TempDir home: Path) =
        held(home, HELD) { file ->
            val two = arrayOf("--model", "llama3:8b:65536", "--model", "gemma3")
            assertTrue(add("local", "--name", "ollama", *two, "--live"), shown())

            val text = Files.readString(file)
            assertTrue(text.startsWith(HELD), "what the person wrote stays as it was: $text")
            val ollama = ollama(file)
            val before = TopologyLoader.parse(HELD).providers.getValue("ollama")
            val windows = ollama.models.map { it.id to it.contextWindow }
            assertEquals(listOf("qwen3:4b" to 32_768L, "llama3:8b" to 65_536L, "gemma3" to 128_000L), windows)
            assertEquals(before, ollama.copy(models = before.models))
            assertEquals(setOf("ollama", "openrouter"), TopologyLoader.parse(text).providers.keys)
            assertTrue("(+llama3:8b, gemma3 in [providers.ollama])" in shown(), shown())
            assertTrue("/model claude-ollama--llama3:8b" in shown(), "it names the new model: ${shown()}")
            assertEquals(listOf("ollama" to "claude-ollama--llama3:8b"), liveSent, "the live turn runs the new model")
        }

    @Test
    fun `models written inline on the provider take the new one too`(@TempDir home: Path) {
        val inline = """
            [providers.ollama]
            dialect = "openai-chat"
            base_url = "$OLLAMA"
            auth = { kind = "api-key", env = "OLLAMA_API_KEY" }
            models = [{ id = "qwen3:4b", context_window = 32768 }]
        """.trimIndent() + "\n"
        held(home, inline) { file ->
            assertTrue(add("local", "--name", "ollama", "--model", "gemma3"), shown())
            assertEquals(listOf("qwen3:4b", "gemma3"), ollama(file).models.map { it.id })
        }
    }

    @Test
    fun `a model the provider held before does not stand in the way of a new one`(@TempDir home: Path) {
        refuses["qwen3:4b"] = "the runtime no longer serves it"
        held(home, HELD) { file ->
            assertTrue(add("local", "--name", "ollama", "--model", "gemma3"), shown())
            assertEquals(listOf("qwen3:4b", "gemma3"), ollama(file).models.map { it.id })
        }
    }

    @Test
    fun `the provider keeps the key it has, though the local profile asks for none`(@TempDir home: Path) =
        held(home, HELD) { file ->
            assertTrue(add("local", "--name", "ollama", "--model", "gemma3"), shown())
            assertEquals(setOf<String?>("Bearer real-key"), askedWith)
            assertFalse(Files.exists(file.resolveSibling("keys.toml")), "nothing is written beside splice.toml")
        }

    /** A first row would become the default model of the first, replace the model the second and third pin, and never be
     *  served by the last, whose servers decide its models. */
    @Test
    fun `a provider that does not serve its rows takes none`(@TempDir home: Path) {
        val rowless = HELD.substringBefore("pinned_model")
        val head = "[heads.old]\nprovider = \"ollama\"\nport = 3901\ndiscovery_prefix = \"claude-old--\"\n"
        val others = listOf(
            rowless + "discovery = { local = true }\n",
            rowless + "pinned_model = \"qwen3:4b\"\n",
            rowless + head + "pinned_model = \"qwen3:4b\"\n",
            HELD + "[server.upstreams.ollama]\nfile = \"upstreams.json\"\n",
        )
        others.forEach { text ->
            held(home, text) { file ->
                said.clear()
                assertFalse(add("local", "--name", "ollama", "--model", "gemma3"), text)
                assertTrue("'ollama' serves the models its server lists" in shown(), "$text\n${shown()}")
                assertEquals(text, Files.readString(file))
            }
        }
    }

    @Test
    fun `a provider that serves nothing yet takes its first model`(@TempDir home: Path) {
        val empty = HELD.substringBefore("pinned_model")
        held(home, empty) { file ->
            assertTrue(add("local", "--name", "ollama", "--model", "gemma3"), shown())
            assertEquals(listOf("gemma3"), ollama(file).models.map { it.id })
        }
    }

    @Test
    fun `an add for another provider, or one that brings nothing new, is refused`(@TempDir home: Path) =
        held(home, HELD) { file ->
            val taken = "'ollama' is already in splice.toml; pick another --name"
            val refused = mapOf(
                listOf("local", "--name", "ollama") to
                    "'ollama' is already in splice.toml; pass --model to add a model to it, or pick another --name",
                listOf("local", "--name", "ollama", "--model", "gemma3", "--model", "qwen3:4b") to
                    "'ollama' already has the model 'qwen3:4b' in splice.toml",
                listOf("local", "--name", "ollama", "--base-url", STUDIO, "--model", "gemma3") to taken,
                listOf("deepseek", "--name", "ollama", "--model", "gemma3") to taken,
                listOf("openrouter", "--name", "ollama", "--model", "gemma3") to taken,
                listOf("codex", "--name", "ollama", "--model", "gemma3") to taken,
            )
            refused.forEach { (words, why) ->
                said.clear()
                assertFalse(add(*words.toTypedArray()), words.toString())
                assertTrue("splice add: $why" in said, "$words: ${shown()}")
                assertEquals(HELD, Files.readString(file), words.toString())
            }
        }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `console profile views ask for manual models only on local and custom endpoints`() {
        val views = AddViews()
        val profiles = AddProfiles().catalog()
        val byName = profiles.associate { profile ->
            val asks = views.profile(profile).getValue("asks").jsonArray.map { it.jsonPrimitive.content }
            profile.name to asks
        }
        val cloud = listOf("codex", "grok", "kimi", "muse", "deepseek", "openrouter", "claude")
        cloud.forEach { name ->
            assertEquals(emptyList<String>(), byName.getValue(name), "cloud profile '$name' must not ask for models")
        }
        assertTrue("models" in byName.getValue("local"), "local profile must still accept manual models")
        assertTrue("models" in byName.getValue("api-key"), "custom api-key profile must still accept manual models")
    }

    private fun shown(): String = said.joinToString("\n")

    private fun ollama(file: Path): ProviderConfig =
        TopologyLoader.parse(Files.readString(file)).providers.getValue("ollama")

    /** [block] against a home whose splice.toml holds [text]. */
    private fun held(home: Path, text: String, block: (Path) -> Unit) = UserHome.within(home) {
        val file = TopologyLoader.configPath(env)
        Files.createDirectories(file.parent)
        Files.writeString(file, text)
        block(file)
    }

    /** `splice add <words> --yes` with Ollama and LM Studio both answering, and no daemon running. */
    private fun add(vararg words: String): Boolean {
        val terminal = TerminalOutput { said += it.replace(COLOURS, "") }
        val http = AddHttp { _, url, headers, _ ->
            if (url.endsWith("/models")) askedWith += headers["Authorization"]
            AddHttpReply(200, """{"data":[{"id":"llama3:8b"},{"id":"gemma3"}]}""")
                .takeIf { url.startsWith(OLLAMA) || url.startsWith(STUDIO) }
        }
        val runtime = LocalRuntimeRows { _, _, rows -> LocalRowsAnswer(refused = refuses.filterKeys { it in rows }) }
        val ports = AddPorts(
            login = { _, _, _ -> error("the provider has its key") },
            restart = { true },
            daemonStatus = { BoundDaemon.Free },
            prompt = { _, default -> default },
            liveTurn = { provider, model, _ ->
                liveSent += provider to model
                AddLiveResult(true, "the gateway answered")
            },
        )
        val command = AddCommand(terminal, terminal, AddChecks(terminal, http, runtime), ports)
        return runBlocking { command.add(words.toList() + "--yes", env) }
    }
}
