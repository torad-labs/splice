package splice.codemode.bridge.state.repository

import kotlinx.serialization.json.Json
import org.sqlite.SQLiteConfig
import splice.codemode.bridge.CodeModeJournaling
import splice.codemode.bridge.CodeModeRecords
import splice.codemode.bridge.CodeModeStateLocation
import java.nio.file.Path

private const val CRASH_PAD_CHARS = 512 * 1024

/** Child-JVM entry points for two-process handover fencing and crash-recovery checks. */
internal object SqliteCodeProbe {
    private val json = Json {
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    @JvmStatic
    fun main(args: Array<String>) {
        val mode = args.first()
        when (mode) {
            "handover" -> handover(args[1], args[2], args[3], args[4])
            "adopt" -> adopt(args[1], args[2], args[3])
            "crash" -> crash(args[1])
            else -> error("unknown probe mode $mode")
        }
    }

    private fun handover(dir: String, legacy: String, heldKey: String, otherKey: String) {
        val repo = SqliteCodeModeRepository(location(dir, legacy), json)
        try {
            val loaded = repo.load()
            val held = repo.save(
                heldKey,
                loaded.executionRevisions[heldKey] ?: 0L,
                listOf(snapshot(heldKey, "child-held")),
                emptyList(),
            )
            val other = repo.save(
                otherKey,
                loaded.executionRevisions[otherKey] ?: 0L,
                listOf(snapshot(otherKey, "child-other")),
                emptyList(),
            )
            println("generation=${repo.ownerGeneration} held=${describe(held)} other=${describe(other)}")
        } finally {
            repo.close()
        }
    }

    private fun adopt(dir: String, legacy: String, key: String) {
        val repo = SqliteCodeModeRepository(location(dir, legacy), json)
        try {
            val revision = repo.adopt(key)
            val saved = if (revision == null) {
                "no-adopt"
            } else {
                describe(repo.save(key, revision, listOf(snapshot(key, "child-adopted")), emptyList()))
            }
            println("generation=${repo.ownerGeneration} adopt=$revision save=$saved")
        } finally {
            repo.close()
        }
    }

    private fun crash(dir: String) {
        val db = Path.of(dir).resolve("code-mode.db")
        val config = SQLiteConfig()
        config.setJournalMode(SQLiteConfig.JournalMode.WAL)
        config.setSynchronous(SQLiteConfig.SynchronousMode.FULL)
        val connection = config.createConnection("jdbc:sqlite:${db.toAbsolutePath()}")
        val padding = "x".repeat(CRASH_PAD_CHARS)
        connection.createStatement().use { statement ->
            statement.execute("PRAGMA cache_size = 1")
            statement.execute("BEGIN IMMEDIATE")
        }
        connection.prepareStatement("UPDATE execution_records SET snapshot = ?").use { statement ->
            statement.setString(1, "{\"torn\":true,\"pad\":\"$padding\"}")
            statement.executeUpdate()
        }
        println("uncommitted-written")
        System.out.flush()
        Runtime.getRuntime().halt(0)
    }

    private fun location(dir: String, legacy: String): CodeModeStateLocation =
        CodeModeStateLocation(Path.of(dir), Path.of(legacy), CodeModeJournaling { true })

    private fun snapshot(key: String, output: String) =
        CodeModeRecords.of(key, 2).snapshot().copy(output = output)

    private fun describe(write: CodeModeRepositoryWrite): String = when (write) {
        is CodeModeRepositoryWrite.Committed -> "Committed(${write.revision})"
        is CodeModeRepositoryWrite.NotOwner -> "NotOwner"
        is CodeModeRepositoryWrite.RevisionConflict -> "RevisionConflict"
    }
}
