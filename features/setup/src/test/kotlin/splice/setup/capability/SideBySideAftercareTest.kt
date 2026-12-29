// Upgrade aftercare installs `claude-splice` side-by-side without touching `~/.claude` or a foreign file,
// and `ClaudeLaneLook` points unwrapped users to `claude-splice` without nagging to wrap default `claude`.
package splice.setup.capability

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.terminal.TerminalOutput
import splice.core.topology.Topology
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.desktop.lane.ClaudeLaneLook
import splice.lifecycle.seatd.SeatdRehearsal
import splice.lifecycle.upgrade.aftercare.AftercareStep
import splice.storage.config.StatePaths
import splice.storage.retired.CommandRetirement
import splice.storage.retired.CommandRetirements
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import kotlin.io.path.isSymbolicLink
import kotlin.io.path.readSymbolicLink

class SideBySideAftercareTest {
    @Test
    fun `upgrade aftercare links claude-splice without touching default claude or user claude dir`(
        @TempDir home: Path,
    ) {
        UserHome.within(home) {
            val env = EnvReader { null }
            val share = Files.createDirectories(home.resolve(".local/share/splice"))
            val shim = Files.writeString(share.resolve("splice-launch"), "#!/bin/sh\n")
            shim.toFile().setExecutable(true)
            val lines = mutableListOf<String>()

            CapabilityAftercare(
                env,
                AftercareStep { emptyList() },
                seatd = SeatdRehearsal(env).installer(),
                osName = "Linux",
            ).aftercare(TerminalOutput { lines += it }).run(auto = false)

            val link = home.resolve(".local/bin/claude-splice")
            assertTrue(link.isSymbolicLink(), "claude-splice should be linked by aftercare: $lines")
            assertEquals(shim, link.readSymbolicLink())
            assertTrue(
                lines.any { "claude-splice is installed" in it && "existing settings, MCPs, skills" in it },
                "$lines",
            )
            assertFalse(Files.exists(home.resolve(".local/bin/claude"), NOFOLLOW_LINKS))
            assertFalse(Files.exists(home.resolve(".claude/settings.json"), NOFOLLOW_LINKS))
            assertFalse(Files.exists(home.resolve(".claude/commands/login.md"), NOFOLLOW_LINKS))
        }
    }

    @Test
    fun `upgrade aftercare leaves a foreign claude-splice untouched`(@TempDir home: Path) {
        UserHome.within(home) {
            val env = EnvReader { null }
            val share = Files.createDirectories(home.resolve(".local/share/splice"))
            Files.writeString(share.resolve("splice-launch"), "#!/bin/sh\n").toFile().setExecutable(true)
            val bin = Files.createDirectories(home.resolve(".local/bin"))
            val foreign = Files.writeString(bin.resolve("claude-splice"), "#!/bin/sh\necho mine\n")

            CapabilityAftercare(
                env,
                AftercareStep { emptyList() },
                seatd = SeatdRehearsal(env).installer(),
                osName = "Linux",
            ).aftercare(TerminalOutput { }).run(auto = false)

            assertFalse(foreign.isSymbolicLink())
            assertEquals("#!/bin/sh\necho mine\n", Files.readString(foreign))
        }
    }

    @Test
    fun `doctor lane reading points unwrapped installs to claude-splice without nagging to wrap claude`(
        @TempDir home: Path,
    ) {
        UserHome.within(home) {
            val reading = ClaudeLaneLook(
                Topology(),
                StatePaths(envReader = EnvReader { null }),
                LogSink { },
                claudeWrapped = false,
            ).reading()

            assertTrue(reading.onDoor)
            assertTrue("claude-splice" in reading.said, reading.said)
            assertTrue("claude on PATH stays untouched" in reading.said, reading.said)
            assertEquals(null, reading.fix)
        }
    }

    @Test
    fun `upgrade aftercare respects explicit claude-splice retirement`(@TempDir home: Path) {
        UserHome.within(home) {
            val env = EnvReader { null }
            val share = Files.createDirectories(home.resolve(".local/share/splice"))
            Files.writeString(share.resolve("splice-launch"), "#!/bin/sh\n").toFile().setExecutable(true)
            val stateDir = StatePaths(envReader = env).stateDir
            CommandRetirements(stateDir).retire(
                CommandRetirement("claude-splice", "claude-splice", null, backup = "backup-1"),
            )

            CapabilityAftercare(
                env,
                AftercareStep { emptyList() },
                seatd = SeatdRehearsal(env).installer(),
                osName = "Linux",
            ).aftercare(TerminalOutput { }).run(auto = false)

            assertFalse(Files.exists(home.resolve(".local/bin/claude-splice"), NOFOLLOW_LINKS))
        }
    }

    @Test
    fun `upgrade aftercare surfaces claude-splice link failure with splice launch claude alternative`(
        @TempDir home: Path,
    ) {
        UserHome.within(home) {
            val env = EnvReader { null }
            val lines = mutableListOf<String>()

            CapabilityAftercare(
                env,
                AftercareStep { emptyList() },
                seatd = SeatdRehearsal(env).installer(),
                osName = "Linux",
            ).aftercare(TerminalOutput { lines += it }).run(auto = false)

            assertTrue(
                lines.any { "could not link claude-splice" in it && "splice launch claude" in it },
                "$lines",
            )
        }
    }
}
