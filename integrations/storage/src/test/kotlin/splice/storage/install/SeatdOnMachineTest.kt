package splice.storage.install

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.storage.config.InstallPaths
import java.nio.file.Files
import java.nio.file.Path

class SeatdOnMachineTest(@param:TempDir private val tmp: Path) {
    private val home = tmp.resolve("home")
    private val share = tmp.resolve("share")
    private val bin = home.resolve(".local/bin")
    private val onPath = tmp.resolve("usr-bin")
    private val env = EnvReader { key ->
        when (key) {
            "HOME" -> home.toString()
            "SPLICE_SHARE_DIR" -> share.toString()
            "SPLICE_BIN_DIR" -> bin.toString()
            "SPLICE_SYSTEM_ROOT" -> tmp.resolve("sysroot").toString()
            "PATH" -> onPath.toString()
            else -> null
        }
    }
    private val pinned = checkNotNull(InstallPaths(envReader = env).seatdBin)

    @Test
    fun `a machine with no seatd has none, and its launchers are laid for where splice's copy will land`() {
        assertNull(SeatdOnMachine(env).find())
        assertEquals(pinned.resolveSibling("seatd-pipe"), SeatdOnMachine(env).launcherPipe())
    }

    @Test
    fun `probing absent home and share paths leaves no handled failure`() {
        val absentHome = Path.of("/nonexistent-splice-test-home")
        val absentShare = Path.of("/nonexistent-splice-test-share")
        val probeEnv = EnvReader { key ->
            when (key) {
                "HOME" -> absentHome.toString()
                "SPLICE_SHARE_DIR" -> absentShare.toString()
                "SPLICE_BIN_DIR" -> absentHome.resolve(".local/bin").toString()
                "PATH" -> "/usr/bin"
                else -> null
            }
        }
        val before = HandledFailures.totalCount()

        assertNull(SeatdOnMachine(probeEnv).find())
        assertEquals(before, HandledFailures.totalCount())
    }

    @Test
    fun `a PATH entry the filesystem cannot spell is still recorded as a handled failure`() {
        val malformedEnv = EnvReader { key ->
            when (key) {
                "HOME" -> home.toString()
                "SPLICE_SHARE_DIR" -> share.toString()
                "SPLICE_BIN_DIR" -> bin.toString()
                "PATH" -> "bad\u0000entry"
                else -> null
            }
        }
        val before = HandledFailures.totalCount()

        assertNull(SeatdOnMachine(malformedEnv).find())
        assertEquals(before + 1, HandledFailures.totalCount())
        assertEquals("seatd_on_machine.path_entry", HandledFailures.recent().last().operation)
    }

    @Test
    fun `a seatd the person installed themselves is the one this machine runs, even beside splice's copy`() {
        install(pinned.parent)
        val theirs = install(tmp.resolve("lib/seatd"))
        Files.createDirectories(bin)
        val linked = Files.createSymbolicLink(bin.resolve("seatd"), theirs)
        Files.createSymbolicLink(bin.resolve("seatd-pipe"), theirs.resolveSibling("seatd-pipe"))

        val found = checkNotNull(SeatdOnMachine(env).find())

        assertEquals(linked, found.seatd)
        assertEquals(theirs.toRealPath(), found.pipe.toRealPath())
        assertFalse(found.ours)
        assertNull(found.version)
        assertEquals(found.pipe, SeatdOnMachine(env).launcherPipe())
    }

    @Test
    fun `a seatd-pipe another install left in the bin folder is not taken for splice's`() {
        val ours = install(pinned.parent)
        Files.createDirectories(bin)
        Files.createSymbolicLink(bin.resolve("seatd"), ours)
        program(bin.resolve("seatd-pipe"))

        val found = checkNotNull(SeatdOnMachine(env).find())

        assertTrue(found.ours)
        assertEquals(ours.toRealPath(), found.pipe.toRealPath())
    }

    @Test
    fun `while an older copy of splice's is the one on the PATH, launchers name this release's place`() {
        val older = install(share.resolve("seatd/0.0.9"))
        Files.createDirectories(bin)
        Files.createSymbolicLink(bin.resolve("seatd"), older)

        assertEquals("0.0.9", SeatdOnMachine(env).find()?.version)
        assertEquals(pinned.resolveSibling("seatd-pipe"), SeatdOnMachine(env).launcherPipe())
    }

    @Test
    fun `the newest of splice's older copies is the one with the greater number, not the later text`() {
        install(share.resolve("seatd/0.0.9"))
        install(share.resolve("seatd/0.0.10"))

        assertEquals("0.0.10", SeatdOnMachine(env).find()?.version)
    }

    @Test
    fun `splice's own copy is found where it was installed, and through the link splice put on the PATH`() {
        val ours = install(pinned.parent)
        val version = pinned.parent.fileName.toString()

        val direct = checkNotNull(SeatdOnMachine(env).find())
        assertEquals(ours, direct.seatd)
        assertTrue(direct.ours)
        assertEquals(version, direct.version)

        Files.createDirectories(bin)
        val linked = Files.createSymbolicLink(bin.resolve("seatd"), ours)
        val through = checkNotNull(SeatdOnMachine(env).find())
        assertEquals(linked, through.seatd)
        assertEquals(ours.toRealPath(), through.pipe.toRealPath())
        assertTrue(through.ours)
        assertEquals(version, through.version)
    }

    @Test
    fun `an older copy of splice's still runs when this release's is not installed yet`() {
        val older = install(share.resolve("seatd/0.0.9"))

        val found = checkNotNull(SeatdOnMachine(env).find())

        assertEquals(older, found.seatd)
        assertTrue(found.ours)
        assertEquals("0.0.9", found.version)
    }

    @Test
    fun `another program named seatd, with no seatd-pipe beside it, is not taken for seatd`() {
        program(onPath.resolve("seatd"))
        assertNull(SeatdOnMachine(env).find())

        val ours = install(pinned.parent)
        assertEquals(ours, SeatdOnMachine(env).find()?.seatd)
    }

    @Test
    fun `a store that is a link is not read as splice's own`() {
        val elsewhere = tmp.resolve("elsewhere")
        install(elsewhere.resolve(pinned.parent.fileName))
        Files.createDirectories(share)
        Files.createSymbolicLink(share.resolve("seatd"), elsewhere)

        assertNull(SeatdOnMachine(env).find())
    }

    @Test
    fun `minimal daemon PATH still finds external seatd in canonical homebrew or user bin dirs`() {
        val sysRoot = tmp.resolve("sysroot")
        val brewSeatd = install(sysRoot.resolve("opt/homebrew/bin"))
        val daemonEnv = EnvReader { key ->
            when (key) {
                "HOME" -> home.toString()
                "SPLICE_SHARE_DIR" -> share.toString()
                "SPLICE_BIN_DIR" -> bin.toString()
                "SPLICE_SYSTEM_ROOT" -> sysRoot.toString()
                "PATH" -> "/usr/bin:/bin"
                else -> null
            }
        }

        val found = checkNotNull(SeatdOnMachine(daemonEnv).find())
        assertEquals(brewSeatd, found.seatd)
        assertFalse(found.ours)
    }

    /** A seatd as its release lays it: the program, and `seatd-pipe` as a link to it. */
    private fun install(dir: Path): Path {
        val seatd = program(dir.resolve("seatd"))
        Files.createSymbolicLink(dir.resolve("seatd-pipe"), Path.of("seatd"))
        return seatd
    }

    private fun program(file: Path): Path {
        Files.createDirectories(file.parent)
        Files.writeString(file, "#!/bin/sh\nexit 0\n")
        file.toFile().setExecutable(true)
        return file
    }
}
