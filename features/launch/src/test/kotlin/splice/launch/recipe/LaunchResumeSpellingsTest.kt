// NEW: V4-115 redo — the five resume spellings and the refusal, split out of LaunchServiceTest.kt
// so that class stays under its size ceiling (LargeClass). The five spellings Claude Code admits
// for a named resume — `-r <id>`, `--resume <id>`, `-r=<id>`, `--resume=<id>`, and the glued
// `-r<id>` — all reach the same resolver. Each form is its own test with its own session id (a
// copy is refused when the target already holds the id), and each asserts the transcript landed
// in THIS head's tree: that is what proves the form was resolved to the id it named, not merely
// parsed. Two of these were broken and no test touched them: `--resume <id>` took substring(2)
// on a length-8 flag and resolved the literal id resume (a silent wrong-session resume), and the
// glued `-r<id>` was not matched by the finder at all, though the resolver's own comment claimed
// it.
package splice.launch.recipe

import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.request.forms.submitForm
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.http.Parameters
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.client.ClaudeConfigMaterializer
import splice.client.ClaudePolicy
import splice.client.resume.MovingTrust
import splice.client.resume.ResumeAcrossHeads
import splice.client.resume.SessionOwnership
import splice.client.resume.TranscriptModelRewrite
import splice.client.resume.originals.TranscriptOriginals
import splice.client.wrap.ClaudeToRun
import splice.client.wrap.WrapStateRead
import splice.client.wrap.WrappedHead
import splice.http.JsonBody
import splice.launch.GatewayBearer
import splice.launch.HeadTrees
import splice.launch.LaunchAudit
import splice.launch.LaunchGateway
import splice.launch.LaunchHead
import splice.launch.LaunchModels
import splice.launch.LaunchOutcome
import splice.launch.LaunchSignIn
import splice.launch.LaunchSpec
import splice.launch.absentAuth
import splice.launch.launch
import splice.launch.launchHeadsOf
import splice.launch.runningHead
import splice.storage.config.StatePaths
import java.nio.file.Files
import java.nio.file.Path

// What a launch of [command], pinned to gpt-5.6-sol, says when no door is open (head-catalog, Nov 19, 2026).
private fun headsNotice(command: String): String =
    "`$command` is a custom head, and custom heads are deprecated and will be removed in a coming " +
        "release: run `claude-splice` (or `splice claude door`, then `claude`) and type `/model gpt-5.6-sol`"

class LaunchResumeSpellingsTest(@param:TempDir private val tmp: Path) {

    private val state = StatePaths(baseOverride = tmp.resolve("state"))
    private val resumes = ResumeAcrossHeads(TranscriptModelRewrite(originals = TranscriptOriginals(state)))
    private val service = LaunchService(ClaudeConfigMaterializer(tmp), resumeAcrossHeads = resumes)

    private fun spec(
        head: String,
        pinned: String = "gpt-5.6-sol",
        available: List<String> = listOf("gpt-5.6-sol", "gpt-5.4-mini"),
        labels: Map<String, String> = available.associateWith { it },
    ) = LaunchSpec(
        trees = HeadTrees(tmp.resolve(".claude-$head")),
        models = LaunchModels(
            pinnedModel = pinned,
            availableModelIds = available,
            modelLabels = labels,
            contextWindow = 272000,
            modelOptionsCache = kotlinx.serialization.json.buildJsonObject { },
        ),
        signIn = LaunchSignIn(
            loginCommand = "claudex login",
            signInLabel = "Codex (ChatGPT)",
        ),
        gateway = LaunchGateway(
            statuslineCommand = "\"/bin/curl\" -s :3096/statusline",
            port = 3099,
            bearer = GatewayBearer.Planted("test-inference-token"),
            apiTimeoutMs = 960_000,
        ),
        policy = ClaudePolicy(share = emptySet(), isolate = emptySet()),
    )

    @Test
    fun `a bare -c resumes this head's own newest session in the cwd, by name`() {
        val mine = spec("owner")
        val cwd = Files.createDirectories(tmp.resolve("owner-work")).toString()
        val transcript = tmp.resolve(".claude-owner/projects/-owner-work/own-session.jsonl")
        Files.createDirectories(transcript.parent)
        Files.writeString(
            transcript,
            """{"type":"user","sessionId":"own-session","message":{"role":"user","content":"resume me"}}""" + "\n",
        )
        SessionOwnership(mine.trees.own).record("own-session", cwd, transcript)

        val recipe = service.launch(
            mine,
            extraArgs = listOf("-c"),
            dangerouslySkipPermissions = false,
            caller = LaunchCaller(cwd = cwd, command = "owner"),
        )
        assertEquals(listOf("--resume", "own-session"), recipe.argv.takeLast(2), recipe.argv.toString())
        assertFalse(recipe.argv.contains("-c"))
        assertEquals(
            headsNotice("owner"),
            recipe.warning,
            "resuming one's own session says nothing but the heads notice: ${recipe.warning}",
        )
    }

    @Test
    fun `bare -c chooses the older usable own session when the newest transcript is empty`() {
        val mine = spec("owner-empty")
        val cwd = Files.createDirectories(tmp.resolve("owner-work")).toString()
        val root = tmp.resolve(".claude-owner-empty/projects/-owner-work")
        Files.createDirectories(root)
        val older = Files.writeString(
            root.resolve("older.jsonl"),
            """{"type":"user","sessionId":"older","message":{"role":"user","content":"resume me"}}""" + "\n",
        )
        val empty = Files.writeString(root.resolve("newer.jsonl"), "")
        val owned = SessionOwnership(mine.trees.own)
        owned.record("older", cwd, older)
        owned.record("newer", cwd, empty)

        val recipe = service.launch(
            mine,
            extraArgs = listOf("-c"),
            dangerouslySkipPermissions = false,
            caller = LaunchCaller(cwd = cwd, command = "owner-empty"),
        )
        assertEquals(listOf("--resume", "older"), recipe.argv.takeLast(2), recipe.argv.toString())
        assertEquals(
            headsNotice("owner-empty"),
            recipe.warning,
            "an older usable own session is still a quiet continue",
        )
    }

    @Test
    fun `explicit resume names an empty transcript rather than claiming the session is absent`() {
        val mine = spec("empty-resume")
        val empty = tmp.resolve(".claude-empty-resume/projects/-owner-work/empty-session.jsonl")
        Files.createDirectories(empty.parent)
        Files.writeString(empty, "")

        val recipe = service.launch(mine, extraArgs = listOf("-r", "empty-session"), dangerouslySkipPermissions = false)

        assertTrue(recipe.warning.orEmpty().contains("transcript exists but is empty"), recipe.warning)
        assertFalse(recipe.warning.orEmpty().contains("no transcript tree"), recipe.warning)
        assertEquals(0L, Files.size(empty), "the refused transcript remains untouched")
    }

    private fun spellingsSpec(sibling: Path) =
        spec("spellings").copy(trees = HeadTrees(tmp.resolve(".claude-spellings"), listOf(sibling)))

    @Test
    fun `-r with a space copies the transcript from the next argument`() {
        val sibling = seedSiblingSession("abc-123")
        service.launch(spellingsSpec(sibling), extraArgs = listOf("-r", "abc-123"), dangerouslySkipPermissions = false)
        assertTrue(
            Files.isRegularFile(tmp.resolve(".claude-spellings/projects/-home-x/abc-123.jsonl")),
            "-r <id>: the id is the next argument",
        )
    }

    @Test
    fun `--resume with a space copies the transcript from the next argument`() {
        val sibling = seedSiblingSession("abc-124")
        service.launch(
            spellingsSpec(sibling),
            extraArgs = listOf("--resume", "abc-124"),
            dangerouslySkipPermissions = false,
        )
        assertTrue(
            Files.isRegularFile(tmp.resolve(".claude-spellings/projects/-home-x/abc-124.jsonl")),
            "--resume <id>: the id is the next argument, never the literal id resume",
        )
    }

    @Test
    fun `-r=id copies the transcript from after the equals`() {
        val sibling = seedSiblingSession("abc-125")
        service.launch(spellingsSpec(sibling), extraArgs = listOf("-r=abc-125"), dangerouslySkipPermissions = false)
        assertTrue(
            Files.isRegularFile(tmp.resolve(".claude-spellings/projects/-home-x/abc-125.jsonl")),
            "-r=<id>: the id is after the equals",
        )
    }

    @Test
    fun `--resume=id copies the transcript from after the equals`() {
        val sibling = seedSiblingSession("abc-126")
        service.launch(
            spellingsSpec(sibling),
            extraArgs = listOf("--resume=abc-126"),
            dangerouslySkipPermissions = false,
        )
        assertTrue(
            Files.isRegularFile(tmp.resolve(".claude-spellings/projects/-home-x/abc-126.jsonl")),
            "--resume=<id>: the id is after the equals",
        )
    }

    @Test
    fun `glued -rID copies the transcript via substring 2`() {
        val sibling = seedSiblingSession("abc-127")
        service.launch(spellingsSpec(sibling), extraArgs = listOf("-rabc-127"), dangerouslySkipPermissions = false)
        assertTrue(
            Files.isRegularFile(tmp.resolve(".claude-spellings/projects/-home-x/abc-127.jsonl")),
            "-r<id> glued: substring(2) applies only to -r followed by a non-flag character",
        )
    }

    // A named `-r` id no head holds is refused in words rather than silently launching into a
    // session that is not there.
    @Test
    fun `a named -r id no head holds is refused in words`() {
        val sibling = seedSiblingSession("abc-123")
        val mine = spellingsSpec(sibling)

        val missing = service.launch(
            mine,
            extraArgs = listOf("-r", "99999999-8888-7777-6666-555555555555"),
            dangerouslySkipPermissions = false,
        )
        assertTrue(
            missing.warning.orEmpty().contains("is in no transcript tree"),
            "the refusal names the id and says nothing was copied: ${missing.warning}",
        )
    }

    // v0.4.0 review round 2: the adoption hands the rewrite this head's whole roster, so a row on a
    // model the head serves is copied in as it is — Claude Code restores a served model unchanged.
    @Test
    fun `-r SESSION_ID keeps a row whose model this head serves`() {
        val sibling = seedSiblingSession("abc-456")
        val mine = spec("server", available = listOf("gpt-5.6-sol", "k3-256k"))
            .copy(trees = HeadTrees(tmp.resolve(".claude-server"), listOf(sibling)))

        service.launch(mine, extraArgs = listOf("-r", "abc-456"), dangerouslySkipPermissions = false)

        val adopted = Files.readString(tmp.resolve(".claude-server/projects/-home-x/abc-456.jsonl"))
        assertTrue(adopted.contains("\"model\":\"k3-256k\""), adopted)
    }

    @Test
    fun `resuming a gateway-launched head session with its canonical model id stays in place without copying`() {
        val mine = spec("codex", pinned = "gpt-5-codex", available = listOf("gpt-5-codex"))
        val cwd = Files.createDirectories(tmp.resolve("codex-work")).toString()
        val encoded = cwd.replace(Regex("[^A-Za-z0-9]"), "-")
        val sid = "5e55a0d1-0000-4000-8000-000000000071"
        val transcript = tmp.resolve(".claude-codex/projects/$encoded/$sid.jsonl")
        Files.createDirectories(transcript.parent)
        Files.writeString(
            transcript,
            """{"type":"assistant","sessionId":"$sid","message":{"role":"assistant","model":"claude-oai--5-oai",""" +
                """"content":[{"type":"text","text":"ok"}]}}""" + "\n",
        )
        val gateway = GatewayAt(
            base = "http://127.0.0.1:3096/door",
            key = "terminal-key",
            window = 272_000L,
            model = "claude-oai--5-oai",
            servedModels = listOf("claude-oai--5-oai"),
        )
        val outcome = service.launchOutcome(
            mine,
            extraArgs = listOf("--resume", sid),
            dangerouslySkipPermissions = false,
            caller = LaunchCaller(cwd = cwd, gateway = gateway),
        )
        val recipe = (outcome as? LaunchOutcome.Ready)?.recipe ?: error("expected ready recipe: $outcome")
        assertEquals(listOf("--resume", sid), recipe.argv.takeLast(2), "must resume in place, not fork a copy")
        assertFalse(recipe.warning.orEmpty().contains("goes on here as its copy"), recipe.warning.orEmpty())
    }

    @Test
    fun `Continue on copies only the leaving head's history to the door under the same id`() = runTest {
        val id = "5e55a0d1-0000-4000-8000-000000000072"
        val selector = "claude-oai--5-oai"
        val relative = "projects/-home-x/$id.jsonl"
        val source = seedSiblingSession(id).resolve(relative)
        val original = Files.readString(source)
        val other = tmp.resolve(".claude-other").resolve(relative)
        Files.createDirectories(other.parent)
        Files.writeString(other, original.replace("hi", "another head"))
        val target = tmp.resolve(".claude").resolve(relative)
        val moving = MovingTrust(state.movingTrustDir)
        withDoor { client, url ->
            resumeOnDoor(client, url, id, selector)
            assertFalse(Files.exists(target), "a manual resume does not import a head's transcript")
            val folder = Path.of("/home/x")
            moving.granted(id, folder, 1L)
            resumeOnDoor(client, url, id, selector)
            assertFalse(Files.exists(target), "trust granted to an ordinary head move authorizes no door copy")
            moving.granted(id, folder, 1L, MovingTrust.DoorMove("sibling", selector))
            resumeOnDoor(client, url, id, "claude-other--5-oai")
            resumeOnDoor(client, url, id, selector, cwd = "/home/other")
            assertFalse(Files.exists(target), "neither a different selector nor a different project has the grant")
            resumeOnDoor(client, url, id, selector)
        }
        assertEquals(original, Files.readString(source))
        assertFalse(Files.isSameFile(source, target))
        val rows = Files.readAllLines(target).map { Json.parseToJsonElement(it).jsonObject }
        assertEquals("hi", rows.first().getValue("message").jsonObject.getValue("content").jsonPrimitive.content)
        assertEquals(id, rows.last().getValue("sessionId").jsonPrimitive.content)
        assertEquals(selector, rows.last().getValue("message").jsonObject.getValue("model").jsonPrimitive.content)
    }

    @Test
    fun `an existing door transcript is neither rewritten nor forked during or after Continue on`() = runTest {
        val id = "5e55a0d1-0000-4000-8000-000000000073"
        val selector = "claude-oai--5-oai"
        val relative = "projects/-home-x/$id.jsonl"
        val cached = Files.readString(seedSiblingSession(id).resolve(relative)).replace("hi", "newer local work")
        val target = tmp.resolve(".claude").resolve(relative)
        Files.createDirectories(target.parent)
        Files.writeString(target, cached)
        val moving = MovingTrust(state.movingTrustDir)
        moving.granted(id, Path.of("/home/x"), 1L, MovingTrust.DoorMove("sibling", selector))
        withDoor { client, url ->
            resumeOnDoor(client, url, id, selector)
            moving.done(id)
            resumeOnDoor(client, url, id, selector)
        }
        assertEquals(cached, Files.readString(target))
        assertEquals(listOf(target), Files.list(target.parent).use { it.toList() }, "no fork beside the original")
    }

    private suspend fun resumeOnDoor(
        client: HttpClient,
        url: String,
        id: String,
        model: String,
        cwd: String = "/home/x",
    ) {
        val args = listOf("-r", id, "--model", model)
        val response = client.submitForm(
            url,
            Parameters.build {
                append("cwd", cwd)
                args.forEach { append("arg", it) }
            },
        )
        val body = response.bodyAsText()
        assertEquals(HttpStatusCode.OK, response.status, body)
        val argv = Json.parseToJsonElement(body).jsonObject.getValue("argv").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(args, argv.takeLast(args.size))
    }

    private suspend fun withDoor(block: suspend (HttpClient, String) -> Unit) {
        val door = object : ClaudeDoor {
            override suspend fun launch(): DoorLaunchSpec? = null
            override suspend fun launchSideBySide() = DoorLaunchSpec(emptyMap(), emptyList(), "{}", 200_000)
            override fun onDoor() = false
        }
        val launch = LaunchService(
            ClaudeConfigMaterializer(tmp),
            resumeAcrossHeads = resumes,
            wrap = WrappedHead(tmp),
            wrapState = WrapStateRead { ClaudeToRun.ThroughPath },
            moving = MovingTrust(state.movingTrustDir),
            plugins = LaunchPlugins(door = door),
        )
        val audit = object : LaunchAudit {
            override fun launched(key: String, argv: List<String>) = Unit
            override fun warned(message: String) = Unit
            override fun refused(key: String, reason: String) = Unit
        }
        val heads = launchHeadsOf(
            LaunchHead(runningHead("other"), absentAuth("test"), spec("other")),
            LaunchHead(runningHead("sibling"), absentAuth("test"), spec("sibling")),
        )
        val routes = LaunchRoutes(heads, launch, audit, JsonBody())
        val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
            routing { post("/launch/{head}") { routes.launch(call) } }
        }.start()
        try {
            val port = server.engine.resolvedConnectors().single().port
            HttpClient(CIO).use { client -> block(client, "http://127.0.0.1:$port/launch/claude-splice") }
        } finally {
            server.stop()
        }
    }

    /** A SIBLING head's projects tree holding [sessionId] under the encoded cwd `-home-x`. The head
     *  name is fixed and distinct from every calling head in these tests: seeding the CALLING head's
     *  own dir would make the adoption a no-op (HeadOwned) and pin nothing. */
    private fun seedSiblingSession(sessionId: String): Path {
        val path = tmp.resolve(".claude-sibling/projects/-home-x/$sessionId.jsonl")
        Files.createDirectories(path.parent)
        Files.writeString(
            path,
            """{"type":"user","sessionId":"$sessionId","message":{"role":"user","content":"hi"}}
{"type":"assistant","sessionId":"$sessionId","message":{"id":"m1","model":"k3-256k","content":[]}}
""",
        )
        return tmp.resolve(".claude-sibling")
    }
}
