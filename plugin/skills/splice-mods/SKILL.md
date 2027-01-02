---
name: splice-mods
description: "Build or troubleshoot Splice mods, hooks and MCP apps."
---
<!-- splice-managed: splice-plugin -->

# Build a Splice extension

Build against the installed Splice release. Don't patch the gateway or the copies of this skill
in a user's home. Choose where the extension belongs **before** running any code.

## One layout, two places

```text
<root>/.splice/mods/
  turnwatch/
    .splice-mod/mod.json
    hooks/hooks.json
    hooks/register.ts
    tools/probe.json
    tools/probe.md
  inventory.jar
<root>/.splice/mcp-services/
  notes.json            {"server": {"command": "notes-server", "args": ["serve"]}}
```

- **Global:** `<root>` is the operator's home, even with legacy or redirected daemon state. Every
  session gets it.
- **Project:** `<root>` is a folder the operator trusts in Claude Code. Only sessions whose
  verified project root is that folder get it.

Both places have the same powers: tools, `ui://` views, rows, pages and commands, turn and
session hooks, archive routes and lifecycle hooks, and MCP server records. Everything runs as the
operator, unsandboxed: the JAR inside the daemon, a TypeScript mod in its own Bun process, a
server record under the MCP hub. Manifest capabilities decide what Splice
hands a TypeScript mod; they are not a sandbox. Only
publish code the operator would run themselves.

**Trust is the gate for a project.** Claude Code's folder trust (`hasTrustDialogAccepted` for
the folder, or a parent up to its git root, in `~/.claude.json`) already lets the folder's
`.mcp.json` servers and hooks run as the user, so Splice serves the folder's `.splice/` under the
same grant and no other. An untrusted folder, and home itself, get nothing. Withdrawing trust
withdraws the project's mods, archives and records. Don't write trust on someone's behalf.

What a project gets, and how it differs from global:

- **Tools** reach the project's own sessions at the CLI and Desktop doors as
  `mcp__project_<server>__<tool>`, from both TypeScript mods and archives (door and `mcp`
  kinds). While the project is served, its mods and `kind = "mcp"` archives are also listed as
  MCP servers under their clean `<name>` (or a readable `<name>-<repo-slug>` when a global
  mod, mode, person's MCP server or another repository holds that name) in the MCP list of a
  launch in that repository and in Desktop's `claude_desktop_config.json` (its connectors);
  Desktop reads that file when it starts. Linked git worktrees share their main checkout's
  project, so one repository is one connector. Splice checks a session's folder when it offers it the tools.
  A call of an offered tool is refused only when the folder's trust is gone, and the daemon's log
  then has `[mods] refused <tool>`.
- **Hooks:** a project TypeScript mod hears its own project's sessions and turns only. An
  archive's door hooks run for its project's sessions after the global ones.
- **Rows:** `$.sessions.list()` and `next(e)` list only the project's sessions.
- **Names:** the daemon names a project mod `<name>` (`splice mod list`, `/mcp/<name>` with its
  `ui://` views, its rows, store and log), and a project `kind = "mcp"` archive serves
  `/mcp/<server>`; a collision with a global mod, mode or person's MCP server uses
  `<name>-<repo-slug>`, and two distinct repositories with the same mod name also get readable
  slugs. Legacy `<name>-<8hex>` entries are pruned on sync. Linked worktrees share their main
  checkout. The mod still knows itself as `<name>`. Archive routes answer
  only where no built-in, pinned or global route does. A project mod also gets
  `SPLICE_PROJECT_ROOT`.
- **MCP records** load in sessions started in the folder, one shared copy per server and
  folder, running in the folder (or its `cwd` resolved against it). See the MCP hub docs.

A project starts serving when a session launches or starts in it, or at its first door turn,
whose tools wait up to 10 s for its mods to load. It stops after 30 minutes without a session.
Verification needs a live Claude Code session registration in `~/.claude/sessions` naming the
folder. On Linux the door also checks kernel socket ownership and the process's working
directory; macOS has no such lookup, so the registration and the grant decide there.

## Choose the package

- **TypeScript, Bun:** start with [Mods v2](references/ts-mod-v2.md) and the
  [type contract](references/contract.ts). Use a lowercase alphanumeric name starting with a
  letter (40 characters max). Declare `tools: ["probe"]` and a tool schema of type `object`,
  put the tool description in its Markdown file and register a filtered `tool.call` handler.
  `hooks/hooks.json` lists `{"modules":["./register.ts"]}`. Global turn events are metadata-only
  observations, not rewrites. `launch.prepare` and `http.request` are refused, and `Register<"full">` is not served; use
  `Register` or `Register<"serve">`. Private request observations require a separate owner grant.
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
3. Global discovery runs at boot and samples filesystem metadata while the daemon runs. A
   served project's folder is sampled the same way. Confirm the **answer** changes after replacement,
   not just the filename or list. Test a malformed replacement in a disposable home: the
   previous accepted generation should still answer. A last-good snapshot isn't a backup
   across restarts. Restore the previous files by rename, or move the package out to withdraw it.
4. Check global TypeScript status with `splice mod list` or `GET /api/mods` (both list every
   extension with how it runs and where it is declared; TypeScript mods have `runtime: "ts"`), JARs with
   `GET /api/modes` (check callers and `server_taken`), then make a harmless call from the
   intended client. A client that caches its **tool list** may need a new session or Desktop
   relaunch to see new names. That doesn't require a daemon restart. For a project check the
   actual offer and call from two projects, including one without trust, not a global list:
   project mods appear in `splice mod list` as `<name>` or `<name>-<repo-slug>` once a session there starts.
5. Existing `splice mod install` copies and links and `[[mods.jar]]` pins still work. Keep pins
   for hash enforcement or URL downloads. To migrate a pin, rehearse in a scratch home first.
   Back up the config, binary and original archive, stage a copy, remove only that pin in the
   candidate config, preserve mode switches, run `splice check-config`, and compare tool and
   resource lists. The first upgrade or change to boot configuration needs a planned handover
   with the owner's approval. To undo, withdraw the loose copy and restore the original
   binary, archive and config together. Subsequent folder updates don't edit that configuration.
