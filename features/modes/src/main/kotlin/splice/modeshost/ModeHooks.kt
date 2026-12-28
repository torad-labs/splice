// NEW: a mode's hooks as the harness's mode-hook port (modes/README.md, "Hooks"): the hooks of every mode on for the
// session's head and caller, in the order their manifests decide, each answered by the mode's handler in-process or by
// the worker its manifest names.
package splice.modeshost

import splice.harness.agent.AgentSession
import splice.harness.hook.HookAnswer
import splice.harness.hook.HookCall
import splice.harness.hook.HookMoment
import splice.harness.hook.HookRun
import splice.harness.hook.HookSpec
import splice.harness.hook.HookWorker
import splice.harness.hook.ModeHookPort
import splice.modes.api.FoundMode
import splice.modes.api.ModeCaller
import splice.modes.api.ModeHook
import splice.modes.api.ModeHookAnswer
import splice.modes.api.ModeHookCall
import splice.modes.api.ModeHookMoment
import splice.modes.api.ModeHookWorker
import splice.modes.api.ModeHooks as ModeHooksAnswer

/** Head [head]'s mode hooks, read from [modes] on every request, so a switch reaches the next one. */
public class ModeHooks(private val modes: DaemonModes, private val head: String) : ModeHookPort {
    override fun hooks(session: AgentSession): List<HookSpec> {
        val caller = ModeSessions.caller(session.caller) ?: return emptyList()
        val global = modes.hooksOn(head, caller).flatMap { mode -> mode.hooks.map { spec(mode, it, mode.name) } }
        return global + project(session, caller)
    }

    /** The hooks of the archives in the session's own trusted project, after the operator's. */
    private fun project(session: AgentSession, caller: ModeCaller): List<HookSpec> {
        val jars = modes.projectModes ?: return emptyList()
        val root = session.project?.root()?.path ?: return emptyList()
        return jars.catalog(root).filter { it.hooks.isNotEmpty() && modes.state(it, head, caller).on }
            .flatMap { mode -> mode.hooks.map { spec(mode, it, jars.store(root, mode)) } }
    }

    private fun spec(mode: FoundMode, hook: ModeHook, store: String): HookSpec = HookSpec(
        mode.name,
        hookMoment(hook.moment),
        mode.hookOrder,
        hook.timeoutS * 1_000L,
        hook.failClosed,
        worker(mode, hook, store),
    )

    private fun worker(mode: FoundMode, hook: ModeHook, store: String): HookWorker = when (val worker = hook.worker) {
        null -> HookWorker.InProcess(HookRun { call -> inProcess(mode, call, store) })
        is ModeHookWorker.Http -> HookWorker.Http(worker.url, worker.authEnv)
        is ModeHookWorker.Mcp -> HookWorker.Mcp(worker.server, worker.tool)
    }

    private fun inProcess(mode: FoundMode, call: HookCall, store: String): HookAnswer {
        val handler = mode.handler as? ModeHooksAnswer ?: return HookAnswer.Pass
        val run = ModeFailure.hook {
            handler.hook(
                ModeHookCall(
                    modeMoment(call.moment),
                    ModeSessions.from(call.session),
                    call.body,
                    modes.store(store),
                ),
            )
        }
        return when (run) {
            is ModeRun.Done -> answer(run.value)
            is ModeRun.Threw -> HookAnswer.Failed(run.said)
        }
    }

    private fun hookMoment(moment: ModeHookMoment): HookMoment = HookMoment.entries.first { it.wire == moment.wire }

    private fun modeMoment(moment: HookMoment): ModeHookMoment = ModeHookMoment.entries.first { it.wire == moment.wire }

    private fun answer(answer: ModeHookAnswer): HookAnswer = when (answer) {
        ModeHookAnswer.Pass -> HookAnswer.Pass
        is ModeHookAnswer.AddContext -> HookAnswer.AddContext(answer.text)
        is ModeHookAnswer.ChooseModel -> HookAnswer.ChooseModel(answer.model)
        is ModeHookAnswer.Refuse -> HookAnswer.Refuse(answer.reason)
        is ModeHookAnswer.Rewrite -> HookAnswer.Rewrite(answer.body)
        is ModeHookAnswer.Replace -> HookAnswer.Replace(answer.text)
        is ModeHookAnswer.Continue -> HookAnswer.Continue(answer.text)
    }
}
