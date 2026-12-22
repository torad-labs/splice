package splice.setup.testing

import splice.core.head.HeldTurnReading
import splice.core.terminal.CliPalette
import splice.core.terminal.ColorDepth
import splice.core.usage.QuotaFull
import splice.core.util.LocalTimeText
import splice.core.util.WallClock
import splice.daemonclient.gateway.GatewayLineup
import splice.setup.status.StatusReadings
import splice.setup.status.StatusTable

/** The lines `splice status` prints for a lineup, without colour. */
public class StatusRows(
    clock: WallClock = WallClock(System::currentTimeMillis),
    times: LocalTimeText = LocalTimeText(),
) {
    private val table = StatusTable(CliPalette(ColorDepth.NONE), clock, times)

    public fun lines(
        lineup: GatewayLineup,
        refusedUntil: Map<String, Long> = emptyMap(),
        full: Map<String, QuotaFull> = emptyMap(),
        held: Map<String, List<HeldTurnReading>> = emptyMap(),
        refusing: Map<String, String> = emptyMap(),
    ): List<String> = table.lines(
        lineup,
        StatusReadings(quotaResetAtEpochSeconds = refusedUntil, quotaFull = full, held = held, refusing = refusing),
    )
}
