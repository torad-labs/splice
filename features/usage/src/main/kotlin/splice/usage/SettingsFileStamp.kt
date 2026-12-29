// What the stores that serve a settings file from memory (budgets.json, alerts.json) compare to know it is still the one
// they read.
package splice.usage

import splice.core.util.HandledFailures
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path

internal class SettingsFileStamp(private val file: Path) {
    /** Which file is there and what it looks like now: another file moved into its place, or the same one written
     *  again, has another stamp. Null when it does not exist or cannot be read. */
    fun now(): Map<String, Any>? {
        if (!Files.exists(file)) return null
        return try {
            Files.readAttributes(file, "fileKey,size,lastModifiedTime")
        } catch (failure: IOException) {
            HandledFailures.record("settings_file_stamp.now", failure)
            null
        }
    }
}
