// DTOs for the MCP source census, split from McpInventory's behavior.
package splice.core.mcp

public enum class McpDisposition { MIGRATED, EXCLUDED, PENDING }

/** Why a registration is or is not shared-hosted. */
public data class McpDispositioned(
    val registration: McpRegistration,
    val disposition: McpDisposition,
    val reason: String,
    /** The same reason as a key and value the console words; null for a server that is shared. */
    val why: McpWhy? = null,
    /** How the hub runs the server (hub step 3), for a server the canonical plan decides; null for one it does not. */
    val shareClass: McpShareClass? = null,
)

public data class McpCensusReport(
    val dispositioned: List<McpDispositioned>,
)

/** The canonical home's plan, read fresh every census (never cached — same rule as every other MCP
 *  state read in this daemon): what McpSharing actually decided for the file the materializer
 *  rewrites. The census asks THIS, rather than re-deriving eligibility itself, so the two can never
 *  disagree about why one server did or did not move. */
public fun interface McpGlobalPlan {
    public operator fun invoke(): McpPlan
}
