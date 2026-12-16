// NEW: status table (lines / pad) extracted from LoginKimi so that file keeps only the Kimi device-login spec.
// StatusCommand constructs this. Nov 30, 2026 (0.7.0): one row per provider the gateway knows, read from the daemon's
// lineup (GET /api/gateway), never from splice.toml's heads: a head is not a row.
package splice.app.cli.status

import splice.core.head.HeldTurnReading
import splice.core.terminal.CliPalette
import splice.core.terminal.ColorDepthProbe
import splice.core.usage.QuotaFullWindow
import splice.core.util.EnvReader
import splice.core.util.LocalTimeText
import splice.core.util.WallClock
import splice.daemonclient.gateway.GatewayLineup
import splice.daemonclient.gateway.GatewayProvider
import java.util.concurrent.TimeUnit

internal class StatusTable(
    private val palette: CliPalette = CliPalette(ColorDepthProbe(EnvReader(System::getenv)).depth()),
    private val clock: WallClock = WallClock(System::currentTimeMillis),
    private val times: LocalTimeText = LocalTimeText(),
) {
    private val ansi = Regex("\\u001B\\[[0-9;]*m")

    /**
     * The whole table — the header, then one row per provider the gateway knows — laid out as ONE grid: every column is
     * as wide as its widest cell, header label included, measured from the rows about to be printed.
     *
     * The widths used to be constants sized to the longest value in the shipped EXAMPLE topology, and an operator's
     * real names overran them. Alignment is a property of the table, so the table is the unit.
     */
    internal fun lines(lineup: GatewayLineup, readings: StatusReadings = StatusReadings()): List<String> {
        // A provider the gateway could not start still has a row, since hiding it hides exactly the failure the
        // operator needs to read (V4-406).
        val unbuilt = lineup.unbuilt.map { (key, reason) ->
            Row(palette.paint(palette.strain, STRAIN_GLYPH), listOf(key, "-", "-"), notRunning(reason))
        }
        val rows = lineup.providers.map { row(it, readings) } + unbuilt
        // Each width is the larger of the header label and the widest cell, so it never maxes over an empty list:
        // nothing served still lays out its header before the setup action (DR-173 was that shape in doctor).
        val widths = COLUMNS.mapIndexed { i, label ->
            maxOf(label.length, rows.maxOfOrNull { visible(it.cells[i]) } ?: 0) + GAP
        }
        // The last label goes unpadded: nothing follows it in the header, and the action column below it has no
        // label because "ready" or a sentence reads as its own heading.
        val labels = COLUMNS.mapIndexed { i, label -> if (i == COLUMNS.lastIndex) label else pad(label, widths[i]) }
        // Four leading spaces: two of indent plus the glyph gutter every row opens with.
        val header = "    " + palette.paint(palette.quiet, labels.joinToString(""))
        val data = rows.map { row ->
            "  ${row.glyph} " + row.cells.mapIndexed { i, cell -> pad(cell, widths[i]) }.joinToString("") + row.action
        }
        val setup = if (lineup.providers.isEmpty() && lineup.unbuilt.isEmpty()) {
            listOf(
                "  " + palette.paint(palette.quiet, "not set up yet; connect a plan: ") +
                    palette.paint(palette.signal, "splice setup"),
            )
        } else {
            emptyList()
        }
        return listOf(header) + data + setup
    }

    /** One provider: its key, the models the gateway serves from it, its name, and one action. A provider left out
     *  says the gateway's own reason, which names what to do; one served says ready, or what stops its turns now. */
    private fun row(provider: GatewayProvider, readings: StatusReadings): Row {
        val models = if (provider.served) provider.servedModels.toString() else "-"
        val cells = listOf(provider.key, models, provider.label)
        val word = readings.wordFor(provider.keys)
        val refusal = refusal(word) ?: "no models available".takeIf { provider.servedModels == 0 }
        val action = when {
            !provider.served -> palette.paint(palette.strain, "left out: ${provider.leftOut}")
            refusal != null -> palette.paint(palette.strain, refusal)
            else -> palette.paint(palette.quiet, ready(provider, word)) + held(word.held)
        }
        val live = provider.served && refusal == null
        val glyph = if (live) palette.paint(palette.live, LIVE_GLYPH) else palette.paint(palette.strain, STRAIN_GLYPH)
        return Row(glyph, cells, action)
    }

    /** What stops a turn on a provider the gateway serves, or null.
     *
     *  V4-398: a provider that refuses until a known instant is not ready however it is set up; a reset that has
     *  already passed reads ready, since the daemon drops it on its own once the provider recovers. V4-415: the same
     *  for a local runtime that does not answer, whose word outranks a quota it has none of. */
    private fun refusal(word: ProviderWord): String? {
        word.runtimeEndpoint?.let { return "runtime not answering on $it" }
        word.refusing?.let { return "refusing every turn: $it" }
        val resetAt = word.quotaResetAtEpochSeconds?.takeIf { TimeUnit.SECONDS.toMillis(it) > clock() }
        return resetAt?.let { "out of quota until ${times.at(it)}" }
    }

    /** The ready word, where the provider is served, and beside it the reading when that names a window fully used
     *  (V4-452). The reading is not a refusal: claudex served turns all day at a week read 100%, so the row stays
     *  ready and only says it. A reading whose reset has passed says nothing. */
    private fun ready(provider: GatewayProvider, word: ProviderWord): String {
        val ready = if (provider.desktopOnly) "ready in Claude Desktop" else "ready"
        val full = word.quotaFull?.takeIf { TimeUnit.SECONDS.toMillis(it.resetsAtEpochSeconds) > clock() }
            ?: return provider.quotaNote?.let { "$ready · $it" } ?: ready
        val window = when (full.window) {
            QuotaFullWindow.FIVE_HOUR -> "5 hours"
            QuotaFullWindow.SEVEN_DAY -> "week"
        }
        return "$ready · $window at 100%, resets ${times.at(full.resetsAtEpochSeconds)}"
    }

    /** Failure-handling slice 5: the turns the provider holds in their own requests, when it holds any: how many, when
     *  the first goes on, and the memory their requests keep while they wait. */
    private fun held(turns: List<HeldTurnReading>): String {
        val first = turns.firstOrNull() ?: return ""
        val count = if (turns.size == 1) "1 turn held" else "${turns.size} turns held"
        val until = first.untilEpochSeconds?.let { " until ${times.at(it)}" } ?: " until its limit lifts"
        val lead = if (turns.size == 1) until else ", the first$until"
        val heap = turns.sumOf { it.heapBytes }
        return palette.paint(palette.quiet, " · ") +
            palette.paint(palette.strain, "$count$lead") +
            palette.paint(palette.quiet, " (${Mebibytes.of(heap)} kept)")
    }

    private fun notRunning(reason: String): String = palette.paint(palette.strain, "not running: $reason")

    // pad by VISIBLE width (ANSI escapes don't count toward column alignment).
    private fun pad(s: String, w: Int): String = s + " ".repeat((w - visible(s)).coerceAtLeast(1))

    private fun visible(s: String): Int = ansi.replace(s, "").length
}

/** One provider, before layout: the state glyph, the cells [COLUMNS] names, and the action — which is unpadded because
 *  nothing follows it on the line. */
private data class Row(val glyph: String, val cells: List<String>, val action: String)

/** The labelled columns, in order. A row's cells line up with these by index. */
private val COLUMNS = listOf("provider", "models", "upstream")

/** How a held turn's memory reads: in MiB, to one decimal. */
private object Mebibytes {
    // why: a binary mebibyte is exactly 2^20 bytes, independent of locale or the size of the held turn.
    private const val MEBIBYTE_BYTES = 1_048_576.0

    fun of(bytes: Long): String = "%.1f MB".format(java.util.Locale.ROOT, bytes / MEBIBYTE_BYTES)
}

// Why 3: with no rules between columns, whitespace is the only separator, and cells are free text whose own words are
// one space apart. A two-space gap is barely wider than a gap inside a cell; three reads as a column boundary.
private const val GAP = 3

// The state glyphs. These are the reason colour can be confined to one character per row, and the reason the table
// still reads with colour stripped — so they must stay visually distinct as SHAPES, not merely as tones.
private const val LIVE_GLYPH = "▸"

private const val STRAIN_GLYPH = "!"
