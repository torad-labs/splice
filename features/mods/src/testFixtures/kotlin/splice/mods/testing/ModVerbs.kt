package splice.mods.testing

import kotlinx.serialization.json.JsonObject
import splice.mods.command.ModLines
import splice.mods.install.ModBun
import java.nio.file.Path

/** What `splice mod` prints and which Bun it records, as a person's shell gives them. */
public class ModVerbs {
    public fun list(answer: JsonObject): String = ModLines().list(answer)

    public fun bun(): Path? = ModBun().atInstall()
}
