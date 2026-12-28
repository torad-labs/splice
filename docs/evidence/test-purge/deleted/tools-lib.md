# Deleted tests: tools-lib (2)

### tools/lib/browser.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| applies standard sandbox-safe flags and leaves executablePath undefined when unset | **duplicate**: Its only extra assertion is a caller-mutation guard; the default args list is already pinned exactly by the replacement/extraArgs test, which goes red on any change to defaults. | browser.test.ts > browserLaunchOptions > supports args replacement, extraArgs deduplication, and Playwright options passthrough |

### tools/lib/daemon.test.ts

| Test | Why it went | What still covers it |
|---|---|---|
| resolves once isReady returns true | **duplicate**: It asserts an internal poll count of three; readiness resolving is already proven end to end by the startDaemon test, which hangs or fails if waitForReady never resolves. | daemon.test.ts > startDaemon > spawns a process, validates /health JSON body + pid, and stops cleanly |
