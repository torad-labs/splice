// NEW: the deadline a test gives a real worker when it asserts what a script DOES, never how fast. A test
// FIXTURE (LAYOUT-01) because this module's runtime tests and :app's two code-mode tests all start one.
//
// The runtime only checks that this hint is positive. What it times is opening the script's place on a host,
// a cold worker's boot included, against HostLaunch.startTimeoutMs. A test that asserts a DEADLINE passes its
// own small start budget there.
package splice.codemode

const val SCRIPT_DEADLINE_MS: Long = 30_000

/** How long the worker host waits for a worker to start. The default is this module's own (`internal` in
 *  main), so a sibling module's test that bounds a turn by it reads it here and not from a second copy. */
const val WORKER_START_TIMEOUT_MS: Long = DEFAULT_WORKER_START_TIMEOUT_MS
