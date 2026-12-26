# Topology reads

The daemon boots through `Main` and `TopologyLoader.loadForBoot`: validate the file and
the settings beside it before binding. A part of the file that cannot be used is left
out and named in `Topology.off`, and the rest runs; a file that cannot be read as TOML,
or a control port or state folder that cannot be used, stops the start. The daemon keeps
two topologies: the one it runs, without the parts that are off, and the one the file
declares (`LoadedTopology.declared`), which the writer and later reads compare with.
A single `TopologySnapshot` for that file is shared by account
management, native login setup, local model probes, MCP synchronization, upgrade
and price policies, the topology writer and the live-window reader.

The snapshot caches one parsed revision by digest, not by time or file size. Reads
observe the current bytes, including external edits. A bad or missing file is a
failed read, not permission to serve a previous declaration or create a new file.
A live read of a `[daemon]` switch goes through `HeldBack`, as the start does, so a
switch nobody can read is off.
Writer candidates are parsed against their own bytes; the locked write still checks
the original bytes. Reading a declaration never hot-applies it: `TopologyWindows`
retains its own live-key checks, local probes and running digest. Restart preflight
validates the current candidate and its external dependencies anew.

Moving `[daemon].state_dir` relocates Splice's stores, not client-owned files.
`StatePaths` retains the selected home separately for native logins, sessions, MCP
and launch. The login locations come from the booted declaration; the control plane
never reopens the file to decide which logins its heads use.

## Without a running daemon

The following commands need to read or create configuration independently:

- `Command`, `StatusCommand`, `LoginCommand`, `LaunchOwnerCommand`, `LaunchCatalogs`,
  `DesktopLaunchEnv` and `ShareTopologyFile` resolve the current installation.
- `SetupCommand`, `SetupHeads`, `SetupModes`, `SetupAutoUpdate`, `SetupMcpShare`
  and `DesktopOfferCommand` inspect or edit a candidate before starting it.
- The CLI paths in `InstallWiring`, `ModelsWiring.run`, `TraceWiring` and `PerfWiring`
  support installation and offline inspection.
- `check-config`, the boot canary and listener inventory use one read-only `ConfigPreflight`.
  They and `ConfigFixOffer` share the daemon’s mode, route and runtime checks with
  current-build restart and launcher preflight. An upgrade checks the successor jar’s
  declarations with that jar, not the outgoing build’s mode catalog.
