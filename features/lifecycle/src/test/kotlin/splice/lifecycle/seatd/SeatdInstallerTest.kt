package splice.lifecycle.seatd

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import splice.core.GATEWAY_VERSION
import splice.core.config.UserHome
import splice.core.install.HostSystem
import splice.core.util.EnvReader
import splice.lifecycle.upgrade.UpgradeFetch
import splice.lifecycle.upgrade.UpgradeFetchFailed
import splice.storage.install.seatdPipeRepository
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat

class SeatdInstallerTest(@TempDir scratch: Path) {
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
    private val release = home.resolve("released-splice")
    private val platform = SeatdPlatform()
    private val asset = release.resolve("seatd-3.0.0-${requireNotNull(platform.key())}.tar.gz")
    private val binary = "stand-in executable".toByteArray()
    private val archives = SeatdArchiveFixture(binary, "3.0.0", platform)
    private val archive = archives.bytes()
    private val target = share.resolve("seatd/3.0.0/seatd")
    private val targetPipe = share.resolve("seatd/3.0.0/seatd-pipe")
    private val retry = "splice desktop on"
    private val pin = requireNotNull(SeatdPins.bundled).copy(
        version = "3.0.0",
        platforms = mapOf(requireNotNull(platform.key()) to SeatdAsset(asset.fileName.toString(), sha256(archive))),
    )

    @Test
    fun `a verified download lands the full bundle and links seatd and seat in binDir`() = inHome {
        assertNull(installer.installed(pin, platform))
        publish(archive)

        val result = assertInstanceOf(SeatdInstaller.Result.Installed::class.java, install())

        assertEquals(SeatdInstaller.Location(target, "3.0.0"), result.location)
        assertEquals(result.location, installer.installed(pin, platform))
        assertArrayEquals(binary, Files.readAllBytes(target))
        assertEquals(PosixFilePermissions.fromString("rwxr-xr-x"), Files.getPosixFilePermissions(target))
        assertTrue(Files.isSymbolicLink(targetPipe))
        assertEquals(Path.of("seatd"), Files.readSymbolicLink(targetPipe))
        assertTrue(Files.isExecutable(targetPipe))
        assertEquals(archives.license, Files.readString(target.resolveSibling("LICENSE")))
        assertEquals(archives.notices, Files.readString(target.resolveSibling("THIRD_PARTY_NOTICES.md")))
        val screenLib = if (platform.linux) "libseatd_screen.so" else "libseatd_screen.dylib"
        assertTrue(Files.isRegularFile(target.resolveSibling(screenLib)))
        assertEquals("splice\nsplice setup --update\n", Files.readString(target.resolveSibling(".managed-by")))
        assertEquals(target, Files.readSymbolicLink(bin.resolve("seatd")))
        assertEquals(target.resolveSibling("seat"), Files.readSymbolicLink(bin.resolve("seat")))
    }

    @Test
    fun `binDir symlinks update splice-owned links without overwriting user-managed installs`() = inHome {
        Files.createDirectories(bin)
        val userManaged = home.resolve(".local/lib/seatd/seatd")
        Files.createDirectories(userManaged.parent)
        Files.writeString(userManaged, "user-managed")
        Files.createSymbolicLink(bin.resolve("seatd"), userManaged)

        val oldSpliceSeat = share.resolve("seatd/2.0.0/seat")
        Files.createDirectories(oldSpliceSeat.parent)
        Files.createSymbolicLink(bin.resolve("seat"), oldSpliceSeat)

        publish(archive)
        assertInstanceOf(SeatdInstaller.Result.Installed::class.java, install())

        assertEquals(userManaged, Files.readSymbolicLink(bin.resolve("seatd")))
        assertEquals(target.resolveSibling("seat"), Files.readSymbolicLink(bin.resolve("seat")))
    }

    @Test
    fun `a full install atomically replaces an older slim seatd-pipe directory of the same version`() = inHome {
        val legacyPipe = share.resolve("seatd/3.0.0/seatd-pipe")
        Files.createDirectories(legacyPipe.parent)
        Files.writeString(legacyPipe, "legacy slim")
        Files.setPosixFilePermissions(legacyPipe, PosixFilePermissions.fromString("rwxr-xr-x"))
        assertNull(installer.installed(pin, platform))
        assertTrue(installer.hasInstallation())

        publish(archive)
        val result = assertInstanceOf(SeatdInstaller.Result.Installed::class.java, install())

        assertEquals(SeatdInstaller.Location(target, "3.0.0"), result.location)
        assertTrue(Files.isSymbolicLink(legacyPipe))
        assertEquals(Path.of("seatd"), Files.readSymbolicLink(legacyPipe))
    }

    @Test
    fun `the pinned asset installs from the running Splice version's release`() = inHome {
        val bundled = requireNotNull(SeatdPins.bundled)
        val staged = System.getProperty("splice.seatdRehearsalDist")?.let(Path::of)
        val sums = staged?.let {
            Files.readAllLines(it.resolve("sha256sums.txt")).associate { line ->
                val (sum, name) = line.split("  ", limit = 2)
                name to sum
            }
        }
        val bundledArchive = SeatdArchiveFixture(binary, bundled.version, platform).bytes()
        val reviewedAssets = bundled.platforms.mapValues { (_, row) ->
            row.copy(sha256 = sums?.getValue(row.asset) ?: sha256(bundledArchive))
        }
        val reviewed = bundled.copy(platforms = reviewedAssets)
        val row = reviewed.platforms.getValue(requireNotNull(platform.key()))
        val bytes = staged?.let { Files.readAllBytes(it.resolve(row.asset)) } ?: bundledArchive
        val fetch = UpgradeFetch { url ->
            assertEquals("https://splice.torad.ai/download/v$GATEWAY_VERSION/${row.asset}", url)
            bytes
        }

        val result = installer.install(reviewed, platform, retry, fetch)
        val installed = assertInstanceOf(SeatdInstaller.Result.Installed::class.java, result)
        val path = share.resolve("seatd/${bundled.version}/seatd")
        assertEquals(SeatdInstaller.Location(path, bundled.version), installed.location)
        assertTrue(Files.isExecutable(path))
        assertTrue(Files.isExecutable(path.resolveSibling("seatd-pipe")))
    }

    @Test
    fun `SPLICE_RELEASE_BASE_URL redirects seatd downloads to the mirror base`() = inHome {
        val mirrorBase = "http://127.0.0.1:41999/v$GATEWAY_VERSION"
        val mirrorInstaller = SeatdInstaller(
            EnvReader { key ->
                when (key) {
                    "SPLICE_SHARE_DIR" -> share.toString()
                    "SPLICE_BIN_DIR" -> bin.toString()
                    "SPLICE_RELEASE_BASE_URL" -> "$mirrorBase/"
                    else -> null
                }
            },
        )
        var requestedUrl: String? = null
        val fetch = UpgradeFetch { url ->
            requestedUrl = url
            archive
        }

        val result = mirrorInstaller.install(pin, platform, retry, fetch)

        assertInstanceOf(SeatdInstaller.Result.Installed::class.java, result)
        assertEquals("$mirrorBase/${asset.fileName}", requestedUrl)
    }

    @Test
    fun `a checksum mismatch never lands and tells the person how to retry`() = inHome {
        publish("wrong bytes".toByteArray())

        failed(install(), SeatdInstaller.Failure.CHECKSUM_MISMATCH, "checksum", retry)
        assertFalse(Files.exists(target.parent))
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "path traversal",
            "nested traversal",
            "absolute path",
            "wrong prefix",
            "symlink escape",
            "unexpected symlink",
            "wrong platform file",
            "device",
            "extra file",
            "missing program",
            "missing pipe symlink",
            "pax metadata",
        ],
    )
    fun `a verified archive with an invalid inventory installs nothing`(kind: String) = inHome {
        val bytes = archives.bytes(kind)
        val edited = pin.copy(platforms = pin.platforms.mapValues { (_, row) -> row.copy(sha256 = sha256(bytes)) })
        publish(bytes)

        val result = assertInstanceOf(
            SeatdInstaller.Result.Failed::class.java,
            installer.install(edited, platform, retry, releaseAsset()),
        )
        assertEquals(SeatdInstaller.Failure.INVALID_ARCHIVE, result.kind)
        assertTrue(result.message.contains("archive"), result.message)
        assertTrue(result.message.contains("Nothing was installed"), result.message)
        assertFalse(Files.exists(target.parent))
        assertFalse(Files.exists(share.resolve("seatd/x")))
    }

    @Test
    fun `a missing exact release directs source builds to a released Splice without falling back`() = inHome {
        failed(
            install(),
            SeatdInstaller.Failure.DOWNLOAD_FAILED,
            "No published Splice $GATEWAY_VERSION release with seatd",
            "Install a released Splice",
            "https://splice.torad.ai/download",
            retry,
        )
        assertFalse(Files.exists(target))
    }

    @Test
    fun `a network failure gives retry advice without exposing its exception`() = inHome {
        val fetch = UpgradeFetch { throw UpgradeFetchFailed("internal transport detail") }
        val result = installer.install(pin, platform, retry, fetch)
        failed(result, SeatdInstaller.Failure.DOWNLOAD_FAILED, "connection", retry)
        assertFalse(assertInstanceOf(SeatdInstaller.Result.Failed::class.java, result).message.contains("internal"))
        assertFalse(Files.exists(target))
    }

    @Test
    fun `an unwritable version folder is named with the way to retry`() = inHome {
        publish(archive)
        val folder = Files.createDirectories(target.parent.parent)
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("r-x------"))
        try {
            assumeFalse(Files.isWritable(folder), "This test needs a user subject to directory permissions.")
            failed(install(), SeatdInstaller.Failure.NOT_WRITABLE, folder.toString(), retry)
            assertFalse(Files.exists(target.parent))
        } finally {
            Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"))
        }
    }

    @Test
    fun `an unreleased version refuses without creating an install folder`() = inHome {
        val placeholder = pin.copy(version = "0.0.0-unreleased")

        failed(
            installer.install(
                placeholder,
                platform,
                retry,
                UpgradeFetch { error("An unreleased pin must not download") },
            ),
            SeatdInstaller.Failure.NO_REVIEWED_RELEASE,
            "No reviewed seatd release is pinned yet",
            seatdPipeRepository,
        )
        assertNull(installer.installed(placeholder, platform))
        assertFalse(Files.exists(share))
    }

    @Test
    fun `the shipped pin determines which local executable is reported`() = inHome {
        val bundled = requireNotNull(SeatdPins.bundled)
        assertNull(installer.installed())
        val path = version(bundled.version)

        assertEquals(path, installer.installed()?.path)
        assertFalse(installer.current())
        assertTrue(installer.hasInstallation())
    }

    @Test
    fun `a symlinked seatd root is never reported as installed`() = inHome {
        val realRoot = Files.createDirectories(home.resolve("real-seatd"))
        val dir = Files.createDirectories(realRoot.resolve("3.0.0"))
        val binFile = Files.write(dir.resolve("seatd"), binary)
        Files.setPosixFilePermissions(binFile, PosixFilePermissions.fromString("rwxr-xr-x"))
        Files.createSymbolicLink(dir.resolve("seatd-pipe"), Path.of("seatd"))
        Files.createDirectories(share)
        Files.createSymbolicLink(share.resolve("seatd"), realRoot)

        assertNull(installer.installed(pin, platform))
        assertFalse(installer.hasInstallation())
    }

    @Test
    fun `a release with placeholder checksums refuses before it can fetch anything`() = inHome {
        val unreviewed = "0".repeat(64)
        val placeholder = pin.copy(platforms = pin.platforms.mapValues { (_, row) -> row.copy(sha256 = unreviewed) })

        failed(
            installer.install(placeholder, platform, retry, UpgradeFetch { error("A placeholder must not download") }),
            SeatdInstaller.Failure.NO_REVIEWED_RELEASE,
            "No reviewed seatd release is pinned yet",
        )
        assertFalse(Files.exists(share))
    }

    @Test
    fun `an unsupported platform gets a clear refusal without creating an install folder`() = inHome {
        failed(
            installer.install(pin, SeatdPlatform(HostSystem("Windows 11", "AMD64")), retry),
            SeatdInstaller.Failure.UNSUPPORTED_PLATFORM,
            "Windows 11 (AMD64)",
            seatdPipeRepository,
        )
        assertFalse(Files.exists(share))
    }

    @Test
    fun `a full same-version refresh switches launchers and saves their original siblings together`() = inHome {
        val old = "original executable".toByteArray()
        val screen = if (platform.linux) "libseatd_screen.so" else "libseatd_screen.dylib"
        Files.write(version("3.0.0"), old)
        Files.writeString(target.resolveSibling(screen), "original library")
        Files.createDirectories(bin)
        Files.createSymbolicLink(bin.resolve("seatd"), target)
        Files.createSymbolicLink(bin.resolve("seat"), target.resolveSibling("seat"))
        publish(archive)

        Files.newInputStream(target).use { running ->
            assertInstanceOf(SeatdInstaller.Result.Installed::class.java, install())
            assertArrayEquals(old, running.readAllBytes())
        }
        for (path in listOf(target, targetPipe, bin.resolve("seat"), bin.resolve("seatd"))) {
            assertArrayEquals(binary, Files.readAllBytes(path))
        }
        assertEquals("fixture $screen\n", Files.readString(target.resolveSibling(screen)))
        val previous = Files.list(share.resolve("seatd/.rollback")).use { it.toList().single() }
        assertArrayEquals(old, Files.readAllBytes(previous.resolve("seatd-pipe")))
        assertEquals("original library", Files.readString(previous.resolve(screen)))
    }

    @Test
    fun `an installed pinned version is kept without downloading or pruning again`() = inHome {
        publish(archive)
        assertInstanceOf(SeatdInstaller.Result.Installed::class.java, install())
        val existing = version("1.0.0")

        val offline = UpgradeFetch { error("Matching archive must be usable offline") }
        val result = assertInstanceOf(
            SeatdInstaller.Result.AlreadyInstalled::class.java,
            installer.install(pin, platform, retry, offline),
        )

        assertEquals(SeatdInstaller.Location(target, "3.0.0"), result.location)
        assertArrayEquals(binary, Files.readAllBytes(target))
        assertTrue(Files.exists(existing))
    }

    @Test
    fun `an install prunes inactive old versions but keeps rollback and a running older version`() = inHome {
        val rollback = version("2.10.0")
        val stale = version("2.9.0")
        val newer = version("4.0.0")
        val running = share.resolve("seatd/1.0.0/seatd")
        Files.createDirectories(running.parent)
        val session = startSession(running)
        try {
            val reply = session.inputStream.bufferedReader()
            assertEquals("ready", reply.readLine())
            publish(archive)

            // Inspect the real running executable, not unrelated companions sharing this Linux host.
            val proc = Files.createDirectory(home.resolve("proc"))
            if (platform.linux) {
                val pid = session.pid().toString()
                Files.createSymbolicLink(proc.resolve(pid), platform.procRoot.resolve(pid))
            }
            val result = installer.install(pin, SeatdPlatform(procRoot = proc), retry, releaseAsset())
            assertInstanceOf(SeatdInstaller.Result.Installed::class.java, result)
            assertTrue(Files.exists(rollback))
            assertFalse(Files.exists(stale.parent))
            assertTrue(Files.exists(newer))
            assertTrue(Files.exists(running))
            assertTrue(session.isAlive)
            session.outputStream.bufferedWriter().use { it.newLine() }
            assertEquals("1.0.0", reply.readLine())
            assertEquals(0, session.waitFor())
        } finally {
            session.destroyForcibly().waitFor()
        }
    }

    private fun startSession(path: Path): Process {
        // Compile a real executable: system sleep may be a multicall binary or restricted to its original location.
        val build = ProcessBuilder("cc", "-x", "c", "-", "-o", path.toString()).redirectErrorStream(true).start()
        build.outputStream.bufferedWriter().use {
            it.write(
                """
                #include <stdio.h>
                int main(void) {
                    puts("ready");
                    fflush(stdout);
                    if (getchar() == EOF) return 1;
                    puts("1.0.0");
                    return 0;
                }
                """.trimIndent(),
            )
        }
        val diagnostics = build.inputStream.bufferedReader().use { it.readText() }
        assertEquals(0, build.waitFor(), diagnostics)
        return ProcessBuilder(path.toString()).start()
    }

    private fun inHome(body: () -> Unit) = UserHome.within(home, body)

    private fun install(): SeatdInstaller.Result = installer.install(pin, platform, retry, releaseAsset())

    private fun releaseAsset(): UpgradeFetch = UpgradeFetch { url ->
        assertEquals("https://splice.torad.ai/download/v$GATEWAY_VERSION/${asset.fileName}", url)
        if (Files.exists(asset)) Files.readAllBytes(asset) else null
    }

    private fun sha256(bytes: ByteArray): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))

    private fun publish(bytes: ByteArray) {
        Files.createDirectories(release)
        Files.write(asset, bytes)
    }

    private fun version(version: String): Path {
        val dir = share.resolve("seatd/$version")
        Files.createDirectories(dir)
        val binPath = Files.write(dir.resolve("seatd"), binary)
        Files.setPosixFilePermissions(binPath, PosixFilePermissions.fromString("rwxr-xr-x"))
        Files.createSymbolicLink(dir.resolve("seatd-pipe"), Path.of("seatd"))
        Files.createSymbolicLink(dir.resolve("seat"), Path.of("seatd"))
        return binPath
    }

    private fun failed(result: SeatdInstaller.Result, kind: SeatdInstaller.Failure, vararg words: String) {
        val failure = assertInstanceOf(SeatdInstaller.Result.Failed::class.java, result)
        assertEquals(kind, failure.kind)
        words.forEach { assertTrue(failure.message.contains(it), failure.message) }
    }
}
