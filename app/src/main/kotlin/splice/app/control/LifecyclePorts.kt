package splice.app.control

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import splice.client.mcp.McpAccessKey
import splice.core.head.TurnRouteLifetime
import splice.core.util.HandledFailures
import splice.core.util.LogSafe
import splice.core.util.LogSink
import splice.core.util.SafeFailureText
import splice.lifecycle.restart.DaemonSupervised
import splice.lifecycle.restart.ShutdownDaemon
import splice.lifecycle.upgrade.UpgradeChecks
import splice.lifecycle.upgrade.UpgradeRuns
import splice.lifecycle.upgrade.UpgradeStatus
import splice.storage.config.CONSOLE_LAUNCH_PAGE
import splice.storage.config.DASHBOARD_PAGE
import splice.storage.config.MgmtKey
import splice.storage.config.StatePaths
import splice.storage.config.TurnKey
import java.io.IOException
import java.nio.file.Files

// The words of the rotation's answer that `splice rotate-key` reads (RotateKeyCommand).
internal const val HEADER_WRITTEN = "written"
internal const val MCP_REPLACED = "replaced"
internal const val RETIRED_KEPT = "kept"

internal interface LifecyclePorts {
    val upgrade: UpgradeStatus?
    val upgradeChecks: UpgradeChecks?
    val upgradeRuns: UpgradeRuns?
    val supervised: DaemonSupervised?
    val keyRotation: KeyRotation?
    val handOver: HandOver?
    val gatewayRoutes: GatewayRoutes?
    val successor: splice.lifecycle.restart.DaemonSuccessor?

    /** True when this daemon runs under systemd AND its launcher supervises side-by-side hand-overs. */
    fun handsOver(): Boolean = supervised?.invoke() == true && handOver != null

    /** #523: what a restart this daemon takes on runs when its turn comes (the console's Restart, a save that needs
     *  one). Under the launcher's supervisor, in a unit systemd owns, that is a request for the next daemon, which
     *  takes over beside this one while the answers in progress finish. Anywhere else, or when the launcher could
     *  not be asked, it is [shutdown], and the unit or the armed successor brings the daemon back. A daemon systemd
     *  does not own armed that successor for this restart (DaemonRestarts.take): it waits for this process to end
     *  and restarts whatever then serves, so a next daemon from the launcher as well would be stopped by it.
     *  [supervised] and [handOver] are read when it runs. */
    fun restartBy(shutdown: ShutdownDaemon): ShutdownDaemon =
        ShutdownDaemon { if (supervised?.invoke() != true || handOver?.next?.start() != true) shutdown() }
}

/** #523: the two halves of a hand-over as the control plane holds them. [retire] is what the next daemon asks of
 *  this one: stop taking requests, release the daemon lock and finish the answers in progress. [next] asks the
 *  launcher to start that next daemon. */
internal data class HandOver(val retire: ShutdownDaemon, val next: NextDaemon)

/** The turn routes the gateway is serving now, one per provider, read when asked and never copied. */
internal fun interface GatewayRoutes {
    fun running(): List<TurnRouteLifetime>
}

/** Asks for the next daemon, and says whether it was asked. */
internal fun interface NextDaemon {
    fun start(): Boolean
}

/** Replaces the management key and everything made from it, in one call (`POST /api/mgmt-key/rotate`). */
internal class KeyRotation(
    private val mgmtKey: MgmtKey,
    private val mcpAccess: McpAccessKey,
    private val statePaths: StatePaths,
    private val log: LogSink,
) {
    private val turnKey = TurnKey(mgmtKey)

    /** One rotation at a time, so each one keeps the key it replaces: two at once could both keep the first key, and
     *  the key minted between them would then be neither current nor known as splice's. */
    private val rotating = Any()

    /** The key is replaced first: a failure after it is reported in the answer, never undone, because the old key is
     *  the one that was exposed. Only the old key's record as a retired key comes before it, so no moment passes in
     *  which that key is neither current nor known as splice's. */
    fun rotate(): JsonObject = synchronized(rotating) {
        val retired = retireCurrent()
        mgmtKey.replace()
        val header = rewriteHeader()
        val mcp = replaceMcpAccess()
        val removed = listOf(CONSOLE_LAUNCH_PAGE, DASHBOARD_PAGE).filter(::deleted)
        log(
            "[mgmt-key] the management key was replaced; the old key and its turn key are refused from now on " +
                "(kept as retired: ${LogSafe.str(retired)}, turn-key file: ${LogSafe.str(header)}, " +
                "MCP access key: ${LogSafe.str(mcp)}, pages removed: ${LogSafe.list(removed)})\n",
        )
        buildJsonObject {
            put("replaced", true)
            put("key_file", statePaths.mgmtKeyFile.toString())
            put("retired_keys", retired)
            put("turn_header", header)
            put("mcp_access", mcp)
            putJsonArray("pages_removed") { removed.forEach { add(it) } }
        }
    }

    /** Keeps the key about to be replaced, and the turn key made from it, known as splice's ([MgmtKey.retired]), so the
     *  launch shim, a forwarding head and `splice sessions relaunch` still know them once they open nothing. A failure
     *  is reported and the rotation goes on: the old key is replaced whether or not it is kept. */
    private fun retireCurrent(): String = try {
        mgmtKey.retired.retire(mgmtKey.get())
        RETIRED_KEPT
    } catch (e: IOException) {
        SafeFailureText.render(e)
    }

    private fun rewriteHeader(): String = try {
        turnKey.headerFile()
        HEADER_WRITTEN
    } catch (e: IOException) {
        SafeFailureText.render(e)
    }

    /** Deletes [page] from the state folder when it is there. One that cannot be deleted stays, and is not named. */
    private fun deleted(page: String): Boolean = try {
        Files.deleteIfExists(statePaths.stateDir.resolve(page))
    } catch (failure: IOException) {
        HandledFailures.record("control.key_rotation.delete_page", failure, log)
        false
    }

    private fun replaceMcpAccess(): String = try {
        mcpAccess.managementReplaced()
        MCP_REPLACED
    } catch (e: IOException) {
        SafeFailureText.render(e)
    } catch (failure: UnsupportedOperationException) {
        HandledFailures.record("control.key_rotation.replace_mcp_access", failure, log)
        "MCP state requires owner-only filesystem permissions"
    }
}

internal data class LifecyclePortsWiring(
    override val upgrade: UpgradeStatus,
    override val upgradeChecks: UpgradeChecks,
    override val upgradeRuns: UpgradeRuns,
    override val supervised: DaemonSupervised,
    override val keyRotation: KeyRotation,
    override val handOver: HandOver? = null,
    override val gatewayRoutes: GatewayRoutes?,
    override val successor: splice.lifecycle.restart.DaemonSuccessor,
) : LifecyclePorts
