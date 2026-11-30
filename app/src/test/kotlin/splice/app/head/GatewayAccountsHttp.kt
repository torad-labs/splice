package splice.app.head

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.Assertions.assertEquals
import splice.accounts.availability.AccountAvailabilityJson
import splice.app.control.ControlAuth
import splice.app.control.ManagedHead
import splice.app.control.controlServerFor
import splice.app.desktop.DaemonDesktop
import splice.core.config.ConfigService
import splice.core.config.MgmtKey
import splice.core.config.StatePaths
import splice.daemonclient.ControlPlaneClient

/** A disposable control listener sharing the same runtime as the synthetic gateway turn. */
internal class GatewayAccountsHttp(
    paths: StatePaths,
    heads: Map<String, ManagedHead>,
    desktop: DaemonDesktop,
) : AutoCloseable {
    private val key = MgmtKey(paths)
    private val control = controlServerFor(0, heads, ConfigService(paths), ControlAuth(key, log = {}))

    init {
        control.ports.desktop = desktop
    }

    suspend fun start() = control.start()
    override fun close() = control.stop()

    fun report() = requireNotNull(AccountAvailabilityJson.decode(get("/api/accounts/availability")))

    fun assertRoster(headCount: Int) {
        val roster = Json.parseToJsonElement(get("/api/accounts")).jsonObject
        val rows = roster.getValue("accounts").jsonArray.map { it.jsonObject }
        assertEquals(2, rows.size, "a shared credential has one row, with or without its legacy head")
        assertEquals(1, rows.count { it["available"].toString() == "true" })
        val labels = rows.map { it.getValue("gateway_labels").jsonObject.getValue("codex").jsonPrimitive.content }
        assertEquals(setOf("primary", "backup"), labels.toSet())
        assertEquals(setOf(headCount), rows.map { it.getValue("heads").jsonArray.size }.toSet())
        assertEquals(setOf("100.0"), rows.map { it["seven_day_used_percent"].toString() }.toSet())
        assertEquals(setOf("codex"), roster.getValue("provider_pools").jsonObject.keys)
    }

    private fun get(path: String): String {
        val url = "http://127.0.0.1:${control.listeningPort}$path"
        val reply = requireNotNull(ControlPlaneClient.send(url, "GET", key.get()))
        assertEquals(200, reply.status)
        return reply.body
    }
}
