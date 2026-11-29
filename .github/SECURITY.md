# Security Policy

## Supported Versions

Security fixes ship in the next release of the latest minor line (0.7.x today). Older lines
get none, and there are no maintained release branches. Update to the latest release
(`splice upgrade`) before reporting.

## Threat model

splice is a single-user daemon, and its security boundary is your Unix account.

- **Everything listens on loopback.** The control plane and every head bind `127.0.0.1` and
  refuse a request whose `Host` is not `127.0.0.1`, `localhost` or `[::1]`, which closes DNS
  rebinding from a browser page.
- **Two keys.** The management key (`<state>/mgmt-key`, 0600) opens the whole control plane. A
  launched session holds only a turn key, derived one-way from it. The turn key opens that
  install's head turns, status-line routes and resume hooks, but no management route.
- **A Claude head serves its logins only to splice's own sessions.** A head that forwards the
  caller's own Claude login and also holds logins of its own runs a turn on one of those only
  for a caller that names the turn key in `x-splice-launch-proof`, as every session splice
  launches does, or that already forwards one of those logins. Any other caller gets a 401.
- **State is owner-only.** The state and log directories are 0700, and credentials are written
  0600 from the instant they exist.
- **Out of scope:** a process running as your own user. It can read `mgmt-key`, as it can read
  your other credentials. So can anyone who can already run code as you, including a model
  whose tools you let run commands. In scope: a key reaching a transcript, an argv or page
  another account or origin can read, or another account on the machine getting past the
  control plane's key.

## Linux `systemd-run --user` re-exec in `splice desktop launch`

On Linux, when Claude Desktop restarts itself in-app (for example after an update or relaunch), the
restarted Desktop process can carry the kernel's `NoNewPrivs: 1` bit, which every Code-tab session
started beneath it inherits and which prevents child sandbox helpers or `sudo` from functioning
inside the session.

When `splice desktop launch` (the managed `processWrapper` launcher; `PrivilegeEscape` /
`EscapedLaunch`) detects `NoNewPrivs: 1` in `/proc/self/status`, is not already inside an escaped
launch (`SPLICE_DESKTOP_ESCAPED=1`), and can reach the user's systemd manager
(`DBUS_SESSION_BUS_ADDRESS`, `$XDG_RUNTIME_DIR/bus`, or `$XDG_RUNTIME_DIR/systemd/private`), it
re-executes itself as a transient user unit (`splice-desktop-launch-<pid>`):

```text
systemd-run --user --pipe --wait --quiet --collect --same-dir --unit=splice-desktop-launch-<pid> -E NAME ... -- <command>
```

- **Same Unix user only:** `--user` runs strictly inside the caller's own systemd user manager as
  the same Unix user; it never escalates privileges or invokes root `systemd`.
- **No secret values on the command line:** environment variables are forwarded by name only
  (`-E NAME`, never `NAME=VALUE`), so `systemd-run` reads each value from its own environment and
  no key or token appears in `argv`. Only valid shell identifiers are passed, and systemd's own
  unit variables (`NOTIFY_SOCKET`, `LISTEN_PID`, `LISTEN_FDS`, `LISTEN_FDNAMES`, `INVOCATION_ID`,
  `JOURNAL_STREAM`, `SYSTEMD_EXEC_PID`, `MANAGERPID`, `WATCHDOG_PID`, `WATCHDOG_USEC`) are omitted.
- **Bounded lifecycle and fallback:** standard streams remain connected (`--pipe`), the launcher
  waits for exit (`--wait`), cleans up the transient unit (`--collect`), preserves the working
  directory (`--same-dir`), and relays `TERM`, `INT`, `HUP` (and `QUIT` where the JVM allows) to
  the unit via `systemctl --user kill --kill-whom=main`. If `systemd-run` or the user bus is
  unavailable, the launch runs directly in place.

## Reporting a Vulnerability

Report privately via **GitHub Security Advisories**:
https://github.com/torad-labs/splice/security/advisories/new

Do not open a public issue for a suspected vulnerability.

**Do not attach tokens, API keys, `~/.codex/auth.json`, or live request/response logs to a
report.** splice proxies a live ChatGPT Codex / xAI session; captured traffic can contain
bearer tokens and conversation content. Redact secrets and trim logs to the minimal
reproducing snippet before attaching anything.

## Response Expectations

This is a personal project maintained best-effort, not a funded security team. There is no
SLA. Reports are triaged as time allows; issues touching auth bypass, the loopback bind
contract, or secret leakage get priority.

## Reasoning-cache retention

`reasoning_cache` is on by default for ChatGPT, OpenAI Responses and Muse heads. It sends the
model's reasoning back with every earlier tool call in the conversation until the conversation compacts.
The daemon stores one JSONL file per conversation under `<state>/heads/<head>/reasoning/`,
in a 0700 directory with 0600 files. Each envelope contains the provider's encrypted reasoning
and any readable summary the provider supplied. The summary defaults to detailed where supported.
The envelope is base64-encoded JSON; base64 does not encrypt the readable summary.

The keyed cache survives a daemon restart and has no inactivity expiry. A conversation is removed
when it compacts, when the provider rejects its reasoning as stale, or when the head exceeds
8192 rounds or 64 MB across conversations, least recently used conversation first. Setting
`quirks = { reasoning_cache = false }` deletes the stored files the next time the daemon starts
(`splice restart`); removing the head deletes its directory at that start too. Entries are keyed by
conversation. Sending reasoning back through Claude Code's own transcript is a separate setting,
`replay_reasoning` in `[daemon]`, and defaults on.

Code mode is separate from this cache: its records keep the model's reasoning summaries in
plaintext on disk until 24 hours after the record's last use, checked every 5 minutes whether or not
the head is used again. [What splice keeps on your disk](../docs/wiki/disk-and-privacy.md#what-splice-keeps-on-your-disk)
lists the files splice writes, what each holds and how long it stays.
