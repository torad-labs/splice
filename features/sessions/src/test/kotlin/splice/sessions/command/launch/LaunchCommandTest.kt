package splice.sessions.command.launch

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.terminal.TerminalOutput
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
    fun `peer lookup unavailable warns without failing detached launch`(@TempDir tmp: Path) {
        val rig = createRig(
            tmp,
            RigOptions(lookupOutcome = PeerLookupOutcome.Unavailable("daemon offline")),
        ) { SeatdCommandResult(0, """{"ok":true,"result":{"pid":99}}""", "") }

        assertEquals(0, rig.command.run(listOf("claude", "--name", "solo", "--detach")))
        assertTrue(rig.stdout.single().contains("seat=solo") && rig.stdout.single().contains("peer=solo(unavailable)"))
        assertTrue(rig.stderr.single().contains("daemon offline"))
    }

    private data class RigOptions(
        val seatdPresent: Boolean = true,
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
                override fun claudeOnPathIsSplice(): Boolean = true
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
