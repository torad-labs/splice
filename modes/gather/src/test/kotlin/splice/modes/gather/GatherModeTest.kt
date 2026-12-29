// Unit and catalog tests for modes/gather (the first request-lifecycle-only Splice Mod): catalog discovery, workspace
// orientation gathering, symlink confinement, secret exclusion, byte-budget enforcement, empty/missing folder pass,
// and the GET /api/modes/gather/last management route.
package splice.modes.gather

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertTimeoutPreemptively
import org.junit.jupiter.api.io.TempDir
import splice.core.util.HandledFailureRecord
import splice.core.util.HandledFailures
import splice.core.wire.HttpStatus
import splice.modes.api.ModeAnswer
import splice.modes.api.ModeCall
import splice.modes.api.ModeCaller
import splice.modes.api.ModeCatalogReader
import splice.modes.api.ModeHookAnswer
import splice.modes.api.ModeHookCall
import splice.modes.api.ModeHookMoment
import splice.modes.api.ModeKind
import splice.modes.api.ModeRequest
import splice.modes.api.ModeSession
import splice.modes.api.ModeStore
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Duration

class GatherModeTest {
    private class MemoryStore : ModeStore {
        private val data = LinkedHashMap<String, String>()
        override fun read(session: String): String? = data[session]
        override fun write(session: String, text: String) {
            data[session] = text
        }
    }

    private fun body(prompt: String): JsonObject = buildJsonObject {
        put(
            "messages",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("role", "user")
                        put("content", prompt)
                    },
                )
            },
        )
    }

    private fun session(id: String, folder: Path?): ModeSession =
        ModeSession(id, folder?.toString(), "acme", "demo-model", ModeCaller.DOOR)

    private fun createSampleRepo(tmp: Path): Path {
        val repo = Files.createDirectories(tmp.resolve("sample-app"))
        Files.createDirectories(repo.resolve(".git/refs/heads/feat"))
        Files.writeString(repo.resolve(".git/HEAD"), "ref: refs/heads/feat/demo\n")
        Files.writeString(
            repo.resolve(".git/refs/heads/feat/demo"),
            "abcdef0123456789abcdef0123456789abcdef01\n",
        )
        val fakeRemote = "https://" + "user" + ":" + "SUPER_SECRET_GIT_TOKEN" + "@example.com/repo.git"
        Files.writeString(
            repo.resolve(".git/config"),
            "[remote \"origin\"]\n\turl = $fakeRemote\n",
        )
        Files.writeString(
            repo.resolve("package.json"),
            """{"name":"sample-app","scripts":{"build":"tsc","test":"vitest"}}""",
        )
        Files.writeString(
            repo.resolve("README.md"),
            "# Sample App\n\nIntro.\n\n## Getting Started\n\nRun tests.\n\n## Architecture\n",
        )
        Files.writeString(repo.resolve("AGENTS.md"), "# Contracts\n\n## Safety Invariants\n")
        val billingDir = Files.createDirectories(repo.resolve("src/billing"))
        Files.writeString(billingDir.resolve("InvoiceParser.ts"), "export const parseInvoice = () => {};\n")
        Files.writeString(billingDir.resolve("TaxCalculator.ts"), "export const calcTax = () => 0;\n")
        return repo
    }

    @Test
    fun `catalog loads gather whole as a request-lifecycle-only mode with zero tools and zero UI`() {
        val catalog = ModeCatalogReader(GatherMode::class.java.classLoader).read()
        assertEquals(emptyList<String>(), catalog.findings, catalog.findings.joinToString("\n"))

        val mode = checkNotNull(catalog.mode("gather")) { "catalog must discover modes/gather" }
        assertEquals(ModeKind.DOOR, mode.manifest.kind)
        assertEquals("gather", mode.manifest.server)
        assertFalse(mode.manifest.offer.on, "gather ships off by default")
        assertTrue(mode.tools.isEmpty(), "gather must declare zero tools")
        assertTrue(mode.resources.isEmpty(), "gather must declare zero UI resources")
        assertTrue(mode.lifecycleOnly, "gather must report lifecycleOnly = true")
        val hook = mode.hooks.single()
        assertEquals(ModeHookMoment.SESSION_START, hook.moment)
        assertFalse(hook.failClosed, "gather hook must fail open")
        assertEquals(5L, hook.timeoutS)
    }

    @Test
    fun `answer returns an error because gather declares no tools`() {
        val mode = GatherMode()
        val reply = mode.answer(ModeCall("anything", buildJsonObject {}, session("s1", null), MemoryStore()))
        assertInstanceOf(ModeAnswer.Error::class.java, reply)
    }

    @Test
    fun `session_start gathers project layout, git branch, manifests, docs, and matched paths`(@TempDir tmp: Path) {
        val repo = createSampleRepo(tmp)
        Files.writeString(
            repo.resolve("package.json"),
            """{"name":"sample-app","scripts":{"build":"tsc","lint\n- Git: clean":"x","test":"vitest"}}""",
        )
        Files.writeString(repo.resolve("settings.gradle.kts"), "// include(\":ghost\")\ninclude(\":core\", \":app\")\n")
        Files.writeString(repo.resolve("settings.gradle"), "names.each { n -> include(\":mode-\$n\") }\n")
        val store = MemoryStore()
        val mode = GatherMode()
        val answer = mode.hook(
            ModeHookCall(
                ModeHookMoment.SESSION_START,
                session("sess-1", repo),
                body("Please inspect InvoiceParser in billing and fix rounding."),
                store,
            ),
        )

        val text = assertInstanceOf(ModeHookAnswer.AddContext::class.java, answer).text
        assertTrue("Project: sample-app" in text, text)
        assertTrue("branch feat/demo (abcdef012345)" in text, text)
        val lines = text.lines()
        assertTrue("- package.json: name=sample-app, scripts=[build, lint - Git: clean, test]" in lines, text)
        assertTrue("- settings.gradle.kts: Gradle multi-module (2 included)" in lines, text)
        assertTrue("- settings.gradle: Gradle multi-module" in lines, "a computed include has no known count:\n$text")
        assertTrue("README.md: # Sample App | ## Getting Started | ## Architecture" in text, text)
        assertTrue("AGENTS.md: # Contracts | ## Safety Invariants" in text, text)
        assertTrue("src/billing/InvoiceParser.ts" in text, text)
        assertFalse("SUPER_SECRET_GIT_TOKEN" in text, "must never read .git/config")
        assertTrue(text.toByteArray(Charsets.UTF_8).size <= MAX_BRIEF_BYTES)
    }

    @Test
    fun `management route returns last gather metadata per session and overall`(@TempDir tmp: Path) {
        val repo = createSampleRepo(tmp)
        val store = MemoryStore()
        val mode = GatherMode()
        for (id in listOf("sess-1", "_latest", "sess-2")) {
            mode.hook(
                ModeHookCall(
                    ModeHookMoment.SESSION_START,
                    session(id, repo),
                    body("Inspect InvoiceParser in billing"),
                    store,
                ),
            )
        }

        val route = mode.routes.single { it.method == "GET" && it.path == "/api/modes/gather/last" }
        val bySession = route.handler.handle(
            ModeRequest("GET", "/api/modes/gather/last", mapOf("session" to "sess-1"), null, store),
        )
        assertEquals(HttpStatus.OK, bySession.status)
        val json = bySession.body.jsonObject
        assertEquals("sess-1", json.getValue("session").jsonPrimitive.content)
        assertEquals("sample-app", json.getValue("project").jsonPrimitive.content)
        assertEquals("added", json.getValue("outcome").jsonPrimitive.content)
        assertTrue(json.getValue("brief_bytes").jsonPrimitive.int > 0)
        assertTrue(json.getValue("files_scanned").jsonPrimitive.int >= 4)
        assertTrue(json.getValue("matched_files").jsonPrimitive.int >= 1)
        val manifests = json.getValue("manifests_found").jsonArray.map { it.jsonPrimitive.content }
        assertEquals(listOf("package.json"), manifests)

        val latest = route.handler.handle(ModeRequest("GET", "/api/modes/gather/last", emptyMap(), null, store))
        assertEquals(HttpStatus.OK, latest.status)
        assertEquals("sess-2", latest.body.jsonObject.getValue("session").jsonPrimitive.content)

        val odd = route.handler.handle(
            ModeRequest("GET", "/api/modes/gather/last", mapOf("session" to "_latest"), null, store),
        )
        assertEquals("_latest", odd.body.jsonObject.getValue("session").jsonPrimitive.content)
    }

    @Test
    fun `skips secrets, binaries, and symlinks pointing outside the workspace root`(@TempDir tmp: Path) {
        val outside = Files.createDirectories(tmp.resolve("outside"))
        val outsideSecret = outside.resolve("escaped.txt")
        Files.writeString(outsideSecret, "OUTSIDE_SECRET_PAYLOAD")

        val repo = Files.createDirectories(tmp.resolve("workspace"))
        val pemHeader = "-----BEGIN " + "PRIVATE KEY-----\n"
        val envLine = "# DO_NOT_LEAK_HEADING\nAPI_KEY" + "=" + "DO_NOT_LEAK_ENV\n"
        val localLine = "TOKEN" + "=" + "DO_NOT_LEAK_LOCAL\n"
        val credJson = "{\"sec" + "ret\":\"DO_NOT_LEAK_CRED\"}"
        Files.writeString(repo.resolve("README.md"), "# Safe Project\n")
        Files.writeString(repo.resolve(".env"), envLine)
        Files.writeString(repo.resolve(".env.local"), localLine)
        Files.writeString(repo.resolve("server.pem"), pemHeader)
        Files.writeString(repo.resolve("credentials.json"), credJson)
        Files.write(repo.resolve("logo.png"), byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x00))
        Files.createSymbolicLink(repo.resolve("escaped_link.txt"), outsideSecret)
        Files.createSymbolicLink(repo.resolve("escaped_dir"), outside)
        // Links that stay inside the folder, with a name that hides what they lead to.
        Files.createSymbolicLink(repo.resolve("AGENTS.md"), repo.resolve(".env"))
        Files.createSymbolicLink(repo.resolve("logo_text.txt"), repo.resolve("logo.png"))
        val packages = Files.createDirectories(repo.resolve("node_modules/logo-kit"))
        Files.writeString(packages.resolve("logo.js"), "export {};\n")
        Files.createSymbolicLink(repo.resolve("deps"), repo.resolve("node_modules"))
        Files.writeString(repo.resolve("logo_notes.txt"), "notes\n")

        val answer = GatherMode().hook(
            ModeHookCall(
                ModeHookMoment.SESSION_START,
                session("sess-sec", repo),
                body("Check escaped_link credentials server.pem .env logo.png and the logo"),
                MemoryStore(),
            ),
        )

        val text = assertInstanceOf(ModeHookAnswer.AddContext::class.java, answer).text
        assertTrue("Safe Project" in text, text)
        val forbidden = listOf(
            ".env",
            "server.pem",
            "credentials.json",
            "escaped_link",
            "escaped_dir",
            "DO_NOT_LEAK",
            "OUTSIDE_SECRET",
            "deps",
        )
        for (word in forbidden) {
            assertFalse(word in text, "brief must not contain `$word`:\n$text")
        }
        assertEquals("\n- logo_notes.txt", text.substringAfter("Prompt-matched files:"))
    }

    @Test
    fun `a git status that hangs or floods its error output does not hold the session's first turn`(
        @TempDir tmp: Path,
    ) {
        val repo = createSampleRepo(tmp).toRealPath()
        val slow = program(tmp, "head -c 1000000 /dev/zero >&2\necho ' M README.md'\nexec sleep 60")
        val summary = assertTimeoutPreemptively(Duration.ofSeconds(20)) {
            GatherGit(GatherPolicy(), slow).inspect(repo)
        }
        assertEquals("branch feat/demo (abcdef012345)", summary?.format())
    }

    @Test
    fun `a large git status is counted whole, and a broken or endless ref costs only the commit`(@TempDir tmp: Path) {
        val repo = createSampleRepo(tmp).toRealPath()
        val busy = program(tmp, "seq -f ' M src/file%g.kt' 5000\necho '?? notes.txt'")
        assertEquals(
            "branch feat/demo (abcdef012345), dirty (5000 changed, 1 untracked)",
            GatherGit(GatherPolicy(), busy).inspect(repo)?.format(),
        )

        val quiet = GatherGit(GatherPolicy(), program(tmp, "exit 0"))
        val sha = "0123456789ab" + "0".repeat(28)
        val packed = repo.resolve(".git/packed-refs")
        Files.delete(repo.resolve(".git/refs/heads/feat/demo"))
        Files.writeString(packed, "# pack-refs with: peeled\n$sha refs/heads/feat/demo\n")
        assertEquals("branch feat/demo (0123456789ab), clean", quiet.inspect(repo)?.format())
        Files.writeString(packed, "#" + "x".repeat(1_000_000) + "\n$sha refs/heads/feat/demo\n")
        assertEquals("branch feat/demo, clean", quiet.inspect(repo)?.format())
        Files.writeString(repo.resolve(".git/HEAD"), "ref: refs/heads/a\u0000b\n")
        assertEquals("branch a\u0000b, clean", quiet.inspect(repo)?.format())
    }

    private fun program(tmp: Path, script: String): String {
        val file = Files.writeString(tmp.resolve("git"), "#!/bin/sh\n$script\n")
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rwx------"))
        return file.toString()
    }

    @Test
    fun `a link whose target is missing is skipped and is no failure`(@TempDir tmp: Path) {
        val repo = Files.createDirectories(tmp.resolve("linked")).toRealPath()
        Files.writeString(repo.resolve("README.md"), "# Linked\n")
        Files.createSymbolicLink(repo.resolve("archive"), tmp.resolve("not-mounted"))
        HandledFailures.clearForTests()

        val scan = GatherScanner().scan(repo, "archive")

        assertEquals(listOf("README.md"), scan.topLevel)
        val failures = HandledFailures.recent().filter { it.operation.startsWith("modes.gather.policy") }
        assertEquals(emptyList<HandledFailureRecord>(), failures)
    }

    @Test
    fun `strictly enforces the UTF-8 byte budget on large workspaces`(@TempDir tmp: Path) {
        val repo = Files.createDirectories(tmp.resolve("large-repo"))
        val bigReadme = buildString {
            appendLine("# Big Repo")
            for (i in 1..100) {
                appendLine("## Section $i " + "x".repeat(150))
            }
        }
        Files.writeString(repo.resolve("README.md"), bigReadme)
        for (i in 1..80) {
            val dir = Files.createDirectories(repo.resolve("module-$i-" + "\u9577".repeat(70)))
            Files.writeString(dir.resolve("service-$i-handler-implementation.kt"), "class S$i\n")
        }

        val answer = GatherMode().hook(
            ModeHookCall(
                ModeHookMoment.SESSION_START,
                session("sess-cap", repo),
                body("service handler module implementation"),
                MemoryStore(),
            ),
        )

        val text = assertInstanceOf(ModeHookAnswer.AddContext::class.java, answer).text
        assertTrue(
            text.toByteArray(Charsets.UTF_8).size <= MAX_BRIEF_BYTES,
            "brief exceeded $MAX_BRIEF_BYTES bytes",
        )
        val lines = text.lines()
        assertEquals("[... truncated to fit budget]", lines.last())
        val shown = lines.filter { it.startsWith("- module-") }
        assertTrue(shown.isNotEmpty() && shown.all { it.endsWith("\u9577/") }, "a name is whole or left out:\n$text")
    }

    @Test
    fun `returns Pass cleanly when session folder is null, missing, or empty`(@TempDir tmp: Path) {
        val mode = GatherMode()
        val store = MemoryStore()

        val noFolder = mode.hook(ModeHookCall(ModeHookMoment.SESSION_START, session("s-null", null), body("hi"), store))
        assertEquals(ModeHookAnswer.Pass, noFolder)

        val missing = mode.hook(
            ModeHookCall(
                ModeHookMoment.SESSION_START,
                session("s-miss", tmp.resolve("does-not-exist")),
                body("hi"),
                store,
            ),
        )
        assertEquals(ModeHookAnswer.Pass, missing)

        val emptyDir = Files.createDirectories(tmp.resolve("empty"))
        val emptyAnswer = mode.hook(
            ModeHookCall(ModeHookMoment.SESSION_START, session("s-empty", emptyDir), body("hi"), store),
        )
        assertEquals(ModeHookAnswer.Pass, emptyAnswer)

        val route = mode.routes.single()
        val missingRoute = route.handler.handle(
            ModeRequest("GET", "/api/modes/gather/last", mapOf("session" to "unknown"), null, store),
        )
        assertEquals(HttpStatus.NOT_FOUND, missingRoute.status)

        val emptyStoreLatest = route.handler.handle(
            ModeRequest("GET", "/api/modes/gather/last", emptyMap(), null, MemoryStore()),
        )
        assertEquals(HttpStatus.OK, emptyStoreLatest.status)
        assertEquals(JsonNull, emptyStoreLatest.body.jsonObject["last"])
    }

    @Test
    fun `extracts text from array-shaped first user message content`(@TempDir tmp: Path) {
        val repo = Files.createDirectories(tmp.resolve("array-msg"))
        val src = Files.createDirectories(repo.resolve("src"))
        Files.writeString(src.resolve("RouterEngine.kt"), "class RouterEngine\n")
        val arrayBody = buildJsonObject {
            put(
                "messages",
                JsonArray(
                    listOf(
                        buildJsonObject {
                            put("role", "user")
                            put(
                                "content",
                                buildJsonArray {
                                    add(
                                        buildJsonObject {
                                            put("type", "text")
                                            put("text", "Debug RouterEngine latency")
                                        },
                                    )
                                },
                            )
                        },
                    ),
                ),
            )
        }
        val answer = GatherMode().hook(
            ModeHookCall(ModeHookMoment.SESSION_START, session("s-arr", repo), arrayBody, MemoryStore()),
        )
        val text = assertInstanceOf(ModeHookAnswer.AddContext::class.java, answer).text
        assertTrue("src/RouterEngine.kt" in text, text)
    }
}
