package splice.diagnostics.testing

import kotlinx.coroutines.Job
import splice.diagnostics.probe.LocalRuntimeWatch
import splice.diagnostics.probe.TurnPathProbeLoop

fun LocalRuntimeWatch.checkNow() = tick()

fun LocalRuntimeWatch.watchJob(job: Job): Job = supervise(job)

fun TurnPathProbeLoop.watchJob(job: Job): Job = supervise(job)
