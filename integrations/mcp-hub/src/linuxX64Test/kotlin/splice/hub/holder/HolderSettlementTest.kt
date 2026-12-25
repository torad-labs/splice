package splice.hub.holder

import splice.hub.io.Bytes
import kotlin.test.Test
import kotlin.test.assertEquals

class HolderSettlementTest {
    private val toServer = Bytes()
    private val toControl = Bytes()
    private val settlement = HolderSettlement(toServer, toControl).also { it.controlChanged(true) }

    @Test
    fun cancelledCallsTheServerNeverAnswersLeaveRoomForNewCalls() {
        for (n in 1..CANCELLED_CALLS) {
            val key = "f:$n"
            settlement.acceptClient(call(key), recorded = true)
            settlement.acceptClient(cancel(key), recorded = true)
            assertEquals(emptyList(), events(), "call $n is still the server's until it has the cancel")

            settlement.serverFed(toServer.size)
            assertEquals(listOf(HolderProtocol.Event.Settled(key)), events())
            settlement.acceptControl(HolderControlWire.acknowledge(key))
        }
    }

    @Test
    fun aCancelledCallAnsweredAnywaySettlesOnce() {
        settlement.acceptClient(call("f:1"), recorded = true)
        settlement.acceptClient(cancel("f:1"), recorded = true)
        settlement.serverFed(toServer.size)
        assertEquals(listOf(HolderProtocol.Event.Settled("f:1")), events())

        settlement.clientDelivered("""{"jsonrpc":"2.0","id":"f:1","result":{}}""")
        assertEquals(emptyList(), events())
    }

    private fun call(key: String): String = """{"jsonrpc":"2.0","id":"$key","method":"tools/call"}"""

    private fun cancel(key: String): String =
        """{"jsonrpc":"2.0","method":"notifications/cancelled","params":{"requestId":"$key"}}"""

    /** What the holder told the front since the last read. */
    private fun events(): List<HolderProtocol.Event> {
        val lines = toControl.text(0, toControl.size).lines()
        toControl.clear()
        return lines.mapNotNull(HolderProtocol::event)
    }
}

/** One more than the calls a holder retains at once. */
private const val CANCELLED_CALLS = 513
