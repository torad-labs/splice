package splice.sessions.command.launch

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.accounts.availability.AccountCounts
import splice.accounts.availability.AvailabilityReport
import splice.accounts.availability.AvailabilityStatus
import splice.accounts.availability.ProviderAvailability
import splice.accounts.availability.ProviderModelAvailability
import splice.accounts.availability.UnavailableProvider
import splice.accounts.command.AvailabilitySource
import splice.accounts.command.NoAvailability
import splice.core.terminal.TerminalOutput
import splice.core.util.JsonScalars
import splice.sessions.command.seat.PeerBridgeOutcome
import splice.sessions.command.seat.PeerLookupOutcome
import splice.sessions.command.seat.PeerSendOutcome
import splice.sessions.command.seat.SeatdCli
import splice.sessions.command.seat.SeatdCommandResult
import splice.sessions.command.seat.SeatdInvocation
import splice.sessions.command.seat.SeatdLocator
import splice.sessions.command.seat.SeatdRunner
import splice.sessions.command.seat.SessionPeerBridge
import java.nio.file.Path

class LaunchCommandTest {

    @Test
    fun `LaunchArgsParser parses flags, aliases, equals forms, and forwards extra args`() {
        val parser = LaunchArgsParser()
        val parsed = parser.parse(
            listOf(
                "--name", "worker-1",
                "--cwd=/tmp/demo",
                "--model", "gpt-5.6-sol",
                "--profile=work",
                "--detach",
                "--brief", "fix the tests",
                "--json",
                "-p", "hello",
                "--", "--detach", "literal",
            ),
        )
        assertTrue(parsed is LaunchParseResult.Parsed)
        val options = (parsed as LaunchParseResult.Parsed).options
        assertEquals("worker-1", options.seat.name)
        assertEquals("/tmp/demo", options.seat.workDir)
        assertEquals("gpt-5.6-sol", options.model)
        assertEquals("work", options.profile)
        assertTrue(options.seat.detach)
        assertEquals("fix the tests", options.seat.brief)
        assertTrue(options.seat.json)
        assertEquals(listOf("-p", "hello", "--detach", "literal"), options.extraArgs)

        assertTrue(parser.parse(listOf("--json")) is LaunchParseResult.Invalid)
        assertTrue(parser.parse(listOf("--direct", "--detach")) is LaunchParseResult.Invalid)
        assertTrue(parser.parse(listOf("--name", "bad/name")) is LaunchParseResult.Invalid)
        assertTrue(parser.parse(listOf("--cwd", "/a", "--work-dir", "/b")) is LaunchParseResult.Invalid)
    }

    @Test
    fun `human detached launch uses claude profile and passes brief as opening prompt arg`(@TempDir tmp: Path) {
        val calls = mutableListOf<SeatdInvocation>()
        val rig = createRig(tmp, RigOptions(claudeOnPathIsSplice = true, peerCaller = false)) { invocation ->
            calls += invocation
            SeatdCommandResult(0, """{"ok":true,"command":"start","result":{"pid":5511}}""", "")
        }

        val work = tmp.resolve("my-project")
        val code = rig.command.run(
            listOf(
                "claude",
                "--name", "builder-1",
                "--cwd", work.toString(),
                "--model", "gpt-5.6-sol",
                "--detach",
                "--brief", "implement feature X",
                "--json",
            ),
        )
        assertEquals(0, code)
        assertEquals(1, calls.size)
        val startArgs = calls[0].args
        assertTrue(
            startArgs.containsAll(listOf("start", "builder-1", "--provider", "claude", "--model", "gpt-5.6-sol")),
        )
        assertTrue("SPLICE_HEAD=claude-splice" in startArgs)
        assertTrue("SPLICE_PEER_NAME=builder-1" in startArgs)
        assertEquals(listOf("--", "implement feature X"), startArgs.takeLast(2))
        assertTrue(rig.sentPeerBriefs.isEmpty())

        val doc = Json.parseToJsonElement(rig.stdout.single()).jsonObject
        assertTrue(doc["ok"]!!.jsonPrimitive.boolean)
        assertEquals("builder-1", JsonScalars.str(doc, "seat"))
        assertEquals("prompt", JsonScalars.str(doc, "briefChannel"))
        assertTrue(doc["briefSent"]!!.jsonPrimitive.boolean)
        assertEquals(5511L, JsonScalars.long(doc, "pid"))
    }

    @Test
    fun `peer-bound caller delivers brief via Splice Peer UDS socket and never seatd send`(
        @TempDir tmp: Path,
    ) {
        val calls = mutableListOf<SeatdInvocation>()
        val sendQueue = ArrayDeque(
            listOf(
                PeerSendOutcome.NotReady("unknown peer yet"),
                PeerSendOutcome.Sent("msg-99"),
            ),
        )
        val rig = createRig(
            tmp,
            RigOptions(claudeOnPathIsSplice = true, peerCaller = true, sendOutcomes = sendQueue),
        ) { invocation ->
            calls += invocation
            SeatdCommandResult(0, """{"ok":true,"command":"start","result":{"pid":7700}}""", "")
        }

        val code = rig.command.run(
            listOf("claude", "--name", "worker-2", "--detach", "--brief", "review PR 42", "--json"),
        )
        assertEquals(0, code)
        assertEquals(1, calls.size)
        assertFalse("review PR 42" in calls[0].args)
        assertEquals(listOf("worker-2" to "review PR 42", "worker-2" to "review PR 42"), rig.sentPeerBriefs)
        assertEquals(listOf(250L), rig.pauses)

        val doc = Json.parseToJsonElement(rig.stdout.single()).jsonObject
        assertTrue(doc["ok"]!!.jsonPrimitive.boolean)
        assertEquals("peer", JsonScalars.str(doc, "briefChannel"))
        assertEquals("msg-99", JsonScalars.str(doc, "briefMsgId"))
        assertTrue(doc["briefSent"]!!.jsonPrimitive.boolean)
        assertTrue(doc["peerAttached"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun `peer-bound interactive launch with brief delivers via peer then attaches`(@TempDir tmp: Path) {
        val verbs = mutableListOf<String>()
        val rig = createRig(
            tmp,
            RigOptions(peerCaller = true, sendOutcomes = ArrayDeque(listOf(PeerSendOutcome.Sent("m-1")))),
        ) { invocation ->
            verbs += invocation.args.first()
            when (invocation.args.first()) {
                "start" -> SeatdCommandResult(0, """{"ok":true,"result":{"pid":12}}""", "")
                "attach" -> {
                    assertEquals(true, invocation.inheritIo)
                    SeatdCommandResult(0, "", "")
                }
                else -> error("unexpected ${invocation.args}")
            }
        }

        val code = rig.command.run(listOf("claude", "--brief", "start here"))
        assertEquals(0, code)
        assertEquals(listOf("start", "attach"), verbs)
        assertEquals(listOf("auto-seat" to "start here"), rig.sentPeerBriefs)
    }

    @Test
    fun `unwrapped side-by-side install falls back to shim provider and forwards --model`(@TempDir tmp: Path) {
        val calls = mutableListOf<SeatdInvocation>()
        val rig = createRig(
            tmp,
            RigOptions(claudeOnPathIsSplice = false, knownProfiles = setOf("work")),
        ) { invocation ->
            calls += invocation
            SeatdCommandResult(0, "", "")
        }

        val code = rig.command.run(listOf("claude", "--profile", "work", "--model", "m1", "-p", "hi"))
        assertEquals(0, code)
        assertEquals(1, calls.size)
        val shim = tmp.resolve("share/splice/splice-launch").toString()
        assertTrue(calls[0].args.containsAll(listOf("--provider", shim, "--attach")))
        assertTrue("SPLICE_LAUNCH_PROFILE=work" in calls[0].args)
        assertEquals(listOf("--", "--profile", "work", "--model", "m1", "-p", "hi"), calls[0].args.takeLast(7))
    }

    @Test
    fun `unknown --profile explains splice toml setup and suggests --model directly`(@TempDir tmp: Path) {
        val emptyRig = createRig(tmp) { error("must not start") }
        assertEquals(1, emptyRig.command.run(listOf("claude", "--profile", "fast")))
        val emptyMsg = emptyRig.stderr.single()
        assertTrue(emptyMsg.contains("[launch.profiles.fast]"), emptyMsg)
        assertTrue(emptyMsg.contains("[profiles.fast]"), emptyMsg)
        assertTrue(emptyMsg.contains("--model <model>"), emptyMsg)

        val knownRig = createRig(tmp, RigOptions(knownProfiles = setOf("work", "deep"))) {
            error("must not start")
        }
        assertEquals(1, knownRig.command.run(listOf("claude", "--profile", "fast")))
        val knownMsg = knownRig.stderr.single()
        assertTrue(knownMsg.contains("deep, work"), knownMsg)
        assertTrue(knownMsg.contains("--model <model>"), knownMsg)
    }

    @Test
    fun `missing seatd allows plain and direct launches but explains seat flags`(@TempDir tmp: Path) {
        val directCalls = mutableListOf<SeatdInvocation>()
        val rig = createRig(
            tmp,
            RigOptions(
                seatdPresent = false,
                directRunner = SeatdRunner { invocation ->
                    directCalls += invocation
                    SeatdCommandResult(0, "", "")
                },
            ),
        ) { error("seatd is missing") }

        for (flags in listOf(listOf("--detach"), listOf("--name", "s1"), listOf("--brief", "go"))) {
            assertEquals(1, rig.command.run(listOf("claude") + flags))
            assertTrue("splice setup --update" in rig.stderr.single())
            rig.stderr.clear()
        }
        assertTrue(directCalls.isEmpty())
        assertEquals(0, rig.command.run(listOf("claude", "--model", "gpt-5.6", "-p", "hi")))
        assertTrue("this terminal only" in rig.stderr.single())
        assertEquals(listOf("--model", "gpt-5.6", "-p", "hi"), directCalls.single().args)
        rig.stderr.clear()
        assertEquals(0, rig.command.run(listOf("claude", "--direct", "-p", "hi")))
        assertTrue(rig.stderr.isEmpty())
        assertEquals(listOf("-p", "hi"), directCalls.last().args)
    }

    @Test
    fun `seatd daemon unavailable exit 4 is preserved for plain launch and seat flags`(
        @TempDir tmp: Path,
    ) {
        val directCalls = mutableListOf<SeatdInvocation>()
        val rig = createRig(
            tmp,
            RigOptions(
                seatdPresent = true,
                directRunner = SeatdRunner { invocation ->
                    directCalls += invocation
                    SeatdCommandResult(0, "", "")
                },
            ),
        ) { SeatdCommandResult(4, "", "NO_TOKEN") }

        assertEquals(4, rig.command.run(listOf("claude", "--detach", "--name", "s1")))
        assertTrue(directCalls.isEmpty())

        rig.stderr.clear()
        assertEquals(4, rig.command.run(listOf("claude", "--model", "m1", "-p", "hi")))
        assertTrue(directCalls.isEmpty())
        assertTrue(rig.stderr.single().contains("NO_TOKEN"))
    }

    @Test
    fun `explicit --direct bypasses seatd even when installed`(@TempDir tmp: Path) {
        val directCalls = mutableListOf<SeatdInvocation>()
        val rig = createRig(
            tmp,
            RigOptions(
                directRunner = SeatdRunner { invocation ->
                    directCalls += invocation
                    SeatdCommandResult(0, "", "")
                },
            ),
        ) { error("seatd must not be called under --direct") }

        assertEquals(0, rig.command.run(listOf("claude", "--direct", "-p", "hi")))
        assertEquals(1, directCalls.size)
        assertEquals(listOf("-p", "hi"), directCalls[0].args)
    }

    @Test
    fun `explicit direct print mode forwards output-format flags cleanly via claude-splice`(@TempDir tmp: Path) {
        val directCalls = mutableListOf<SeatdInvocation>()
        val rig = createRig(
            tmp,
            RigOptions(
                seatdPresent = true,
                directRunner = SeatdRunner { invocation ->
                    directCalls += invocation
                    SeatdCommandResult(0, "", "")
                },
            ),
        ) { error("direct launch starts no seat") }

        val code = rig.command.run(listOf("claude", "--direct", "-p", "hi", "--output-format", "text"))
        assertEquals(0, code)
        assertEquals(1, directCalls.size)
        assertEquals("claude-splice", directCalls[0].env["SPLICE_HEAD"])
        assertEquals(listOf("-p", "hi", "--output-format", "text"), directCalls[0].args)
    }

    @Test
    fun `peer lookup unavailable warns without failing detached launch`(@TempDir tmp: Path) {
        val rig = createRig(
            tmp,
            RigOptions(lookupOutcome = PeerLookupOutcome.Unavailable("daemon offline")),
        ) { SeatdCommandResult(0, """{"ok":true,"result":{"pid":99}}""", "") }

        assertEquals(0, rig.command.run(listOf("claude", "--name", "solo", "--detach")))
        assertTrue(rig.stdout.single().contains("seat=solo") && rig.stdout.single().contains("peer=solo(unavailable)"))
        assertTrue(rig.stderr.single().contains("daemon offline"))
    }

    @Test
    fun `exhausted default model warns with working alternatives and still launches`(@TempDir tmp: Path) {
        val availability = fixedAvailability(exhaustedClaudeReport())
        val calls = mutableListOf<SeatdInvocation>()
        val warnRig = createRig(tmp, availability = availability) { invocation ->
            calls += invocation
            SeatdCommandResult(0, """{"ok":true,"result":{"pid":42}}""", "")
        }

        assertEquals(0, warnRig.command.run(listOf("claude", "--name", "w1", "--detach", "--json")))
        assertEquals(1, calls.size)
        val stderrMsg = warnRig.stderr.single()
        assertTrue(stderrMsg.contains("claude-opus-5-5") && stderrMsg.contains("0 of 6 logins open"), stderrMsg)
        assertTrue(stderrMsg.contains("try --model claude-codex--gpt-6.2-sol"), stderrMsg)
        val doc = Json.parseToJsonElement(warnRig.stdout.single()).jsonObject
        assertTrue(doc["ok"]!!.jsonPrimitive.boolean)
        assertTrue(JsonScalars.str(doc, "availabilityWarning").orEmpty().contains("0 of 6 logins open"))
        assertEquals(
            listOf("claude-codex--gpt-6.2-sol"),
            doc.getValue("availableModels").jsonArray.mapNotNull(JsonScalars::str),
        )
    }

    @Test
    fun `fail-if-exhausted refuses launch before starting seatd and emits json warning`(@TempDir tmp: Path) {
        val failRig = createRig(tmp, availability = fixedAvailability(exhaustedClaudeReport())) {
            error("seatd must not start when --fail-if-exhausted trips")
        }
        val failArgs = listOf(
            "claude",
            "--name",
            "w2",
            "--model",
            "claude-opus-5-5",
            "--detach",
            "--json",
            "--fail-if-exhausted",
        )

        assertEquals(1, failRig.command.run(failArgs))
        val refusal = Json.parseToJsonElement(failRig.stdout.single()).jsonObject
        assertFalse(refusal["ok"]!!.jsonPrimitive.boolean)
        assertTrue(JsonScalars.str(refusal, "availabilityWarning").orEmpty().contains("claude-opus-5-5"))
        assertEquals(
            listOf("claude-codex--gpt-6.2-sol"),
            refusal.getValue("availableModels").jsonArray.mapNotNull(JsonScalars::str),
        )
    }

    private fun exhaustedClaudeReport(): AvailabilityReport = AvailabilityReport(
        providers = listOf(
            ProviderAvailability(
                provider = "claude",
                status = AvailabilityStatus.EXHAUSTED,
                counts = AccountCounts(0, 6),
                models = ProviderModelAvailability(),
                earliestResetEpochSeconds = 1_800_086_400L,
                reason = "0 of 6 logins open · 7d at 100%, resets Jan 16, 8:00 AM UTC",
            ),
            ProviderAvailability(
                provider = "codex",
                status = AvailabilityStatus.AVAILABLE,
                counts = AccountCounts(1, 2),
                models = ProviderModelAvailability(readyModels = listOf("claude-codex--gpt-6.2-sol")),
                earliestResetEpochSeconds = null,
                reason = "1 of 2 logins open (Work, 7d 41%)",
            ),
        ),
        availableModels = listOf("claude-codex--gpt-6.2-sol"),
        unavailableProviders = listOf(
            UnavailableProvider(
                provider = "claude",
                status = AvailabilityStatus.EXHAUSTED,
                earliestResetEpochSeconds = 1_800_086_400L,
                reason = "0 of 6 logins open · 7d at 100%, resets Jan 16, 8:00 AM UTC",
            ),
        ),
        defaultModel = "claude-opus-5-5",
    )

    private fun fixedAvailability(report: AvailabilityReport): AvailabilitySource = object : AvailabilitySource {
        override fun read(): AvailabilityReport = report
    }

    private data class RigOptions(
        val seatdPresent: Boolean = true,
        val claudeOnPathIsSplice: Boolean = true,
        val peerCaller: Boolean = false,
        val knownProfiles: Set<String> = emptySet(),
        val lookupOutcome: PeerLookupOutcome = PeerLookupOutcome.Pending,
        val sendOutcomes: ArrayDeque<PeerSendOutcome> = ArrayDeque(),
        val directRunner: SeatdRunner = SeatdRunner { SeatdCommandResult(0, "", "") },
    )

    private data class TestRig(
        val command: LaunchCommand,
        val stdout: MutableList<String>,
        val stderr: MutableList<String>,
        val sentPeerBriefs: MutableList<Pair<String, String>>,
        val pauses: MutableList<Long>,
    )

    private fun createRig(
        tmp: Path,
        options: RigOptions = RigOptions(),
        availability: AvailabilitySource = NoAvailability,
        seatdRunner: SeatdRunner,
    ): TestRig {
        val stdout = mutableListOf<String>()
        val stderr = mutableListOf<String>()
        val sentBriefs = mutableListOf<Pair<String, String>>()
        val pauses = mutableListOf<Long>()
        val shimPath = tmp.resolve("share/splice/splice-launch")
        val seatdPath = if (options.seatdPresent) tmp.resolve("seatd") else null
        val deps = LaunchDependencies(
            seatd = SeatdCli(
                object : SeatdLocator {
                    override fun find(): Path? = seatdPath
                },
                seatdRunner,
            ),
            peers = object : SessionPeerBridge {
                override fun lookup(name: String): PeerLookupOutcome = options.lookupOutcome

                override fun sendAsPeer(target: String, text: String): PeerSendOutcome {
                    sentBriefs += target to text
                    return options.sendOutcomes.removeFirstOrNull() ?: PeerSendOutcome.Failed("no reply")
                }

                override fun revoke(name: String): PeerBridgeOutcome = PeerBridgeOutcome.Ok
            },
            profiles = object : LaunchProfileLookup {
                override fun knownProfiles(): Set<String> = options.knownProfiles
            },
            names = object : SeatNameGenerator {
                override fun generate(workDir: Path): String = "auto-seat"
            },
            shims = object : ShimLocator {
                override fun expectedPath(): Path = shimPath
                override fun find(): Path = shimPath
                override fun claudeOnPathIsSplice(): Boolean = options.claudeOnPathIsSplice
            },
            runtime = LaunchRuntime(
                directRunner = options.directRunner,
                defaultWorkDir = tmp.toAbsolutePath().normalize(),
                caller = object : CallerIdentity {
                    override fun isPeerBound(): Boolean = options.peerCaller
                },
                pause = object : PeerWaitPause {
                    override fun pauseMs(ms: Long) {
                        pauses += ms
                    }
                },
            ),
            availability = availability,
        )
        val command = LaunchCommand(
            out = TerminalOutput(stdout::add),
            err = TerminalOutput(stderr::add),
            desktop = { error("this test launches no Desktop") },
            deps = deps,
        )
        return TestRig(command, stdout, stderr, sentBriefs, pauses)
    }
}
