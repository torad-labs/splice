// Regression tests for B1: interrupted restore detection/recovery, snapshot refusal while incomplete,
// and fail-closed unreachable/permission/NoSuchBucket handling in folder and bucket snapshot targets.
package splice.server.backup

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertInstanceOf
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import splice.core.topology.ServerBackup
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.server.routes.ServerAnswer
import splice.upstream.codemode.ProcessWaiter
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.atomic.AtomicReference

internal class ServerBackupResilienceTest {
    @TempDir lateinit var work: Path

    private val clock = Clock.fixed(Instant.parse("2026-11-15T12:00:00Z"), ZoneOffset.UTC)
    private val run = BackupRun(Dispatchers.IO, clock, ProcessWaiter(), LogSink {})
    private val noEnv = EnvReader { null }

    @Test
    fun `interrupted mid-restore leaves marker, blocks unsafe boot or backup, and recovers on retry`() = runBlocking {
        val backupDir = Files.createDirectories(work.resolve("backups"))
        val snapshotFiles = sampleSnapshotFiles()
        val originalSnapshot = ServerSnapshotCodec().encode(TAKEN_AT, snapshotFiles)
        val latestPath = writeSnapshot(backupDir, originalSnapshot)

        val stateDir = Files.createDirectories(work.resolve("disk-interrupted"))
        val blocker = blockPeopleWrite(stateDir)

        val config = ServerBackup(to = "file://$backupDir", every = "1h")
        val store = ServerBackupStore(config, stateDir, run)
        assertThrows(IOException::class.java) { store.restoreIfEmpty(noEnv) }
        assertTrue(Files.isRegularFile(stateDir.resolve(KEYS_FILE)), "partial file written before failure")
        assertTrue(Files.isRegularFile(stateDir.resolve(RESTORE_IN_PROGRESS_MARKER)))
        assertFalse(Files.exists(stateDir.resolve("budgets.json")))
        Files.writeString(stateDir.resolve("ledger.jsonl"), "stale-partial-row\n")

        assertRefusesBoot(ServerBackup(to = "file://${work.resolve("missing-volume")}", every = "1h"), stateDir)
        assertRefusesBoot(ServerBackup(), stateDir)

        store.open(noEnv)
        val refused = assertInstanceOf(ServerAnswer.Refused::class.java, store.now())
        assertEquals(502, refused.status.value)
        assertEquals(String(originalSnapshot), Files.readString(latestPath))
        store.close()

        Files.delete(blocker.resolve("block"))
        Files.delete(blocker)
        ServerBackupStore(config, stateDir, run).restoreIfEmpty(noEnv)
        assertFalse(Files.exists(stateDir.resolve(RESTORE_IN_PROGRESS_MARKER)))
        assertFalse(Files.exists(stateDir.resolve("ledger.jsonl")), "stale file absent from snapshot must be gone")
        for ((name, expected) in snapshotFiles) {
            assertEquals(expected, Files.readString(stateDir.resolve(name)), "file $name should be restored")
        }
    }

    @Test
    fun `interrupted restore refuses to boot fresh when backup store reports Missing`() {
        val emptyBackupDir = Files.createDirectories(work.resolve("empty-backups"))
        val stateDir = Files.createDirectories(work.resolve("disk-partial"))
        Files.writeString(stateDir.resolve(RESTORE_IN_PROGRESS_MARKER), TAKEN_AT)
        Files.writeString(stateDir.resolve(KEYS_FILE), """{"keys":[]}""")

        assertRefusesBoot(ServerBackup(to = "file://$emptyBackupDir", every = "1h"), stateDir)
    }

    // The unreadable directory comes last: where the filesystem does not enforce permissions the test stops there,
    // after the two cases that need none.
    @Test
    fun `folder snapshot target fails closed on unreadable directory, non-directory parent, and dangling symlink`() {
        val badParentDir = Files.createDirectories(work.resolve("file-as-dir-backups"))
        Files.writeString(badParentDir.resolve("splice-state"), "not-a-directory")
        assertInstanceOf(
            SnapshotRead.Failed::class.java,
            FolderSnapshotTarget(badParentDir, Dispatchers.IO).get(LATEST_SNAPSHOT_KEY),
        )

        val symlinkDir = Files.createDirectories(work.resolve("symlink-backups"))
        val symlinkSub = Files.createDirectories(symlinkDir.resolve("splice-state"))
        Files.createSymbolicLink(symlinkSub.resolve("latest.json"), work.resolve("nowhere.json"))
        assertInstanceOf(
            SnapshotRead.Failed::class.java,
            FolderSnapshotTarget(symlinkDir, Dispatchers.IO).get(LATEST_SNAPSHOT_KEY),
        )

        val backupDir = Files.createDirectories(work.resolve("perm-backups"))
        val subDir = Files.createDirectories(backupDir.resolve("splice-state"))
        val latest = subDir.resolve("latest.json")
        Files.writeString(latest, """{"version":1,"taken_at":"$TAKEN_AT","files":{}}""")

        val noPerms = PosixFilePermissions.fromString("---------")
        val fullPerms = PosixFilePermissions.fromString("rwx------")
        assumeTrue(enforcesNoAccess(subDir, latest, noPerms, fullPerms), "POSIX permission enforcement required")

        Files.setPosixFilePermissions(subDir, noPerms)
        try {
            val read = FolderSnapshotTarget(backupDir, Dispatchers.IO).get(LATEST_SNAPSHOT_KEY)
            assertInstanceOf(SnapshotRead.Failed::class.java, read)
        } finally {
            Files.setPosixFilePermissions(subDir, fullPerms)
        }
    }

    @Test
    fun `bucket snapshot target treats only S3 NoSuchKey 404 as Missing and fails closed on other 404s`() {
        val nextResponse = AtomicReference(404 to "")
        val server = startCannedServer(nextResponse)
        try {
            val config = bucketAt(server)
            val freshDisk = work.resolve("s3-fail-closed")
            val failCases = listOf(
                404 to "<Error><Code>NoSuchBucket</Code><Message>bucket does not exist</Message></Error>",
                404 to "<html><body>404 Not Found</body></html>",
                404 to "",
                403 to "<Error><Code>AccessDenied</Code></Error>",
            )
            for (case in failCases) {
                nextResponse.set(case)
                val failure = assertThrows(IllegalStateException::class.java) {
                    ServerBackupStore(config, freshDisk, run).restoreIfEmpty(bucketEnv)
                }
                assertTrue("refusing to start empty" in failure.message.orEmpty(), failure.message)
            }

            nextResponse.set(404 to """<?xml version="1.0" encoding="UTF-8"?><Error><Code>NoSuchKey</Code></Error>""")
            ServerBackupStore(config, freshDisk, run).restoreIfEmpty(bucketEnv)
            assertFalse(Files.exists(freshDisk.resolve(KEYS_FILE)))
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `bucket snapshot target reads Missing only from a whole S3 error document whose own code is NoSuchKey`() {
        val nextResponse = AtomicReference(404 to "")
        val server = startCannedServer(nextResponse)
        try {
            val config = bucketAt(server)
            val freshDisk = work.resolve("s3-not-the-bucket")
            val notTheBucketsAnswer = listOf(
                "<html><Error><Code>NoSuchKey</Code></Error></html>",
                "<Error><Code>NoSuchKey</Code>",
                "<Error><Message>for example <Code>NoSuchKey</Code></Message></Error>",
                "<Error><Code>NoSuchKey</Code></Error> and more",
            )
            for (body in notTheBucketsAnswer) {
                nextResponse.set(404 to body)
                val failure = assertThrows(
                    IllegalStateException::class.java,
                    { ServerBackupStore(config, freshDisk, run).restoreIfEmpty(bucketEnv) },
                    body,
                )
                assertTrue("refusing to start empty" in failure.message.orEmpty(), failure.message)
            }

            val wholeDocument = "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n<Error><Message>The specified key does " +
                "not exist.</Message><Code>NoSuchKey</Code><Key>prod/splice-state/latest.json</Key></Error>\n"
            nextResponse.set(404 to wholeDocument)
            ServerBackupStore(config, freshDisk, run).restoreIfEmpty(bucketEnv)
            assertFalse(Files.exists(freshDisk.resolve(KEYS_FILE)))
        } finally {
            server.stop(0)
        }
    }

    private val bucketEnv = EnvReader { name -> mapOf("K" to "access", "S" to "secret")[name] }

    private fun bucketAt(server: HttpServer) = ServerBackup(
        to = "s3://missing-bucket/prod",
        endpoint = "http://127.0.0.1:${server.address.port}",
        region = "us-east-1",
        pathStyle = true,
        accessKeyEnv = "K",
        secretKeyEnv = "S",
    )

    private fun sampleSnapshotFiles(): Map<String, String> = mapOf(
        KEYS_FILE to """{"keys":[{"id":"k1"}]}""",
        "people.json" to """{"people":["ada@team.example"]}""",
        "budgets.json" to """{"budgets":[{"scope":"team","name":"core"}]}""",
        "audit.jsonl" to """{"event":"boot"}\n""",
    )

    private fun writeSnapshot(backupDir: Path, bytes: ByteArray): Path {
        val latest = backupDir.resolve(LATEST_SNAPSHOT_KEY)
        Files.createDirectories(latest.parent)
        Files.write(latest, bytes)
        return latest
    }

    private fun blockPeopleWrite(stateDir: Path): Path {
        val blocker = Files.createDirectories(stateDir.resolve("people.json"))
        Files.writeString(blocker.resolve("block"), "occupied")
        return blocker
    }

    private fun assertRefusesBoot(config: ServerBackup, stateDir: Path) {
        val failure = assertThrows(IllegalStateException::class.java) {
            ServerBackupStore(config, stateDir, run).restoreIfEmpty(noEnv)
        }
        assertTrue("interrupted restore" in failure.message.orEmpty(), failure.message)
    }

    private fun enforcesNoAccess(
        dir: Path,
        file: Path,
        noPerms: Set<java.nio.file.attribute.PosixFilePermission>,
        fullPerms: Set<java.nio.file.attribute.PosixFilePermission>,
    ): Boolean = try {
        Files.setPosixFilePermissions(dir, noPerms)
        try {
            !Files.isReadable(file)
        } finally {
            Files.setPosixFilePermissions(dir, fullPerms)
        }
    } catch (failure: IOException) {
        HandledFailures.record("server_backup_resilience_test.chmod_probe", failure)
        false
    } catch (failure: UnsupportedOperationException) {
        HandledFailures.record("server_backup_resilience_test.posix_perms_unsupported", failure)
        false
    }

    private fun startCannedServer(nextResponse: AtomicReference<Pair<Int, String>>): HttpServer =
        HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                val (status, body) = nextResponse.get()
                val bytes = body.toByteArray()
                if (bytes.isEmpty()) {
                    ex.sendResponseHeaders(status, -1)
                } else {
                    ex.sendResponseHeaders(status, bytes.size.toLong())
                    ex.responseBody.use { it.write(bytes) }
                }
                ex.close()
            }
            start()
        }
}

private const val TAKEN_AT = "2026-11-15T11:00:00Z"
private const val KEYS_FILE = "keys.json"
