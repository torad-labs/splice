---
name: splice-mods
description: >-
  Build, publish, replace and troubleshoot Splice TypeScript mods and external JAR modes,
  including trusted project tools, global MCP servers, MCP Apps, routes and lifecycle hooks.
---
<!-- splice-managed: splice-plugin -->

# Build a Splice extension

Build against the installed Splice release. Don't patch the gateway or the copies of this skill
in a user's home. Choose where the extension belongs **before** running any code.

## One folder layout, two trust boundaries

```text
<root>/.splice/mods/
  turnwatch/
    .splice-mod/mod.json
    hooks/hooks.json
    hooks/register.ts
    tools/probe.json
    tools/probe.md
  inventory.jar
```

- **Global:** `<root>` is the operator's home, even with legacy or redirected daemon state.
  Only publish code the operator trusts with their account. The JAR runs inside the daemon;
  the Bun process runs as the same user. Manifest capabilities are disclosure, not a sandbox.
  Global packages can observe sessions, serve MCP, and (for JARs) register routes and hooks.
- **Project:** `<root>` is the exact working directory Claude Code already trusts. Use small,
  self-contained **model tools** with text answers. Splice offers them on tool-bearing turns as
  `mcp__project_<server>__<tool>`, not on the shared MCP endpoint. App-only tools, views,
  rows, commands, prompts, hooks, HTTP routes and access to shared stores are not exported.
  A project package never becomes global because a client supplied a path or a session ID.

The project boundary currently requires Linux, a local CLI or Desktop Code door connection,
a unique live registration in the user's Claude Code sessions directory matching the process
and its working directory, kernel socket ownership, and explicit trust for that canonical path
in the user's Claude Code configuration. Trust is checked again on invocation. No parent
search, repository markers, transcript fallback, network relay or implicit home trust.
Don't write trust on someone's behalf. Missing evidence means no project tools.

Project workers need `bwrap` with user namespaces and `prlimit`. Validation and calls each run
in a fresh isolated process with only the package copy and runtime mounted, a temporary store,
no host network and no daemon credentials. No sandbox means no execution. Keep the tree below
8 MiB and 512 files/directories. Use regular files only; bundle dependencies. Don't expect
access to the checkout itself. Use a separate explicitly configured MCP server for work that
needs permissions beyond this boundary.

## Choose the package

- **TypeScript, Bun:** start with [Mods v2](references/ts-mod-v2.md) and the
  [type contract](references/contract.ts). Use a lowercase alphanumeric name starting with a
  letter (40 characters max). Declare `tools: ["probe"]` and a tool schema of type `object`,
  put the tool description in its Markdown file and register a filtered `tool.call` handler.
  `hooks/hooks.json` lists `{"modules":["./register.ts"]}`. Global turn events are metadata-only
  observations, not rewrites. `launch.prepare` and `http.request` are refused. Private request
  observations require a separate owner grant.
- **JAR, JDK 21:** follow the [mode API and archive layout](references/external-jar-mode.md).
  Compile against the installed `splice.jar` without bundling Splice. Include the index,
  manifest, tools and service provider. Set `on = true` or an appropriate `on_for` in the
  manifest. Global `kind = "door"` handles calls inside a turn; `kind = "mcp"` serves
  `/mcp/<server>` and can carry `ui://` resources. For lifecycle-only global modes use
  `tools = []` plus the hook declarations. Treat nullable `ModeSession.caller` as a hint,
  never authorization. See `modes/template`, `modes/templateapp` and `modes/gather` for examples.
- **Existing server:** use `splice mcp import` and `splice mcp sync` rather than wrapping
  a working MCP service as an extension.

## Publish, verify and roll back

1. Stage the complete package outside the watched folder on the same filesystem. Use private,
   non-symlink directories (0700) and files (0600). Keep backups **outside** the folder.
   Never copy an entire checkout or credential file. A new global folder is an execution grant.
2. Rename a finished JAR onto its stable filename. For TypeScript publish the whole folder by
   rename, then replace changed files atomically; don't edit a running state install.
   No TOML path, digest, install command or daemon restart is required for folder discovery.
   Keep the same names. Built-ins and existing pins reserve their names; managed TypeScript
   installs, including disabled ones, take precedence over loose copies.
3. Global discovery runs at boot and samples filesystem metadata while the daemon runs.
   Project discovery runs on eligible turns. Confirm the **answer** changes after replacement,
   not just the filename or list. Test a malformed replacement in a disposable home: the
   previous accepted generation should still answer. A last-good snapshot isn't a backup
   across restarts. Restore the previous files by rename, or move the package out to withdraw it.
4. Check global TypeScript status with `splice mod list` or `GET /api/mods`, JARs with
   `GET /api/modes` (check callers and `server_taken`), then make a harmless call from the
   intended client. A client that caches its **tool list** may need a new session or Desktop
   relaunch to see new names. That doesn't require a daemon restart. For project tools check
   the actual offer and call from two projects, including one without trust, not a global list.
5. Existing `splice mod install` copies and links and `[[mods.jar]]` pins still work. Keep pins
   for hash enforcement or URL downloads. To migrate a pin, rehearse in a scratch home first.
   Back up the config, binary and original archive, stage a copy, remove only that pin in the
   candidate config, preserve mode switches, run `splice check-config`, and compare tool and
   resource lists. The first upgrade or change to boot configuration needs a planned handover
   with the owner's approval. To undo, withdraw the loose copy and restore the original
   binary, archive and config together. Subsequent folder updates don't edit that configuration.
