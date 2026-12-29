package splice.codemode.bridge.clientscripts

import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonElement
import splice.codemode.bridge.CodeModeStateLocation
import splice.core.json.SpliceJson
import splice.core.util.HandledFailures
import splice.core.util.LogSink
import splice.core.util.LruSizing
import splice.core.util.SafeFailureText
import splice.storage.io.SecureFile
import java.io.IOException
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.security.MessageDigest
import java.time.Clock
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap

/** What a finished script gave the model: its output as the Responses wire carries it, the progress it reported on
 *  the way, named for the exec that reported it, the images its calls read and the tools its searches loaded. */
@Serializable
internal data class ClientScriptOutput(
    val output: JsonElement,
    val notifications: List<String> = emptyList(),
    val notifiedBy: String = "",
    val media: List<JsonElement> = emptyList(),
    val loaded: List<String> = emptyList(),
)

/** Finished outputs by upstream call id, and what each load told the model by its own ([ClientScriptCalls.loadId]). The
 *  client's own copy is text alone, and it shortens a long one, so the exact output is kept here: in memory, and in one
 *  owner-only file each while the head keeps its code-mode work. */
internal class ClientScriptOutputs(state: CodeModeStateLocation, private val clock: Clock, private val log: LogSink) {
    private val dir: Path = state.dir.resolve(OUTPUTS_DIR)
    private val journaling = state.journaling
    private val json = SpliceJson.ignoreUnknown
    private val hot = LinkedHashMap<String, HotOutput>(HOT_INITIAL, LruSizing.LOAD_FACTOR, true)
    private var hotChars = 0L

    // When each output found in memory was last asked for, until a trim gives its file that time. A request looks up
    // every script in its history, so a lookup writes nothing.
    private val askedAt = ConcurrentHashMap<String, Instant>()

    fun save(callId: String, output: ClientScriptOutput) {
        val text = json.encodeToString(ClientScriptOutput.serializer(), output)
        remember(callId, output, text.length)
        if (!journaling.now()) return
        try {
            Files.createDirectories(dir)
            SecureFile.ownerOnlyDirectory(dir)?.let { throw IOException(it) }
            SecureFile.writeAtomic0600(file(callId), text)
        } catch (failure: IOException) {
            log(
                "[code-mode] a script's output was not saved, so a restart sends the client's copy of it " +
                    "(${SafeFailureText.render(failure)})\n",
            )
        }
    }

    fun find(callId: String): ClientScriptOutput? {
        val now = clock.instant()
        val held = synchronized(hot) { hot[callId]?.also { it.askedAt = now }?.output } ?: read(callId) ?: return null
        askedAt[callId] = now
        return held
    }

    private fun remember(callId: String, output: ClientScriptOutput, chars: Int): Unit = synchronized(hot) {
        hot.put(callId, HotOutput(output, chars, clock.instant()))?.let { hotChars -= it.chars }
        hotChars += chars
        val eldest = hot.entries.iterator()
        while (hotChars > HOT_CHARS && hot.size > 1) {
            hotChars -= eldest.next().value.chars
            eldest.remove()
        }
    }

    private fun read(callId: String): ClientScriptOutput? = try {
        val path = file(callId)
        val text = Files.readString(path)
        json.decodeFromString(ClientScriptOutput.serializer(), text).also { found ->
            remember(callId, found, text.length)
            date(path)
        }
    } catch (failure: NoSuchFileException) {
        HandledFailures.record("codemode.clientScripts.output_absent", failure)
        null
    } catch (failure: IOException) {
        HandledFailures.record("codemode.clientScripts.output_read", failure)
        null
    } catch (failure: SerializationException) {
        HandledFailures.record("codemode.clientScripts.output_decode", failure)
        null
    }

    /** A file just read counts as asked for at once, for another daemon's trim. One that cannot be dated was still
     *  read, and the next trim here dates it again. */
    private fun date(path: Path) {
        try {
            Files.setLastModifiedTime(path, FileTime.from(clock.instant()))
        } catch (failure: IOException) {
            HandledFailures.record("codemode.clientScripts.output_date", failure)
        }
    }

    /** Outputs last asked for before [beforeMs] go from memory and disk alike. */
    fun expireBefore(beforeMs: Long) {
        synchronized(hot) {
            val eldest = hot.values.iterator()
            while (eldest.hasNext()) {
                val held = eldest.next()
                if (held.askedAt.toEpochMilli() >= beforeMs) break
                hotChars -= held.chars
                eldest.remove()
            }
        }
        trimBefore(beforeMs)
    }

    /** Saved outputs last asked for before [beforeMs] go from disk; a conversation resumed later sends the client's
     *  copy. One in memory stays until it expires, so a live conversation's requests do not change. */
    fun trimBefore(beforeMs: Long) {
        try {
            dateFiles()
            if (!Files.isDirectory(dir)) return
            Files.newDirectoryStream(dir).use { files ->
                files.filter { Files.getLastModifiedTime(it).toMillis() < beforeMs }.forEach(Files::deleteIfExists)
            }
        } catch (failure: IOException) {
            HandledFailures.record("codemode.clientScripts.output_sweep", failure)
        }
    }

    /** Moves each file's time up to when its output was last asked for. A daemon that handed over may find a later time
     *  there, from the next one. An output kept in memory alone has no file. */
    private fun dateFiles() = askedAt.forEach { (callId, at) ->
        val path = file(callId)
        if (Files.exists(path) && Files.getLastModifiedTime(path).toInstant() < at) {
            Files.setLastModifiedTime(path, FileTime.from(at))
        }
        askedAt.remove(callId, at)
    }

    // A model's call id names no file: it is hashed, so nothing in it can reach outside the folder.
    private fun file(callId: String): Path = dir.resolve(
        MessageDigest.getInstance("SHA-256").digest(callId.toByteArray()).joinToString("") { "%02x".format(it) },
    )
}

/** An output in memory, how much of the budget it takes, and when it was last asked for. */
private data class HotOutput(val output: ClientScriptOutput, val chars: Int, var askedAt: Instant)

// Inside the head's code-mode folder, so what clears or removes that work takes these with it.
private const val OUTPUTS_DIR = "client-scripts"

// why: the outputs live sessions send again each turn; past this the least recently sent is read from disk.
private const val HOT_CHARS = 64L * 1024 * 1024
private const val HOT_INITIAL = 64
