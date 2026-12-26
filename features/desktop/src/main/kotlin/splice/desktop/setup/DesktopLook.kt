// NEW: desktop-full (docs/specs/desktop-full.md, df-diagnostics). Claude Desktop's mode, read where splice keeps it by a
// command that runs with no daemon: `splice doctor` says it (ClaudeLaneCheck), and warns while Desktop has not been
// reopened since splice changed its configuration or its MCP servers changed, since Desktop reads both only at launch.
package splice.desktop.setup

import splice.client.desktop.DesktopAppConfig
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.desktop.record.DesktopRecords
import splice.diagnostics.doctor.DesktopReading
import splice.storage.config.StatePaths

public class DesktopLook(statePaths: StatePaths, env: EnvReader, log: LogSink) {
    private val records = DesktopRecords(statePaths.desktopFile, log)
    private val app = DesktopAppMode(
        records,
        DesktopAppLibrary(DesktopAppConfig(env)),
        DesktopPrograms(statePaths.stateDir),
    )

    public fun reading(): DesktopReading {
        val record = records.get()
        val reopen = app.relaunched(record) == false
        val servers = app.servers(record)
        val said = listOfNotNull("Claude Desktop: ${app.said(record)}", servers?.said()).joinToString("; ")
        val unread = servers?.loaded == false
        val fix = when {
            reopen -> REOPEN_TO_APPLY
            unread -> REOPEN_FOR_SERVERS
            else -> null
        }
        return DesktopReading(said, warn = fix != null, fix = fix)
    }
}

private const val REOPEN_FOR_SERVERS =
    "its MCP servers changed since Claude Desktop last started; quit and reopen it to load them"
private const val REOPEN_TO_APPLY =
    "no request from Claude Desktop yet; if it was already open, quit and reopen it to apply splice's configuration"
