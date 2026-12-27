# Desktop Project mail (Linux, Splice 0.8.0)

An optional, single-operator door mod for the Linux Claude-3p gateway profile.
It does not patch Desktop, change Claude permissions, create a seat or wake an idle model.
A chat registers on its first eligible model request, not when you open a sidebar item.
A new message changes the mail tool's description at the next request that offers tools.
The model must call the inbox tool to read it. A transport receipt is not a read receipt.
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

Installing a JAR executes code as the daemon user. This mod registers owner-bound
helpers and lists peers through the local management API. Only the peer key is used
for mail. As with a normal peer, the default registration scope is all peers.
The tool accepts local peer IDs, display names or explicit `peer@machine` addresses, not arbitrary URLs or sender identities.
Installing the mod makes its slugged project and conversation titles visible in
the peer directory and allows the model to exchange messages without a Desktop
permission prompt. Treat incoming text as untrusted. No messages are appended
to a user or system prompt. Only token-authenticated, registered senders' text is
returned. The mod stores sequence numbers, not message bodies or keys. Normal
Splice journals and model traffic still apply.

## Build and test

Run `bash build.sh` here with Kotlin 2.3 and JDK 21+, Node and an installed
Splice JAR (or set `SPLICE_JAR`). It builds `build/desktoppeers.jar`, checks
the manifest against the installed catalog and exercises isolated fixtures.
`--discover` adds a read-only check against live Desktop Projects.
`--live` exchanges test messages between two temporary peer owners through
your running daemon. It does not send to real chats. Test journals remain
subject to Splice's retention policy.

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

Move the archive out of the watched folder to unload it. Already registered helpers
retire with their owner process; removing the archive alone does not revoke
them or erase journals. Use `splice peer revoke <id>` for immediate retirement.

For an idle conversation, the separate [Linux Cowork command](../../../../tools/cowork/README.md)
can open the original chat and submit a fixed inbox notification. The JAR alone does not wake Desktop.

## The Cowork command inside

The archive carries that command's files in `cowork/`, so one file installs and updates both. Splice never runs them
and serves no tool, page or route for them: a chat that can call `mail` can't type into Desktop through it. A program
that holds the pinned signing key, as Torad Code does, unpacks `cowork/` to a private folder of its own and runs
`bun main.ts` there. That needs neither the daemon nor a running session. Replacing the archive updates the mail tool
within seconds and the command at its next start; one that is already putting a message in finishes on its own files.
