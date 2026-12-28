// NEW: issue #1001. What splice.toml's `[desktop]` table says the launcher is to carry: the Claude Code folder of
// Desktop Code sessions on the door (`code_config_dir`) and the seatd group their seats start in (`seat_group`). The
// launcher is rewritten whole each time it is laid, by the daemon and by `splice launch claude-desktop` alike, so a
// line a gateway added to it by hand was gone the next time the app opened. Read from splice.toml at every lay, the
// settings are in each rewrite, whoever lays it.
package splice.desktop.setup

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import splice.core.capability.TomlTree
import splice.core.config.UserHome
import splice.core.topology.desktop.DesktopRead
import splice.core.topology.desktop.DesktopToml
import splice.core.util.EnvReader
import splice.core.util.HandledFailures
import splice.topology.TopologyLoader
import java.io.IOException
import java.nio.file.Files

public class DesktopLaunchToml(private val env: EnvReader = EnvReader(System::getenv)) {
    /** The folder as the launcher exports it, a leading `~` being this home; empty when splice.toml states none,
     *  states one that cannot run (the daemon refuses boot on that finding), or cannot be read. */
    public fun codeConfigDir(): String =
        read()?.config?.codeConfigDir?.let { UserHome.declared(it, UserHome.dir(env)) }?.toString().orEmpty()

    /** The seatd group Desktop seats start in; null when splice.toml names none, names one seatd would refuse (the
     *  daemon refuses boot on that finding), or cannot be read. */
    public fun seatGroup(): String? = read()?.config?.seatGroup

    /** The MCP servers splice.toml keeps out of Desktop, by name; none when it names none or cannot be read. */
    public fun mcpExclude(): List<String> = read()?.config?.mcpExclude.orEmpty()

    /** Whether sessions on the door load the mod that runs GPT's scripts: they do unless splice.toml's
     *  `[daemon] client_scripts` switches it off, or states what is no switch (the daemon refuses boot on that). */
    public fun clientScripts(): Boolean {
        val daemon = text()?.let(TomlTree::read)?.get("daemon") as? JsonObject
        val stated = daemon?.get("client_scripts") ?: return true
        return stated == JsonPrimitive(true)
    }

    /** What is wrong with the group splice.toml names, as the boot finding says it; null where nothing is. */
    public fun seatGroupFault(): String? =
        read()?.findings?.firstOrNull { it.path == SEAT_GROUP_PATH }?.let { "$SEAT_GROUP_PATH ${it.message}" }

    /** The `[desktop]` table as splice.toml writes it. */
    internal fun read(): DesktopRead? = text()?.let { DesktopToml.split(it).read }

    private fun text(): String? {
        val file = TopologyLoader.configPath(env)
        if (!Files.isRegularFile(file)) return null
        return try {
            Files.readString(file)
        } catch (failure: IOException) {
            HandledFailures.record("desktop.codeConfigDir.readConfig", failure)
            null
        }
    }
}

// Where splice.toml names the seat group, as its findings name the key.
private const val SEAT_GROUP_PATH = "desktop.seat_group"
