# Deleted tests: features-share (6)

### features/share/src/test/kotlin/splice/share/LanAdmissionTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a machine on a carrier's 100_64 network is not on a tailnet, so its neighbours are turned away | **duplicate**: Dropping the whole-host-prefix rule admits the carrier neighbour in the sibling test too. | LanAdmissionTest > a tailnet machine that also sits on a carrier's network turns that range away |

### features/share/src/test/kotlin/splice/share/RemoteLaunchesTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a linked command runs no status line, since a team's server answers none | **restates-source**: Asserts that statuslineCommand equals the literal "" that RemoteLaunches.kt:157 hard-codes, so it only goes red when that line is edited on purpose. |  |

### features/share/src/test/kotlin/splice/share/RemotePeersTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a remote session keeps its plain name unless one here or on another machine has it | **duplicate**: The route-level peer list asserts plain names, local-name collision and the same name on two machines. | TailnetPeersTest > the peer list shows another machine's sessions by plain name, and a shared name with its machine |

### features/share/src/test/kotlin/splice/share/ShareDoorTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| an unknown path under the door is a 404 in the machine's name | **duplicate**: Only checks a 404 status for an unknown door path, the same not-found branch that the GET-alone test already pins for PUT, DELETE and PATCH. | ShareDoorTest.kt > the launch and the models are read with GET alone, as a team's door reads its models |

### features/share/src/test/kotlin/splice/share/ShareListenerTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a daemon with no door says this machine runs none | **duplicate**: Same listener, same /door/launch request, same 404 and same "devbox runs no door" text as the ShareDoorTest test it duplicates. | ShareDoorTest.kt > a daemon with no door says devbox runs none |

### features/share/src/test/kotlin/splice/share/TailnetOwnerCheckTest.kt

| Test | Why it went | What still covers it |
|---|---|---|
| a machine of the same owner is admitted under the name Tailscale gives it | **duplicate**: The same-owner admission under the Tailscale name is also asserted by the real-CLI test on the same BUILD_BOX address, which would fail if the owner check broke. | TailnetOwnerCheckTest.kt > the real CLI runner reads a JSON answer and passes the argv whole |
