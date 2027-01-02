// NEW: the harness (docs/specs/harness.md). A head's harness, built from what the daemon handed the head: the
// capabilities it declares, where its threads and the model's kept calls are recorded, and the log and clock the head
// runs by.
package splice.harness.capabilities

import splice.core.util.ElapsedClock
import splice.core.util.LogSink
import splice.harness.agent.DirectModeTools
import splice.harness.agent.ToolBounds
import splice.harness.hook.HookRuns
import splice.harness.threads.AgentAnswers
import splice.harness.threads.AgentBeside
import splice.harness.threads.AgentCalls
import splice.harness.threads.AgentRecords
import splice.harness.threads.AgentStops
import splice.harness.threads.CallOwners
import splice.harness.threads.RecordUpkeep
import splice.harness.threads.ThreadRecords
import splice.harness.workers.ContextGetter
import splice.harness.workers.GathererRun
import splice.harness.workers.HttpWorker
import splice.harness.workers.McpWorker
import splice.head.port.TurnHarness
import splice.head.wire.direct.DirectModes
import splice.http.HttpClients
import splice.upstream.LifecycleScope
import splice.upstream.codemode.ProcessDispatchers
import java.net.http.HttpClient
import java.time.Duration

public class HeadHarness(
    private val clients: HttpClients = HttpClients(),
    /** The daemon the head runs in, which a call it works is recorded by. */
    private val daemon: ProcessHandle = ProcessHandle.current(),
) {
    private fun workerClient(): HttpClient = clients.jdk(
        connectTimeout = Duration.ofSeconds(WORKER_CONNECT_S),
        redirects = HttpClient.Redirect.NEVER,
    )

    /** Desktop's direct transport needs no head records, hold queue or HTTP round interceptor. */
    public fun direct(head: String, inputs: HarnessInputs, log: LogSink): DirectModes {
        val client = workerClient()
        val io = ProcessDispatchers().io()
        val http = HttpWorker(client, io, inputs.keys)
        val mcp = McpWorker(inputs.mcpServers, client, io)
        // A tool's handler and a mode's hook run in a scope of this harness's own, as [of]'s do, and never in one the
        // daemon ends with its background work: a daemon that hands over closes that work while the replies it keeps
        // are still answering, and a reply kept there calls its tools until it ends. Nothing runs here but one job a
        // call, which ends with its call or at its time limit, so there is nothing left to end with the daemon.
        val scope = LifecycleScope(io)
        val hooks = HookRuns(head, inputs.hooks, http, mcp, scope, log)
        return DirectModeTools(head, inputs.tools, hooks, ToolBounds(head, scope, log))
    }

    /** The harness of head [head] over [inputs], logging to [log] and timing its holds by [clock]. */
    public fun of(head: String, inputs: HarnessInputs, log: LogSink, clock: ElapsedClock): TurnHarness {
        val client = workerClient()
        val io = ProcessDispatchers().io()
        val http = HttpWorker(client, io, inputs.keys)
        val mcp = McpWorker(inputs.mcpServers, client, io)
        val getter = ContextGetter(inputs.gatherers, GathererRun(io))
        val calls = CapabilityCall(http, mcp, getter)
        // The worker of a call made beside the client's, a mode's hook that passed its limit and the records' cleaning
        // outlive the turn that called them: the harness owns where they run.
        val scope = LifecycleScope(io)
        val records = ThreadRecords(inputs.recordsDir, log, RecordUpkeep(scope, clock, log))
        val stops = AgentStops()
        val hooks = HookRuns(head, inputs.hooks, http, mcp, scope, log)
        val answers = AgentAnswers(head, calls, stops, log, clock, scope, hooks)
        val kept = AgentRecords(inputs.recordsDir?.resolve(KEPT_DIR), log, RecordUpkeep(scope, clock, log))
        val besides =
            AgentBeside(inputs.capabilities, inputs.tools, kept, answers, scope, CallOwners(daemon), log)
        val agent = AgentCalls(head, inputs.capabilities, inputs.tools, kept, answers, besides, stops)
        return Harness(agent, calls, records, log, clock, hooks)
    }
}

/** why: a worker on this machine or the next answers a connection in well under this; one that cannot be reached is a
 *  failure the turn should not wait its whole time limit for. */
private const val WORKER_CONNECT_S = 10L

/** why: the threads' records are named by their thread, a main thread's by its session; the kept calls are named by
 *  their session too, so they sit in a folder of their own. */
private const val KEPT_DIR = "agent-calls"
