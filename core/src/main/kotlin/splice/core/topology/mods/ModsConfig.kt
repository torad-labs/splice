package splice.core.topology.mods

import splice.core.topology.TopologyFinding
import java.net.URI

/** Pinned mode archives declared outside the canonical topology schema. */
public data class ModsConfig(
    val dir: String? = null,
    val jars: List<ModJar> = emptyList(),
    val dirLine: Int? = null,
    /** The paths of pinned archives whose entry has a fault, as written: never run, from the mods folder either. */
    val withheld: List<String> = emptyList(),
    /** True when an entry with a fault pins an archive nobody can name, so no archive of the mods folder can be told
     *  from it. */
    val unlocated: Boolean = false,
)

/** A well-formed declaration, still to be verified against its archive. */
public data class ModJar(
    val name: String,
    val path: String?,
    val url: URI?,
    val sha256: String,
    val index: Int,
    val lines: Map<String, Int>,
) {
    public fun finding(message: String, key: String = ""): TopologyFinding =
        JarEntry(index, lines).finding(message, key)
}

/** Where the entry numbered [index] says its faults: at the line of the key at fault, else at the entry's own. */
internal class JarEntry(private val index: Int, private val lines: Map<String, Int>) {
    fun finding(message: String, key: String): TopologyFinding {
        val field = if (key.isEmpty()) "" else ".$key"
        return TopologyFinding("mods.jar[$index]$field", message, lines[key] ?: lines[""])
    }
}
