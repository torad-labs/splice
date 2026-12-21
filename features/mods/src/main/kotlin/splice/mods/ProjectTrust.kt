package splice.mods

import java.nio.file.Path

/** Trust and live-registration gate for trusted project folders, implemented by the client/desktop layer. */
public interface ProjectTrust {
    /** The trusted folder of live session [id], or null when it has no single live registration or no grant. */
    public fun folder(id: String): Path?

    /** Whether the operator's own config trusts [root], a real path. */
    public fun granted(root: Path): Boolean
}
