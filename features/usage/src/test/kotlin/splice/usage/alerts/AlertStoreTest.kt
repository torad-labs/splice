// NEW: V4-133 — AlertStore: OFF is the default every install starts in, a replace round-trips a
// 0600 file, webhook_url is validated (blank refused, only http(s) accepted, null clears it), and a
// file that will not parse degrades GET to OFF rather than replacing it.
package splice.usage.alerts

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

class AlertStoreTest {

    @Test
    fun `a fresh store answers OFF, and a replace round-trips a 0600 file`(@TempDir tmp: Path) {
        val file = tmp.resolve("alerts.json")
        val store = AlertStore(file)
        assertEquals(defaultAlertSettings, store.settings())
        assertFalse(store.settings().desktop)
        assertNull(store.settings().webhookUrl)

        val saved = AlertSettings(desktop = true, webhookUrl = "https://hooks.example/x")
        assertEquals(saved, store.replace(saved))
        assertEquals(saved, store.settings())
        assertEquals(saved, AlertStore(file).settings(), "a store opened on the file reads what was saved")
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)))
    }

    @Test
    fun `a blank webhook_url is refused, only http(s) is accepted, and null clears it`(@TempDir tmp: Path) {
        val store = AlertStore(tmp.resolve("alerts.json"))
        val blank = assertThrows(AlertRefusal::class.java) {
            store.replace(AlertSettings(webhookUrl = "  "))
        }
        assertEquals("The webhook URL can't be blank; clear the field to remove it.", blank.message)

        val badScheme = assertThrows(AlertRefusal::class.java) {
            store.replace(AlertSettings(webhookUrl = "ftp://hooks.example/x"))
        }
        // Never echoed: a webhook URL often carries its secret in the path, and this text reaches the console.
        assertEquals("The webhook URL must start with https:// or http://.", badScheme.message)

        store.replace(AlertSettings(desktop = true, webhookUrl = "https://hooks.example/x"))
        val cleared = store.replace(AlertSettings(desktop = true, webhookUrl = null))
        assertNull(cleared.webhookUrl)
        assertNull(store.settings().webhookUrl)
    }

    @Test
    fun `a file that does not parse degrades GET to OFF, and a write recovers it`(@TempDir tmp: Path) {
        val file = tmp.resolve("alerts.json")
        Files.writeString(file, "{ not json")
        val store = AlertStore(file)
        assertEquals(defaultAlertSettings, store.settings(), "GET must always answer something")

        val recovered = store.replace(AlertSettings(desktop = true))
        assertEquals(recovered, store.settings())
        assertEquals(AlertSettings(desktop = true), AlertStore(file).settings(), "the file itself is whole again")
    }
}
