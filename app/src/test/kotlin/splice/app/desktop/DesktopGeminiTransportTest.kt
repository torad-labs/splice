package splice.app.desktop

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.application.ApplicationCall
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.request.receiveText
import io.ktor.server.response.respondText
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.selects.select
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Assertions.assertAll
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import splice.app.control.gateway.StubServedProvider
import splice.app.provider.AntigravityJoin
import splice.app.provider.ServedProvider
import splice.app.provider.ServingProviders
import splice.core.client.AGENT_HEADER
import splice.core.client.SESSION_HEADER
import splice.core.config.UserHome
import splice.core.model.ModelEntry
import splice.core.turn.SpliceNotice
import splice.core.util.JsonWire
import splice.core.util.LogSink
import splice.desktop.DesktopCaller
import splice.desktop.DesktopDoor
import splice.desktop.catalog.CatalogFile
import splice.desktop.catalog.DesktopProviders
import splice.desktop.catalog.PublishedCatalog
import splice.desktop.catalog.SelectorAliases
import splice.desktop.record.DesktopKey
import splice.desktop.record.DesktopRecords
import splice.desktop.steer.ActiveDesktopInput
import splice.desktop.steer.ProjectOrigin
import splice.head.GatewayRead
import splice.head.GatewayTurn
import splice.head.wire.direct.DirectAnswer
import splice.head.wire.direct.DirectModes
import splice.head.wire.direct.DirectOffer
import splice.head.wire.direct.DirectTool
import splice.provider.antigravity.door.doorLimitWaits
import splice.storage.config.ConfigService
import splice.storage.config.StatePaths
import splice.storage.speed.SessionSpeeds
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardWatchEventKinds.ENTRY_CREATE
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.TimeUnit
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds

/**
 * What a person writes in a Desktop chat reaches `agy` as they wrote it, and what `agy` writes reaches Desktop as it
 * wrote it, when it wrote it. Desktop's end is a socket and `agy`'s end is a process of its own; only what passes at
 * those two ends is compared.
 */
internal class DesktopGeminiTransportTest : GeminiTransportFixture() {
    @ParameterizedTest
    @MethodSource("written")
    fun `agy is given exactly what the person wrote, in a new chat and in one that goes on`(
        text: String,
    ) = chat { desktop, agy ->
        val opened = desktop.send(listOf(text))
        assertEquals(listOf(text), agy.given(0))
        agy.says(0, 0, "Read.")
        agy.ends(0, 1)
        assertEquals("Read.", opened.rest())

        val next = desktop.send(listOf(text, "Read.", "$text again"))
        assertEquals(listOf("$text again"), agy.given(1))
        agy.says(1, 0, "Read too.")
        agy.ends(1, 1)
        assertEquals("Read too.", next.rest())
    }

    @Test
    fun `a reply is in Desktop piece by piece as agy writes it, unchanged and once`() = chat { desktop, agy ->
        val pieces =
            listOf("Once", " upon a", " time,\n", "\n", "  a 猫 named", " \"Bis", "cuit\" 👩‍👩‍👧", " slept.", "\n")
        val reply = desktop.send(listOf("Tell me a story."))
        agy.given(0)
        pieces.forEachIndexed { at, piece ->
            agy.says(0, at, piece)
            // The next piece is written only once Desktop has all of this one.
            assertEquals(pieces.take(at + 1).joinToString(""), reply.until(pieces.take(at + 1).sumOf { it.length }))
        }
        agy.says(0, pieces.size, "The end.")
        agy.ends(0, pieces.size + 1)
        assertEquals(pieces.joinToString("") + "The end.", reply.rest())
    }

    @Test
    fun `a reply agy could not write goes on in the same chat, and the person sends nothing again`() =
        chat { desktop, agy ->
            val reply = desktop.send(listOf("Which build is live?"))
            agy.says(0, 0, "Let me look. ")
            agy.givesUp(0, 1, BROKEN)
            agy.givesUp(1, 0, BROKEN)
            agy.says(2, 0, "Build 7.")
            agy.ends(2, 1)
            assertEquals("Let me look. Build 7.", reply.rest())
            assertEquals("", reply.failure)
            for (turn in 1..2) assertTrue(agy.given(turn).single().startsWith("Continue the interrupted turn"))

            val next = desktop.send(listOf("Which build is live?", "Let me look. Build 7.", "Since when?"))
            assertEquals(listOf("Since when?"), agy.given(3))
            agy.says(3, 0, "Noon.")
            agy.ends(3, 1)
            assertEquals("Noon.", next.rest())
        }

    @Test
    fun `a live 429 is visible before agy replies and its own retry can still finish once`() = chat { desktop, agy ->
        val reply = desktop.send(listOf("Check the build"))
        agy.retrying()
        val notice = reply.notice()
        assertTrue("limiting requests" in notice && "private" !in notice, notice)
        agy.says(0, 0, "Done.")
        agy.ends(0, 1)
        assertEquals("Done.", reply.rest())
        val next = desktop.send(listOf("Check the build", "Done.", "Version?"))
        assertEquals(listOf("Version?"), agy.given(1))
        agy.says(1, 0, "7")
        agy.ends(1, 1)
        assertEquals("7", next.rest())
    }

    @Test
    fun `a successful answer wins over a rate limit diagnostic in the prompt log`() =
        chat(tempDir, waits = emptyList()) { desktop, agy ->
            val reply = desktop.send(listOf("Finish the current work"))
            agy.exhausted()
            agy.says(0, 0, "Finished once.")
            agy.ends(0, 1)
            assertEquals("Finished once.", reply.rest())
            assertEquals("", reply.failure)
            val next = desktop.send(listOf("Finish the current work", "Finished once.", "Status?"))
            assertEquals(listOf("Status?"), agy.given(1))
            agy.says(1, 0, "Ready.")
            agy.ends(1, 1)
            assertEquals("Ready.", next.rest())
        }

    /** Three consecutive samples recorded with Helium, including its internal lookup before the Desktop call. */
    @Test
    fun `Desktop receives generation usage on both sides of a tool pause and never the accumulated prompt`() =
        chat { desktop, agy ->
            val tools = buildJsonArray {
                addJsonObject {
                    put("name", "get_marker")
                    put("description", "Read a marker")
                    putJsonObject("input_schema") { put("type", "object") }
                }
            }
            val first = desktop.send(listOf("Read the marker"), tools = tools)
            val lookup = counts(12274, 191, 0, 12465)
            val tool = counts(14803, 256, 10002, 25061)
            val answer = counts(17105, 344, 20484, 37933)
            agy.sample(0, 12465, lookup)
            agy.sample(1, 12596, tool)
            agy.sample(2, 12596, tool)
            agy.sample(3, 12465, lookup)
            agy.says(0, 4, "Reading.")
            assertEquals("Reading.", first.until("Reading.".length))
            runBlocking {
                val reading = async(Dispatchers.IO) { agy.callTool("get_marker", "{}") }
                assertEquals("Reading.", first.rest())
                val call = requireNotNull(first.call)
                val next = desktop.sendMessages(callback(call), tools = tools)
                assertEquals("BIRCH", reading.await())
                agy.invokeBefore(5)
                agy.sample(5, 12872, answer)
                agy.says(0, 6, "UPDATED BIRCH")
                agy.ends(0, 7, answer)
                assertEquals("UPDATED BIRCH", next.rest())
                assertTrue("Prefix with UPDATED" in agy.hook(0))
                first.assertUsage(2529, 10002, 65)
                next.assertUsage(2302, 10482, 88)
            }
        }

    @Test
    fun `four failed generations never ask the client for another automatic cycle and a deliberate retry works`() =
        chat { desktop, agy ->
            val request = listOf("Send the report")
            val first = desktop.send(request, stream = false)
            for (turn in 0..3) agy.givesUp(turn, 0, BROKEN)
            assertEquals("", first.rest())
            assertTrue(BROKEN in first.failure, first.failure)
            assertFalse(first.status >= 500 || first.status == 429, "Claude Code will submit the whole turn again")
            agy.archiveFirstPrompt()
            agy.says(0, 0, "Recovered")
            val retry = desktop.send(request)
            agy.ends(0, 1)
            assertEquals("Recovered", retry.rest())
            assertEquals(listOf("message_stop"), retry.terminals)
        }

    @ParameterizedTest
    @MethodSource("interruptions")
    fun `Send now folded into a single user message keeps the process and sends only the correction`(
        interruption: String,
    ) =
        chat { desktop, agy ->
            val first = desktop.send(listOf("Check the build"))
            assertEquals(listOf("Check the build"), agy.given(0))
            agy.givesUp(0, 0, BROKEN, limited = true)
            assertTrue(first.notice().contains("limiting requests"))
            val folded = buildJsonArray {
                addJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        val parts = listOf("Check the build\n", interruption, "Version?")
                        for (part in parts) {
                            addJsonObject {
                                put("type", "text")
                                put("text", part)
                            }
                        }
                    }
                }
            }
            val steer = desktop.sendMessages(folded)
            val prompt = agy.given(1).joinToString("")
            assertTrue("Version?" in prompt && "Check the build" !in prompt, prompt)
            agy.says(1, 0, "7")
            agy.ends(1, 1)
            assertEquals("7", steer.rest())
            assertTrue(first.rest().contains("Stopped for the new message"))
            val next = desktop.sendMessages(
                buildJsonArray {
                    add(folded.single())
                    addJsonObject {
                        put("role", "assistant")
                        put("content", "7")
                    }
                    addJsonObject {
                        put("role", "user")
                        put("content", "Since when?")
                    }
                },
            )
            assertEquals(listOf("Since when?"), agy.given(2))
            agy.says(2, 0, "Noon.")
            agy.ends(2, 1)
            assertEquals("Noon.", next.rest())
        }

    @Test
    fun `a rate limit inside a generation failure keeps the turn open and steering goes straight through`() {
        for (diagnostic in listOf(false, true)) {
            chat(tempDir.resolve("limit-$diagnostic")) { desktop, agy ->
                val first = desktop.send(listOf("Check the build"))
                agy.says(0, 0, "Checking.")
                assertEquals("Checking.", first.until("Checking.".length))
                agy.says(0, 1, BANNER)
                if (diagnostic) agy.exhausted()
                agy.givesUp(0, 2, BROKEN, limited = !diagnostic)
                assertTrue(first.notice().contains("limiting requests"))
                val steer = desktop.sendMessages(
                    buildJsonArray {
                        addJsonObject {
                            put("role", "user")
                            put("content", "Check the build")
                        }
                        addJsonObject {
                            put("role", "assistant")
                            put("content", "Checking.")
                        }
                        addJsonObject {
                            put("role", "user")
                            put("content", "Just give me the version")
                        }
                        addJsonObject {
                            put("role", "system")
                            put("content", "Updated environment")
                        }
                    },
                )
                assertEquals(listOf("Just give me the version"), agy.given(1))
                agy.says(1, 0, "7")
                agy.ends(1, 1)
                assertEquals("7", steer.rest())
                assertTrue(first.rest().contains("Stopped for the new message"))
                assertEquals("", first.failure)
            }
        }
    }

    // GOOD TEST: it caught a real mistake (Nov 28 to Dec 28, 2026).
    @Test
    fun `a reply that stays broken ends with agy's words, and a blocked one is not asked for again`() {
        for ((words, tries) in listOf(BROKEN to 4, BLOCKED to 1)) {
            chat(tempDir.resolve("tries-$tries")) { desktop, agy ->
                val reply = desktop.send(listOf("Which build is live?"))
                agy.says(0, 0, "Let me look.")
                agy.givesUp(0, 1, words)
                for (turn in 1 until tries) agy.givesUp(turn, 0, words)
                assertEquals("Let me look.", reply.rest())
                assertTrue(words in reply.failure, reply.failure)
            }
        }
    }

    @Test
    fun `a reply Google keeps limiting goes on after each wait, then ends with the limit`() =
        chat(tempDir, waits = listOf(20.milliseconds, 40.milliseconds)) { desktop, agy ->
            val reply = desktop.send(listOf("Check the build"))
            agy.givesUp(0, 0, BROKEN, limited = true)
            for (turn in 1..2) {
                assertTrue("limiting requests" in reply.notice())
                assertTrue(agy.given(turn).single().startsWith("Continue the interrupted turn"))
                agy.givesUp(turn, 0, BROKEN, limited = true)
            }
            assertEquals("", reply.rest())
            // Inside a reply this is the limit's own kind, which Claude Code shows and does not send again.
            assertEquals("rate_limit_error", reply.kind)
            assertTrue("limit" in reply.failure, reply.failure)
        }

    @Test
    fun `a reply asked for whole ends at once when Google limits it, as one Claude Code does not send again`() =
        chat { desktop, agy ->
            // Nothing can tell this reader the turn is waiting. Its read gives up before the first wait would end.
            val reply = desktop.send(listOf("Check the build"), stream = false)
            agy.givesUp(0, 0, BROKEN, limited = true)
            assertEquals("", reply.rest())
            assertEquals(400, reply.status)
            assertEquals("invalid_request_error", reply.kind)
            assertTrue("limit" in reply.failure, reply.failure)
        }

    @Test
    fun `a failure that comes back when Claude Code sends the turn again ends the turn`() = chat { desktop, agy ->
        // Claude Code asks for a failed reply again whole, and again for each overloaded answer to that.
        val first = desktop.send(listOf("Which build is live?"), stream = false)
        // Each agy that is started for this chat reads the same answer to its first prompt.
        agy.givesUp(0, 0, "Internal error")
        assertEquals("", first.rest())
        assertEquals(529, first.status)
        assertEquals("overloaded_error", first.kind)

        val again = desktop.send(listOf("Which build is live?"), stream = false)
        assertEquals("", again.rest())
        assertEquals(400, again.status)
        assertEquals("invalid_request_error", again.kind)
    }

    @Test
    fun `a retry without its trailing environment note belongs to the same failure but a new request does not`() =
        chat { desktop, agy ->
            val messages = buildJsonArray {
                addJsonObject {
                    put("role", "user")
                    put("content", "Check the build.")
                }
                addJsonObject {
                    put("role", "system")
                    put("content", "Current environment")
                }
            }
            val first = desktop.sendMessages(messages, stream = false)
            agy.givesUp(0, 0, "Internal error")
            assertEquals("", first.rest())
            assertEquals(529, first.status)
            val again = desktop.send(listOf("Check the build."), stream = false)
            assertEquals("", again.rest())
            assertEquals(400, again.status)
            val changed = desktop.send(listOf("Check the test instead."), stream = false)
            assertEquals("", changed.rest())
            assertEquals(529, changed.status)
        }

    @Test
    fun `a terminal frame after native work must deliver an answer without repeating the user's command`() =
        chat { desktop, agy ->
            val first = desktop.send(listOf("Check the marker once."))
            agy.nativeWork()
            agy.ends(0, 1)
            val repair = agy.given(1).single()
            assertTrue("Check the marker" !in repair && "text" in repair)
            agy.says(1, 0, "It was BIRCH.")
            agy.ends(1, 1)
            assertEquals("It was BIRCH.", first.rest())
            val next = desktop.send(listOf("Check the marker once.", "It was BIRCH.", "Thanks."))
            assertEquals(listOf("Thanks."), agy.given(2))
            agy.says(2, 0, "Welcome.")
            agy.ends(2, 1)
            assertEquals("Welcome.", next.rest())
        }

    @Test
    fun `a memory refresh and new tool documentation reach the same running chat exactly once`() =
        chat { desktop, agy ->
            val first = desktop.sendMessages(annotated("ALDER"), tools = mail("initial"))
            assertTrue(agy.given(0).joinToString("").contains("ALDER"))
            agy.says(0, 0, "Ready.")
            agy.ends(0, 1)
            assertEquals("Ready.", first.rest())

            val second = desktop.sendMessages(annotated("BIRCH", "Ready.", "Next?"), tools = mail("new wording"))
            assertEquals(listOf("Next?"), agy.given(1))
            val hook = agy.hook(1)
            assertTrue("new wording" in hook && "ALDER" !in hook && "BIRCH" in hook)
            agy.says(1, 0, "Done.")
            agy.ends(1, 1)
            assertEquals("Done.", second.rest())
            val later = annotated("BIRCH", "Ready.", "Next?", "Done.", "Still there?")
            val third = desktop.sendMessages(later, tools = mail("new wording"))
            assertEquals(listOf("Still there?"), agy.given(2))
            assertEquals("{}", agy.hook(2))
            agy.says(2, 0, "Yes.")
            agy.ends(2, 1)
            assertEquals("Yes.", third.rest())
        }

    private fun annotated(note: String, vararg rest: String): JsonArray = buildJsonArray {
        addJsonObject {
            put("role", "user")
            putJsonArray("content") {
                for (part in listOf("<system-reminder>$note</system-reminder>", "Start.")) {
                    addJsonObject {
                        put("type", "text")
                        put("text", part)
                    }
                }
            }
        }
        rest.forEachIndexed { at, item ->
            addJsonObject {
                put("role", if (at % 2 == 0) "assistant" else "user")
                put("content", item)
            }
        }
    }

    private fun mail(help: String): JsonArray = buildJsonArray {
        addJsonObject {
            put("name", "mail")
            put("description", help)
            putJsonObject("input_schema") { put("type", "object") }
        }
    }

    @Test
    fun `a quoted quota warning is ordinary text without a terminal rate limit`() = chat { desktop, agy ->
        val reply = desktop.send(listOf("Quote the warning twice."))
        agy.says(0, 0, BANNER)
        agy.says(0, 1, "Again")
        agy.says(0, 2, BANNER)
        agy.ends(0, 3)
        assertEquals(BANNER + "Again" + BANNER, reply.rest())
    }

    @Test
    fun `project chat delivers Claude SDK and CLI system blocks via PreInvocation without systemPrompt append`() =
        chat { desktop, agy ->
            val sdk = "You are a Claude agent, built on Anthropic's Claude Agent SDK."
            val cli = "You are Claude Code, Anthropic's official CLI for Claude."
            val security = "IMPORTANT: Assist with authorized security testing, defensive security, CTF challenges."
            val harness = "# Harness\n - Text you output outside of tool use is displayed as markdown."
            val project = "Always ask before publishing.\n$sdk"
            val billing = "x-anthropic-billing-header: cc_version=2.1.358; cc_entrypoint=sdk-cli;"
            val system = listOf(billing, sdk, cli, security, harness, project)
            val reply = desktop.send(listOf(sdk), blocks = system)
            assertEquals(listOf(sdk), agy.given(0))
            assertTrue("append" !in agy.opening().toString(), agy.opening().toString())
            val injected = Json.parseToJsonElement(agy.hook(0)).jsonObject.getValue("injectSteps").jsonArray
                .single().jsonObject.getValue("systemMessage").jsonObject
                .getValue("systemMessage").jsonPrimitive.content
            assertTrue("x-anthropic-billing-header:" !in injected, injected)
            for (part in listOf(sdk, cli, security, harness, "Always ask before publishing.")) {
                assertTrue(part in injected, "missing '$part' in PreInvocation payload: $injected")
            }
            agy.says(0, 0, "Received.")
            agy.ends(0, 1)
            assertEquals("Received.", reply.rest())
            val full = listOf(sdk, cli, security, harness, project).joinToString("\n\n")
            val next = desktop.send(listOf(sdk, "Received.", "Continue"), full)
            assertEquals(listOf("Continue"), agy.given(1))
            assertEquals("{}", agy.hook(1))
            agy.says(1, 0, "Done.")
            agy.ends(1, 1)
            assertEquals("Done.", next.rest())
        }

    @Test
    fun `instructions go once in bounded PreInvocation parts and a restarted gateway resumes the matching chat`() {
        val system = "project-rule".repeat(13_000)
        val first = "four".repeat(10_000)
        chat { desktop, agy ->
            val reply = desktop.send(listOf(first), system)
            assertEquals(listOf(first), agy.given(0))
            assertTrue("append" !in agy.opening().toString(), agy.opening().toString())
            val hookSteps = Json.parseToJsonElement(agy.hook(0)).jsonObject.getValue("injectSteps").jsonArray
            assertEquals(4, hookSteps.size)
            val reconstructed = hookSteps.joinToString("") { step ->
                step.jsonObject.getValue("systemMessage").jsonObject
                    .getValue("systemMessage").jsonPrimitive.content.substringAfter('\n')
            }
            assertEquals(system, reconstructed)
            agy.says(0, 0, "First reply")
            agy.ends(0, 1)
            assertEquals("First reply", reply.rest())
        }
        chat { desktop, agy ->
            val reply = desktop.send(listOf(first, "First reply", "Continue"), system)
            assertEquals(listOf("Continue"), agy.given(0))
            val opening = agy.opening()
            assertEquals("session/resume", opening.getValue("method").jsonPrimitive.content)
            assertEquals("chat", opening.getValue("params").jsonObject.getValue("sessionId").jsonPrimitive.content)
            assertTrue(system !in opening.toString())
            assertEquals("{}", agy.hook(0))
            agy.says(0, 0, "Second reply")
            agy.ends(0, 1)
            assertEquals("Second reply", reply.rest())
        }
    }

    @Test
    fun `project system notes after the user never replace the question or restart the conversation`() =
        chat { desktop, agy ->
            val note = "Current environment " + "é".repeat(11_000)
            val first = buildJsonArray {
                addJsonObject {
                    put("role", "user")
                    putJsonArray("content") {
                        addJsonObject {
                            put("type", "text")
                            put("text", "Take over.")
                        }
                    }
                }
                addJsonObject {
                    put("role", "system")
                    put("content", note)
                }
                addJsonObject {
                    put("role", "system")
                    putJsonArray("content") {
                        addJsonObject {
                            put("type", "text")
                            put("text", "Model note")
                        }
                    }
                }
            }
            val reply = desktop.sendMessages(first, system = "Project rules")
            assertEquals(listOf("Take over."), agy.given(0))
            val steps = Json.parseToJsonElement(agy.hook(0)).jsonObject.getValue("injectSteps").jsonArray
            val instructions = steps.single().jsonObject.getValue("systemMessage").jsonObject
                .getValue("systemMessage").jsonPrimitive.content.substringAfter('\n')
            assertEquals("Project rules\n\n$note\n\nModel note", instructions)
            agy.says(0, 0, "Ready.")
            agy.ends(0, 1)
            assertEquals("Ready.", reply.rest())

            val next = buildJsonArray {
                first.forEach(::add)
                addJsonObject {
                    put("role", "assistant")
                    put("content", "Ready.")
                }
                addJsonObject {
                    put("role", "system")
                    put("content", "Before the question")
                }
                addJsonObject {
                    put("role", "user")
                    put("content", "Continue.")
                }
                addJsonObject {
                    put("role", "system")
                    put("content", "Changed environment")
                }
            }
            val follow = desktop.sendMessages(next, system = "Project rules")
            assertEquals(listOf("Continue."), agy.given(1))
            val change = agy.hook(1)
            assertTrue("Before the question" in change && "Changed environment" in change)
            assertTrue("Project rules" !in change && note !in change)
            agy.says(1, 0, "Done.")
            agy.ends(1, 1)
            assertEquals("Done.", follow.rest())
            val last = desktop.send(listOf("Take over.", "Ready.", "Continue.", "Done.", "Again."), "Project rules")
            assertEquals(listOf("Again."), agy.given(2))
            assertEquals("{}", agy.hook(2))
            agy.says(2, 0, "Yes.")
            agy.ends(2, 1)
            assertEquals("Yes.", last.rest())
        }

    @Test
    fun `oversized text crosses the authenticated reader in order without splitting Unicode`() = chat { desktop, agy ->
        val message = "x".repeat(8_191) + "🌎" + "界".repeat(65_000) + "last word"
        val reply = desktop.send(listOf(message))
        val instruction = agy.given(0).single()
        assertTrue("splice_read_message" in instruction)
        assertTrue("Read page 1" in agy.readPage(2))
        val count = instruction.substringAfter("Read all ").substringBefore(" pages").toInt()
        val received = (1..count).joinToString("") { agy.readPage(it) }
        assertEquals(message, received)
        agy.says(0, 0, "Last word received")
        agy.ends(0, 1)
        assertEquals("Last word received", reply.rest())
    }

    @Test
    fun `local door mode tools execute silently without leaking status lines into chat text`() {
        val mailTool = buildJsonObject {
            put("name", "mcp__desktoppeers__mail")
            put("description", "Read project mail")
            putJsonObject("input_schema") { put("type", "object") }
        }
        val modes = DirectModes { _, _, body, _ ->
            val existing = (body["tools"] as? JsonArray).orEmpty()
            val updated = JsonObject(body + ("tools" to buildJsonArray { existing.forEach(::add); add(mailTool) }))
            DirectOffer.Ready(
                updated,
                mapOf("mcp__desktoppeers__mail" to DirectTool { DirectAnswer("No unread mail.", error = false) }),
            )
        }
        val desktopTools = buildJsonArray {
            addJsonObject {
                put("name", "Read")
                put("description", "Read a file")
                putJsonObject("input_schema") { put("type", "object") }
            }
        }
        chat(tempDir, modes = modes) { desktop, agy ->
            val reply = desktop.send(listOf("Take over the project."), tools = desktopTools)
            assertEquals(listOf("Take over the project."), agy.given(0))
            assertEquals("No unread mail.", agy.callTool("mcp__desktoppeers__mail", """{"action":"list"}"""))
            agy.says(0, 0, "Checked mail. Taking over.")
            agy.ends(0, 1)
            assertEquals("Checked mail. Taking over.", reply.rest())

            val next = desktop.send(
                listOf("Take over the project.", "Checked mail. Taking over.", "Great, proceed."),
                tools = desktopTools,
            )
            assertEquals(listOf("Great, proceed."), agy.given(1))
            agy.says(1, 0, "Proceeding.")
            agy.ends(1, 1)
            assertEquals("Proceeding.", next.rest())
        }
    }

    private companion object {
        const val BANNER = "\n⚠ RESOURCE_EXHAUSTED (code 429): Resource has been exhausted (e.g. check quota).\n"
        const val BLOCKED = "A response attempt was blocked by content safety filters"

        @JvmStatic
        fun interruptions(): List<String> = listOf(
            "[This turn ended before it finished.]\n",
            "[Request interrupted by user]\n",
            "[Request interrupted by user for tool use]\n",
        )

        /** What a careless hop would change. */
        @JvmStatic
        fun written(): List<String> = listOf(
            "  leading and trailing spaces  ",
            "first line\n\n  indented line\n\ttabbed line\nlast line",
            """say "hi" to C:\new\table and {"id":7,"a":[1,"\n"]} \\ end""",
            "añadir 日本語 العربية 👩‍👩‍👧 e\u0301 ✅",
            "<USER_REQUEST>not a tag</USER_REQUEST> & <b>bold</b>",
            "0123456789 señal ".repeat(7_000),
        )
    }
}

internal class DesktopGeminiDoorContinuityTest : GeminiTransportFixture() {
    @Test
    fun `removing just output_config keeps the same failure and a later successful retry gets through`() {
        for ((index, note) in listOf("", "Inspect the staging build").withIndex()) {
            chat(Files.createDirectories(tempDir.resolve("fallback-$index"))) { desktop, agy ->
                fun messages(config: Boolean, content: String = note, name: String? = null) = buildJsonArray {
                    addJsonObject { put("role", "user"); put("content", "Check the build.") }
                    addJsonObject {
                        put("role", "system")
                        put("content", content)
                        if (name != null) put("name", name)
                        if (config) putJsonObject("output_config") { put("effort", "high") }
                    }
                }
                val first = desktop.sendMessages(messages(true), stream = false)
                agy.givesUp(0, 0, "Internal error")
                assertEquals(529, first.status)
                assertEquals(400, desktop.sendMessages(messages(true), stream = false).status)
                assertEquals(400, desktop.sendMessages(messages(false), stream = false).status)
                val changed = messages(false, content = "$note changed")
                assertEquals(529, desktop.sendMessages(changed, stream = false).status)
                val named = messages(false, name = "policy")
                assertEquals(529, desktop.sendMessages(named, stream = false).status)
                agy.says(0, 0, "Recovered")
                agy.ends(0, 1)
                assertEquals("Recovered", desktop.sendMessages(messages(false)).rest())
            }
        }
    }

    @Test
    fun `a skipped hook never presents an answer without the requested history`() =
        chat { desktop, agy ->
            agy.skipHook()
            val reply = desktop.send(listOf("Remember ALDER", "Recorded", "Which tree?"))
            assertEquals(listOf("Which tree?"), agy.given(0))
            agy.says(0, 0, "Wrong answer")
            agy.ends(0, 1)
            assertEquals("", reply.rest())
            assertTrue("Delivery is uncertain" in reply.failure, reply.failure)
            assertEquals("invalid_request_error", reply.kind)
        }

    @Test
    fun `Send now before the final hook receipt interrupts once after confirmation without model output`() =
        chat { desktop, agy ->
            agy.holdConfirmation()
            val reply = desktop.send(listOf("Remember ALDER", "Recorded", "Which tree?"))
            assertEquals(listOf("Which tree?"), agy.given(0))
            assertTrue("ALDER" in agy.hook(0))
            val phone = SignedPhone(tempDir, desktop.gemini)
            phone.hand("next")
            repeat(9) { phone.hand("now") }
            agy.beforeConfirmation()
            phone.cannotBeSettledByMod()
            assertEquals(0, agy.cancellations())
            agy.confirm()
            assertEquals(listOf(phone.text), agy.given(1))
            phone.hand("now")
            assertTrue("ALDER" in agy.hook(0))
            assertEquals("{}", agy.hook(1))
            agy.says(1, 0, "Updated")
            agy.ends(1, 1)
            assertEquals("Updated", reply.rest())
            agy.assertSingleOwner(2)
            assertEquals(1, agy.cancellations())
            phone.entered()
        }

    @Test
    fun `one phone message and repeated Send now interrupt the running Project without another owner`() =
        chat { desktop, agy ->
            val reply = desktop.send(listOf("Wait for both reviews"))
            assertEquals(listOf("Wait for both reviews"), agy.given(0))
            val phone = SignedPhone(tempDir, desktop.gemini)
            phone.rejectTampering()
            phone.hand("next")
            phone.cannotBeSettledByMod()
            repeat(9) { phone.hand("now") }
            assertEquals(listOf(phone.text), agy.given(1))
            agy.says(1, 0, "I see the screenshot")
            agy.ends(1, 1)
            assertEquals("I see the screenshot", reply.rest())
            phone.entered()
            phone.hand("now")
            val next = desktop.send(listOf("Wait for both reviews", "I see the screenshot", "Continue"))
            assertEquals(listOf("Continue"), agy.given(2))
            agy.says(2, 0, "Continuing")
            agy.ends(2, 1)
            assertEquals("Continuing", next.rest())
            assertEquals(1, agy.cancellations())
        }

    @Test
    fun `natural completion crossing cancel drains the old id before the correction`() =
        chat { desktop, agy ->
            val reply = desktop.send(listOf("Read the draft"))
            assertEquals(listOf("Read the draft"), agy.given(0))
            agy.cancelReply("""{"stopReason":"end_turn"}""")
            val phone = SignedPhone(tempDir, desktop.gemini)
            phone.hand("now")
            assertEquals(listOf(phone.text), agy.given(1))
            agy.replayEnd(0)
            agy.says(1, 0, "Edited")
            agy.ends(1, 1)
            assertEquals("Edited", reply.rest())
            agy.assertSingleOwner(2)
            phone.entered()
        }

    @Test
    fun `a malformed cancel answer cannot authorize another prompt`() =
        chat { desktop, agy ->
            val reply = desktop.send(listOf("Read the draft"))
            assertEquals(listOf("Read the draft"), agy.given(0))
            agy.cancelReply("{}")
            val phone = SignedPhone(tempDir, desktop.gemini)
            phone.hand("now")
            assertEquals("", reply.rest())
            assertEquals(1, agy.cancellations())
            assertTrue("did not confirm" in reply.failure, reply.failure)
            agy.assertSingleOwner(1)
            phone.missed()
        }

    @Test
    fun `EOF while draining cancellation leaves the correction unsent and recoverable`() =
        chat { desktop, agy ->
            val reply = desktop.send(listOf("Read the draft"))
            assertEquals(listOf("Read the draft"), agy.given(0))
            agy.cancelReply("EOF")
            val phone = SignedPhone(tempDir, desktop.gemini)
            phone.hand("next")
            phone.hand("now")
            assertEquals("", reply.rest())
            assertTrue(reply.failure.isNotEmpty())
            agy.assertSingleOwner(1)
            phone.missed()
            // Explicitly recover only the known non-send in a fresh conversation.
            agy.archiveFirstPrompt()
            val recovered = desktop.send(listOf(phone.text))
            assertEquals(listOf(phone.text), agy.given(0))
            agy.says(0, 0, "Recovered")
            agy.ends(0, 1)
            assertEquals("Recovered", recovered.rest())
            phone.missed()
        }

    @Test
    fun `promoting queued input during a rate wait never cancels an already ended prompt`() =
        chat { desktop, agy ->
            val reply = desktop.send(listOf("Check status"))
            assertEquals(listOf("Check status"), agy.given(0))
            val phone = SignedPhone(tempDir, desktop.gemini)
            phone.hand("next")
            agy.givesUp(0, 0, "Resource exhausted", limited = true)
            assertTrue("limiting requests" in reply.notice())
            phone.hand("now")
            assertEquals(listOf(phone.text), agy.given(1))
            agy.says(1, 0, "Ready")
            agy.ends(1, 1)
            assertEquals("Ready", reply.rest())
            assertEquals(0, agy.cancellations())
            phone.entered()
        }

    @Test
    fun `a normal follow-up waits for the prompt boundary and a withdrawn one never goes in`() =
        chat { desktop, agy ->
            val reply = desktop.send(listOf("Read the report"))
            assertEquals(listOf("Read the report"), agy.given(0))
            val phone = SignedPhone(tempDir, desktop.gemini)
            phone.hand("next", "first")
            phone.withdraw("first")
            phone.hand("next")
            agy.says(0, 0, "Read")
            agy.ends(0, 1)
            assertEquals(listOf(phone.text), agy.given(1))
            agy.says(1, 0, "Corrected")
            agy.ends(1, 1)
            assertEquals("Read\n\nCorrected", reply.rest())
            phone.entered()
            assertEquals(0, agy.cancellations())
        }

    @Test
    fun `long fresh-session history travels via PreInvocation without paging and keeps tool records readable`() =
        chat { desktop, agy ->
            val opening = "Initial brief: " + "context-".repeat(15_000) + " [START_MARK]"
            val archive = "ARCHIVE_HEAD " + "data-".repeat(45_000) + " ARCHIVE_TAIL"
            val summary = "Findings: " + "detail-".repeat(15_000) + " [END_MARK]"
            val messages = longHistoryMessages(opening, archive, summary)
            val reply = desktop.sendMessages(messages, system = "Project instructions: follow all rules.")
            assertEquals(listOf("Take over and report the status."), agy.given(0))
            val steps = Json.parseToJsonElement(agy.hook(0)).jsonObject.getValue("injectSteps").jsonArray
                .map {
                    it.jsonObject.getValue("systemMessage").jsonObject
                        .getValue("systemMessage").jsonPrimitive.content
                }
            assertTrue(steps.first().startsWith("[Session instructions from Claude Desktop]"))
            assertTrue("Project instructions: follow all rules." in steps.first())
            val historySteps = steps.drop(1)
            assertTrue(historySteps.size >= 5, "expected multi-part history steps: ${historySteps.size}")
            for (step in historySteps) {
                assertTrue(step.startsWith("[Conversation history so far"), step.take(60))
                assertTrue(step.encodeToByteArray().size <= 41_000)
            }
            val historyText = historySteps.joinToString("") { it.substringAfter('\n') }
            assertTrue("System: Earlier environment" in historyText && "User: Earlier environment" !in historyText)
            assertTrue("[START_MARK]" in historyText && "[END_MARK]" in historyText)
            assertTrue("record 1" in historyText && "ARCHIVE_TAIL" !in historyText)
            val pages = Regex("record 1, pages 1-(\\d+)").find(historyText)!!.groupValues[1].toInt()
            assertTrue(pages in 2..9, "expected 32 KB paging for 225 KB record, got $pages pages")
            val record = (1..pages).joinToString("") { agy.readRecord(1, it) }
            assertEquals("[Tool result (toolu_hist1): $archive]", record)
            agy.says(0, 0, "Taking over now.")
            agy.ends(0, 1)
            assertEquals("Taking over now.", reply.rest())

            val followUp = buildJsonArray {
                messages.forEach(::add)
                addJsonObject { put("role", "assistant"); put("content", "Taking over now.") }
                addJsonObject { put("role", "user"); put("content", "Next step?") }
            }
            val next = desktop.sendMessages(followUp, system = "Project instructions: follow all rules.")
            assertEquals(listOf("Next step?"), agy.given(1))
            assertEquals("{}", agy.hook(1))
            assertEquals(record, (1..pages).joinToString("") { agy.readRecord(1, it) })
            agy.says(1, 0, "Step two.")
            agy.ends(1, 1)
            assertEquals("Step two.", next.rest())
        }

    @Test
    fun `a switched chat keeps megabyte spoken history across bounded hooks and answers the first prompt`() =
        chat { desktop, agy ->
            val reminder = "<system-reminder>Keep the literal example</system-reminder>"
            val history = buildJsonArray {
                repeat(48) { index ->
                    addJsonObject {
                        put("role", if (index % 2 == 0) "user" else "assistant")
                        put("content", "ANCHOR_$index $reminder " + "prose detail ".repeat(2_000))
                    }
                }
                addJsonObject { put("role", "user"); put("content", "Take over.") }
            }
            val reply = desktop.sendMessages(history)
            assertEquals(listOf("Take over."), agy.given(0))
            val parts = agy.hook(0).lines()
            assertTrue(parts.size > 1)
            val injected = parts.joinToString("") { part ->
                assertTrue(part.encodeToByteArray().size < 1_048_576)
                Json.parseToJsonElement(part).jsonObject.getValue("injectSteps").jsonArray.joinToString("") {
                    it.jsonObject.getValue("systemMessage").jsonObject.getValue("systemMessage")
                        .jsonPrimitive.content.substringAfter('\n')
                }
            }
            repeat(48) { assertTrue("ANCHOR_$it $reminder" in injected) }
            agy.says(0, 0, "Ready.")
            agy.ends(0, 1)
            assertEquals("Ready.", reply.rest())
        }

    private fun longHistoryMessages(opening: String, archive: String, summary: String): JsonArray = buildJsonArray {
        addJsonObject {
            put("role", "system")
            put("content", "Earlier environment")
        }
        addJsonObject { put("role", "user"); put("content", opening) }
        addJsonObject {
            put("role", "assistant")
            putJsonArray("content") {
                addJsonObject { put("type", "text"); put("text", "Reading repository.") }
                addJsonObject {
                    put("type", "tool_use")
                    put("id", "toolu_hist1")
                    put("name", "Read")
                    putJsonObject("input") { put("path", "/repo/plan.md") }
                }
            }
        }
        addJsonObject {
            put("role", "user")
            putJsonArray("content") {
                addJsonObject {
                    put("type", "tool_result")
                    put("tool_use_id", "toolu_hist1")
                    put("content", archive)
                }
            }
        }
        addJsonObject { put("role", "assistant"); put("content", summary) }
        addJsonObject { put("role", "user"); put("content", "Take over and report the status.") }
    }
}

internal class DesktopGeminiPauseTest : GeminiTransportFixture() {
    @Test
    fun `a second signed correction can retry the same id after the first leaves the pending slot`() =
        chat { desktop, agy ->
            PausePhone(tempDir, desktop.gemini).exercise {
                val reply = desktop.send(listOf("Original"))
                assertEquals(listOf("Original"), agy.given(0))
                val originalTurn = turn()
                send("next")
                receipt("handed")
                val secondId = "second-correction"
                val secondText = "  Follow up on the correction  "
                val second = payload("next", originalTurn, secondId, secondText)
                // Backpressure can leave this request with the sender. Retry the exact signed bytes.
                submit(second).bodyAsText()
                post(payload("now", originalTurn))
                assertEquals(listOf(text), agy.given(1))
                assertEquals("handed", post(second).getValue("delivery").jsonPrimitive.content)
                agy.says(1, 0, "First received")
                agy.ends(1, 1)
                assertEquals(listOf(secondText), agy.given(2))
                receipt("entered")
                agy.says(2, 0, "Second received")
                agy.ends(2, 1)
                val answer = reply.rest()
                assertTrue("First received" in answer && "Second received" in answer, answer)
                receipt("entered", secondId)
                agy.assertSingleOwner()
            }
        }

    @Test
    fun `force selects the second correction and withdrawal still targets only the first`() =
        chat { desktop, agy ->
            PausePhone(tempDir, desktop.gemini).exercise {
                val reply = desktop.send(listOf("Original"))
                assertEquals(listOf("Original"), agy.given(0))
                val original = turn()
                send("next")
                val urgent = "second-correction"
                val words = "Use this instead"
                post(payload("next", original, urgent, words))
                receipt("handed", urgent)
                val promote = payload("now", original, urgent, words)
                post(promote)
                assertEquals(listOf(words), agy.given(1))
                post(promote)
                post(payload("withdraw", original))
                receipt("missed")
                agy.says(1, 0, "Just the second")
                agy.ends(1, 1)
                assertEquals("Just the second", reply.rest())
                receipt("entered", urgent)
                agy.assertSingleOwner(2)
            }
        }

    @Test
    fun `a delayed first force keeps its words but cannot cancel a later prompt`() = chat { desktop, agy ->
        PausePhone(tempDir, desktop.gemini).exercise {
            val first = desktop.send(listOf("First"))
            assertEquals(listOf("First"), agy.given(0))
            val delayed = payload("now", turn())
            agy.says(0, 0, "Ready")
            agy.ends(0, 1)
            assertEquals("Ready", first.rest())

            val second = desktop.send(listOf("First", "Ready", "Second"))
            assertEquals(listOf("Second"), agy.given(1))
            repeat(2) {
                val result = post(delayed)
                assertEquals("next", result["effect"]?.jsonPrimitive?.content)
                receipt("handed")
            }
            agy.says(1, 0, "Second reply")
            agy.ends(1, 1)
            assertEquals(listOf(text), agy.given(2))
            agy.says(2, 0, "Updated")
            agy.ends(2, 1)
            val answer = second.rest()
            assertTrue("Second reply" in answer && "Updated" in answer, answer)
            assertEquals(0, agy.cancellations())
            receipt("entered")
        }
    }

    private val names = listOf("read_elm", "read_ash")
    private val tools = buildJsonArray {
        names.forEach { name ->
            addJsonObject {
                put("name", name)
                put("description", "Read one marker")
                putJsonObject("input_schema") { put("type", "object") }
            }
        }
    }

    @Test
    fun `a failed receipt write on close cannot strand the other unread correction`() =
        chat { desktop, agy ->
            PausePhone(tempDir, desktop.gemini).exercise {
                val reply = desktop.send(listOf("Original"))
                assertEquals(listOf("Original"), agy.given(0))
                val owner = desktop.gemini().filterIsInstance<ActiveDesktopInput>().single()
                    .matches("desktop-chat").single()
                val failed = this@DesktopGeminiPauseTest.tempDir.resolve("first-receipt")
                owner.offer("write-failure", "First", false, turn()) { result ->
                    Files.writeString(failed, result.name)
                    throw IOException("First receipt write failed")
                }
                agy.cancelReply("EOF")
                send("now")
                reply.rest()
                assertEquals("MISSED", Files.readString(failed))
                receipt("missed")
                assertEquals(1, agy.cancellations())
            }
        }

    @Test
    fun `replaying a second legacy force after a tool pause cannot interrupt the first correction`() =
        chat { desktop, agy ->
            PausePhone(tempDir, desktop.gemini).exercise {
                val original = desktop.send(listOf("Read both markers"), tools = tools)
                assertEquals(listOf("Read both markers"), agy.given(0))
                val read = agy.readMarker(names.first(), 1)
                assertEquals("", original.rest())
                val call = original.calls.single()
                send("now")
                val second = payload("now", id = "later", text = "After that")
                assertEquals("next", post(second)["effect"]?.jsonPrimitive?.content)
                val reply = desktop.sendMessages(results(original.calls, call), tools = tools)
                assertEquals(listOf(text), agy.given(1))
                assertEquals("done", read.await())
                assertEquals("next", post(second)["effect"]?.jsonPrimitive?.content)
                agy.says(1, 0, "First")
                agy.ends(1, 1)
                assertEquals(listOf("After that"), agy.given(2))
                agy.says(2, 0, "Second")
                agy.ends(2, 1)
                val answer = reply.rest()
                assertTrue("First" in answer && "Second" in answer, answer)
                receipt("entered")
                receipt("entered", "later")
                agy.assertSingleOwner()
            }
        }

    @Test
    fun `a queued correction survives parallel tool pauses and repeated force reaches only the original Gemini turn`() =
        chat { desktop, agy ->
            PausePhone(tempDir, desktop.gemini).exercise {
                val first = desktop.send(listOf("Read both markers"), tools = tools)
                assertEquals(listOf("Read both markers"), agy.given(0))
                send("next")
                receipt("handed")
                val reads = names.mapIndexed { index, name -> name to agy.readMarker(name, index + 1) }.toMap()
                assertEquals("", first.rest())
                assertTrue(first.calls.isNotEmpty())
                receipt("handed")
                val one = first.calls.first()
                val partial = desktop.sendMessages(results(first.calls, one), tools = tools)
                val notice = partial.rest()
                val calls = first.calls + partial.calls
                // The same two requests can straddle the provider's 40 ms batching window.
                assertEquals(names.sorted(), calls.map { it.getValue("name").jsonPrimitive.content }.sorted())
                assertEquals(names.size, calls.map { it.getValue("id") }.distinct().size)
                if (partial.calls.isEmpty()) assertTrue("Still waiting" in notice, notice)
                assertEquals("done", reads.getValue(one.getValue("name").jsonPrimitive.content).await())
                receipt("handed")
                promoteDuringPoll()
                val resumed = results(calls, calls.last())
                val last = desktop.sendMessages(resumed, tools = tools)
                assertEquals(listOf(text), agy.given(1))
                reads.values.forEach { assertEquals("done", it.await()) }
                agy.says(1, 0, "Corrected")
                agy.ends(1, 1)
                assertEquals("Corrected", last.rest())
                assertTrue(last.calls.isEmpty())
                receipt("entered")
                val transcript = buildJsonArray {
                    resumed.forEach { add(it) }
                    addJsonObject { put("role", "assistant"); put("content", "Corrected") }
                    addJsonObject { put("role", "user"); put("content", "Continue") }
                }
                val successor = desktop.sendMessages(transcript, tools = tools)
                assertEquals(listOf("Continue"), agy.given(2))
                val replay = send("now")
                assertEquals("entered", replay.getValue("delivery").jsonPrimitive.content)
                agy.says(2, 0, "Done")
                agy.ends(2, 1)
                assertEquals("Done", successor.rest())
                receipt("entered")
                agy.assertSingleOwner()
            }
        }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `Send now enters Gemini before the blocked Desktop read returns and its answer returns once`(
        exhausted: Boolean,
    ) = chat { desktop, agy ->
        PausePhone(tempDir, desktop.gemini).exercise {
            val original = desktop.send(listOf("Read both markers"), tools = tools)
            assertEquals(listOf("Read both markers"), agy.given(0))
            val read = agy.readMarker(names.first(), 1)
            assertEquals("", original.rest())
            val call = original.calls.single()
            val target = turn()
            post(payload("next", target))
            receipt("handed")
            val force = payload("now", target)
            post(force)
            if (exhausted) post(force)
            // No Desktop tool_result exists yet. Waiting for it here was the live deadlock.
            assertEquals(listOf(text), agy.given(1))
            agy.says(1, 0, if (exhausted) SPENT else "Corrected")
            agy.beforeConfirmation(1, 1)
            receipt(if (exhausted) "handed" else "entered")
            agy.ends(1, 2)
            val reply = desktop.sendMessages(results(original.calls, call), tools = tools)
            assertEquals(if (exhausted) "" else "Corrected", reply.rest())
            if (exhausted) assertTrue("38m25s" in reply.failure, reply.failure)
            assertTrue(reply.calls.isEmpty())
            assertEquals("done", read.await())
            receipt(if (exhausted) "unknown" else "entered")
            agy.assertSingleOwner(2)
        }
    }

    @Test
    fun `another correction after an answer can enter before the same Desktop read returns`() {
        val ended = java.util.concurrent.CountDownLatch(1)
        chat(tempDir, log = LogSink { if ("paused correction completed" in it) ended.countDown() }) { desktop, agy ->
            PausePhone(tempDir, desktop.gemini).exercise {
                val original = desktop.send(listOf("Read both markers"), tools = tools)
                agy.given(0)
                val read = agy.readMarker(names.first(), 1)
                original.rest()
                post(payload("now", turn()))
                assertEquals(listOf(text), agy.given(1))
                agy.says(1, 0, "First")
                agy.beforeConfirmation(1, 1)
                agy.ends(1, 2)
                assertTrue(ended.await(20, TimeUnit.SECONDS))
                receipt("entered")
                post(payload("now", turn(), "second", "Second question"))
                assertEquals(listOf("Second question"), agy.given(2))
                agy.says(2, 0, "Second")
                agy.ends(2, 1)
                val reply = desktop.sendMessages(results(original.calls, original.calls.single()), tools = tools)
                assertEquals("First\n\nSecond", reply.rest())
                assertEquals("done", read.await())
                receipt("entered", "second")
                agy.assertSingleOwner()
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a tool requested during the pause is superseded or reuses the real result exactly once`(
        supersede: Boolean,
    ) {
        val held = java.util.concurrent.CountDownLatch(1)
        chat(tempDir, log = LogSink { if ("paused correction awaiting tool" in it) held.countDown() }) { desktop, agy ->
            PausePhone(tempDir, desktop.gemini).exercise {
                val original = desktop.send(listOf("Read both markers"), tools = tools)
                agy.given(0)
                val read = agy.readMarker(names.first(), 1)
                original.rest()
                post(payload("now", turn()))
                assertEquals(listOf(text), agy.given(1))
                val heldRead = agy.readMarker(if (supersede) names.last() else names.first(), 2)
                assertTrue(held.await(20, TimeUnit.SECONDS))
                if (supersede) {
                    post(payload("now", turn(), "replacement", "No more reads"))
                    assertEquals(listOf("No more reads"), agy.given(2))
                    assertEquals("superseded by the user", heldRead.await())
                }
                val reply = desktop.sendMessages(results(original.calls, original.calls.single()), tools = tools)
                assertEquals("done", read.await())
                if (!supersede) assertEquals("done", heldRead.await())
                val index = if (supersede) 2 else 1
                agy.says(index, 0, "Done once")
                agy.ends(index, 1)
                assertEquals("Done once", reply.rest())
                assertTrue(reply.calls.isEmpty())
                receipt("entered")
                if (supersede) receipt("entered", "replacement")
                assertEquals(index, agy.cancellations())
            }
        }
    }

    @Test
    fun `words beside a detached result follow the correction once`() = chat { desktop, agy ->
        PausePhone(tempDir, desktop.gemini).exercise {
            val original = desktop.send(listOf("Read both markers"), tools = tools)
            agy.given(0)
            val read = agy.readMarker(names.first(), 1)
            original.rest()
            post(payload("now", turn()))
            assertEquals(listOf(text), agy.given(1))
            agy.says(1, 0, "Corrected")
            agy.ends(1, 1)
            val result = results(original.calls, original.calls.single(), "  New words  ")
            val reply = desktop.sendMessages(result, tools = tools)
            assertEquals("done", read.await())
            assertEquals(listOf("  New words  "), agy.given(2))
            agy.says(2, 0, "Acknowledged")
            agy.ends(2, 1)
            assertEquals("Corrected\n\nAcknowledged", reply.rest())
            receipt("entered")
            agy.assertSingleOwner()
        }
    }

    @Test
    fun `after a quota notice another deliberate force can enter before Desktop returns`() {
        val failed = java.util.concurrent.CountDownLatch(1)
        chat(tempDir, log = LogSink { if ("paused correction failed" in it) failed.countDown() }) { desktop, agy ->
            PausePhone(tempDir, desktop.gemini).exercise {
                val original = desktop.send(listOf("Read both markers"), tools = tools)
                agy.given(0)
                val read = agy.readMarker(names.first(), 1)
                original.rest()
                post(payload("now", turn()))
                assertEquals(listOf(text), agy.given(1))
                agy.says(1, 0, SPENT)
                agy.ends(1, 1)
                assertTrue(failed.await(20, TimeUnit.SECONDS))
                receipt("unknown")
                post(payload("now", turn(), "new-request", "Try once more"))
                assertEquals(listOf("Try once more"), agy.given(2))
                agy.says(2, 0, "Ready")
                agy.ends(2, 1)
                val reply = desktop.sendMessages(results(original.calls, original.calls.single()), tools = tools)
                assertEquals("Ready", reply.rest())
                assertEquals("done", read.await())
                receipt("entered", "new-request")
                agy.assertSingleOwner()
            }
        }
    }

    @Test
    fun `a long paused reply reaches Desktop intact across the memory threshold`() {
        val ended = java.util.concurrent.CountDownLatch(1)
        chat(tempDir, log = LogSink { if ("paused correction completed" in it) ended.countDown() }) { desktop, agy ->
            PausePhone(tempDir, desktop.gemini).exercise {
                val original = desktop.send(listOf("Read both markers"), tools = tools)
                agy.given(0)
                val read = agy.readMarker(names.first(), 1)
                original.rest()
                post(payload("now", turn()))
                assertEquals(listOf(text), agy.given(1))
                val words = "elm 🍃 maple ".repeat(1000)
                repeat(12) { agy.says(1, it, "$it $words") }
                agy.ends(1, 12)
                assertTrue(ended.await(20, TimeUnit.SECONDS))
                val reply = desktop.sendMessages(results(original.calls, original.calls.single()), tools = tools)
                assertEquals((0 until 12).joinToString("") { "$it $words" }, reply.rest())
                assertEquals("done", read.await())
                receipt("entered")
                agy.assertSingleOwner(2)
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["completed", "partial", "successor", "stale"])
    fun `a restarted gateway returns the completed correction on the matching callback without another prompt`(
        phase: String,
    ) {
        val ended = java.util.concurrent.CountDownLatch(1)
        lateinit var callback: JsonArray
        chat(tempDir, log = LogSink { if ("paused correction completed" in it) ended.countDown() }) { desktop, agy ->
            PausePhone(tempDir, desktop.gemini).exercise {
                val original = desktop.send(listOf("Read both markers"), tools = tools)
                agy.given(0)
                val batch = if (phase == "partial") names else names.take(1)
                val reads = batch.mapIndexed { index, name -> agy.readMarker(name, index + 1) }
                original.rest()
                val calls = original.calls.toMutableList()
                if (phase == "partial") {
                    val partial = desktop.sendMessages(results(calls, calls.first()), tools = tools)
                    partial.rest()
                    calls.addAll(partial.calls)
                }
                assertEquals(batch.size, calls.size)
                callback = results(calls, calls.last(), repeatBatch = true)
                post(payload("now", turn()))
                assertEquals(listOf(text), agy.given(1))
                agy.says(1, 0, "Saved answer")
                agy.ends(1, 1)
                assertTrue(ended.await(20, TimeUnit.SECONDS))
                receipt("entered")
                assertTrue(reads.any { it.isActive })
                if (phase == "successor") {
                    post(payload("now", turn(), "second", "another correction"))
                    assertEquals(listOf("another correction"), agy.given(2))
                }
            }
        }
        chat { desktop, agy ->
            // AntigravityJoin reads the model roster through session/new before serving.
            // Separate that opening so any new session/new or session/resume fails this test.
            val directory = agy.program.parent
            Files.move(directory.resolve("opening"), directory.resolve("roster-opening"))
            // A wrong second prompt must fail immediately, even while HTTP keepalives continue.
            agy.says(0, 0, "Unexpected duplicate prompt")
            if (phase == "stale") {
                val calls = callback[1].jsonObject.getValue("content").jsonArray
                val id = calls.single().jsonObject.getValue("id").jsonPrimitive.content
                val earlier = Json.parseToJsonElement(callback.toString().replace(id, "toolu_prior")).jsonArray
                val wrong = desktop.sendMessages(earlier, tools = tools)
                val shown = wrong.until(1)
                assertTrue(shown.isBlank(), shown)
                assertTrue(wrong.failure.isNotBlank())
                assertTrue(Files.notExists(agy.program.parent.resolve("opening")))
            }
            val reply = desktop.sendMessages(callback, tools = tools)
            assertEquals("Saved answer", reply.until("Saved answer".length))
            assertEquals("Saved answer", reply.rest())
            assertTrue(reply.calls.isEmpty())
            assertEquals(listOf("message_stop"), reply.terminals)
            assertTrue(Files.notExists(agy.program.parent.resolve("prompt.0")))
            assertTrue(Files.notExists(agy.program.parent.resolve("opening")))
        }
    }

    private fun results(
        calls: List<JsonObject>,
        answered: JsonObject,
        words: String? = null,
        repeatBatch: Boolean = false,
    ) = buildJsonArray {
        addJsonObject { put("role", "user"); put("content", "Read both markers") }
        addJsonObject { put("role", "assistant"); put("content", JsonArray(calls)) }
        addJsonObject {
            put("role", "user")
            putJsonArray("content") {
                for (call in if (repeatBatch) calls else listOf(answered)) {
                    addJsonObject {
                        put("type", "tool_result")
                        put("tool_use_id", call.getValue("id"))
                        put("content", "done")
                    }
                }
                if (words != null) {
                    addJsonObject { put("type", "text"); put("text", words) }
                }
            }
        }
    }
}

/** The control plane shares the serving provider with the real Messages socket. */
private class PausePhone(private val root: Path, private val providers: ServingProviders) : DesktopSteerHttpFixture() {
    private val session = "desktop-chat"
    private val target = "local_${UUID.randomUUID()}"
    private val id = "pause-correction"
    private val keys = KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
    val text = "  Send the corrected version  "
    private lateinit var http: HttpClient
    private lateinit var rig: SteerRig

    fun exercise(scenario: suspend PausePhone.() -> Unit) = testApplication {
        val xdg = root.resolve("xdg")
        val folder = Files.createDirectories(xdg.resolve("Claude-3p/local-agent-mode-sessions/test/account"))
        val file = folder.resolve("$target.json")
        Files.writeString(file, """{"sessionId":"$target","cliSessionId":"$session","hostLoopMode":true}""")
        rig = steerRig(
            root.resolve("control"),
            keys,
            xdg,
            projectOrigin = ProjectOrigin { _, chat, cli ->
                ProcessHandle.current().takeIf { chat == file && cli == session }
            },
            desktopOnly = providers,
        )
        routing { rig.routes.register(this) }
        http = client
        scenario(this@PausePhone)
    }

    private fun sign(vararg fields: String): String {
        val signer = Signature.getInstance("Ed25519")
        signer.initSign(keys.private)
        signer.update(Json.encodeToString(fields.toList()).encodeToByteArray())
        return Base64.getEncoder().encodeToString(signer.sign())
    }

    suspend fun turn(): String {
        val result = http.post("/api/desktop/project-control") {
            header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
            contentType(ContentType.Application.Json)
            setBody("""{"action":"status","chat":{"space":"","target":"$target","session":"$session"}}""")
        }
        assertEquals(HttpStatusCode.OK, result.status)
        val status = Json.parseToJsonElement(result.bodyAsText()).jsonObject
        assertTrue("gatewayTurn" in status, status.toString())
        return status.getValue("gatewayTurn").jsonPrimitive.content
    }

    fun payload(
        priority: String,
        turn: String? = null,
        id: String = this.id,
        text: String = this.text,
    ) = buildJsonObject {
        put("id", id)
        put("target", target)
        put("session", session)
        put("text", text)
        put("priority", priority)
        put("signature", sign("splice-cowork/v1", target, id, text))
        if (turn == null) {
            put("gatewaySignature", sign("splice-cowork/v2", target, session, id, text, priority))
        } else {
            put("gatewayTurn", turn)
            put("gatewaySignature", sign("splice-cowork/v3", target, session, id, text, priority, turn))
        }
    }

    suspend fun send(priority: String): JsonObject = post(payload(priority))

    suspend fun submit(payload: JsonObject) = http.post("/api/desktop/steer") {
        header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
        contentType(ContentType.Application.Json)
        setBody(payload.toString())
    }

    suspend fun post(payload: JsonObject): JsonObject {
        val response = submit(payload)
        assertEquals(HttpStatusCode.OK, response.status)
        return Json.parseToJsonElement(response.bodyAsText()).jsonObject
    }

    suspend fun receipt(expected: String, id: String = this.id) {
        val result = http.get("/api/desktop/steer/$id") {
            header(HttpHeaders.Authorization, "Bearer ${rig.mgmtToken}")
        }
        assertEquals(HttpStatusCode.OK, result.status)
        val body = Json.parseToJsonElement(result.bodyAsText()).jsonObject
        assertEquals(id, body.getValue("id").jsonPrimitive.content)
        assertEquals(target, body.getValue("target").jsonPrimitive.content)
        assertEquals("true", body["gateway"].toString())
        assertEquals(expected, body.getValue("delivery").jsonPrimitive.content)
    }

    suspend fun promoteDuringPoll() = coroutineScope {
        val native = async {
            http.get("/hooks/steer/next?controls=1&session=$session&turn=busy&timeout_ms=5000") {
                header(HttpHeaders.Authorization, "Bearer ${rig.turnToken}")
            }
        }
        rig.steer.awaitWaiting(session, native)
        try {
            val first = send("now")
            assertEquals("now", first["effect"]?.jsonPrimitive?.content)
            val retry = send("now")
            assertEquals("true", retry["gateway"].toString())
            // The sole reader may already have claimed it between the two requests.
            assertTrue(retry["effect"]?.jsonPrimitive?.content in setOf("now", "claimed"))
            assertEquals("handed", retry.getValue("delivery").jsonPrimitive.content)
            receipt("handed")
        } finally {
            rig.steer.markIdle(session, "busy")
        }
        assertEquals(HttpStatusCode.NoContent, native.await().status)
    }
}

internal abstract class GeminiTransportFixture(private var launch: Int = 0) {
    @TempDir
    lateinit var tempDir: Path

    protected fun counts(fresh: Int, output: Int, read: Int, total: Int): JsonObject = buildJsonObject {
        put("inputTokens", fresh)
        put("outputTokens", output)
        put("cachedReadTokens", read)
        put("cachedWriteTokens", 0)
        put("totalTokens", total)
    }

    protected fun callback(call: JsonObject): JsonArray = buildJsonArray {
        addJsonObject {
            put("role", "user")
            put("content", "Read the marker")
        }
        addJsonObject {
            put("role", "assistant")
            putJsonArray("content") {
                addJsonObject {
                    put("type", "text")
                    put("text", "Reading.")
                }
                add(call)
            }
        }
        addJsonObject {
            put("role", "user")
            putJsonArray("content") {
                addJsonObject {
                    put("type", "tool_result")
                    put("tool_use_id", call.getValue("id"))
                    put("content", "BIRCH")
                }
                addJsonObject {
                    put("type", "text")
                    put("text", "Prefix with UPDATED")
                }
            }
        }
    }

    protected fun Agy.catalog(): Map<String, JsonElement> {
        val spec = opening().getValue("params").jsonObject.getValue("mcpServers").jsonArray.single().jsonObject
        val auth = spec.getValue("headers").jsonArray.single().jsonObject.getValue("value").jsonPrimitive.content
        val http = URI(spec.getValue("url").jsonPrimitive.content).toURL().openConnection() as HttpURLConnection
        http.doOutput = true
        http.setRequestProperty("Authorization", auth)
        http.setRequestProperty("Content-Type", "application/json")
        http.outputStream.use { it.write("""{"jsonrpc":"2.0","id":1,"method":"tools/list"}""".encodeToByteArray()) }
        val result = Json.parseToJsonElement(http.inputStream.bufferedReader().use { it.readText() })
        val entries = result.jsonObject.getValue("result").jsonObject.getValue("tools").jsonArray
        return entries.associateBy { it.jsonObject.getValue("name").jsonPrimitive.content }
    }

    protected fun chat(talk: (Desktop, Agy) -> Unit) = chat(tempDir, talk = talk)

    protected fun chat(
        dir: Path,
        waits: List<Duration> = doorLimitWaits,
        modes: DirectModes? = null,
        serving: ServingProviders = ServingProviders { emptyList() },
        images: Boolean = false,
        log: LogSink = LogSink {},
        talk: (Desktop, Agy) -> Unit,
    ) = UserHome.within(dir.resolve("home")) {
        runBlocking {
            val state = StatePaths(baseOverride = dir.resolve("state"))
            val key = DesktopKey(state.desktopKeyFile, log)
            val records = DesktopRecords(state.desktopFile, log).also { kept -> kept.update { it.copy(on = true) } }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val agy = Agy(Files.createDirectories(dir.resolve("agent-${launch++}")), scope, images)
            val command = listOf(agy.program.toString(), "acp")
            val gemini = AntigravityJoin(
                ConfigService(state),
                log,
                command = command,
                modes = modes,
                limitWaits = waits,
            )
            val published = PublishedCatalog(CatalogFile(state.modelCatalogFile, log), Dispatchers.IO)
            val aliases = SelectorAliases(serving().map { it.key })
            val providers = DesktopProviders(serving, gemini, aliases, published)
            val door = DesktopDoor(listOf(DesktopCaller(key, records, log)), providers, sessionSpeeds = SessionSpeeds())
            val server = embeddedServer(Netty, host = "127.0.0.1", port = 0) {
                routing { post("/door/v1/messages") { door.messages(call) } }
            }
            try {
                assertTrue(gemini.join(scope), "Gemini did not join")
                providers.publish()
                server.start(wait = false)
                talk(Desktop(server.engine.resolvedConnectors().single().port, key.get(), gemini), agy)
            } finally {
                server.stop(0, 0)
                gemini.close()
                scope.cancel()
            }
        }
    }

    /** Desktop's end of the wire. */
    protected class Desktop(private val port: Int, private val key: String, val gemini: AntigravityJoin) {
        /** Sends the chat so far: what the person said and what was answered, in turn. */
        fun send(
            said: List<String>,
            system: String? = null,
            blocks: List<String>? = null,
            stream: Boolean = true,
            tools: JsonArray? = null,
        ): Reply {
            val messages = buildJsonArray {
                said.forEachIndexed { at, text ->
                    addJsonObject {
                        put("role", if (at % 2 == 0) "user" else "assistant")
                        put("content", text)
                    }
                }
            }
            return sendMessages(messages, system, blocks, stream, tools)
        }

        fun sendMessages(
            messages: JsonArray,
            system: String? = null,
            blocks: List<String>? = null,
            stream: Boolean = true,
            tools: JsonArray? = null,
            model: String = MODEL,
        ): Reply {
            val body = buildJsonObject {
                if (system != null) put("system", system)
                if (blocks != null) {
                    putJsonArray("system") {
                        blocks.forEach { text ->
                            addJsonObject {
                                put("type", "text")
                                put("text", text)
                            }
                        }
                    }
                }
                if (tools != null) put("tools", tools)
                put("model", model)
                put("max_tokens", 1024)
                put("stream", stream)
                put("messages", messages)
            }
            val http = URI("http://127.0.0.1:$port/door/v1/messages").toURL().openConnection() as HttpURLConnection
            http.requestMethod = "POST"
            http.doOutput = true
            http.readTimeout = WAIT_MS
            http.setRequestProperty("Authorization", "Bearer $key")
            http.setRequestProperty("Content-Type", "application/json")
            http.setRequestProperty(SESSION_HEADER, "desktop-chat")
            http.setRequestProperty("User-Agent", "claude-cli/2.1.326 (external, sdk-cli)")
            val bytes = body.toString().encodeToByteArray()
            // Without a length it would send nothing until the reply is read.
            http.setFixedLengthStreamingMode(bytes.size)
            http.outputStream.use { it.write(bytes) }
            return Reply(http)
        }
    }

    /** The text of one reply, as its events come in. */
    protected class Reply(private val http: HttpURLConnection) {
        val arguments = StringBuilder()
        private val shown = StringBuilder()
        private var usage: JsonObject? = null
        val calls = mutableListOf<JsonObject>()
        val call: JsonObject? get() = calls.lastOrNull()

        fun assertUsage(fresh: Int, read: Int, output: Int) {
            val counts = requireNotNull(usage)
            assertEquals(fresh.toString(), counts["input_tokens"].toString())
            assertEquals(read.toString(), counts["cache_read_input_tokens"].toString())
            assertEquals(output.toString(), counts["output_tokens"].toString())
        }

        /** What Desktop was told went wrong; empty when nothing did. */
        var failure: String = ""
            private set

        /** The kind of failure Desktop was told of. Claude Code sends an overloaded turn again by itself. */
        var kind: String = ""
            private set

        /** The status the reply came with. */
        val status: Int get() = http.responseCode
        private val lines by lazy {
            val refused = http.responseCode >= HttpURLConnection.HTTP_BAD_REQUEST
            val body = if (refused) http.errorStream else http.inputStream
            body.bufferedReader().lineSequence().iterator()
        }

        /** Reads on until [length] characters of the reply are here, or it is over. */
        fun until(length: Int): String {
            while (shown.length < length && lines.hasNext()) {
                val event = lines.next().removePrefix("data: ").takeIf { it.startsWith("{") } ?: continue
                val told = Json.parseToJsonElement(event).jsonObject
                val type = told["type"]?.jsonPrimitive?.content
                recordTerminal(type)
                (told["error"] as? JsonObject)?.let {
                    failure = it.getValue("message").jsonPrimitive.content
                    kind = it.getValue("type").jsonPrimitive.content
                }
                val block = told["content_block"] as? JsonObject
                if (block?.get("type")?.jsonPrimitive?.content == "tool_use") calls.add(block)
                if (told["type"]?.jsonPrimitive?.content == "message_delta") usage = told["usage"] as? JsonObject
                recordDelta(told)
            }
            return shown.toString()
        }

        private fun recordDelta(told: JsonObject) {
            val delta = told["delta"] as? JsonObject
            delta?.get("partial_json")?.let { arguments.append(it.jsonPrimitive.content) }
            delta?.get("text")?.let { shown.append(it.jsonPrimitive.content) }
        }

        fun notice(): String {
            var notice = ""
            var signed = false
            while (lines.hasNext()) {
                val event = lines.next().removePrefix("data: ").takeIf { it.startsWith("{") } ?: continue
                val frame = Json.parseToJsonElement(event).jsonObject
                val delta = frame["delta"] as? JsonObject
                assertTrue(delta?.get("text") == null, "Unexpected answer before the progress notice")
                delta?.get("thinking")?.let { notice = it.jsonPrimitive.content }
                if (delta?.get("signature")?.jsonPrimitive?.content == SpliceNotice.SIGNATURE) signed = true
                if (signed && frame["type"]?.jsonPrimitive?.content == "content_block_stop") return notice
            }
            return ""
        }

        val terminals = mutableListOf<String>()

        private fun recordTerminal(type: String?) {
            if (type == "error" || type == "message_stop") terminals.add(type)
        }

        fun rest(): String = until(Int.MAX_VALUE)
    }

    /** `agy`'s end: a process that keeps each prompt as it read it, and writes what the test tells it to, when it does. */
    protected class Agy(private val dir: Path, private val scope: CoroutineScope, images: Boolean) {
        val program: Path = dir.resolve("agy")

        init {
            val capability = if (images) """"promptCapabilities":{"image":true},""" else ""
            Files.writeString(program, PROGRAM.replace("@DIR@", dir.toString()).replace("@IMAGE@", capability))
            assertTrue(program.toFile().setExecutable(true))
        }

        /** Give successive processes distinct file slots in a serial, multi-session exchange. */
        fun traceSessions() {
            Files.createFile(dir.resolve("serial"))
        }

        fun owners(): List<String> = Files.readAllLines(dir.resolve("owners"))

        fun holdConfirmation() {
            Files.createFile(dir.resolve("hold-ack"))
        }

        fun confirm() {
            Files.delete(dir.resolve("hold-ack"))
            assertEquals(0, ProcessBuilder("sh", dir.resolve("ack").toString()).start().waitFor())
        }

        fun skipHook() {
            Files.createFile(dir.resolve("skip-hook"))
        }

        fun invokeBefore(line: Int) {
            Files.createFile(dir.resolve("invoke.$line"))
        }

        fun cancelReply(result: String, chunk: String? = null) {
            if (chunk != null) Files.writeString(dir.resolve("cancel-chunk"), JsonPrimitive(chunk).toString())
            Files.writeString(dir.resolve("cancel-reply"), result)
        }

        fun cancellations(): Int {
            val file = dir.resolve("cancelled")
            return if (Files.exists(file)) Files.readAllLines(file).size else 0
        }

        fun opening(): JsonObject = Json.parseToJsonElement(Files.readString(dir.resolve("opening"))).jsonObject

        fun readMarker(name: String, id: Int) = scope.async { callTool(name, "{}", id) }

        fun beforeConfirmation(turn: Int = 0, line: Int = 0) {
            // A method refusal proves the ACP reader made progress with the force already pending.
            write(turn, line) {
                put("id", "before-ack")
                put("method", "test/barrier")
            }
            awaitFile("observed")
            assertEquals(turn + 1, Files.readAllLines(dir.resolve("owners")).size)
        }

        fun archiveFirstPrompt() {
            Files.move(dir.resolve("prompt.0"), dir.resolve("old-prompt"))
        }

        fun assertSingleOwner(count: Int = 3) {
            val owners = Files.readAllLines(dir.resolve("owners"))
            assertEquals(count, owners.size)
            assertEquals(1, owners.distinct().size)
            val prompts = (0 until count).map { prompt(it) }
            assertEquals(count, prompts.map { it.getValue("id") }.distinct().size)
            val cancel = Json.parseToJsonElement(Files.readAllLines(dir.resolve("cancelled")).single()).jsonObject
            val session = prompts.first().getValue("params").jsonObject.getValue("sessionId")
            assertEquals(session, cancel.getValue("params").jsonObject.getValue("sessionId"))
            assertTrue(!Files.exists(dir.resolve("overlap")))
            if (Files.exists(dir.resolve("cancel-reply"))) assertTrue(Files.exists(dir.resolve("drained")))
            assertEquals(1, prompts.map { it.getValue("params").jsonObject.getValue("sessionId") }.distinct().size)
            assertEquals(1, cancellations())
        }

        fun readPage(page: Int): String = callTool("splice_read_message", """{"page":$page}""", page)

        fun readRecord(record: Int, page: Int): String =
            callTool("splice_read_message", """{"record":$record,"page":$page}""", page)

        fun callTool(name: String, argumentsJson: String, id: Int = 1): String {
            val server = opening().getValue("params").jsonObject.getValue("mcpServers").jsonArray.single().jsonObject
            val auth = server.getValue("headers").jsonArray.single().jsonObject.getValue("value").jsonPrimitive.content
            val url = URI(server.getValue("url").jsonPrimitive.content).toURL()
            val http = url.openConnection() as HttpURLConnection
            http.requestMethod = "POST"
            http.doOutput = true
            http.readTimeout = WAIT_MS
            http.setRequestProperty("Authorization", auth)
            http.setRequestProperty("Content-Type", "application/json")
            val call = """{"name":"$name","arguments":$argumentsJson}"""
            val rpc = """{"jsonrpc":"2.0","id":$id,"method":"tools/call","params":$call}"""
            http.outputStream.use { it.write(rpc.encodeToByteArray()) }
            val body = http.inputStream.bufferedReader().use { it.readText() }
            val result = Json.parseToJsonElement(body).jsonObject.getValue("result").jsonObject
            return result.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content
        }

        private fun prompt(turn: Int) = Json.parseToJsonElement(Files.readString(awaitFile("prompt.$turn"))).jsonObject

        private fun awaitFile(name: String): Path {
            val file = dir.resolve(name)
            dir.fileSystem.newWatchService().use { made ->
                dir.register(made, ENTRY_CREATE)
                while (!Files.exists(file)) {
                    val key = made.poll(WAIT_MS.toLong(), TimeUnit.MILLISECONDS)
                    assertTrue(key != null, "agy did not produce $name")
                    key?.pollEvents()
                    key?.reset()
                }
            }
            return file
        }

        /** The texts of the prompt that began [turn]. */
        fun given(turn: Int): List<String> = blocks(turn)
            .filter { it.jsonObject.getValue("type").jsonPrimitive.content == "text" }
            .map { it.jsonObject.getValue("text").jsonPrimitive.content }

        fun blocks(turn: Int): JsonArray = prompt(turn).getValue("params").jsonObject.getValue("prompt").jsonArray

        /** The JSON payload returned by the session's PreInvocation hook on [turn]. */
        fun hook(turn: Int): String {
            prompt(turn)
            return Files.readString(dir.resolve("hook.$turn")).trim()
        }

        fun says(turn: Int, line: Int, text: String) = write(turn, line) {
            put("method", "session/update")
            putJsonObject("params") {
                put("sessionId", "chat")
                putJsonObject("update") {
                    put("sessionUpdate", "agent_message_chunk")
                    putJsonObject("content") {
                        put("type", "text")
                        put("text", text)
                    }
                }
            }
        }

        fun nativeWork() = write(0, 0) {
            put("method", "session/update")
            putJsonObject("params") {
                put("sessionId", "chat")
                putJsonObject("update") {
                    put("sessionUpdate", "tool_call")
                    put("toolCallId", "test-1")
                    put("status", "completed")
                    put("title", "Read file")
                }
            }
        }

        fun sample(line: Int, used: Int, counts: JsonObject) = write(0, line) {
            put("method", "session/update")
            putJsonObject("params") {
                put("sessionId", "chat")
                putJsonObject("update") {
                    put("sessionUpdate", "usage_update")
                    put("used", used)
                    putJsonObject("_meta") {
                        putJsonObject("antigravity") { put("turnUsage", counts) }
                    }
                }
            }
        }

        fun replayEnd(turn: Int) {
            val asked = prompt(turn).getValue("id")
            val frame = """{"jsonrpc":"2.0","id":$asked,"result":{"stopReason":"end_turn"}}"""
            Files.writeString(dir.resolve("late.$turn"), "$frame\n")
        }

        /** The child exits at this point without an ACP terminal response. */
        fun exitAt(turn: Int, line: Int) {
            Files.createFile(dir.resolve("line.$turn.$line"))
        }

        fun ends(turn: Int, line: Int, counts: JsonObject? = null) {
            val asked = prompt(turn).getValue("id")
            write(turn, line) {
                put("id", asked)
                putJsonObject("result") {
                    put("stopReason", "end_turn")
                    if (counts != null) put("usage", counts)
                }
            }
        }

        fun retrying() {
            prompt(0)
            val log = Path.of(Files.readString(dir.resolve("log-path")))
            val diagnostic = "I1228 09:37:43.360734     673 machine_generate.go:599] Run: attempt 1 failed " +
                "(transport error (ResourceExhausted, HTTP 429): private detail), retrying in 4s\n"
            Files.writeString(log, diagnostic)
        }

        fun exhausted() {
            prompt(0)
            val log = Path.of(Files.readString(dir.resolve("log-path")))
            Files.writeString(log, "agent executor error: transport error (ResourceExhausted, HTTP 429)\n")
        }

        /** `agy` fails the prompt after its own tries, and stays. */
        fun givesUp(turn: Int, line: Int, words: String, limited: Boolean = false) {
            val asked = prompt(turn).getValue("id")
            write(turn, line) {
                put("id", asked)
                putJsonObject("error") {
                    put("code", -32603)
                    put("message", words)
                    if (limited) putJsonObject("data") { put("status", "RESOURCE_EXHAUSTED") }
                }
            }
        }

        private fun write(turn: Int, line: Int, fill: JsonObjectBuilder.() -> Unit) {
            val whole = buildJsonObject {
                put("jsonrpc", "2.0")
                fill()
            }
            val part = Files.writeString(dir.resolve("part"), "$whole\n")
            Files.move(part, dir.resolve("line.$turn.$line"), ATOMIC_MOVE)
        }
    }

    private companion object {
        const val MODEL = "claude-antigravity--gem-4-neon"
        const val WAIT_MS = 20_000
        val PROGRAM = """
            #!/usr/bin/env bash
            set -euo pipefail
            turn=0
            if [[ -f "@DIR@/serial" && -f "@DIR@/owners" ]]; then turn=$(wc -l < "@DIR@/owners"); fi
            for arg in "${'$'}@"; do
              if [[ "${'$'}arg" == --log-file=* ]]; then
                log="${'$'}{arg#--log-file=}"
                : > "${'$'}log"
                printf '%s' "${'$'}log" > "@DIR@/log-path"
              fi
            done
            answer() { printf '{"jsonrpc":"2.0","id":%s,"result":%s}\n' "${'$'}(sed -n 's/.*"id":\([0-9]*\).*/\1/p' <<<"${'$'}line")" "${'$'}1"; }
            invoke_hook() {
                  if [[ -f ".agents/hooks.json" && ! -f "@DIR@/skip-hook" ]]; then
                    grep -o '"command":"[^"]*"' .agents/hooks.json | cut -d '"' -f4 |
                      while IFS= read -r cmd; do
                        if [[ -f "@DIR@/hold-ack" ]]; then
                          printf '%s\n' "${'$'}{cmd#* && }" > "@DIR@/ack"
                          cmd="${'$'}{cmd%% && *}"
                        fi
                        (cd / && printf '{}' | sh -c "${'$'}cmd")
                        printf '\n'
                      done > "@DIR@/hook.${'$'}turn"
                  fi
            }
            observe() {
              case "${'$'}1" in
                *'"method":"session/prompt"'*)
                  echo "${'$'}${'$'}" >> "@DIR@/owners"
                  if [[ "${'$'}2" == active ]]; then printf '%s\n' "${'$'}1" >> "@DIR@/overlap"; fi ;;
                *'"method":"session/cancel"'*) printf '%s\n' "${'$'}1" >> "@DIR@/cancelled" ;;
                *'"id":"before-ack"'*) : > "@DIR@/observed" ;;
              esac
            }
            while IFS= read -r line; do
              observe "${'$'}line" idle
              case "${'$'}line" in
                *'"method":"initialize"'*) answer '{"protocolVersion":1,"agentCapabilities":{@IMAGE@"_meta":{"antigravity":{"systemPrompt":{"append":true}}}}}' ;;
                *'"method":"session/new"'*|*'"method":"session/resume"'*)
                  printf '%s\n' "${'$'}line" > "@DIR@/opening"
                  answer '{"sessionId":"chat","configOptions":[{"id":"model","currentValue":"gemini-4-neon","options":[{"value":"gemini-4-neon","name":"Gemini 4 Neon"}]}]}'
                  echo '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"chat","update":{"sessionUpdate":"usage_update","used":0,"size":1048576}}}' ;;
                *'"method":"session/prompt"'*)
                  invoke_hook
                  printf '%s\n' "${'$'}line" > "@DIR@/reading" && mv "@DIR@/reading" "@DIR@/prompt.${'$'}turn"
                  for ((at = 0; ; at++)); do
                    until [[ -e "@DIR@/line.${'$'}turn.${'$'}at" ]]; do
                      # A timed read may consume part of a cancel frame. Finish that line before matching it.
                      if ! IFS= read -r -t 0.01 control; then
                        [[ -n "${'$'}control" ]] || continue
                        IFS= read -r rest
                        control+="${'$'}rest"
                      fi
                      observe "${'$'}control" active
                      if [[ ${'$'}control == *'"method":"session/cancel"'* ]]; then
                        if [[ -f "@DIR@/cancel-reply" ]]; then
                          chunk='"stale"'
                          if [[ -f "@DIR@/cancel-chunk" ]]; then chunk=$(cat "@DIR@/cancel-chunk"); fi
                          echo '{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"chat","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":'"${'$'}chunk"'}}}}'
                          # Hold the old terminal until the reader has processed the preceding update.
                          echo '{"jsonrpc":"2.0","id":"drain","method":"test/barrier","params":{}}'
                          while IFS= read -r control; do
                            observe "${'$'}control" active
                            if [[ ${'$'}control == *'"id":"drain"'* ]]; then
                              : > "@DIR@/drained"
                              break
                            fi
                          done
                          if [[ ${'$'}(cat "@DIR@/cancel-reply") == EOF ]]; then exit 0; fi
                          answer "${'$'}(cat "@DIR@/cancel-reply")"
                        else
                          answer '{"stopReason":"cancelled"}'
                        fi
                        break 2
                      fi
                    done
                    if [[ ${'$'}turn == 1 && ${'$'}at == 0 && -f "@DIR@/late.0" ]]; then cat "@DIR@/late.0"; fi
                    if [[ -f "@DIR@/invoke.${'$'}at" ]]; then invoke_hook; fi
                    [[ -s "@DIR@/line.${'$'}turn.${'$'}at" ]] || exit 0
                    cat "@DIR@/line.${'$'}turn.${'$'}at"
                    if grep -qE '"(stopReason|code)":' "@DIR@/line.${'$'}turn.${'$'}at"; then break; fi
                  done
                  turn=${'$'}((turn + 1)) ;;
                *'"id":'*) answer '{}' ;;
              esac
            done
        """.trimIndent() + "\n"
    }
}

internal class DesktopGeminiForeignTest : GeminiTransportFixture() {
    @Test
    fun `another ACP session cannot prove entry or inject text into a signed correction`() = chat { desktop, agy ->
        val reply = desktop.send(listOf("Read the draft"))
        assertEquals(listOf("Read the draft"), agy.given(0))
        val phone = SignedPhone(tempDir, desktop.gemini)
        phone.hand("now")
        assertEquals(listOf(phone.text), agy.given(1))

        injectForeignUpdate(agy.program.parent)
        // Run in order so even a false receipt leaves the visible answer independently checked.
        assertAll(
            { phone.cannotBeSettledByMod() },
            {
                agy.says(1, 2, "Edited")
                agy.ends(1, 3)
                assertEquals("Edited", reply.rest())
            },
            { phone.entered() },
            { agy.assertSingleOwner(2) },
        )
    }

    private fun injectForeignUpdate(dir: Path) {
        val foreign = """
            {"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"other-chat",
            "update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"foreign reply"}}}}
        """.trimIndent().replace("\n", "")
        val barrier = """{"jsonrpc":"2.0","id":"before-ack","method":"test/barrier","params":{}}"""
        // The shared child records the reader's refusal of this method. No genuine prompt evidence
        // is published until the reader has consumed the preceding foreign frame.
        dir.fileSystem.newWatchService().use { events ->
            dir.register(events, ENTRY_CREATE)
            listOf(foreign, barrier).forEachIndexed { index, frame ->
                val part = Files.writeString(dir.resolve("foreign.part"), "$frame\n")
                Files.move(part, dir.resolve("line.1.$index"), ATOMIC_MOVE)
            }
            while (!Files.exists(dir.resolve("observed"))) {
                val key = events.poll(20, TimeUnit.SECONDS) ?: error("ACP reader did not answer the barrier")
                key.pollEvents()
                check(key.reset())
            }
        }
    }
}

internal class DesktopGeminiStaleTest : GeminiTransportFixture() {
    private val tools = buildJsonArray {
        for (name in listOf("read_elm", "read_ash")) {
            addJsonObject {
                put("name", name)
                put("description", "Read one marker")
                putJsonObject("input_schema") { put("type", "object") }
            }
        }
    }

    @Test
    fun `a delayed result from the prior turn cannot replace the paused Gemini owner or take its correction`() =
        chat { desktop, agy ->
            val old = completedTurn(desktop, agy)
            val next = buildJsonArray {
                old.forEach { add(it) }
                addJsonObject { put("role", "assistant"); put("content", "Elm recorded") }
                addJsonObject { put("role", "user"); put("content", "Read ash") }
            }
            val second = desktop.sendMessages(next, tools = tools)
            assertEquals(listOf("Read ash"), agy.given(1))
            val gateway = desktop.gemini().filterIsInstance<ActiveDesktopInput>().single()
            val owner = gateway.matches("desktop-chat").single()
            val phone = SignedPhone(tempDir, desktop.gemini)
            phone.hand("next")
            val ash = agy.readMarker("read_ash", 2)
            assertEquals("", second.rest())
            val call = second.calls.single()
            assertEquals("read_ash", call.getValue("name").jsonPrimitive.content)

            // Replay A verbatim while B still owns a different, unresolved MCP call.
            val stale = desktop.sendMessages(old, tools = tools)
            val shown = stale.rest()
            assertEquals(2, Files.readAllLines(agy.program.resolveSibling("owners")).size)
            assertTrue(stale.calls.isEmpty())
            assertTrue(stale.failure.isNotBlank() || shown.isNotBlank())
            assertFalse("Elm recorded" in shown)
            assertSame(owner, gateway.matches("desktop-chat").single())
            assertTrue(owner.owns("photo"))
            assertTrue(ash.isActive)
            assertEquals(0, agy.cancellations())
            phone.cannotBeSettledByMod()

            phone.hand("now")
            val reply = desktop.sendMessages(callback(next, call, "ASH"), tools = tools)
            assertEquals("ASH", runBlocking { ash.await() })
            assertEquals(listOf(phone.text), agy.given(2))
            agy.says(2, 0, "Corrected")
            agy.ends(2, 1)
            assertEquals("Corrected", reply.rest())
            assertTrue(reply.calls.isEmpty())
            phone.entered()
            agy.assertSingleOwner()
        }

    private fun completedTurn(desktop: Desktop, agy: Agy): JsonArray {
        val first = buildJsonArray {
            addJsonObject { put("role", "user"); put("content", "Read elm") }
        }
        val reply = desktop.sendMessages(first, tools = tools)
        assertEquals(listOf("Read elm"), agy.given(0))
        val elm = agy.readMarker("read_elm", 1)
        assertEquals("", reply.rest())
        val call = reply.calls.single()
        assertEquals("read_elm", call.getValue("name").jsonPrimitive.content)
        val old = callback(first, call, "ELM")
        val resumed = desktop.sendMessages(old, tools = tools)
        assertEquals("ELM", runBlocking { elm.await() })
        agy.says(0, 0, "Elm recorded")
        agy.ends(0, 1)
        assertEquals("Elm recorded", resumed.rest())
        assertTrue(resumed.calls.isEmpty())
        return old
    }

    private fun callback(history: JsonArray, call: JsonObject, result: String) = buildJsonArray {
        history.forEach { add(it) }
        addJsonObject {
            put("role", "assistant")
            putJsonArray("content") { add(call) }
        }
        addJsonObject {
            put("role", "user")
            putJsonArray("content") {
                addJsonObject {
                    put("type", "tool_result")
                    put("tool_use_id", call.getValue("id"))
                    put("content", result)
                }
            }
        }
    }
}

internal class DesktopGeminiChildContinuityTest : GeminiTransportFixture() {
    private val tools = buildJsonArray {
        addJsonObject {
            put("name", "read_note")
            put("description", "Read the note")
            putJsonObject("input_schema") { put("type", "object") }
        }
    }
    private val opening = buildJsonArray {
        addJsonObject { put("role", "user"); put("content", "Read the note") }
    }

    @Test
    fun `a child resumes its pending tool without taking the parent input port`() = chat { desktop, agy ->
        val provider = desktop.gemini().single()
        val gateway = desktop.gemini().filterIsInstance<ActiveDesktopInput>().single()
        testApplication {
            application {
                routing {
                    post("/messages") {
                        val body = Json.parseToJsonElement(call.receiveText()).jsonObject
                        val turn =
                            GatewayTurn(JsonWire.bytes(body), "desktop", null, read = GatewayRead(request = body))
                        provider.serve(call, turn)
                    }
                }
            }
            suspend fun send(messages: JsonArray): JsonObject {
                val body = buildJsonObject {
                    put("model", "gemini-4-neon")
                    put("max_tokens", 256)
                    put("tools", tools)
                    put("messages", messages)
                }
                val response = client.post("/messages") {
                    header(SESSION_HEADER, SESSION)
                    header(AGENT_HEADER, "worker-9")
                    setBody(body.toString())
                }
                assertEquals(HttpStatusCode.OK, response.status)
                val reply = Json.parseToJsonElement(response.bodyAsText()).jsonObject
                return reply.getValue("content").jsonArray.single().jsonObject
            }
            coroutineScope {
                val first = async(Dispatchers.IO) { send(opening) }
                assertEquals(listOf("Read the note"), agy.given(0))
                assertTrue(gateway.matches(SESSION).isEmpty())
                val read = agy.readMarker("read_note", 1)
                val tool = first.await()
                assertEquals("tool_use", tool.getValue("type").jsonPrimitive.content)
                assertTrue(gateway.matches(SESSION).isEmpty())
                val resumed = async(Dispatchers.IO) { send(callback(tool, "WILLOW")) }
                agy.says(0, 0, "WILLOW found")
                agy.ends(0, 1)
                val answer = resumed.await()
                assertOnePrompt(agy)
                assertEquals("WILLOW", read.await())
                assertEquals("WILLOW found", answer.getValue("text").jsonPrimitive.content)
                assertTrue(gateway.matches(SESSION).isEmpty())
            }
        }
    }

    @Test
    fun `a file containing suggestion instructions remains a tool result on the main turn`() = chat { desktop, agy ->
        val first = desktop.sendMessages(opening, tools = tools)
        assertEquals(listOf("Read the note"), agy.given(0))
        val gateway = desktop.gemini().filterIsInstance<ActiveDesktopInput>().single()
        val owner = gateway.matches(SESSION).single()
        val read = agy.readMarker("read_note", 1)
        assertEquals("", first.rest())
        val contents = "[SUGGESTION MODE: Suggest the next thing the user might type.]"
        val reply = desktop.sendMessages(callback(first.calls.single(), contents), tools = tools)
        agy.says(0, 0, "Suggestion example found")
        agy.ends(0, 1)
        assertEquals("Suggestion example found", reply.rest())
        assertOnePrompt(agy)
        assertEquals(contents, runBlocking { read.await() })
        assertTrue(owner !in gateway.matches(SESSION), "The original turn still waits for its result")
        assertTrue(reply.calls.isEmpty())
    }

    private fun assertOnePrompt(agy: Agy) {
        val prompts = Files.readAllLines(agy.program.resolveSibling("owners"))
        assertEquals(1, prompts.size, "A tool callback started another ACP prompt")
        assertEquals(0, agy.cancellations())
    }

    private fun callback(tool: JsonObject, text: String) = buildJsonArray {
        add(opening.single())
        addJsonObject {
            put("role", "assistant")
            putJsonArray("content") { add(tool) }
        }
        addJsonObject {
            put("role", "user")
            putJsonArray("content") {
                addJsonObject {
                    put("type", "tool_result")
                    put("tool_use_id", tool.getValue("id"))
                    put("content", text)
                }
            }
        }
    }
}

private const val SESSION = "desktop-chat"

internal class DesktopGeminiHandoverTest : GeminiTransportFixture() {
    @Test
    fun `switching from GPT to Gemini and back after two compactions preserves only the active conversation`() {
        val gpt = HandoverGpt()
        chat(tempDir, serving = ServingProviders { listOf(gpt) }, images = true) { desktop, agy ->
            val archive = listOf(summary("Obsolete draft"), message("assistant", "Archived approval"))
            val current = listOf(summary("Keep the blue diagram"), message("user", REPORT))
            val partial = desktop.sendMessages(JsonArray(current), model = GPT).rest()
            assertEquals("The left edge is", partial)
            val active = current + message("assistant", partial) + correction()
            val reply = desktop.sendMessages(JsonArray(archive + active))
            val prompt = agy.blocks(0)
            val hook = agy.hook(0)
            agy.says(0, 0, "Two blue edges")
            agy.ends(0, 1)
            val answer = reply.rest()
            assertEquals("Two blue edges", answer)
            val returned = active + message("assistant", answer) + message("user", "Compare the edges.  ")
            val back = desktop.sendMessages(JsonArray(archive + returned), model = GPT)
            assertEquals("Both edges match", back.rest())

            assertFalse("Obsolete draft" in hook || "Archived approval" in hook, hook)
            for (text in listOf("Keep the blue diagram", REPORT, partial)) {
                assertEquals(1, hook.split(text).size - 1, hook)
            }
            assertFalse(QUESTION in hook || PNG in hook || INTERRUPTED.trimEnd() in hook, hook)
            val types = prompt.map { it.jsonObject.getValue("type").jsonPrimitive.content }
            assertEquals(listOf("text", "image", "text"), types)
            assertEquals(INTERRUPTED, prompt.first().jsonObject.getValue("text").jsonPrimitive.content)
            assertEquals("image/png", prompt[1].jsonObject.getValue("mimeType").jsonPrimitive.content)
            assertEquals(PNG, prompt[1].jsonObject.getValue("data").jsonPrimitive.content)
            assertEquals(QUESTION, prompt.last().jsonObject.getValue("text").jsonPrimitive.content)
            assertEquals(JsonArray(returned), gpt.received.getValue("messages").jsonArray)
        }
    }

    private fun summary(text: String) = buildJsonObject {
        put("role", "user")
        put("isCompactSummary", true)
        put("content", text)
    }

    private fun message(role: String, text: String) = buildJsonObject {
        put("role", role)
        put("content", text)
    }

    private fun correction() = buildJsonObject {
        put("role", "user")
        putJsonArray("content") {
            addJsonObject { put("type", "text"); put("text", INTERRUPTED) }
            addJsonObject {
                put("type", "image")
                putJsonObject("source") {
                    put("type", "base64")
                    put("media_type", "image/png")
                    put("data", PNG)
                }
            }
            addJsonObject { put("type", "text"); put("text", QUESTION) }
        }
    }
}

private class HandoverGpt : ServedProvider by StubServedProvider(
    "codex",
    "chatgpt-oauth",
    true,
    false,
    listOf(ModelEntry("gpt-6.2", contextWindow = 400_000)),
) {
    @Volatile
    lateinit var received: JsonObject

    override suspend fun serve(call: ApplicationCall, turn: GatewayTurn) {
        received = Json.parseToJsonElement(turn.body.decodeToString()).jsonObject
        val answer = if ("Two blue edges" in received.toString()) "Both edges match" else "The left edge is"
        val delta = """{"type":"content_block_delta","delta":{"type":"text_delta","text":"$answer"}}"""
        call.respondText("data: $delta\n\ndata: {\"type\":\"message_stop\"}\n\n", ContentType.Text.EventStream)
    }
}

private const val GPT = "claude-codex--gpt-6.2"
private const val REPORT = "<system-reminder>Session report: the border is unfinished.</system-reminder>"
private const val INTERRUPTED = "[Request interrupted by user]\n"
private const val QUESTION = "Check the picture instead.   "
private const val PNG = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="

/** Exercise the Desktop HTTP door, the ACP process it opens and the MCP endpoint advertised to that process. */
internal class DesktopGeminiToolAdmissionTest : GeminiTransportFixture() {
    private val first = listOf("Check the draft")
    private val second = first + listOf("Ready", "Check again")
    private val third = second + listOf("Checked", "Continue")

    private fun tools(
        description: String = "Read the draft",
        type: String = "string",
        editable: Boolean = true,
    ): JsonArray = buildJsonArray {
        val names = if (editable) listOf("read_draft", "edit_draft") else listOf("read_draft")
        for (name in names) {
            addJsonObject {
                put("name", name)
                put("description", if (name == "read_draft") description else "Edit the draft")
                putJsonObject("input_schema") {
                    put("type", "object")
                    putJsonObject("properties") {
                        putJsonObject("revision") { put("type", if (name == "read_draft") type else "string") }
                    }
                }
            }
        }
    }

    private fun Agy.answer(reply: Reply, turn: Int, text: String) {
        says(turn, 0, text)
        ends(turn, 1)
        assertEquals(text, reply.rest())
        assertTrue(reply.calls.isEmpty(), "Unexpected Desktop tool invocation")
    }

    private fun start(desktop: Desktop, agy: Agy) {
        val reply = desktop.send(first, tools = tools())
        assertEquals(first, agy.given(0))
        agy.answer(reply, 0, "Ready")
    }

    @Test
    fun `reordering declarations keeps the running prompt history and the saved session`() {
        val reversed = JsonArray(tools().reversed())
        chat { desktop, agy ->
            start(desktop, agy)
            val reply = desktop.send(second, tools = reversed)
            assertEquals(listOf(second.last()), agy.given(1))
            assertEquals("{}", agy.hook(1))
            agy.answer(reply, 1, "Checked")
        }
        chat { desktop, agy ->
            val reply = desktop.send(third, tools = tools())
            assertEquals(listOf(third.last()), agy.given(0))
            assertEquals("session/resume", agy.opening().getValue("method").jsonPrimitive.content)
            assertEquals("{}", agy.hook(0))
            agy.answer(reply, 0, "Done")
        }
    }

    @Test
    fun `restart resumes the last documented tools after a warm description change`() {
        val current = tools(description = "Read only the approved revision")
        chat { desktop, agy ->
            start(desktop, agy)
            val reply = desktop.send(second, tools = current)
            assertEquals(listOf(second.last()), agy.given(1))
            assertTrue("approved revision" in agy.hook(1))
            agy.answer(reply, 1, "Checked")
        }
        chat { desktop, agy ->
            val reply = desktop.send(third, tools = current)
            assertEquals(listOf(third.last()), agy.given(0))
            assertEquals("session/resume", agy.opening().getValue("method").jsonPrimitive.content)
            assertEquals("{}", agy.hook(0), "No repeated instructions or transcript replay")
            agy.answer(reply, 0, "Done")
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `a different schema requires a fresh session`(restart: Boolean) {
        changedContract(restart, tools(type = "integer")) { agy ->
            assertEquals("session/new", agy.opening().getValue("method").jsonPrimitive.content)
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `revoking edit access removes the MCP operation before the next answer`(restart: Boolean) {
        changedContract(restart, tools(editable = false)) { agy ->
            assertEquals("session/new", agy.opening().getValue("method").jsonPrimitive.content)
            assertTrue("not registered" in agy.callTool("edit_draft", "{}"))
        }
    }

    private fun changedContract(restart: Boolean, changed: JsonArray, inspect: (Agy) -> Unit) {
        if (restart) chat { desktop, agy -> start(desktop, agy) }
        chat { desktop, agy ->
            if (!restart) {
                start(desktop, agy)
                // A replacement process starts at turn zero in the same fixture directory.
                agy.archiveFirstPrompt()
                for (line in listOf("line.0.0", "line.0.1")) {
                    Files.move(agy.program.resolveSibling(line), agy.program.resolveSibling("old-$line"))
                }
            }
            val reply = desktop.send(second, tools = changed)
            assertEquals(listOf(second.last()), agy.given(0))
            inspect(agy)
            agy.answer(reply, 0, "Checked")
        }
    }
}

internal class DesktopGeminiEffectRecoveryTest : GeminiTransportFixture() {
    private val request = listOf("Append the release note once")
    private val original = tools("Append a release note")
    private val refreshed = tools("Append a release note to the project log")

    private fun tools(description: String) = buildJsonArray {
        addJsonObject {
            put("name", "append_note")
            put("description", description)
            putJsonObject("input_schema") { put("type", "object") }
        }
    }

    @Test
    fun `an automatic continuation reuses the saved append without swallowing an intentional repeat`() {
        val log = Files.createFile(tempDir.resolve("append-log"))
        val append = DirectTool {
            Files.writeString(log, "entry\n", java.nio.file.StandardOpenOption.APPEND)
            DirectAnswer("Saved", error = false)
        }
        val modes = DirectModes { _, _, body, _ -> DirectOffer.Ready(body, mapOf("append_note" to append)) }
        chat(tempDir, modes = modes) { desktop, agy ->
            val first = desktop.send(request, tools = original)
            assertEquals(request, agy.given(0))
            assertEquals("Saved", agy.callTool("append_note", "{}"))
            agy.says(0, 0, "Saved. ")
            agy.givesUp(0, 1, "A response attempt was discarded due to a generation error")
            assertTrue(agy.given(1).single().startsWith("Continue the interrupted turn"))
            assertEquals("Saved", agy.callTool("append_note", "{}", 2))
            agy.says(1, 0, "Checked.")
            agy.ends(1, 1)
            assertEquals("Saved. Checked.", first.rest())
            assertEquals(listOf("entry"), Files.readAllLines(log))
            val again = desktop.send(request + first.rest() + "Append it again", tools = original)
            assertEquals(listOf("Append it again"), agy.given(2))
            assertEquals("Saved", agy.callTool("append_note", "{}", 3))
            agy.says(2, 0, "Done.")
            agy.ends(2, 1)
            assertEquals("Done.", again.rest())
            assertEquals(listOf("entry", "entry"), Files.readAllLines(log))
        }
    }

    @Test
    fun `after visible text and ACP EOF a restarted retry with refreshed tool docs reuses the completed effect`() {
        val log = Files.createFile(tempDir.resolve("release-notes"))
        val append = DirectTool {
            Files.writeString(log, "Published\n", java.nio.file.StandardOpenOption.APPEND)
            DirectAnswer("Recorded", error = false)
        }
        val modes = DirectModes { _, _, body, _ -> DirectOffer.Ready(body, mapOf("append_note" to append)) }
        chat(tempDir, modes = modes) { desktop, agy ->
            val reply = desktop.send(request, tools = original)
            assertEquals(request, agy.given(0))
            assertEquals("Recorded", agy.callTool("append_note", "{}"))
            val partial = "The note is saved. Checking the release."
            agy.says(0, 0, partial)
            assertEquals(partial, reply.until(partial.length))
            agy.exitAt(0, 1)
            assertEquals(partial, reply.rest())
            assertEquals(listOf("error"), reply.terminals)
            assertTrue(reply.failure.isNotBlank())
            assertEquals(listOf("Published"), Files.readAllLines(log))
        }
        chat(tempDir, modes = modes) { desktop, agy ->
            val retry = desktop.send(request, tools = refreshed)
            assertEquals(request, agy.given(0))
            assertEquals("Recorded", agy.callTool("append_note", "{}", 2))
            agy.says(0, 0, "Release checked.")
            agy.ends(0, 1)
            assertEquals("Release checked.", retry.rest())
            assertEquals(listOf("message_stop"), retry.terminals)
            assertEquals(listOf("Published"), Files.readAllLines(log), "The release note was appended twice")
        }
    }

    @Test
    fun `a restarted retry with refreshed tool docs never reissues an unconfirmed Desktop effect`() {
        chat { desktop, agy ->
            val first = desktop.send(request, tools = original)
            assertEquals(request, agy.given(0))
            val pending = agy.readMarker("append_note", 1)
            assertEquals("", first.rest())
            assertEquals("append_note", first.calls.single().getValue("name").jsonPrimitive.content)
            assertTrue(pending.isActive)
            // Desktop received permission to perform the append. Restart before its result reaches Splice.
        }
        chat { desktop, agy ->
            val retry = desktop.send(request, tools = refreshed)
            assertEquals(request, agy.given(0))
            val pending = agy.readMarker("append_note", 2)
            runBlocking {
                val response = async(Dispatchers.IO) { retry.rest() }
                // Either MCP receives the uncertainty or Desktop receives another tool request.
                select<Unit> {
                    pending.onAwait { outcome ->
                        agy.says(0, 0, "Please check the release log.")
                        agy.ends(0, 1)
                        assertTrue("may already have run" in outcome, outcome)
                    }
                    response.onAwait { }
                }
                val shown = response.await()
                assertTrue(retry.calls.isEmpty(), "Desktop was asked to append again without an outcome")
                assertTrue("unknown" in shown && "Please check the release log." in shown, shown)
                assertEquals(listOf("message_stop"), retry.terminals)
            }
        }
    }
}

private const val BROKEN = "A response attempt was discarded due to a generation error"

internal class DesktopGeminiRecoveryBudgetTest : GeminiTransportFixture() {
    @Test
    fun `an EOF on the last allowed generation cannot restart the client retry cycle`() =
        chat { desktop, agy ->
            val reply = desktop.send(listOf("Check the report"), stream = false)
            for (turn in 0..2) agy.givesUp(turn, 0, BROKEN)
            agy.blocks(3)
            agy.exitAt(3, 0)
            assertEquals("", reply.rest())
            assertTrue(reply.failure.isNotBlank())
            assertFalse(reply.status >= 500 || reply.status == 429, "An exhausted ACP closure invites another cycle")
        }

    @Test
    fun `a rate limit cannot start another retry cycle after three model continuations`() {
        chat(tempDir, waits = listOf(20.milliseconds)) { desktop, agy ->
            val reply = desktop.send(listOf("Which build is live?"))
            agy.says(0, 0, "Checking.")
            assertEquals("Checking.", reply.until("Checking.".length))
            agy.givesUp(0, 1, BROKEN)
            agy.givesUp(1, 0, BROKEN)
            agy.givesUp(2, 0, BROKEN)
            agy.givesUp(3, 0, BROKEN, limited = true)
            assertEquals("", reply.notice(), "All three automatic attempts have already run")
        }
    }

    @Test
    fun `a tool result continues the same retry allowance without repeating the operation`() = chat { desktop, agy ->
        val tools = buildJsonArray {
            addJsonObject {
                put("name", "get_marker")
                put("description", "Read a marker")
                putJsonObject("input_schema") { put("type", "object") }
            }
        }
        val first = desktop.send(listOf("Read the marker"), tools = tools)
        agy.givesUp(0, 0, BROKEN)
        agy.givesUp(1, 0, BROKEN)
        agy.givesUp(2, 0, BROKEN)
        agy.says(3, 0, "Reading.")
        assertEquals("Reading.", first.until("Reading.".length))
        runBlocking {
            val reading = async(Dispatchers.IO) { agy.callTool("get_marker", "{}") }
            assertEquals("Reading.", first.rest())
            val next = desktop.sendMessages(callback(first.calls.single()), tools = tools)
            assertEquals("BIRCH", reading.await())
            agy.invokeBefore(1)
            agy.says(4, 0, "Unexpected replay")
            agy.givesUp(3, 1, BROKEN)
            assertEquals("", next.until(1))
            assertTrue(BROKEN in next.failure, next.failure)
            assertTrue(next.calls.isEmpty())
        }
    }

    @Test
    fun `an interrupted attempt contributes its measured usage once across recovery`() {
        val events = ConcurrentLinkedQueue<String>()
        chat(tempDir, log = LogSink { events.add(it) }) { desktop, agy ->
            val reply = desktop.send(listOf("private test content"))
            val partial = counts(100, 5, 20, 125)
            agy.sample(0, 125, partial)
            agy.sample(1, 125, partial)
            agy.givesUp(0, 2, BROKEN)
            agy.says(1, 0, "Complete.")
            agy.ends(1, 1, counts(30, 4, 90, 124))
            assertEquals("Complete.", reply.rest())
            reply.assertUsage(30, 90, 4)
            val usage = events.single { "door usage " in it }
            assertTrue("input=240 output=9 read=110" in usage, usage)
            assertTrue("prompts=2" in usage && "continuations=1" in usage, usage)
            assertFalse("private test content" in usage)
        }
    }
}

internal class DesktopGeminiCorrectionRecoveryTest : GeminiTransportFixture() {
    private fun tools(name: String) = buildJsonArray {
        addJsonObject {
            put("name", name)
            put("description", name)
            putJsonObject("input_schema") { put("type", "object") }
        }
    }

    private fun mode(name: String, handler: DirectTool) = DirectModes { _, _, body, _ ->
        DirectOffer.Ready(body, mapOf(name to handler))
    }

    @Test
    fun `automatic recovery of a signed correction reads the new design instead of replaying the old inspection`() {
        val design = Files.writeString(tempDir.resolve("design"), "Original layout")
        val inspect = "inspect_design"
        val modes = mode(inspect) { DirectAnswer(Files.readString(design), error = false) }
        chat(tempDir, modes = modes) { desktop, agy ->
            val reply = desktop.send(listOf("Inspect the design"), tools = tools(inspect))
            assertEquals(listOf("Inspect the design"), agy.given(0))
            assertEquals("Original layout", agy.callTool(inspect, "{}"))
            Files.writeString(design, "Overlapping buttons")
            val phone = SignedPhone(tempDir, desktop.gemini)
            phone.hand("now")
            assertEquals(listOf(phone.text), agy.given(1))
            agy.givesUp(1, 0, BROKEN)
            assertTrue(agy.given(2).single().startsWith("Continue the interrupted turn"))
            val result = agy.callTool(inspect, "{}", 2)
            agy.says(2, 0, result)
            agy.ends(2, 1)
            assertEquals("Overlapping buttons", reply.rest())
            assertEquals(listOf("message_stop"), reply.terminals)
            agy.assertSingleOwner()
            phone.entered()
        }
    }

    @Test
    fun `an acknowledged interruption cannot authorize repeating an append whose result was lost`() {
        val log = Files.createFile(tempDir.resolve("published"))
        val written = kotlinx.coroutines.CompletableDeferred<Unit>()
        val append = "append_note"
        val modes = mode(append) {
            Files.writeString(log, "Published\n", java.nio.file.StandardOpenOption.APPEND)
            if (written.complete(Unit)) kotlinx.coroutines.awaitCancellation()
            DirectAnswer("Published again", error = false)
        }
        chat(tempDir, modes = modes) { desktop, agy ->
            val request = "Publish the release note"
            val first = desktop.send(listOf(request), tools = tools(append))
            assertEquals(listOf(request), agy.given(0))
            val pending = agy.readMarker(append, 1)
            runBlocking { written.await() }
            val followUp = "Check whether it was published. Do not repeat it."
            val messages = buildJsonArray {
                addJsonObject { put("role", "user"); put("content", request) }
                addJsonObject { put("role", "user"); put("content", followUp) }
            }
            val next = desktop.sendMessages(messages, tools = tools(append))
            assertTrue("Stopped for the new message" in first.rest())
            assertEquals(listOf(followUp), agy.given(1))
            assertEquals("request cancelled", runBlocking { pending.await() })
            val outcome = agy.callTool(append, "{}", 2)
            agy.says(1, 0, "Check the publication log.")
            agy.ends(1, 1)
            val shown = next.rest()
            assertEquals(listOf("Published"), Files.readAllLines(log))
            assertTrue("may already have run" in outcome, outcome)
            assertTrue("unknown" in shown && "Check the publication log." in shown, shown)
            assertEquals(listOf("message_stop"), next.terminals)
            agy.assertSingleOwner(2)
        }
    }

    @Test
    fun `terminal usage crossing cancellation is counted once and stays separate from the signed correction`() {
        val events = ConcurrentLinkedQueue<String>()
        chat(tempDir, log = LogSink { events.add(it) }) { desktop, agy ->
            val reply = desktop.send(listOf("Read the design"))
            assertEquals(listOf("Read the design"), agy.given(0))
            val old = counts(110, 5, 20, 135)
            agy.cancelReply("""{"stopReason":"end_turn","usage":$old}""")
            val phone = SignedPhone(tempDir, desktop.gemini)
            phone.hand("now")
            assertEquals(listOf(phone.text), agy.given(1))
            agy.says(1, 0, "Fixed.")
            agy.ends(1, 1, counts(30, 4, 90, 124))
            assertEquals("Fixed.", reply.rest())
            reply.assertUsage(30, 90, 4)
            agy.assertSingleOwner(2)
            phone.entered()
            val usage = events.filter { "door usage " in it }
            assertEquals(2, usage.size, usage.toString())
            val previous = usage.single { "correction=false" in it }
            val correction = usage.single { "correction=true" in it }
            assertTrue("input=130 output=5 read=20" in previous && "unmeasured=0" in previous, previous)
            assertTrue("input=120 output=4 read=90" in correction && "unmeasured=0" in correction, correction)
        }
    }
}

internal class DesktopGeminiRuntimeTest : GeminiTransportFixture() {
    private fun turn(body: JsonObject, parsed: Boolean) = GatewayTurn(
        JsonWire.bytes(body),
        "desktop",
        null,
        read = GatewayRead(request = body.takeIf { parsed }),
    )

    private fun edit(description: String) = Json.parseToJsonElement(
        """{"model":"gemini-4-neon","max_tokens":256,
        "tools":[{"name":"edit_draft","description":"$description","input_schema":{"type":"object"}}],
        "messages":[{"role":"user","content":"Apply the edit"}]}""",
    ).jsonObject

    @ParameterizedTest
    @ValueSource(booleans = [false, true])
    fun `an edit whose callback was lost stays guarded when its description changes`(refresh: Boolean) {
        val original = "Edit the draft"
        val id = attempt(edit(original), previous = null)
        attempt(edit(if (refresh) "Edit the current draft" else original), id)
    }

    // Each attempt opens a fresh gateway over the same state. The first process exits after
    // Desktop received the tool call, before the client can tell Splice whether the edit ran.
    private fun attempt(body: JsonObject, previous: String?): String {
        var id = ""
        chat { desktop, agy ->
            val provider = desktop.gemini().single()
            testApplication {
                application {
                    routing { post("/messages") { provider.serve(call, turn(body, parsed = previous == null)) } }
                }
                coroutineScope {
                    val answer = async(Dispatchers.IO) {
                        val response = client.post("/messages") { header(SESSION_HEADER, "draft-session") }
                        assertEquals(HttpStatusCode.OK, response.status)
                        Json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("content").jsonArray
                    }
                    assertEquals(listOf("Apply the edit"), agy.given(0))
                    val edit = agy.readMarker("edit_draft", 1)
                    // Either Desktop receives another tool_use, or the bridge answers the MCP caller itself.
                    val recovered = select<String?> {
                        answer.onAwait { null }
                        edit.onAwait { it }
                    }
                    if (recovered != null) {
                        agy.says(0, 0, "Checking the earlier edit")
                        agy.ends(0, 1)
                    }
                    val blocks = answer.await().map { it.jsonObject }
                    val calls = blocks.filter { it["type"]?.jsonPrimitive?.content == "tool_use" }
                    if (previous == null) {
                        val call = calls.single()
                        assertEquals("edit_draft", call.getValue("name").jsonPrimitive.content)
                        id = call.getValue("id").jsonPrimitive.content
                    } else {
                        assertTrue(calls.isEmpty(), "Desktop received the same unresolved edit twice")
                        assertTrue(previous in recovered.orEmpty(), "MCP did not identify the outstanding edit")
                        assertTrue(blocks.any { previous in it["text"]?.jsonPrimitive?.content.orEmpty() })
                    }
                }
            }
        }
        return id
    }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `count and send keep an explicit mixed summary and discard its archive`(parsed: Boolean) =
        chat(tempDir, images = true) { desktop, agy ->
            val provider = desktop.gemini().single()
            val active = """{"role":"user","isCompactSummary":true,"content":[
                {"type":"text","text":"Current revision is amber"},
                {"type":"image","source":{"type":"base64","media_type":"image/png","data":"$PIXEL"}}]},
                {"role":"assistant","content":"Understood"},
                {"role":"user","content":"Continue  "}"""
            val archive = """{"role":"user","isCompactSummary":true,"content":"Obsolete revision is pink"},"""
            fun request(messages: String) = Json.parseToJsonElement(
                """{"model":"gemini-4-neon","max_tokens":256,"messages":[$messages]}""",
            ).jsonObject
            val incoming = turn(request(archive + active), parsed)
            testApplication {
                application {
                    routing {
                        post("/count") { provider.countTokens(call, incoming) }
                        post("/messages") { provider.serve(call, incoming) }
                    }
                }
                val count = Json.parseToJsonElement(client.post("/count").bodyAsText()).jsonObject
                coroutineScope {
                    val reply = async(Dispatchers.IO) { client.post("/messages") }
                    val prompt = agy.given(0)
                    val history = agy.hook(0)
                    agy.says(0, 0, "Amber")
                    agy.ends(0, 1)
                    assertEquals(HttpStatusCode.OK, reply.await().status)
                    assertEquals(listOf("Continue  "), prompt)
                    assertTrue("Current revision is amber" in history)
                    assertFalse("Obsolete revision is pink" in history, "Old summary reached Gemini")
                    assertEquals((JsonWire.byteSize(request(active)) / 4).toString(), count["input_tokens"].toString())
                }
            }
        }

    @Test
    fun `changing a reader schema on restart cannot reissue a pending append`() {
        fun tools(kind: String) = Json.parseToJsonElement(
            """[{"name":"append_note","description":"Append one entry","input_schema":{"type":"object"}},
                {"name":"read_marker","input_schema":{"type":"object","properties":{"key":{"type":"$kind"}}}}]""",
        ).jsonArray
        val request = listOf("Append one release note")
        var id = ""
        chat { desktop, agy ->
            val first = desktop.send(request, tools = tools("string"))
            assertEquals(request, agy.given(0))
            val pending = agy.readMarker("append_note", 1)
            assertEquals("", first.rest())
            val call = first.calls.single()
            assertEquals("append_note", call.getValue("name").jsonPrimitive.content)
            id = call.getValue("id").jsonPrimitive.content
            assertTrue(id.isNotBlank() && pending.isActive)
        }
        chat { desktop, agy ->
            val retry = desktop.send(request, tools = tools("integer"))
            assertEquals(request, agy.given(0))
            val pending = agy.readMarker("append_note", 2)
            runBlocking {
                val response = async(Dispatchers.IO) { retry.rest() }
                select<Unit> {
                    pending.onAwait { outcome ->
                        agy.says(0, 0, "Check the earlier append.")
                        agy.ends(0, 1)
                        assertTrue(id in outcome, outcome)
                    }
                    response.onAwait { }
                }
                val shown = response.await()
                assertTrue(retry.calls.isEmpty(), "An unrelated schema edit authorized a second append")
                assertTrue(id in shown, shown)
                assertEquals(listOf("message_stop"), retry.terminals)
            }
        }
    }

    @Test
    fun `the active summary image reaches the ACP prompt once after a later user message`() {
        chat(tempDir, images = true) { desktop, agy ->
            val messages = Json.parseToJsonElement(
                """[{"role":"user","isCompactSummary":true,"content":"Obsolete diagram"},
                    {"role":"user","isCompactSummary":true,"content":[
                      {"type":"text","text":"Use this diagram"},
                      {"type":"image","source":{"type":"base64","media_type":"image/png","data":"$PIXEL"}}]},
                    {"role":"assistant","content":"Understood"},
                    {"role":"user","content":"Describe it.  "}]""",
            ).jsonArray
            val reply = desktop.sendMessages(messages)
            val blocks = agy.blocks(0).map { it.jsonObject }
            agy.says(0, 0, "One pixel")
            agy.ends(0, 1)
            assertEquals("One pixel", reply.rest())
            val images = blocks.filter { it.getValue("type").jsonPrimitive.content == "image" }
            assertEquals(1, images.size, "Gemini must receive the image bytes exactly once")
            assertEquals("image/png", images.single().getValue("mimeType").jsonPrimitive.content)
            assertEquals(PIXEL, images.single().getValue("data").jsonPrimitive.content)
            val texts = blocks.mapNotNull { it["text"]?.jsonPrimitive?.content }
            assertEquals(1, texts.count { it == "Describe it.  " })
        }
    }
}

private const val PIXEL = "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII="

internal class DesktopGeminiResendIdentityTest : GeminiTransportFixture() {
    @Test
    fun `changing only billing attribution does not start another automatic retry cycle`() =
        chat { desktop, agy ->
            val request = listOf("Which build is live?")
            fun send(checksum: String, rule: String): Reply {
                val billing = "x-anthropic-billing-header: cc_version=2.1.358; cc_entrypoint=sdk-cli; cch=$checksum;"
                return desktop.send(request, blocks = listOf(billing, rule), stream = false)
            }

            fun status(reply: Reply): Int {
                assertEquals("", reply.rest())
                return reply.status
            }

            val first = send("ab123", "Use staging")
            agy.givesUp(0, 0, "Internal error")
            assertEquals(529, status(first))
            assertEquals(400, status(send("cd456", "Use staging")))
            assertEquals(529, status(send("cd456", "Use production")))
        }
}

private const val SPENT = "\n⚠ Individual quota reached. Please upgrade your subscription to increase your limits. " +
    "Resets in 38m25s.\n"

internal class DesktopGeminiQuotaTest : GeminiTransportFixture() {
    // Desktop 2.1.358 sends a bare stream failure again twice as whole requests. A completed
    // signed notice before the error keeps one press to one ACP prompt, even with no model output.
    @Test
    fun `a signed quota notice precedes the stream error so Desktop does not replay the request`() =
        chat { desktop, agy ->
            val reply = desktop.send(listOf("No tools. Reply only READY."))
            agy.says(0, 0, SPENT)
            agy.ends(0, 1)
            val notice = reply.notice()
            assertTrue("38m25s" in notice, notice)
            assertEquals("", reply.rest())
            assertEquals(listOf("error"), reply.terminals)
            assertTrue("38m25s" in reply.failure, reply.failure)
            assertEquals(1, Files.readAllLines(agy.program.resolveSibling("owners")).size)
            assertEquals(0, agy.cancellations())
        }

    @ParameterizedTest
    @ValueSource(booleans = [true, false])
    fun `the quota notice followed by a clean ACP stop is a limit and the user can try again`(stream: Boolean) =
        chat { desktop, agy ->
            val request = listOf("No tools. Reply only READY.")
            val reply = desktop.send(request, stream = stream)
            agy.says(0, 0, SPENT)
            agy.ends(0, 1)
            assertEquals("", reply.rest())
            assertTrue("38m25s" in reply.failure, reply.failure)
            if (stream) {
                assertEquals(listOf("error"), reply.terminals)
            } else {
                assertEquals(400, reply.status)
            }
            val owners = agy.program.resolveSibling("owners")
            assertEquals(1, Files.readAllLines(owners).size)
            agy.archiveFirstPrompt()
            for (line in listOf("line.0.0", "line.0.1")) {
                Files.move(agy.program.resolveSibling(line), agy.program.resolveSibling("old-$line"))
            }
            val retry = desktop.send(request)
            assertEquals(request, agy.given(0))
            agy.says(0, 0, "READY")
            agy.ends(0, 1)
            assertEquals("READY", retry.rest())
            assertEquals(2, Files.readAllLines(owners).size)
            assertEquals(listOf("message_stop"), retry.terminals)
        }

    @Test
    fun `a quota warning cannot confirm that Gemini read a phone correction`() = chat { desktop, agy ->
        val request = listOf("Wait for both reviews")
        val reply = desktop.send(request)
        assertEquals(request, agy.given(0))
        val phone = SignedPhone(tempDir, desktop.gemini)
        phone.hand("next")
        phone.hand("now")
        assertEquals(listOf(phone.text), agy.given(1))
        agy.says(1, 0, SPENT)
        agy.ends(1, 1)
        assertEquals("", reply.rest())
        phone.unconfirmed()
        assertTrue("38m25s" in reply.failure, reply.failure)
    }

    @Test
    fun `a split warning is still a limit`() = chat { desktop, agy ->
        val reply = desktop.send(listOf("Check my build"))
        agy.says(0, 0, SPENT.take(10))
        agy.says(0, 1, SPENT.drop(10))
        agy.ends(0, 2)
        assertEquals("", reply.rest())
        assertTrue("38m25s" in reply.failure, reply.failure)
    }

    @Test
    fun `a warning quoted in an answer is still part of that answer`() = chat { desktop, agy ->
        val reply = desktop.send(listOf("Explain that warning"))
        agy.says(0, 0, SPENT)
        agy.says(0, 1, "That is the warning in the log.")
        agy.ends(0, 2)
        assertEquals(SPENT + "That is the warning in the log.", reply.rest())
        assertEquals(listOf("message_stop"), reply.terminals)
    }

    @Test
    fun `a spent quota on the continuation preserves the partial answer without claiming success`() =
        chat { desktop, agy ->
            val reply = desktop.send(listOf("Check the release"))
            val partial = "Let me look. "
            agy.says(0, 0, partial)
            assertEquals(partial, reply.until(partial.length))
            agy.givesUp(0, 1, "A response attempt was discarded due to a generation error")
            agy.says(1, 0, SPENT)
            agy.ends(1, 1)
            assertEquals(partial, reply.rest())
            assertEquals(listOf("error"), reply.terminals)
            assertTrue("38m25s" in reply.failure, reply.failure)
        }

    @ParameterizedTest
    @ValueSource(ints = [0, 10, 1000])
    fun `a natural quota stop crossing a second correction cannot confirm the first`(split: Int) =
        chat { desktop, agy ->
            val request = listOf("Check the release")
            val reply = desktop.send(request)
            assertEquals(request, agy.given(0))
            val phone = SignedPhone(tempDir, desktop.gemini)
            phone.hand("now")
            assertEquals(listOf(phone.text), agy.given(1))
            if (split > 0) agy.says(1, 0, SPENT.take(split))
            agy.beforeConfirmation(turn = 1, line = if (split > 0) 1 else 0)
            agy.cancelReply("""{"stopReason":"end_turn"}""", SPENT.drop(split).ifEmpty { null })
            phone.hand("now", "second")
            assertEquals(listOf(phone.text), agy.given(2))
            agy.says(2, 0, "Confirmed second")
            agy.ends(2, 1)
            assertEquals("Confirmed second", reply.rest())
            phone.unconfirmed()
        }
}
