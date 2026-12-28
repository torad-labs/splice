# Deleted tests: integrations-codemode (83)

### integrations/codemode/src/test/kotlin/splice/codemode/CodeModeArgumentRecoveryTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| caught serialization errors allow a later tool call in both execution modes | **duplicate**: Exercises only the unshipped GraalJS reference worker in testFixtures. The native host's argument rejection is tested directly. | NativeCodeModeRuntimeTest > malformed client function input rejects its promise without issuing a callback |

### integrations/codemode/src/test/kotlin/splice/codemode/CodeModeCapacityTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| cancelling an active script leaves a parked sibling resumable | **duplicate**: Cancellation here lives in the testFixtures reference pool. Native cancellation resumability is tested on the shipped runtime. | NativeCodeModeRecoveryTest > a callback remains available after its observer is cancelled while collecting siblings |

### integrations/codemode/src/test/kotlin/splice/codemode/CodeModeCodexGlobalsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| tools dot Name calls the client tool by its client name and text returns the evidence | **duplicate**: Globals come from the unshipped reference worker; the shipped host supplies its own, exercised by native callback and text tests. | NativeCodeModeRuntimeTest > client text results retain JSON-looking text as strings |
| ALL_TOOLS lists every nested tool with its description and tools dot call still runs | **duplicate**: ALL_TOOLS here is built by the testFixtures worker. The product's description content is asserted in the bridge. | CodeModeExecWireTest > a deferred tool's ALL_TOOLS description carries its declaration |
| text throws what JSON dot stringify throws, as codex's text does | **duplicate**: text() stringify semantics belong to the testFixtures worker; no shipped code changes it. | NativeCodeModeRuntimeTest > client text results retain JSON-looking text as strings |
| descriptions fill the frame at their escaped size and the rest reach ALL_TOOLS as a marker | **duplicate**: Description budgeting is in the testFixtures CodeModeWire, not shipped. The shared escaped-size frame encoder is tested upstream. | CodeModeProtocolTest > result chunks obey encoded frame ceiling with escaped max text and preserve results |
| a nested tool called with no argument sends an empty object, as codex does | **duplicate**: No-argument handling is in the testFixtures worker only; no product change turns it red. | NativeCodeModeRuntimeTest > malformed client function input rejects its promise without issuing a callback |

### integrations/codemode/src/test/kotlin/splice/codemode/CodeModeHostControlTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| another engine opening cannot stop the frame reader from resuming a parked cell | **duplicate**: Exercises the testFixtures host dispatcher; the shipped runtime does not use it. | NativeCodeModeRuntimeTest > callback results can arrive while a separate observation is pending |
| two held opens cannot consume another session's close controls | **duplicate**: Control-lane isolation of the testFixtures dispatcher only; unshipped code. | NativeCodeModeNotificationsTest > closing one native session cancels its pending notification delivery and keeps another session usable |
| duplicate opens of a hung engine cannot occupy its sibling's opening lane | **duplicate**: Opening lanes exist only in the testFixtures GraalJS host, so no product regression can show here. | NativeCodeModeRuntimeTest > simultaneous session callbacks retain separate results when returned in reverse order |

### integrations/codemode/src/test/kotlin/splice/codemode/CodeModeHostControlTimeoutTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a stale control failure cannot quarantine a cleared or replacement generation | **duplicate**: Generation quarantine of the testFixtures CodeModeHostDrains; nothing shipped is guarded. | NativeCodeModeRecoveryTest > handles from a retired runtime cannot wait on or terminate a new execution |

### integrations/codemode/src/test/kotlin/splice/codemode/CodeModeHostDeadlineTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a closed cached host is replaced before its exit notification is published | **duplicate**: Cached-host replacement in the testFixtures pool; shipped host loss is tested natively. | NativeCodeModeRecoveryTest > host loss fails accepted work while a new module runs in a fresh session |
| a late old admission cannot attach its engine open after the generation was cleared | **duplicate**: Admission race internal to testFixtures CodeModeHostDrains, which never ships. | NativeCodeModeRecoveryTest > handles from a retired runtime cannot wait on or terminate a new execution |
| an exit observer racing an opener cannot leave a stale admission attached after clearing | **duplicate**: Lock-region race in testFixtures drains only; unshipped. | NativeCodeModeRecoveryTest > host loss fails accepted work while a new module runs in a fresh session |
| abandoning engine admission rethrows the caller's original cancellation | **duplicate**: Cancellation rethrow in testFixtures drains; shipped observer cancellation is tested natively. | NativeCodeModeRecoveryTest > a callback remains available after its observer is cancelled while collecting siblings |

### integrations/codemode/src/test/kotlin/splice/codemode/CodeModeIncrementalRuntimeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a race dispatches its follow-up while the sibling callback remains pending | **duplicate**: Race scheduling of the testFixtures worker; the shipped runtime has the same scenario tested. | NativeCodeModeRuntimeTest > parallel callbacks retain independent promises and fast dependent branch advances |
| 32 escaped maximum sized results retain ids across byte partitioned frames | **duplicate**: Frame partitioning runs in the testFixtures transport; the shared product chunker and ceiling are tested directly. | CodeModeProtocolTest > result chunks obey encoded frame ceiling with escaped max text and preserve results |

### integrations/codemode/src/test/kotlin/splice/codemode/CodeModeOutboundFrameTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| queued calls stay in id order when the encoded call frame reaches its byte ceiling | **duplicate**: Call-batch splitting is testFixtures worker code; the only shared product piece, the frame encoder, is tested upstream. | CodeModeProtocolTest > result chunks obey encoded frame ceiling with escaped max text and preserve results |

### integrations/codemode/src/test/kotlin/splice/codemode/CodeModeRuntimeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| Promise all resumes with original outputs in resolved call order | **duplicate**: Exercises only the unshipped GraalJS testFixtures worker. Shipped runtime's out-of-order result matching is asserted natively. | NativeCodeModeRuntimeTest > parallel callbacks retain independent promises and fast dependent branch advances |
| four full batches reach the cell cap and the thirty third call is refused | **duplicate**: The 32-call cap belongs to the legacy testFixtures worker. The shipped native host has no such code here, so no product change reaches it. |  |
| approved catalog may exceed execution call limit | **duplicate**: Catalog size acceptance in the unshipped reference worker only; no product code under test. |  |
| worker denies host lookup and exposes no common runtime APIs | **duplicate**: Sandbox check targets the testFixtures GraalJS worker, which never ships. It protects no production security boundary. |  |
| worker protocol fault is fatal rather than a completed guest error | **duplicate**: Fatal-frame protocol of the fixture worker and fixture CodeModeFrames; the shipped runtime uses gRPC instead. |  |
| malformed fatal diagnostics fail closed | **duplicate**: Parses malformed fatal frames with testFixtures CodeModeFrames. No shipped parser involved. |  |
| duplicate client result ids fail closed | **duplicate**: Survivor asserts duplicate result ids throw IllegalArgumentException on the shipped runtime. | NativeCallbackCancellationTest > withdrawn siblings do not break the live call or weaken result validation |
| oversized client result fails closed | **duplicate**: 64 KiB result limit is enforced by testFixtures code only; shipped code cannot break it. |  |
| one host runs a second live cell while the first stays parked | **duplicate**: One parked script with maxWorkers 1 followed by a second start is exactly the capacity 1 case the parameterized covering test runs. | CodeModeCapacityTest.kt > a parked script never queues a new script behind a legacy worker hint |
| runtime close reaps a worker still waiting for its initial reply | **duplicate**: Worker reaping here is testFixtures process management; no shipped code runs. | CodeModeCapacityTest > closing the runtime during an admitted start is worker loss not caller cancellation |
| close releases the cell when protocol output close fails | **duplicate**: Cleanup of the fixture WorkerChannel and JvmCodeModeCell with a synthetic process; neither ships. |  |
| a timed out reap retains cleanup ownership until actual host exit | **duplicate**: Reap ownership of the testFixtures WorkerChannel; no production change can turn it red. |  |
| an already exited host releases a late cleanup observer exactly once | **duplicate**: Late exit observer on the testFixtures WorkerChannel only. |  |
| cells do not share JavaScript globals | **duplicate**: Global isolation of fixture GraalJS contexts; the shipped runtime's state isolation is asserted natively. | NativeCodeModeRuntimeTest > stored values survive cells and remain isolated between sessions |
| closed runtime rejects new cells | **duplicate**: Its only assertion, a start after runtime close failing with an IllegalStateException cause, is the second half of the covering test. | CodeModeCapacityTest.kt > closing the runtime closes parked cells and refuses new starts |
| closed cell rejects any further advance | **duplicate**: Fixture cell only; shipped closed-cell refusal is asserted by the survivor. | NativeConnectionLifecycleTest > closing a script tells its reader the session closed |
| stop during a result exchange remains worker loss | **duplicate**: Stop race inside testFixtures JvmCodeModeCell, which never ships. | CodeModeCapacityTest > closing the runtime closes parked cells and refuses new starts |
| local close during an exchange is not relabeled worker loss | **duplicate**: Local-close versus worker-loss labelling exists only in the testFixtures cell; no product code exercised. |  |
| exchange cancellation is preserved even when a stop has won | **duplicate**: Cancellation precedence in the testFixtures cell only. |  |
| a stopped host classifies even an already closed channel as worker loss | **duplicate**: Fixture SharedWorkerChannel; survivor asserts a stopped host reports worker loss. | CodeModeCapacityTest > closing the runtime closes parked cells and refuses new starts |
| an explicitly closed channel on a live host stays a local closure | **duplicate**: Closed-channel classification in testFixtures SharedWorkerChannel only. |  |

### integrations/codemode/src/test/kotlin/splice/codemode/CodeModeSessionIsolationTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a session exhausting its guest heap cannot exhaust a concurrently parked sibling | **duplicate**: Guest heap isolation of the legacy GraalJS engine, not the shipped native host; costs 6.75s. |  |
| a program starts in a session whose older program is parked and whose newer one was closed | **duplicate**: A control on the fixture runtime; survivor starts a new program after closing one on the shipped runtime. | NativeCodeModeRuntimeTest > timed yield and termination address only their own running cell |
| an exec item starts in a session whose older program is parked and whose newer one was closed | **duplicate**: Streaming variant is a whole-source read in testFixtures; no shipped path exercised. | NativeCodeModeRuntimeTest > timed yield and termination address only their own running cell |
| fifty parked sessions resume with their own callback results | **duplicate**: 13.6s load on the unshipped runtime; result isolation is asserted on the shipped one. | NativeCodeModeRuntimeTest > simultaneous session callbacks retain separate results when returned in reverse order |

### integrations/codemode/src/test/kotlin/splice/codemode/CodeModeSharedHostTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a hundred parked scripts do not hold admission for the next script | **duplicate**: Same admission outcome on the same fixture pool, without a hundred cells. | CodeModeCapacityTest > a parked script never queues a new script behind a legacy worker hint |
| guest retained heap measurement sees allocations and the memory gate can fail | **duplicate**: Measures heap limits of the testFixtures WorkerSession and GraalVM itself; no product code. |  |
| a malformed cell frame replies with a fatal error without abandoning its sibling | **duplicate**: Malformed-frame handling of the testFixtures shared worker; the shipped runtime does not use this protocol. |  |
| aggregate isolate exhaustion leaves parked sibling contexts alive | **duplicate**: Aggregate heap behaviour of GraalVM through the testFixtures WorkerSession; no shipped code involved. |  |

### integrations/codemode/src/test/kotlin/splice/codemode/CodeModeWireFailureTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a cut while writing a frame is worker loss | **duplicate**: CodeModeWire lives in testFixtures, the legacy reference worker never shipped. No product change can turn this red. |  |
| a cut before the header or inside the payload is worker loss | **duplicate**: Exercises only the testFixtures CodeModeWire reader; the native gateway speaks gRPC and never uses it. |  |
| invalid complete lengths JSON and object shapes remain protocol failures | **duplicate**: Frame-parsing classification of the fixture-only wire format. No product source is under test. |  |

### integrations/codemode/src/test/kotlin/splice/codemode/CodeModeWorkerBootTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a worker that starts slower than the advance deadline still runs its script | **duplicate**: Start-versus-advance deadline of JvmCodeModeRuntime, a testFixtures class excluded from the shipped gateway. |  |
| a long execution is not killed by the former advance deadline | **duplicate**: Tests the fixture JVM runtime's advance deadline handling; production runs the native host instead. |  |
| a failed host boot is reaped and a later start boots a healthy replacement | **duplicate**: Boot-failure reaping in the testFixtures host pool. No product code change reaches it; costs 31 seconds. |  |
| concurrent retries after a failed boot elect exactly one replacement host | **duplicate**: Single-replacement election in the testFixtures host pool, not the shipped native pool; costs 32 seconds. |  |
| a replacement host uses the daemon archive after the installed path is swapped | **duplicate**: Worker archive pinning is testFixtures code; production only removes old archives (RetiredWorkerArchives). |  |
| an install before first runtime refuses a mismatched daemon archive before spawn | **duplicate**: Mismatched-archive refusal belongs to the fixture-only JVM worker launcher, which no release starts. |  |
| boot capture precedes first runtime and survives an install before the first script | **duplicate**: Boot-time archive capture is fixture-only; the shipped daemon no longer pins a worker jar. |  |
| a worker still starts after the home a test lent the process at boot is deleted | **duplicate**: Guards test-JVM hygiene of the fixture worker archive pin, not any shipped behaviour. |  |
| a worker's first frame is ready or a failed start, never an early answer | **duplicate**: CodeModeFrames.parseReady and CodeModeFatalFrame are testFixtures; the native host protocol never uses them. |  |

### integrations/codemode/src/test/kotlin/splice/codemode/CodeModeWorkerReportTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| unallowed tool completes with the rejection reason | **duplicate**: The rejection text comes from the fixture GraalJS worker, not the native host. |  |
| a rejected client result carries the tool error text and the log so far | **duplicate**: Error and log reporting of the fixture GraalJS worker only. |  |
| syntax failure is returned without source text | **duplicate**: Syntax-error formatting is produced by the fixture GraalJS worker, which never ships. |  |
| output past the text ceiling is truncated behind a marker not fatal | **duplicate**: Log truncation counter is in testFixtures CodeModeWorker; the product's CodeModeLimits marker is asserted directly elsewhere. | CodeModeLimitsTest (integrations/upstream), truncation marker assertions |

### integrations/codemode/src/test/kotlin/splice/codemode/CodeModeWorkerTaskDeathTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a program nested too deep to parse ends with its own error, as a syntax error does | **duplicate**: Parser stack overflow handling in the fixture GraalJS worker; no product code involved. |  |
| a program whose member chain overflows the worker's stack ends with its own error, never a lost worker | **duplicate**: Stack overflow handling in the fixture GraalJS worker with a pinned JVM stack; not shipped. |  |
| a task that dies of a JVM error with no program cause ends as a lost worker and retires its process | **duplicate**: Task-death retirement is implemented in testFixtures SharedWorkerChannel and pool, not product code. |  |

### integrations/codemode/src/test/kotlin/splice/codemode/HostReplyAddressTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an unknown request id fails the caller instead of hanging | **duplicate**: Reply address validation lives in the testFixtures host channel; native transport is gRPC. |  |
| a wrong cell id fails the caller instead of corrupting sibling results | **duplicate**: Wrong-cell reply handling is testFixtures-only; no shipped path reads these frames. |  |
| a failed boot closes its host before an undispatched caller can request a replacement | **duplicate**: Failed-boot close ordering of testFixtures SharedWorkerChannel. No product change can fail it. |  |
| a reply proof belongs only to its issued cell request and host generation | **duplicate**: HostReplyAddresses is a testFixtures class, so this proof check protects no shipped security boundary. |  |

### integrations/codemode/src/test/kotlin/splice/codemode/NativeCodeModeNotificationsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a subscribed notification settles before any foreground observation without a duplicate Notified step | **duplicate**: It asserts a notification settles then the cell completes with no Notified step, which the non-native notification test already asserts with the same Notified-then-Completed sequence. | NativeCodeModeRuntimeTest > notification arrives while the native cell remains available for completion |

### integrations/codemode/src/test/kotlin/splice/codemode/NativeCodeModeRuntimeTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| explicit yield retains one cell and wait returns only its suffix | **duplicate**: Yield then suffix-only output is asserted by two surviving native tests; no distinct mutation found. | NativeCodeModeRuntimeTest > an explicit yield after the callback is not mistaken for an expired observation |
| simultaneous sessions with the same native cell id keep their callbacks isolated | **duplicate**: Two sessions each issue one Read and get their own answer back, which the reverse-order test already asserts with identical structure and assertions. | NativeCodeModeRuntimeTest > simultaneous session callbacks retain separate results when returned in reverse order |

### integrations/codemode/src/test/kotlin/splice/codemode/SharedWorkerChannelCellCloseTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| closing one cell ends its withheld exchange and accepts its late reply | **duplicate**: Cell close and late replies in testFixtures SharedWorkerChannel; no shipped code exercised. |  |
| cancelling an exchange releases its slot while the cell and host stay healthy | **duplicate**: Slot release on cancellation in the fixture-only worker channel. |  |
| an authenticated late task death closes the generation without a retained caller | **duplicate**: Late fatal-frame handling in the fixture-only worker channel. |  |
| a cancelled slot cannot claim a fatal reply through a stale recipient lookup | **duplicate**: Race in the testFixtures channel's pending map; product code never runs it. |  |
| a fatal control reply without an owed result wakes its waiter before the control deadline | **duplicate**: Fatal control reply wake-up in the fixture-only worker channel. |  |

### integrations/codemode/src/test/kotlin/splice/codemode/WorkerArtifactPinsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a pin is named by the opened bytes and hardlinked when possible | **duplicate**: WorkerArtifactPins lives in testFixtures (legacy reference worker, never shipped). No product change can turn this red. |  |
| a link to a swapped pathname is replaced by a copy of the opened archive | **duplicate**: Exercises only the testFixtures WorkerArtifactPins; no shipped code is behind the swapped-link fallback. |  |
| a symlink source pins its bytes rather than following later target installs | **duplicate**: Symlink pinning is testFixtures-only behaviour of the unshipped reference worker. |  |
| a failed partial copy leaves no published pin and a retry succeeds | **duplicate**: Partial-copy publication is testFixtures-only code; nobody using the product would notice. |  |
| boot reaps gone and reused owners but preserves live owners and unknown births | **duplicate**: Owner reaping here is testFixtures-only; product RetiredWorkerArchives is separate code with its own test. |  |
