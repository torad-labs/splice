// NEW: Oct 16, 2026 (whatever a person can do in the console, an agent should be able to do too). The relay
// that lets `splice console <action>` drive the console a person has open. The CLI posts one order; the daemon hands
// it to the tab the person looked at last, which acts on its own page (pilot.js) and posts its answer back, and the
// CLI prints that answer. The daemon reads nothing in an order but its action word: what a tap or a fill does is the
// page's to decide, so a new console control needs no daemon change to be driven.
package splice.app.control

import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import splice.core.json.SpliceJson
import splice.core.util.JsonScalars
import splice.diagnostics.probe.MS_PER_SECOND
import splice.http.JsonReply
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/** How long a tab's ask for its next order is held open before it answers "nothing" and the tab asks again. */
private const val ASK_MS = 20_000L

/** A tab that has not asked in this long is gone: closed, hidden, or its machine asleep. */
private const val GONE_MS = ASK_MS + 10_000L

/** How long an order waits for the page's answer: a tap on a link waits for the next page, and an act waits for the
 *  calls it started to settle (pilot.js), so this sits well above both. */
private const val ANSWER_MS = 25_000L

// why: allow a page to reconnect after daemon handover within the CLI's thirty-second request budget.
private const val RECONNECT_MS = 3_000L

/** A tab names itself with a random word the page draws once; anything longer is not one of ours. */
private const val MAX_TAB_NAME = 64

/** An order carries a few words and a target, never a document. */
private const val MAX_ORDER_BYTES = 65_536

internal class ConsolePilot {

    /**
     * One order on its way to a page; [taken] once a tab's ask carried it away, after which it may have run. Its text
     * carries the order's own id, so two orders are never equal.
     */
    private data class Order(val id: String, val text: String) {
        @Volatile
        var taken = false
    }

    /** One open console tab: the orders waiting for its next ask, and the ask the daemon is holding open for it. */
    private class Tab(asking: Long) {
        val queue = ArrayDeque<Order>()
        var waiter: CompletableDeferred<Order?>? = null

        /** When it last asked. A tab is born at its first ask, never at 0, so an order picking between its creation and
         *  its stamp cannot read it as long gone. */
        @Volatile
        var askedAt = asking

        @Volatile
        var focusedAt = 0L

        /** It let an order go unanswered: other tabs go first until it asks again. */
        @Volatile
        var owes = false

        @Volatile
        var hidden = false
    }

    private val tabs = ConcurrentHashMap<String, Tab>()
    private val arrivals = MutableStateFlow(0L)

    /** An order's answer as the CLI waits on it, and the tab it went to. */
    private data class Awaited(val answer: CompletableDeferred<String>, val tab: Tab)

    private val answers = ConcurrentHashMap<String, Awaited>()
    private val json = SpliceJson.ignoreUnknown

    /** The CLI's side: one order for the tab the person looked at last, answered with what the page said. */
    suspend fun order(body: String): JsonReply {
        val long = body.encodeToByteArray().size > MAX_ORDER_BYTES
        val order = if (long) null else JsonScalars.objectOrNull(json, body)
        if (order == null || JsonScalars.str(order, "action").isNullOrBlank()) {
            val why = if (long) {
                "an order is at most 64 KiB; send less at once"
            } else {
                "an order is a JSON object that names an action"
            }
            return refused(HttpStatusCode.BadRequest, why)
        }
        val tab = target(order) ?: return refused(
            HttpStatusCode.Conflict,
            "No console tab is listening. Open the console with `splice console` and take a fresh snapshot.",
        )
        val id = UUID.randomUUID().toString()
        val answer = CompletableDeferred<String>()
        answers[id] = Awaited(answer, tab)
        try {
            val sent = Order(id, JsonObject(order + ("id" to JsonPrimitive(id))).toString())
            deliver(tab, sent)
            val said = withTimeoutOrNull(ANSWER_MS) { answer.await() }
            return said?.let { JsonReply(HttpStatusCode.OK, it) } ?: unanswered(tab, sent)
        } finally {
            answers.remove(id)
            synchronized(tab) { tab.queue.removeAll { it.id == id } }
        }
    }

    /** An order no answer came back for. One still waiting in the queue is taken back, so nothing was done; one a tab
     *  carried away may have run. Either way the tab goes behind the others until it asks again, since a closed tab
     *  never does. */
    private fun unanswered(tab: Tab, sent: Order): JsonReply {
        val taken = synchronized(tab) { sent.taken.also { if (!it) tab.queue.remove(sent) } }
        tab.owes = true
        val wait = ANSWER_MS / MS_PER_SECOND
        val sentence = if (taken) {
            "the console took the order but did not answer in $wait s, so it may have run. Run " +
                "`splice console snapshot` before you try again."
        } else {
            "The selected tab did not collect the order within $wait s. It expired without acting. " +
                "Show that tab and use `splice console snapshot` to see its current controls."
        }
        return refused(HttpStatusCode.GatewayTimeout, sentence)
    }

    /** Only a fresh, untargeted observation can follow another tab through a reconnect. A delayed
     * click or fill must never land on a screen the caller hasn't seen. */
    private suspend fun target(order: JsonObject): Tab? {
        val selected = pick()
        if (selected != null) return selected
        val action = JsonScalars.str(order, "action")
        if (action != "read" && action != "snapshot") return null
        if (!(order["words"] as? JsonArray).isNullOrEmpty()) return null
        return withTimeoutOrNull(RECONNECT_MS) {
            arrivals.first { pick() != null }
            pick()
        }
    }

    /** The page's side: its ask for the next order, held open until one comes or [ASK_MS] passes (204). */
    suspend fun next(tabName: String?, focused: Boolean): JsonReply {
        if (tabName == null || !ownName(tabName)) {
            return refused(HttpStatusCode.BadRequest, "a tab asks under its own name")
        }
        val now = System.currentTimeMillis()
        dropGone(now)
        val tab = tabs.computeIfAbsent(tabName) { Tab(now) }
        tab.askedAt = now
        tab.owes = false
        tab.hidden = false
        if (focused) tab.focusedAt = now
        val wait = synchronized(tab) {
            tab.queue.removeFirstOrNull()?.let { return JsonReply(HttpStatusCode.OK, taking(it)) }
            // A newer ask replaces an older one: the page that sent the older one has stopped listening to it.
            tab.waiter?.complete(null)
            CompletableDeferred<Order?>().also { tab.waiter = it }
        }
        arrivals.update { it + 1 }
        val got = awaitOrder(tab, wait)
        return got?.let { JsonReply(HttpStatusCode.OK, it.text) } ?: JsonReply(HttpStatusCode.NoContent, "")
    }

    private suspend fun awaitOrder(tab: Tab, wait: CompletableDeferred<Order?>): Order? = try {
        withTimeoutOrNull(ASK_MS) { wait.await() } ?: lateOrder(tab, wait)
    } finally {
        synchronized(tab) { if (tab.waiter === wait) tab.waiter = null }
    }

    /** The page's answer to the order it was handed, passed to the CLI that is waiting on it. */
    fun answer(body: String): JsonReply {
        val id = JsonScalars.str(JsonScalars.objectOrNull(json, body), "id")
        val waiting = id?.let(answers::remove)
            ?: return refused(HttpStatusCode.NotFound, "no order is waiting on that answer")
        // A tab that answers is alive, however long the act took since its last ask.
        waiting.tab.askedAt = System.currentTimeMillis()
        waiting.answer.complete(body)
        return JsonReply(HttpStatusCode.OK, "{}")
    }

    /** A tab the person just looked at says so at once, without dropping the ask it holds open. */
    fun focus(tabName: String?): JsonReply {
        tabName?.let(tabs::get)?.focusedAt = System.currentTimeMillis()
        return JsonReply(HttpStatusCode.OK, "{}")
    }

    /** A tab that is closing or hidden takes no more orders. */
    fun leave(tabName: String?): JsonReply {
        // Keep an uncollected order tied to this page's random ID across a hide/show cycle.
        // A new page starts with a different ID and cannot inherit the order.
        tabName?.let(tabs::get)?.let { tab ->
            synchronized(tab) {
                tab.hidden = true
                tab.waiter?.complete(null)
                tab.waiter = null
            }
        }
        return JsonReply(HttpStatusCode.OK, "{}")
    }

    /** An order that landed as the ask ran out still goes to this ask: its page is still listening. */
    private suspend fun lateOrder(tab: Tab, wait: CompletableDeferred<Order?>): Order? {
        val landed = synchronized(tab) {
            if (tab.waiter === wait) tab.waiter = null
            !wait.complete(null)
        }
        return if (landed) wait.await() else null
    }

    /** The random word a page draws for itself: letters, digits and dashes, and short. */
    private fun ownName(tabName: String): Boolean =
        tabName.length in 1..MAX_TAB_NAME && tabName.all { it.isLetterOrDigit() || it == '-' }

    /** Marks [order] carried away by an ask; called under the tab's lock. */
    private fun taking(order: Order): String {
        order.taken = true
        return order.text
    }

    private fun deliver(tab: Tab, order: Order) {
        synchronized(tab) {
            val waiting = tab.waiter
            tab.waiter = null
            if (waiting != null && waiting.complete(order)) taking(order) else tab.queue.addLast(order)
        }
    }

    /** Swept as a tab asks and as an order picks one: browsing alone makes tabs, and may never send an order. */
    private fun dropGone(now: Long) {
        tabs.values.removeIf { now - it.askedAt > GONE_MS }
    }

    /** The tab the person looked at last, among those still asking; one that let an order go unanswered goes last. */
    private fun pick(): Tab? {
        dropGone(System.currentTimeMillis())
        return tabs.values.filterNot { it.hidden }
            .maxWithOrNull(compareBy<Tab>({ !it.owes }, { it.focusedAt }, { it.askedAt }))
    }

    private fun refused(status: HttpStatusCode, sentence: String): JsonReply =
        JsonReply(status, buildJsonObject { put("error", sentence) }.toString())
}
