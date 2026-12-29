package splice.codemode

import splice.codemode.host.HostLaunch

/** A fresh reference runtime over the worker classpath the build hands the tests. */
internal fun referenceRuntime(): JvmCodeModeRuntime = JvmCodeModeRuntime(
    launch = HostLaunch(classpath = checkNotNull(System.getProperty("codeMode.testClasspath"))),
    advanceTimeoutMs = SCRIPT_DEADLINE_MS,
)
