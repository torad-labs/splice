package splice.storage.retired

import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import splice.core.json.SpliceJson
import splice.core.util.Cancellables
import splice.core.util.HandledFailures
import splice.storage.io.SecureFile
import java.nio.file.Files
import java.nio.file.Path
import kotlin.reflect.KProperty1

/** A list of records in one owner-only JSON [file], at most one per [key]. Every call reads the file, so a daemon and
 *  the CLI agree; [readLabel] names a failed read among the handled failures. */
internal class RetirementRecords<T>(
    private val file: Path,
    record: KSerializer<T>,
    private val key: KProperty1<T, String>,
    private val readLabel: String,
) {
    private val json = SpliceJson.ignoreUnknown
    private val records = ListSerializer(record)

    /** Every record; none when the file is absent or can't be read. */
    fun all(): List<T> {
        if (!Files.isRegularFile(file)) return emptyList()
        return Cancellables.runCatchingCancellable { json.decodeFromString(records, Files.readString(file)) }.fold(
            onSuccess = { it },
            onFailure = { failure ->
                HandledFailures.record(readLabel, failure)
                emptyList()
            },
        )
    }

    /** Adds [record], replacing an earlier one of the same key. */
    fun put(record: T) {
        write(all().filterNot { key.get(it) == key.get(record) } + record)
    }

    /** Removes the record of [name], if there is one. */
    fun remove(name: String) {
        val all = all()
        if (all.any { key.get(it) == name }) write(all.filterNot { key.get(it) == name })
    }

    private fun write(all: List<T>) {
        SecureFile.writeAtomic0600(file, json.encodeToString(records, all))
    }
}
