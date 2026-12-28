# Deleted tests: integrations-http (6)

### integrations/http/src/test/kotlin/splice/http/HttpClientsTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| jdk and ktor Java factories talk to a loopback HTTP server | **tests-framework**: Checks that the JDK HttpClient and Ktor Java client fetch a body from a stub com.sun HttpServer; it exercises the libraries, and our factory's behaviour is already covered by 11170. |  |

### integrations/http/src/test/kotlin/splice/http/SseResponseTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a body that ends normally is delivered whole and closed clean | **duplicate**: A normally ended SSE body delivering its last frame is exercised through the real head. | HeadServerPacedReleaseTest > the end of a message after a burst reaches the client at once |

### integrations/http/src/test/kotlin/splice/http/ingress/IngressShutdownTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| drain forwards a message it does not own unchanged and unreleased, even while draining | **tests-framework**: IngressDrain is a SimpleChannelInboundHandler&lt;ByteBuf>, so Netty's type matcher forwards a DefaultHttpContent before our code runs; the test checks Netty dispatch, not our logic. |  |

### integrations/http/src/test/kotlin/splice/http/listen/DescriptorAdoptionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a client that connects while no daemon is serving is answered by the next one | **duplicate**: Survivor connects while nobody accepts and asserts the next engine answers it. | DescriptorAdoptionTest > an idle kept-open connection is closed at drain start, so its next request waits for the next daemon |
| an engine stop leaves the manager's socket listening, so the same descriptor serves again | **duplicate**: Stops and restarts over the same adopted descriptor without pausing, asserting the manager socket stays active and serves. | DaemonServerRestartTest > startLive and stopLive preserve a socket-activated listener on the same address |
| a draining engine stops accepting, finishes its turn, and the next engine answers the queued client | **duplicate**: Survivor covers pause, in-flight completion, stop after pause, and the queued client answered by the next engine. | DescriptorAdoptionTest > an idle kept-open connection is closed at drain start, so its next request waits for the next daemon |
