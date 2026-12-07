[README](../../README.md) · [Wiki Home](README.md)

# Getting started

Install Splice, connect a plan or an API key, and launch Claude Code on it. The installer checks your prerequisites, verifies every file it downloads (a SHA-256 check always, and the build-provenance attestation when the GitHub CLI is signed in), finishes with `splice doctor`, and offers the optional `seatd` runtime. No GitHub account is needed.

## Requirements

**Platforms:** Linux and macOS natively; **Windows via WSL2** (run `wsl --install` in PowerShell once, then do everything below inside the WSL shell; it behaves exactly like Linux). Native Windows shells are refused by the installer with the same guidance: the launch shim and daemon are Unix programs.

On macOS, Splice identifies sessions from launcher-written process records; sessions launched outside Splice remain unknown. Hosted MCP servers have no memory cap or OOM protection on macOS. The per-turn write bound still runs on macOS, without the kernel acknowledgement count.

| Dependency | Why | If missing |
| --- | --- | --- |
| **Java 21+** | the spliced daemon ships as a fat jar | nothing to do: the installer takes any Java 21+ on the machine, and on a machine with none it downloads Eclipse Temurin's Java 21 runtime for Splice alone ([below](#java)) |
| **Claude Code** | Splice wraps it; `claude` must resolve on PATH | `curl -fsSL https://claude.ai/install.sh \| bash` (the native installer; no Node needed) |
| **curl** + **bash** | the installer, and the launch shim, which is plain `sh` and `curl` | preinstalled almost everywhere |
| **perl** | the installer takes the lock `splice upgrade` holds, so an install and an upgrade never write the same files at once, and only perl can take that kind of lock from a shell | preinstalled on macOS, Debian and Ubuntu; elsewhere `sudo dnf install perl`, `sudo pacman -S perl`, `sudo zypper install perl` or your package manager's equivalent (a minimal container or Alpine image often has none). The installer needs a 64-bit Linux (x86-64 or aarch64) or macOS perl; with none it stops before it changes anything, and never installs without the lock |
| **GitHub CLI** (optional) | signed in, it lets release installs and `splice upgrade` also verify each asset's build-provenance attestation | [cli.github.com](https://cli.github.com), then `gh auth login`; without it the install still verifies checksums and prints the command that checks provenance later |
| **seatd** (optional) | the runtime behind Claude Desktop on Splice, Gemini through Antigravity, live model switching, and Splice session launching and inspection | the installer, `splice setup` and `splice setup --update` offer it; [The seatd runtime](#the-seatd-runtime) has every way to install it |
| **Bun** (optional) | runs [mods](modes-and-extensions.md) (`splice mod`) | [bun.sh](https://bun.sh); only mods need it |

You don't have to pre-check any of this: `install.sh` verifies every dependency up front and prints the exact fix for your machine's package manager. When you run `./install.sh` with both input and output attached to a terminal, it also offers to run each fix, with consent (the default is no). `splice doctor` re-verifies everything at any time.

## Install a release

```bash
curl -fsSL https://splice.torad.ai/download/install.sh | bash
```

`splice.torad.ai/download` is a Cloudflare Worker in front of an R2 bucket that holds every published release. `/download/install.sh` is the installer of the newest stable release, `/download/latest/<file>` redirects to that file in the newest stable release, `/download/v<version>/<file>` is one release (a published version never changes), and `/download/releases.json` is the list of releases that auto-update and `splice upgrade --check` read. Prereleases never become `latest`.

The installer puts the jar and the `splice-launch` shim in `~/.local/share/splice/`, links `splice` and your launch commands into `~/.local/bin` (make sure that is on your PATH), and runs `splice doctor`. A daemon that was already running stays on its old build until you restart it. When the installer replaces an existing install (a jar and a `splice.toml` were already there) and runs in a terminal, it asks whether to restart the daemon onto the new build now (default yes). The installer ends with the next command to run: `splice setup` on a first install, `splice setup --update` when a `splice.toml` already exists.

The piped command explains the optional `seatd` runtime bundle and skips its download. When the installer itself runs in a terminal, it asks before downloading `seatd` for Desktop gateway mode, live switching, Gemini through Antigravity, and Splice session launching and inspection. It remembers your answer for future Splice upgrades. You can also choose it later in `splice setup --update` or `splice desktop on`. See [The seatd runtime](#the-seatd-runtime).

To pin one version instead of following `latest` (prereleases never become `latest`):

```bash
curl -fsSL https://splice.torad.ai/download/v0.7.0/install.sh \
  | env SPLICE_VERSION=v0.7.0 bash
```

`SPLICE_VERSION` is what selects the release the installer downloads; the version in the URL only chooses which copy of the installer script you run.

### What the installer does

`install.sh` takes no command-line flags. Everything it accepts is an environment variable ([the table below](#installer-environment-variables)). In release mode it runs these steps in order:

1. **Platform check.** Linux and macOS go on; a native Windows shell (MINGW, MSYS, Cygwin) stops with the WSL2 instructions, and any other system stops with an unsupported-platform message.
2. **Prerequisites.** Java 21+ (chosen or downloaded, [below](#java)) and `perl` (with `mkfifo`), then `curl` and `claude`. A missing `curl` or `claude` is printed with its fix and counted, and the install goes on; `splice doctor` re-checks them. A missing `perl` is printed with its fix and stops the install, because it is what takes the install lock.
3. **Download and verify.** It downloads the release's `sha256sums.txt`, then this platform's jar, checks its SHA-256 and attestation, then `splice-launch` with the same two checks ([Verification](#verification)). On Linux x86-64 it also downloads the MCP hub pair, `splice-mcp-holder` and `splice-mcp-front`, when the release lists both, and verifies them the same way. The hub needs `systemd --user`; with no pair, the daemon runs MCP servers in its own process.
4. **Validate before anything goes live.** The candidate jar must answer `version` with `splice <version>`, and the jar and `splice-launch` must agree on both the shim generation and the release. A pair that does not match is refused with the launcher it needs.
5. **Take the install lock, then replace atomically.** The installer takes `~/.local/share/splice/releases/.upgrade.lock`, the lock `splice upgrade` holds while it works. If an upgrade or another install holds it, the installer says so and stops before it changes anything; run it again when the other one is done. Then the previous jar, shim and hub pair are copied aside and the new files move into place. If any later step fails, or the install is stopped (Ctrl-C, a closed terminal, `kill`), the installer puts back the previous files, the `current` and `previous` links and the release folders, and says `previous installation restored`. When even that fails it keeps the copies and prints the exact `mv` commands that finish the restore by hand.
6. **Lay the install.** It runs the new jar's `splice init` (writes a starter `splice.toml` under `~/.config/splice/` when there is none, and the splice manager's folder) and `splice install` (links `splice` and every command your `splice.toml` names into `~/.local/bin`, on Linux lays Splice's systemd user units, and lays the bundled Splice plugin files). It then checks that `~/.local/bin/splice` exists and is not dangling, and rolls back otherwise.
7. **Record the release.** It keeps a pristine copy of this release under `~/.local/share/splice/releases/<version>/`, with `releases/current` pointing at it and the release that was current becoming `releases/previous`. The folder is built whole beside the others and renamed into place, and a failure here puts the install back as above. Once `releases/current` names the new release, it clears displaced copies and writes `~/.local/share/splice/managed-install` (the marker that lets auto-update replace this install). That is what [`splice upgrade --rollback`](upgrading-to-0.7.0.md#roll-back-to-064) goes back to.
8. **Check and offer.** It runs `splice doctor` (its findings are next steps with their fixes, never an installer failure), offers or refreshes `seatd`, releases the install lock, and then offers the daemon restart.

The release folder serves these files: `splice.jar` (one jar for every platform, about 476 MB), one jar per platform at about 210 MB (`splice-linux-amd64.jar`, `splice-linux-aarch64.jar`, `splice-darwin-aarch64.jar`, `splice-windows-amd64.jar`), `splice-launch`, `install.sh`, `splice-mcp-holder`, `splice-mcp-front`, the four `seatd-0.1.0-<platform>.tar.gz` archives, `bom.cdx.json` (the software bill of materials), `dependency-licenses.json`, `LICENSE`, `THIRD_PARTY_NOTICES.md`, `THIRD_PARTY_LICENSES.txt`, `PROVENANCE.md` and `sha256sums.txt`. The installer takes your platform's own jar when the release lists it, and `splice.jar` otherwise (an Intel Mac, for one). Either way it lands as `~/.local/share/splice/splice.jar`.

A download is resumable: a try ends when the connection takes more than 30 seconds or no data arrives for `SPLICE_DOWNLOAD_STALL_S` seconds, and the installer resumes where it stopped. Three tries in a row that get no further end the install with how far it got. A server error (an HTTP 4xx or 5xx) ends it at once.

### Installer environment variables

| Variable | Effect |
| --- | --- |
| `SPLICE_VERSION=vX.Y.Z` | install that release instead of `latest` |
| `SPLICE_JAVA=/path/to/java` | use this Java (it is tried first; a Java below 21 is skipped) |
| `SPLICE_NO_JAVA_DOWNLOAD=1` | stop and print the package command instead of downloading a Java runtime |
| `SPLICE_SHARE_DIR`, `SPLICE_BIN_DIR` | install somewhere other than `~/.local/share/splice` and `~/.local/bin` |
| `SPLICE_DOWNLOAD_STALL_S` | seconds without progress before a download try counts as stalled (default 60) |
| `SPLICE_NONINTERACTIVE=1` | never prompt, even in a terminal: fixes are only printed, the seatd question is only explained, and the daemon is not restarted for you |
| `SPLICE_REQUIRE_ATTESTATION=1` | with a signed-in `gh`, refuse a file that has no attestation instead of warning ([Verification](#verification)) |
| `SPLICE_RELEASE_BASE_URL=<url>` | download from this folder instead of `splice.torad.ai/download` (a mirror; it must hold `sha256sums.txt` and the files it lists). A `file://` folder skips the attestation check. The `seatd` download and `splice upgrade` read the same variable |
| `SPLICE_JAR=/path/to.jar`, `SPLICE_SHIM=/path/to/splice-launch` | install a jar you already have instead of downloading one; the sibling `splice-launch` is found beside it, or fetched from the release the jar names |
| `SPLICE_CONFIG=/path/to/splice.toml` | the topology file the installer looks for when it chooses between the `splice setup` and `splice setup --update` hints |

### Java

The installer looks for Java 21 or newer: `SPLICE_JAVA`, the Java an earlier install linked, the `java` on your PATH, `JAVA_HOME`, macOS's `/usr/libexec/java_home`, and the folders JDKs install to (`/usr/lib/jvm`, `/Library/Java/JavaVirtualMachines`, Homebrew, SDKMAN, `~/.jdks`, mise, asdf). A Mac's `/usr/bin/java` is skipped, because it only forwards to another JDK. On a machine with none, it downloads Eclipse Temurin's Java 21 runtime (about 50 MB, from Adoptium's releases on GitHub), checks it against the sha256 pinned in `install.sh`, and unpacks it into `~/.local/share/splice/runtime/`. Only Splice runs it: the Java the installer chose is linked at `~/.local/share/splice/java`, which the launcher runs, and your PATH and system Java stay as they are.

The runtime download exists for Linux (x86-64 and aarch64) and macOS (Intel and Apple silicon). On a musl Linux (Alpine) or a processor Temurin does not build for, the installer stops and prints the package command for that machine. With `SPLICE_NO_JAVA_DOWNLOAD=1` it does the same on any machine.

A checkout build (below) needs a full JDK and does not take the downloaded runtime.

### Verification

**What is checked automatically.** Every file the installer downloads goes through the same two checks, in this order:

1. **SHA-256.** The file is hashed and compared with its line in the release's `sha256sums.txt`. A missing line, a mismatch, or a machine with neither `sha256sum` nor `shasum` aborts the install. The Java runtime is checked against the hash pinned inside `install.sh`, and the `seatd` archive against the hash pinned inside the jar.
2. **Build provenance.** When the GitHub CLI is installed and signed in, the installer runs `gh attestation verify <file> --repo torad-labs/splice` on the jar, the shim and the hub pair. The release workflow attests every file that `sha256sums.txt` lists, so a genuine release passes. A file whose attestation fails verification aborts the install.

**What fails closed.** A SHA-256 mismatch, a failed attestation, a jar that does not answer `version`, a jar and shim that are not a pair, a hash tool that is missing, and a download that stops three tries in a row each end the install before anything goes live, and the previous jar and shim stay as they were. With no signed-in `gh`, the install does not fail: it continues on the SHA-256 match, says `build provenance not checked here, gh is not installed` (or `is not signed in`), and ends with the commands that check provenance later. A file that has no attestation at all (a build published to the download site without one) is the one case that only warns: in a terminal the installer asks `continue installing using verified SHA-256? [Y/n]`, and a piped install continues. `SPLICE_REQUIRE_ATTESTATION=1` makes that case fatal too.

Both checks come from the same download site as the installer, so they catch a corrupted or swapped file but not a swapped `install.sh`. To be sure of your source, verify the files yourself. `splice upgrade` makes the same two checks, and auto-update (`[daemon] auto_update`) checks only `sha256sums.txt`.

**By hand.** Pick the jar for your machine (`splice-linux-amd64.jar`, `splice-linux-aarch64.jar` or `splice-darwin-aarch64.jar`; `splice.jar` on an Intel Mac) and check it and the shim:

```bash
cd "$(mktemp -d)"
base=https://splice.torad.ai/download/v0.7.0
curl -fsSLO "$base/sha256sums.txt"
curl -fsSLO "$base/splice-linux-amd64.jar"
curl -fsSLO "$base/splice-launch"
grep -E ' (splice-linux-amd64\.jar|splice-launch)$' sha256sums.txt | sha256sum -c -   # macOS: shasum -a 256 -c -
gh attestation verify splice-linux-amd64.jar --repo torad-labs/splice
gh attestation verify splice-launch --repo torad-labs/splice
```

Each `sha256sum -c` line must read `OK`, and `gh attestation verify` must print that it verified the attestation and exit 0. To also require that the release workflow built the file, add `--signer-workflow torad-labs/splice/.github/workflows/release.yml`, the check the maintainers run before publishing.

To check what is already installed, hash the live jar and compare it with the line for your platform's jar in `sha256sums.txt`, or verify its attestation. The installed jar is a copy of the platform's jar, so its hash and attestation are the same:

```bash
sha256sum ~/.local/share/splice/splice.jar
gh attestation verify ~/.local/share/splice/splice.jar --repo torad-labs/splice
gh attestation verify ~/.local/share/splice/splice-launch --repo torad-labs/splice
```

Before replacing anything, the installer runs the candidate jar's `version` and `shim-version` and requires the jar and launcher to match each other; if activation or linking fails, the previous jar and shim are put back.

### From source

```bash
git clone https://github.com/torad-labs/splice.git
cd splice
./install.sh
```

From a checkout, `install.sh` builds the fat jar instead of downloading one. It needs a full JDK 21 and runs `./gradlew :app:shadowJar` (on Linux x86-64 it also builds the MCP hub pair).

### Let your agent do it

Give this prompt to any coding agent with shell access:

```text
Install splice (https://github.com/torad-labs/splice) on this machine and verify it works:
1. Check prerequisites: bash, curl, perl, Java 21+, and Claude Code
   (`claude` on PATH). Install anything missing with this machine's package manager:
   show me each install command and ask before running it.
2. Install from source: `git clone https://github.com/torad-labs/splice && cd splice
   && ./install.sh` (or use the release one-liner from the README instead).
3. Make sure ~/.local/bin is on my PATH (add it to my shell rc if not).
4. Ask me for an OpenRouter API key (I can create one at https://openrouter.ai/keys),
   store it with `splice key set OPENROUTER_API_KEY --stdin`, without printing it, then run
   `splice add openrouter --yes`. The key store also works with a systemd-managed daemon.
5. Run `splice doctor` and fix anything it flags. Every failing check prints its own
   fix command. Repeat until it reports no blockers.
6. Tell me it's ready: `splice launch claude`, then `/model`, picks an OpenRouter model.
```

The agent can drive that loop for the same reason you can: `splice doctor` prints the fix for every failing check.

## Guided setup

```bash
splice setup
```

`splice setup` is what the installer tells you to run next on a first install. It is a guided flow that asks its questions first, shows a summary, and writes nothing until you confirm. Every question is skippable, and the default answer is the safe one. Without a terminal it asks nothing and takes each default: no plan is connected and no optional program is installed, it links the commands, it turns on MCP sharing between sessions (that question's default is yes, unless `[daemon] mcp_share` is already set), and it ends on `splice doctor`.

| Step | What it asks or shows | What it writes when you confirm |
| --- | --- | --- |
| 1. What it found | A line naming the sign-ins and keys it can use (a ChatGPT, Grok, Kimi or Muse sign-in, in splice or in the vendor's own app; an OpenRouter key), whether splice is running, Claude Desktop with the mode splice has it in, `agy`, `codex`, and what Claude Code's managed settings say for the Code tab | nothing |
| 2. Plans to connect | A tick list: `codex` (ChatGPT), `grok`, `kimi`, `muse`, `deepseek`, `openrouter`. A row starts ticked when splice already holds its sign-in or key, or the vendor's own app is signed in. A plan already in `splice.toml` shows as `already installed`. Escape or Ctrl-C ends setup. It then names the three kinds added by command: `splice add claude`, `splice add api-key --name NAME --base-url URL` and `splice add local --name NAME --base-url URL --model ID:WINDOW` | per plan, what `splice add <plan> --yes` writes: a provider and head in `splice.toml`, and for a key plan an API key in `~/.config/splice/keys.toml` (0600) |
| 3. Models | For each ticked plan, which of its models to write and their context windows, and whether to run one short live turn against it once it is up (default no) | the `--model id:window` rows of that plan's `splice add` |
| 4. Launchers | `claude-splice` command in `~/.local/bin` (pre-selected by default on Linux and macOS), and, where Claude Desktop is installed, the `Claude (Splice)` app launcher in your applications folder (pre-selected on macOS) | the chosen links and launcher |
| 5. Claude Desktop | Only where Desktop is installed and off Splice (or on the older Code-tab door): put all of Desktop on Splice with `splice desktop on`? (default no, with a second confirmation that names what it costs) | what `splice desktop on` writes, then the managed `processWrapper` offer |
| 6. Local model | Only on Linux x86-64 with an NVIDIA card and no `bonsai` head yet: hand the card to `rig`, which downloads about 9 GB (about 18 GB of disk in all), writes a systemd user unit and starts the runtime (default no) | `rig`'s files under `~/.local/share/rig`, a `bonsai` head |
| 7. MCP | Share MCP servers between sessions, which uses less memory (default yes; not asked when `[daemon] mcp_share` is already set), then, only when there is something to bring in or `agy` or `codex` is present, an opt-in import of MCP servers you already have and a sync to the harnesses you pick | `[daemon] mcp_share`, the hub's systemd units when sharing is on, the Splice MCP registry and the harness files (backed up first). See [MCP hub and sync](mcp-hub-and-sync.md) |
| 8. Codex peer hooks | Only when `codex` is installed: install (default no) or migrate (default yes) the peer hooks in `~/.codex/hooks.json` | the hooks, with the old file kept as `hooks.json.bak` |
| 9. Modes | One yes/no for each mode that is off (default no); the two sample modes are never offered | `[modes.<name>] on = true`, then one daemon restart |
| 10. Automatic updates | Install new releases automatically? (default no; not asked once `splice.toml` has said it) | `[daemon] auto_update = true` |
| 11. seatd | Install `seatd`? Not asked when it is installed. The default answer is yes when you chose Desktop, the Claude (Splice) app launcher or have `agy`, and no otherwise | your answer in `~/.splice/state/seatd.json` and the bundle ([The seatd runtime](#the-seatd-runtime)) |
| 12. Summary | Everything above in one list, then `Install now?` (default yes). No cancels with nothing written | the install below |

After you confirm, setup does the work in this order: it writes the starter `splice.toml` if there is none and links the commands, adds each plan, restarts the daemon once after the last one, and retires the command each `splice add` linked, because a plan's models run in `claude` through the Splice gateway (`/model`) and custom head commands are deprecated (`splice claude restore <name>` brings one back). It then installs the chosen launchers, the local model, `seatd`, the MCP and hook choices, the modes and the auto-update flag, turns Desktop on, offers the managed `processWrapper` policy, and checks `agy`'s readiness. Last come a sign-in prompt for each plan that still needs one, the optional live turns, and `splice doctor`, which runs whether or not you connected a plan. It closes with the next command to type (`splice launch claude`, or `claude-splice` when setup linked it) and the one anonymous request splice makes by itself, an hourly price-table fetch that `refresh_prices = false` under `[daemon]` turns off.

Your own `claude` and Claude Desktop stay on your personal account. Setup names `splice desktop on` for putting all of Claude Desktop on Splice instead. Claude's models on your own Claude plan run on a head of their own, which is deprecated, added with `splice add claude`.

### `splice setup --update`

```bash
splice setup --update
```

`splice setup --update` is the checkup for an install that already exists. It asks nothing about the plans and heads you have, and offers only what this release can do that your install does not do yet. Run it after every upgrade (the upgrade's "What's new / action needed" list points to it), and again after you install Claude Desktop, `agy` or `codex` on a machine that already runs Splice. It needs an existing `splice.toml`; without one it says `Run splice setup first.` and exits 1. It asks these, skipping any that has nothing to offer:

1. **Upkeep, no question.** The Antigravity shim is laid where it is missing or stale (`Laid the Antigravity shim at <path>`).
2. **`seatd`**, when it is not installed (default no).
3. **Launchers** you do not have yet: `claude-splice` and the `Claude (Splice)` app.
4. **Claude Desktop on Splice** (`splice desktop on`), or a move off the older Code-tab door. With no `seatd` it offers to install it and enable Desktop together.
5. **Managed `processWrapper` policy**, when Claude Code's managed settings do not name both keys: install or merge it now (what `splice desktop wrapper --install` does, with a backup and `sudo` where needed), show the commands, or skip ([Claude Desktop](claude-desktop.md#managed-code-tab-launcher)).
6. **MCP import and harness sync.**
7. **Codex peer hooks**, installed or migrated.
8. **Modes** that are off. A running daemon restarts onto any you turn on.
9. **`[daemon] auto_update`.**
10. **`agy` readiness**, when `agy` is installed: `seatd`, the managed policy, the Gemini shim and `agy`'s sign-in, each reported as `ok` or `!`, with an offer to run `agy acp --login` and restart the daemon.

The one gap it only reports is systemd for the MCP hub, a program splice doesn't install: it prints what to do. It ends on `splice doctor` and a footer: `Up to date.`, or `N open items listed above.` when something was declined or failed. Without a terminal it asks nothing: it prints each gap, then `Run splice setup --update in a terminal to set these up.`, or `Nothing new to set up in what splice checked.` Running it again is safe, because each step only offers what is still missing.

## The seatd runtime

`seatd` is an open-source program that Splice installs only with your consent. Splice runs `seatd` to hold terminal sessions it can attach to, read and stop, and Claude Desktop's Code tab uses it for Gemini and live model switching. Without it, terminal `claude` and every provider keep working.

| What needs `seatd` | Without it |
| --- | --- |
| `splice desktop on` (all of Claude Desktop on Splice) | in a terminal, the command asks to install it, then offers `Retry`, `Continue without seatd (no Gemini/live-switch)` or `Cancel`; with no terminal it prints why and leaves Desktop unchanged. `--yes` is not consent to download it |
| Gemini through Antigravity and live `set_model` switching in the Code tab | both stay off; `splice doctor` and `splice setup --update` say that `seatd` is missing |
| `splice launch claude` (a named seat with peer registration), and its `--name`, `--detach`, `--brief` and `--json` options; see [Seat and availability options](door-and-launchers.md#seat-and-availability-options) | plain `splice launch claude` prints `seatd is not installed (run 'splice setup --update' or 'splice desktop on'); launching claude directly` and runs Claude Code directly; the four options refuse with `seatd is not installed` and exit 1. `--direct` always skips `seatd` |
| `splice session list`, `read`, `screen`, `stop` and `resume` | each prints `seatd is not installed; run 'splice setup --update' or 'splice desktop on' to install it` and exits 1 |
| `splice launch claude-desktop` | in a terminal it asks first (`Install seatd now`, `Launch basic side-by-side without seatd`, `Cancel`); without a terminal it launches the basic side-by-side app and says how to install it |

See [Door and launchers](door-and-launchers.md) for `splice launch` and [Peers and harnesses](peers-and-harnesses.md) for the seat-backed peers.

**The version and where it comes from.** This release pins `seatd` 0.1.0 (`tools/release/seatd.json`, also bundled in the jar). The release workflow fetches the four reviewed archives from `https://github.com/torad-labs/seatd`, checks each against its pinned SHA-256, and republishes them beside the jar as `seatd-0.1.0-linux-x86_64.tar.gz`, `seatd-0.1.0-linux-aarch64.tar.gz`, `seatd-0.1.0-darwin-arm64.tar.gz` and `seatd-0.1.0-darwin-x86_64.tar.gz`, attested like every other release file. Installing downloads the archive for your platform from the release folder of the Splice you are running (`https://splice.torad.ai/download/v<version>/`, or `SPLICE_RELEASE_BASE_URL`), and streams it through the SHA-256 pinned in the jar. A mismatch installs nothing. On any other platform the install says `seatd is not available for <os> (<arch>)`.

**What the bundle contains.** The archive is checked against a fixed layout before anything is unpacked, and an archive with any other entry is refused (`did not match the expected release bundle layout`). It holds:

- `seatd`, the one program, plus `LICENSE` and `THIRD_PARTY_NOTICES.md`.
- Names that link to `seatd`: `seat`, `seatd-pipe`, `seatd-daemon`, `seatd-holder`, `seatd-attach`, `seatd-send` and `seatd-web`.
- On Linux, `libseatd_screen.so` and the service files `seatd.service`, `seatd-holder.service`, `seatd-web.service` and `seatd-agy-mirror.service`. On macOS, `libseatd_screen.dylib` and the launchd files `ai.torad.seatd.plist`, `ai.torad.seatd-holder.plist` and `ai.torad.seatd-web.plist`. Splice installs the whole bundle, the daemon (`seatd-daemon`) included. What it leaves alone is the service files: it unpacks them and does not register them with systemd or launchd.

**Where it installs.** The files land in `~/.local/share/splice/seatd/<version>/` (or `seatd/` under `SPLICE_SHARE_DIR`), published with one rename so the folder is never half-written. Splice then links `~/.local/bin/seatd` and `~/.local/bin/seat` to it, but only when nothing is there or the link already points inside the `seatd/` folder; a file or link of yours is left alone. Splice keeps the current version and the newest older one, plus any older one that is still running, and removes the rest only when it can confirm they are unused. A lock file, `seatd/.install.lock`, stops two installs at once (`Another seatd install is running`).

**When a version is rebuilt.** Splice compares the reviewed platform archive checksum with the installed bundle’s receipt, not the executable’s checksum. A missing or different receipt triggers verification during an approved update. A failed verification leaves your launchers on the old bundle. A successful replacement keeps the previous `seatd` and `seatd-pipe` runnable under `seatd/.rollback/<version>-*/`. Normal launches neither download nor hash the bundle.

**How it gets installed.** There is no `splice seatd` command. Every path below asks first and records your answer (`opted_in` or `declined`) in `~/.splice/state/seatd.json`; a noninteractive default writes nothing.

| Path | When it asks |
| --- | --- |
| `install.sh` | only when it runs in a terminal with input and output both attached (`bash install.sh`), not when piped from `curl`. It runs `splice offer-seatd-pipe`, the installer's hand-off to the same offer and record that setup uses, with `--show` to explain only |
| `splice setup` | step 11 of the guided flow |
| `splice setup --update` | step 2, and again as part of putting Desktop on Splice |
| `splice desktop on` | before it changes Desktop (`Install seatd? [Y/n]`) |
| `splice launch claude-desktop` | before the first side-by-side launch, in a terminal |
| `splice upgrade` | no question: when you opted in earlier and an older `seatd` is installed, the upgrade's aftercare installs the version the new release pins |

When an install fails, setup and `splice desktop on` offer to retry, to continue without `seatd`, or to cancel. The messages name the cause: the download did not match its checksum (`Nothing was installed`), no published release was found, the folder is not writable, or another install is running. Run `splice setup --update` to try again.

**Check it.** `splice doctor` has a `seatd` row in its **tools** section: `installed (0.1.0)`, or `not installed` with the command that installs it. A missing `seatd` is INFO while Desktop is off Splice and WARN once Desktop is on it; neither turns the exit code red. `splice session list` runs it directly and prints `seatd is not installed` when it is absent.

## Choose how you pay

| Path | What you need | Command | Billed as |
| --- | --- | --- | --- |
| API key | a vendor key (OpenRouter, DeepSeek, Moonshot, any OpenAI-compatible endpoint) | `splice add openrouter` (or `deepseek`, `api-key`) | pay per token on that key |
| Subscription | a ChatGPT, Grok, Kimi or Muse plan | `splice add codex`, `grok`, `kimi` or `muse` | your plan's allowance |
| Claude login | your Claude plan, on the deprecated `claude` head | `splice add claude` | your Claude plan |
| Local model | Ollama, LM Studio, vLLM or similar on this machine | `splice add local --name <key>` | your GPU |

### API-key starter: OpenRouter

This is the zero-config provider path. It uses a paid API key, not a subscription allowance.

```bash
export OPENROUTER_API_KEY="…"     # vendor-issued pay-per-token API key
splice add openrouter             # sign in and add [providers.openrouter]
splice launch claude              # Claude Code on splice; pick an OpenRouter model with /model
```

The daemon offers every text-producing, tool-capable model OpenRouter serves, read at start and every hour after. `splice add openrouter` writes `model_slots` to keep the opus, sonnet, haiku and fable tier mappings without restricting the picker, and ten `[[providers.openrouter.models]]` rows. Each model keeps its own window and price. Add or edit a row when you want your own label, window or rates.

`models` remains an explicit serving allowlist. Existing heads keep theirs until you edit it. To keep a discovered roster while choosing tiers, use `model_slots` under the existing head's table instead of a slotted `models` list:

```toml
[heads.example]
provider = "example"
port = 3105
discovery_prefix = "claude-example--"
pinned_model = "vendor/model-a"
model_slots = { opus = "vendor/model-a", sonnet = "vendor/model-b" }
```

Use your existing head key and fields in place of the example. Slot names are opus, sonnet, haiku and fable, with one model per slot. One model may fill several slots, as in `model_slots = { opus = "gpt-6.1-sol", sonnet = "gpt-6.1-sol" }`; the picker still lists it once. A `models` list names each model once, so put one model behind two tiers with `model_slots`. Do not combine `model_slots` with slots inside `models`. An unslotted `models` allowlist can have a separate tier map, but its tier ids must be allowed. A mapped model the endpoint does not list stays unmapped, with a boot-log explanation, rather than selecting another model. Restart after changing tier mappings.

Each of the ten rows carries the rate card read on September 29, 2026, and keeps it until you edit the row. A model the daemon discovers with no row is priced from the card OpenRouter lists for it, read when the daemon starts and every hour after. Either way its turns show a dollar figure on the status line and count against a budget. A model OpenRouter lists no price for reads `no rate card`. A `rates = { input = …, cache_read = …, output = … }` line on the row wins over the listed price.

No export handy? There are two other ways to get the key in. Both land in `~/.config/splice/keys.toml` (0600), which the daemon reads on every request, so a saved key needs no restart:

- `splice add openrouter` without the key: it asks for it with a masked terminal prompt (the key never hits shell history, `ps`, or a session transcript).
- `splice key set OPENROUTER_API_KEY`: the same masked prompt, at any time.

An explicit `OPENROUTER_API_KEY` in the daemon's environment always wins over the store. `splice key set|list|unset` manages the store directly (`--stdin` for scripts):

```bash
splice key set OPENROUTER_API_KEY --stdin < key.txt
splice key list
```

### Subscription setup: ChatGPT, Grok, Kimi or Muse

Run `splice add codex`, `splice add grok`, `splice add kimi` or `splice add muse`. It adds the provider, signs you in and offers to restart the daemon. Then run `splice launch claude` and pick the provider's model with `/model`.

```bash
splice add codex      # ChatGPT sign-in; adds [providers.codex]
splice launch claude  # then /model claude-codex--<model>
```

If the daemon is already running, finish pending work before a full `splice restart` to load topology changes; a `context_window` edit needs none (see [Long-session reliability](architecture-and-troubleshooting.md#long-session-reliability)). A head restart alone does not reload TOML. Splice keeps its own credentials; you don't need to share the vendor CLI's credential file. See [Credential locations](providers-and-accounts.md#credential-locations).

### Claude login

`splice add claude` adds the deprecated `claude` head, which runs Claude Code over its own `~/.claude` with your Claude login. There is one Claude Code login, not one per command; sign in with `/login`. Account pools and the head-versus-door choice are covered in [Providers and accounts](providers-and-accounts.md) and [Door and launchers](door-and-launchers.md).

## Launch

| Command | What it starts |
| --- | --- |
| `claude` | plain Claude Code; on Splice's door when you chose that in setup or with `splice claude door` |
| `splice launch claude [--profile <name>] [args...]` | Claude Code through the Splice gateway, side by side with your usual `claude`, which stays as it is. `splice setup` can also link a `claude-splice` command, which starts the same door launch directly with no seat. With `seatd`, `splice launch claude` runs as a named seat; see [Door and launchers](door-and-launchers.md#seat-and-availability-options) for every option |
| `splice launch claude-desktop [args...]` | Claude Desktop through the gateway in an isolated profile, separate from your normal Desktop |
| `claudex`, `claude-grok`, `claude-openrouter`, … | a provider head's own command (deprecated; kept for heads you already have) |

Inside a session, `/model` lists the models the gateway serves: by default the newest of each provider's model families plus the ones you configured, and an older model still runs when you name it ([Which models a provider lists](door-and-launchers.md#which-models-a-provider-lists-latest-all-custom)). `splice status` shows the daemon, heads, ports and accounts.

### The billing word in Claude Code's header

Claude Code's header prints a billing word beside the model. On `claude` signed in with a Claude subscription, it names that plan, for example `Claude Max`. On every other head it reads `API Usage Billing`: Claude Code only has names for Anthropic's plans and the clouds that sell Claude, so it prints that for any other service. It does not mean Anthropic is billing you. Each head uses the plan, key or GPU you set it up with, and Splice's status line shows an estimate at API rates, never a charge, where Splice has a rate card for the model.

## Check the install

```bash
splice doctor
```

`splice doctor` checks prerequisites, install integrity, config, daemon and auth, and prints the exact fix under every failing check. Run it whenever something looks wrong; [Troubleshooting](architecture-and-troubleshooting.md#troubleshooting) covers `--json` reports and common problems.

## Self-healing and recovery

Splice repairs what it can on its own and says what it did, so you read a line instead of debugging. Everything below prints a line that starts with `splice:` or a step name, and none of it runs silently.

| Where | What it repairs or offers | How it reports |
| --- | --- | --- |
| The installer | A failed step puts the previous jar, shim and MCP hub pair back. A stalled download resumes where it stopped. A hub pair that cannot be installed leaves the daemon running MCP servers in its own process | `previous installation restored`; `the download of <url> stopped at <n> MB; resuming`; `warning: the MCP hub's binaries could not be installed` |
| `splice upgrade` | The new release must pass its own `doctor` and `check-config` on your `splice.toml` before anything stops. After activation, a release that does not serve `/health` with its heads ready, or whose `doctor` is red, is replaced by the release you left, and is recorded in `<state>/upgrade-rejected` so auto-update does not install it again. Aftercare then lays what the new release needs: the Antigravity shim, the bundled plugin files, the MCP hub's units, and a `seatd` refresh when you opted in | `putting back <version>, since <version> failed its checks`; `aftercare` lines; the `What's new / action needed` list |
| Any launcher (`claude`, a head, `splice launch`) | It starts the daemon when none is running (through `splice.service` where that user unit serves this install), and replaces a stale daemon after an upgrade, but only after the new release's `check-config` accepts your `splice.toml`; a refusal leaves the running daemon up and prints every finding. A daemon that fails the version handshake shows the last lines of its boot log | `splice: starting…`; `splice: replacing stale daemon <old> with <new>…`; `the running <head> daemon was not stopped; fix splice.toml, then launch again`; `daemon failed version handshake`. It also warns, without stopping, when the installed launcher is older than the daemon expects or `splice.toml` changed after the daemon booted (`Run: splice restart`) |
| A verb that hits a refused `splice.toml` | It prints every finding, then on a terminal offers the fix session (`check-config --fix`), backs up the file first, and runs the verb again once the file passes | `a fix session can repair this now; your file is backed up before its first change` |
| `splice setup`, `splice setup --update`, `splice desktop on`, `splice launch claude-desktop` | A numbered menu in place of a dead end: retry or continue without `seatd`; when your organization's managed configuration blocks Claude Desktop (including side-by-side profiles), use `splice launch claude` or show the blocking path; when no provider is configured, run `splice setup`; when the daemon will not start or the Desktop program is missing, retry, run terminal `claude` instead, or cancel; when `agy` is signed out, run `agy acp --login` and restart. Off a terminal each menu prints its options and takes none, so nothing blocks | `Choose [1-3] (default 1):` menus; a closing `Next steps: …` line |
| Managed Claude Code settings | `splice desktop wrapper --install` (also offered by setup and `desktop on`) merges `processWrapper` and `parentSettingsBehavior: "merge"` without touching other keys, backs the file up, and falls back to a `managed-settings.d/99-splice.json` drop-in or to the exact commands to run by hand | `Installed managed settings at <file> (using sudo)`; `Backed up previous managed settings to <file>` |
| `splice launch claude` | With no `seatd`, it launches Claude Code directly instead of failing (unless you asked for a seat-only option) | `launching claude directly` |

After any of these, `splice doctor` shows what is still open, with the fix under each row.

## Upgrade

`splice upgrade` fetches, verifies and activates the latest release, then restarts the daemon. Its options, waits and rollback are in [Upgrading to 0.7.0](upgrading-to-0.7.0.md).

## Clear old commands

Heads are no longer supported: type `claude` and choose a model with `/model`. A command an earlier release linked, such as `claudex`, is an old command. Three commands clear it, with a backup and a way back. The details, including what is backed up, are in [Upgrading to 0.7.0](upgrading-to-0.7.0.md#the-gateway-is-one-model-list-heads-are-no-longer-supported) and [Door and launchers](door-and-launchers.md#clear-old-commands).

```bash
splice claude check               # how Claude Code starts here, and which model lists it finds
splice claude retire claudex      # one old command, or: splice claude retire --all
splice claude restore claudex     # put it back exactly as it was, or: splice claude restore --all
```

## Uninstall and reinstall

```bash
splice uninstall          # splice, claude-splice and every old command an earlier release linked
```

`splice uninstall` removes every command link Splice made in `~/.local/bin` (your own `claude` stays), and on Linux stops, disables and removes Splice's systemd user units. It also takes Splice's `/login` out of `~/.claude`, removes the bundled plugin and skill files it laid, puts Claude Desktop back as it was before `splice desktop on`, and removes the `Claude (Splice)` app launcher. It leaves the jar, your topology, keys, sign-ins and state on disk, so you can run the install one-liner again. To re-link a default install still on disk without downloading it again, run:

```bash
SPLICE_HEAD=splice ~/.local/share/splice/splice-launch install
```

`splice uninstall` does not stop `seatd` sessions or remove `seatd`. Before a clean reinstall, list and stop your seats, then remove the bundle and its two links:

```bash
splice session list
splice session stop <name>
trash ~/.local/bin/seatd ~/.local/bin/seat ~/.local/share/splice/seatd
```

Only remove `~/.local/bin/seatd` and `~/.local/bin/seat` when `ls -l` shows they point into `~/.local/share/splice/seatd/`. To be asked about `seatd` again on the next install, also remove `~/.splice/state/seatd.json`.

For a clean reinstall that keeps nothing, run `splice uninstall`, move the three Splice folders to the trash as [Clean uninstall](disk-and-privacy.md#clean-uninstall) lists them, then run the install one-liner and `splice setup`. For a reinstall that keeps your configuration, run only `splice uninstall` and the one-liner; the installer then points you to `splice setup --update`.

## Related pages

- [Upgrading to 0.7.0](upgrading-to-0.7.0.md)
- [Providers and accounts](providers-and-accounts.md)
- [Door and launchers](door-and-launchers.md)
- [Claude Desktop](claude-desktop.md)
- [CLI reference](cli-reference.md)
- [Configuration reference](configuration-reference.md)
- [Disk and privacy](disk-and-privacy.md)
- [Architecture and troubleshooting](architecture-and-troubleshooting.md)
