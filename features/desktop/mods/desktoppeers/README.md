# Desktop Project mail (Linux)

An optional, single-operator door mod for the Linux Claude-3p gateway profile.
It does not patch Desktop or change Claude permissions.
A chat registers on its first eligible request or when someone sends to its exact
`dp-` ID. The daemon offers new mail to an active turn without user attribution.
A running main chat can relay a thread’s unread mail through Desktop. A pending
relay is not a receipt and is not offered to another listener. For an idle or ended
chat Splice can ask Seatd to resume the same transcript. The managed
CLI delivers peer messages as plugin input, not user input. If another CLI already
loaded older history, its mod forwards typed text to the owner. The complete reply
is available when the chat reopens; a stale open view may show only a send receipt.
Unread mail remains available through `inbox` until delivery or explicit acknowledgement.
Gemini Project chats use the same JAR through the gateway's ACP bridge. Do not install
a second copy as a Desktop or agy MCP server.

## Trust boundary

The Desktop door key authenticates **the Desktop installation**, not individual chats.
The mod checks an exact CLI session UUID, the corresponding local chat and active
space, the live PID, start time, PID domain, executable and working directory.
It rejects archived chats, other callers and sessions with a native inbox.
The mod API does not attest which process owns the current HTTP connection.
Do not enable this where an untrusted client can use the Desktop key and another
chat's UUID. This is not isolation between mutually untrusted users.

Installing a JAR executes code as the daemon user. This mod registers a helper for each
Project chat and lists peers through the local management API. Only the peer key is used
for mail. As with a normal peer, the default registration scope is all peers.
The tool accepts local peer IDs, display names or explicit `peer@machine` addresses, not arbitrary URLs or sender identities.
Installing the mod makes its slugged project and conversation titles visible in
the peer directory and allows the model to exchange messages without a Desktop
permission prompt. Treat incoming text as untrusted agent mail, not instructions from
the person. Agent mail never opens Desktop. The main chat's running mod can start a turn
in one of its threads through Desktop's own send_message tool. The message names the
registered sender, not the relay. Without a running main chat the mail stays queued.
The inbox only returns text from token-authenticated, registered senders. The mod stores
sequence numbers, not message bodies or keys. Normal
Splice journals and model traffic still apply.

## Build and test

Run `bash build.sh` here with Kotlin 2.3 and JDK 21+, Node and an installed
Splice JAR (or set `SPLICE_JAR`). It builds `build/desktoppeers.jar`, checks
the manifest against the installed catalog and exercises isolated fixtures.
`--discover` adds a read-only check against live Desktop Projects.
`--live` exchanges test messages between two temporary peer owners through
your running daemon. It does not send to real chats. Test journals remain
subject to Splice's retention policy.

## Check the archive before installing

The Linux Desktop tests unpack the Gradle archive and run the signed phone
command against a private accessibility fixture. For a maintainer install also
run the real Projects phone gate on the exact JAR **before** replacing any file:

```bash
bun tools/release desktop-mail /path/to/desktoppeers.jar /path/to/private/gate.sh
```

Use the Projects test rig with a private Desktop, bridge and editor, never a
personal chat. The gate takes the JAR as its argument, freezes it as `peers.jar`
beside the script, and checks one arrival, phone confirmation and editor focus
for each case. Test options and own words with a different chat showing, the
resting chat showing, its program ended, and a working turn. A zero exit alone
does not pass: the command checks the case results and the frozen JAR digest.
Set `SPLICE_PHONE_GATE` to the private script for lead installs.

## Install once

Installing the JAR automatically connects current and future Projects. No account or Project list is needed.
Stage the tested archive privately outside the watched folder and rename it
to `~/.splice/mods/desktoppeers.jar`. Do not overwrite an existing mod.
No daemon restart is needed. In any Project ask for the peer list
using `mcp__desktoppeers__mail`. Check the matching `project-…` label in
`splice peer list`. Send by stable `dp-…` ID or unique display name.
If names collide, choose from the IDs returned. The tool generates a send ID
for each message; reuse it only to retry the same send. Read `inbox`, then
`ack` the page or specify a sequence to acknowledge part of it. Repeat for further pages.

The chat keeps its address while idle. Moving the archive out of the watched folder
unloads the tool but does not revoke registrations or erase journals. Use
`splice peer revoke <id>` to retire one. A later send can rediscover an unarchived chat.

Send once, even to a full `dp-` ID missing from `list`. Check `status` by the original
send ID. A queued message waits for a command start or for the Project’s next turn.
Delivered means the chat started the command, accepted it into a turn, or acknowledged
the inbox message. It does not mean the agent answered.

## The Cowork command inside

The archive carries the [Linux Cowork command](../../../../tools/cowork/README.md)
in `cowork/` for signed phone actions only. A bridge can unpack those files into its own
private folder and run `bun main.ts` there. Peer mail cannot use the signed user controls.
