// Opt-in `splice setup` step to bring existing user MCP servers into Splice MCP and sync them to
// whichever harnesses (Claude, Antigravity/agy, Codex) the user wants connected. Completely silent in
// non-TTY/headless mode or when neither unimported MCP servers nor agy/codex harnesses are detected.
// Dec 21, 2026: the first question moves all of it at once (McpMoveAll); a no goes on to picking apps one by one.
package splice.setup.wizard

import kotlinx.coroutines.CancellationException
import splice.core.config.UserHome
import splice.core.mcp.McpHarness
import splice.core.util.EnvReader
import splice.core.util.LogSink
import splice.mcp.harness.McpHarnessSyncSeams
import splice.mcp.harness.McpSyncReport
import splice.setup.mcp.sync.McpHarnessSync
import splice.setup.mcp.sync.McpMove
import splice.setup.mcp.sync.McpMoveAll
import splice.terminal.MultiSelectOutcome
import splice.terminal.SelectOption
import splice.terminal.WizardFrame
import splice.topology.TopologyStatePaths
import java.io.IOException

/** User's opt-in MCP import and harness sync choices collected during `splice setup`. */
internal data class McpSyncChoice(
    val move: McpMove? = null,
    val harnesses: Set<McpHarness> = emptySet(),
) {
    val active: Boolean get() = move != null || harnesses.isNotEmpty()
}

/** Offers opt-in MCP import and multi-harness sync during interactive `splice setup`. */
internal class SetupMcpSync(
    private val env: EnvReader,
    private val seams: McpHarnessSyncSeams = McpHarnessSyncSeams(),
) {
    /** Prompts interactively only when a TTY is present and unimported servers or agy/codex harnesses exist. */
    fun offer(prompts: SetupPrompts): McpSyncChoice? {
        if (!prompts.hasConsole()) return McpSyncChoice()
        val home = UserHome.dir(env)
        val paths = TopologyStatePaths(env, home).current()
        val move = McpMoveAll(home, paths, env, seams).plan()
        if (move.needed && prompts.frame.confirm(question(move), false)) return McpSyncChoice(move)
        val external = McpHarness.AGY in move.apps || McpHarness.CODEX in move.apps
        val chosen = if (external) askHarnesses(prompts, move.apps) else emptySet()
        return chosen?.let { McpSyncChoice(harnesses = it) }
    }

    /** The installer's offer: the move alone, asked and done, or with [showOnly] how to do it later. Says nothing when
     *  there is nothing to move. Whether nothing failed. */
    suspend fun offerMove(prompts: SetupPrompts, showOnly: Boolean): Boolean {
        val home = UserHome.dir(env)
        val move = McpMoveAll(home, TopologyStatePaths(env, home).current(), env, seams).plan()
        if (!move.needed) return true
        if (showOnly || !prompts.hasConsole()) {
            prompts.frame.step("${what(move)} can run once in Splice for every app. To move them, run: splice mcp move")
            return true
        }
        if (prompts.frame.confirm(question(move), false)) return apply(McpSyncChoice(move), prompts.frame).failed == 0
        prompts.frame.step("Left your MCP servers as they are; run `splice mcp move` anytime.")
        return true
    }

    private fun question(move: McpMove): String =
        "Move all your MCP servers to Splice, so each runs once for every app? ${what(move)}. " +
            "Changed files are backed up."

    /** What [move] covers, in a few words: "3 MCP servers from Codex", or the apps still running copies of their own. */
    private fun what(move: McpMove): String {
        val from = move.servers.map { it.source.displayName }.distinct().joinToString(" and ")
        val count = move.servers.size
        val apps = move.unconnected.sortedBy { it.wire }.joinToString(" and ") { it.displayName }
        val servers = if (count == 1) "server" else "servers"
        return if (count > 0) "$count MCP $servers from $from" else "The MCP servers of $apps"
    }

    fun summaryLines(choice: McpSyncChoice): List<String> = buildList {
        choice.move?.let { move ->
            add("MCP servers moved to Splice: ${what(move)}")
        }
        if (choice.harnesses.isNotEmpty()) {
            val names = choice.harnesses.sortedBy { it.wire }.joinToString(", ") { it.wire }
            add("MCP harness sync: $names")
        }
    }

    /** Count of applied vs skipped/failed items from [apply]. */
    data class SyncResult(val done: Int = 0, val failed: Int = 0)

    /** Applies [choice] and returns how many chosen items succeeded vs were skipped or failed. */
    suspend fun apply(choice: McpSyncChoice, frame: WizardFrame): SyncResult {
        if (!choice.active) return SyncResult()
        val home = UserHome.dir(env)
        val paths = TopologyStatePaths(env, home).current()
        val move = choice.move
        return try {
            val report = if (move == null) {
                McpHarnessSync(home, paths, env, LogSink {}, seams).sync(choice.harnesses)
            } else {
                McpMoveAll(home, paths, env, seams).run(move)
            }
            said(report, frame)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: IOException) {
            frame.step("MCP servers were not moved or synced (${failure::class.simpleName})")
            SyncResult(done = 0, failed = 1)
        }
    }

    private fun askHarnesses(prompts: SetupPrompts, detected: Set<McpHarness>): Set<McpHarness>? {
        val options = detected.sortedBy { it.wire }.map { harness ->
            SelectOption(value = harness.wire, label = harness.displayName, hint = harnessHint(harness))
        }
        if (options.isEmpty()) return emptySet()
        return when (val picked = prompts.pickMcpHarnesses(options, emptySet())) {
            is MultiSelectOutcome.Chosen -> picked.values.mapNotNull(::harnessFromWire).toSet()
            MultiSelectOutcome.Cancelled -> null
        }
    }

    /** [report] as a line for each app, and its count. */
    private fun said(report: McpSyncReport, frame: WizardFrame): SyncResult {
        report.outcomes.forEach { outcome ->
            val status = if (outcome.ok) "synced" else "skipped"
            frame.step("MCP servers, ${outcome.harness.displayName}: $status (${outcome.detail})")
        }
        val saveFailed = report.registrySaveError?.let { why ->
            frame.step("MCP sync state save skipped ($why)")
            1
        } ?: 0
        return SyncResult(
            done = report.outcomes.count { it.ok },
            failed = report.outcomes.count { !it.ok } + saveFailed,
        )
    }

    private fun harnessHint(harness: McpHarness): String = when (harness) {
        McpHarness.CLAUDE -> "automatic via Splice launch overlay"
        McpHarness.AGY -> "writes ~/.gemini/config/mcp_config.json"
        McpHarness.CODEX -> "updates ~/.codex/config.toml"
    }

    private fun harnessFromWire(wire: String): McpHarness? = when (wire) {
        McpHarness.CLAUDE.wire -> McpHarness.CLAUDE
        McpHarness.AGY.wire -> McpHarness.AGY
        McpHarness.CODEX.wire -> McpHarness.CODEX
        else -> null
    }
}
