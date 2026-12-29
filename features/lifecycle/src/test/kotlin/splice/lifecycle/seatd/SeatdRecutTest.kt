package splice.lifecycle.seatd

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.config.UserHome
import splice.core.util.EnvReader
import splice.lifecycle.upgrade.UpgradeFetch
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat
import java.util.concurrent.atomic.AtomicReference

class SeatdRecutTest(@TempDir scratch: Path) {
    private val home = scratch
    private val share = home.resolve("share with spaces")
    private val bin = home.resolve("local bin")
    private val installer = SeatdInstaller(
        EnvReader { key ->
            when (key) {
                "SPLICE_SHARE_DIR" -> share.toString()
                "SPLICE_BIN_DIR" -> bin.toString()
                else -> null
            }
        },
    )
    private val platform = SeatdPlatform(procRoot = Files.createDirectory(home.resolve("proc")))
    private val target = share.resolve("seatd/3.0.0/seatd")
    private val readOnly = PosixFilePermissions.fromString("r-x------")
    private val fullAccess = PosixFilePermissions.fromString("rwx------")
    private val pin = requireNotNull(SeatdPins.bundled).copy(
        version = "3.0.0",
        platforms = mapOf(
            requireNotNull(platform.key()) to SeatdAsset(
                "seatd-3.0.0-${requireNotNull(platform.key())}.tar.gz",
                "0".repeat(64),
            ),
        ),
    )

    @Test
    fun `a refused directory exchange keeps the running seatd, names what it could not clean up, then retries`() =
        inHome {
            val root = share.resolve("seatd")
            val original = build("original")
            val replacement = build("replacement")
            assertInstanceOf(SeatdInstaller.Result.Installed::class.java, installFrom(original))
            Files.createDirectories(root.resolve(".rollback"))
            assertEquals("original", launch(target))
            assumeTrue(readOnlyIsEnforced(), "This test needs a user subject to directory permissions.")

            val result = try {
                // The real exchange runs after the download and the filesystem refuses it: the folder that holds
                // the live version stops being writable. Removing the staging folder from it is refused too.
                installFrom(replacement) { Files.setPosixFilePermissions(root, readOnly) }
            } finally {
                Files.setPosixFilePermissions(root, fullAccess)
            }

            val stuck = staging(root).single()
            failed(
                result,
                SeatdInstaller.Failure.ATOMIC_ACTIVATION_FAILED,
                "existing installation was not changed",
                "refused the directory exchange",
                "The temporary seatd download could not be removed from $stuck.",
            )
            assertEquals("original", launch(target))
            assertEquals("original", launch(bin.resolve("seatd")))
            assertTrue(saved(root).isEmpty(), "the unfinished update must not stay behind in the rollback folder")
            assertEquals(SeatdInstaller.Location(target, "3.0.0"), installer.installed(original.pin, platform))
            assertTrue(installer.current(original.pin, platform))
            assertFalse(installer.current(replacement.pin, platform))

            assertInstanceOf(SeatdInstaller.Result.Installed::class.java, installFrom(replacement))
            assertEquals("replacement", launch(target))
            assertEquals(listOf("original"), saved(root).map { launch(it.resolve("seatd")) })
        }

    @Test
    fun `a staging folder that cannot be removed is named in the notice of a successful install`() = inHome {
        val root = share.resolve("seatd")
        assumeTrue(readOnlyIsEnforced(), "This test needs a user subject to directory permissions.")
        val locked = AtomicReference<Path>()

        val result = try {
            installFrom(build("original")) {
                val inside = Files.createDirectory(staging(root).single().resolve("locked"))
                Files.writeString(inside.resolve("held"), "cannot be unlinked from a read-only folder")
                locked.set(inside)
                Files.setPosixFilePermissions(inside, readOnly)
            }
        } finally {
            locked.get()?.let { Files.setPosixFilePermissions(it, fullAccess) }
        }

        val installed = assertInstanceOf(SeatdInstaller.Result.Installed::class.java, result)
        val notice = requireNotNull(installed.cleanupNotice)
        assertTrue(notice.contains("could not be removed from ${staging(root).single()}."), notice)
        assertEquals("original", launch(target))
    }

    @Test
    fun `two replacements in one JVM each switch the launcher and leave the previous one runnable`() = inHome {
        val root = share.resolve("seatd")
        assertInstanceOf(SeatdInstaller.Result.Installed::class.java, installFrom(build("first")))
        assertEquals("first", launch(target))

        // The first replacement loads the exchange from its staging folder, which is gone before the second.
        assertInstanceOf(SeatdInstaller.Result.Installed::class.java, installFrom(build("second")))
        assertEquals("second", launch(target))
        assertEquals("second", launch(bin.resolve("seatd")))
        assertEquals(emptyList<Path>(), staging(root))
        assertEquals(listOf("first"), saved(root).map { launch(it.resolve("seatd")) })

        val third = assertInstanceOf(SeatdInstaller.Result.Installed::class.java, installFrom(build("third")))
        assertNull(third.cleanupNotice)
        assertEquals("third", launch(target))
        assertEquals("third", launch(bin.resolve("seatd")))
        assertEquals(emptyList<Path>(), staging(root))
        assertEquals(listOf("second"), saved(root).map { launch(it.resolve("seatd")) })
    }

    @Test
    fun `a rebuilt version does not ask again for the backup its first install asked for`() = inHome {
        val old = Files.createDirectories(share.resolve("seatd/0.2.0")).resolve("seatd")
        Files.writeString(old, "#!/bin/sh\necho old\n").toFile().setExecutable(true)
        Files.createSymbolicLink(old.resolveSibling("seatd-pipe"), Path.of("seatd"))

        val first = assertInstanceOf(SeatdInstaller.Result.Installed::class.java, installFrom(build("first")))
        assertTrue("0.2.0 can no longer open it" in first.daemonNotice.orEmpty(), first.daemonNotice)
        val second = assertInstanceOf(SeatdInstaller.Result.Installed::class.java, installFrom(build("second")))
        assertNull(second.daemonNotice)
        assertEquals("old", launch(old))
    }

    @Test
    fun `a companion whose executable is hidden keeps even the older rollback runnable`() = inHome {
        assumeTrue(platform.linux)
        val root = share.resolve("seatd")
        val process = Files.createDirectory(platform.procRoot.resolve("123"))
        Files.writeString(process.resolve("comm"), "seatd\n")
        // A non-link makes readSymbolicLink fail without simulating an exited (missing) process.
        Files.createFile(process.resolve("exe"))

        assertInstanceOf(SeatdInstaller.Result.Installed::class.java, installFrom(build("first")))
        assertInstanceOf(SeatdInstaller.Result.Installed::class.java, installFrom(build("second")))
        val third = assertInstanceOf(SeatdInstaller.Result.Installed::class.java, installFrom(build("third")))
        assertEquals("third", launch(target))
        val backups = saved(root).associateBy { launch(it.resolve("seatd")) }
        assertEquals(setOf("first", "second"), backups.keys)
        val notice = requireNotNull(third.cleanupNotice)
        assertTrue(notice.contains("${backups.getValue("first")} (could not verify whether it is in use)"), notice)
        assertFalse(notice.contains(backups.getValue("second").toString()), notice)
    }

    @Test
    fun `an install leaves the commands on a newer seatd that already runs`() = inHome {
        val newer = program(Files.createDirectories(share.resolve("seatd/4.0.0")).resolve("seatd"), "newer")
        Files.createSymbolicLink(newer.resolveSibling("seat"), Path.of("seatd"))
        Files.createDirectories(bin)
        for (name in listOf("seatd", "seat")) {
            Files.createSymbolicLink(bin.resolve(name), newer.resolveSibling(name))
        }
        val pinned = build("pinned")

        assertInstanceOf(SeatdInstaller.Result.Installed::class.java, installFrom(pinned))
        assertEquals(listOf("newer", "newer"), listOf("seatd", "seat").map { launch(bin.resolve(it)) })

        assertInstanceOf(SeatdInstaller.Result.AlreadyInstalled::class.java, installFrom(pinned))
        assertEquals(listOf("newer", "newer"), listOf("seatd", "seat").map { launch(bin.resolve(it)) })
        assertEquals("pinned", launch(target))
    }

    @Test
    fun `a command whose path only looks like it is in the store stays the person's`() = inHome {
        val mine = program(Files.createDirectories(home.resolve("mine/sub")).resolveSibling("seat"), "mine")
        val root = Files.createDirectories(share.resolve("seatd"))
        val jump = Files.createSymbolicLink(root.resolve("jump"), mine.resolveSibling("sub"))
        Files.createDirectories(bin)
        Files.createSymbolicLink(bin.resolve("seat"), Path.of("$jump/../seat"))
        assertEquals("mine", launch(bin.resolve("seat")))

        assertInstanceOf(SeatdInstaller.Result.Installed::class.java, installFrom(build("splice")))

        assertEquals("mine", launch(bin.resolve("seat")))
        assertEquals("splice", launch(bin.resolve("seatd")))
    }

    private fun program(path: Path, prints: String): Path {
        Files.writeString(path, "#!/bin/sh\necho $prints\n")
        return Files.setPosixFilePermissions(path, fullAccess)
    }

    private class Build(val pin: SeatdPin, private val bytes: ByteArray) {
        fun archive(): ByteArray = bytes.copyOf()
    }

    /** A full bundle whose `seatd` prints [program], published as the one 3.0.0 asset. */
    private fun build(program: String): Build {
        val bytes = SeatdArchiveFixture("#!/bin/sh\necho $program\n".toByteArray(), "3.0.0", platform).bytes()
        val sums = pin.platforms.mapValues { (_, row) -> row.copy(sha256 = sha256(bytes)) }
        return Build(pin.copy(platforms = sums), bytes)
    }

    private fun installFrom(build: Build, afterStaging: () -> Unit = {}): SeatdInstaller.Result =
        installer.install(
            build.pin,
            platform,
            UpgradeFetch {
                afterStaging()
                build.archive()
            },
        )

    private fun staging(root: Path): List<Path> = Files.list(root).use { children ->
        children.filter { it.fileName.toString().startsWith(".staging-") }.toList()
    }

    private fun saved(root: Path): List<Path> {
        val folder = root.resolve(".rollback")
        return if (Files.isDirectory(folder)) Files.list(folder).use { it.toList() } else emptyList()
    }

    private fun launch(program: Path): String {
        val process = ProcessBuilder(program.toString()).redirectErrorStream(true).start()
        val output = process.inputStream.bufferedReader().readText().trim()
        assertEquals(0, process.waitFor(), output)
        return output
    }

    private fun readOnlyIsEnforced(): Boolean {
        val probe = Files.createDirectory(home.resolve("read-only-probe"))
        Files.setPosixFilePermissions(probe, readOnly)
        return try {
            !Files.isWritable(probe)
        } finally {
            Files.setPosixFilePermissions(probe, fullAccess)
        }
    }

    private fun inHome(body: () -> Unit) = UserHome.within(home, body)

    private fun sha256(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun failed(result: SeatdInstaller.Result, kind: SeatdInstaller.Failure, vararg words: String) {
        val failure = assertInstanceOf(SeatdInstaller.Result.Failed::class.java, result)
        assertEquals(kind, failure.kind)
        words.forEach { assertTrue(failure.message.contains(it), failure.message) }
    }
}
