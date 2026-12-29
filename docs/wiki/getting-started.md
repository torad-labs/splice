[README](../../README.md) · [Wiki Home](README.md)

# Getting started

Install Splice, connect a plan or an API key, and launch Claude Code on it. The installer checks your prerequisites, verifies every file it downloads against the release's `sha256sums.txt`, offers a way to run without `seatd`, and finishes with `splice doctor`. No GitHub account is needed.

## Requirements

**Platforms:** Linux and macOS natively; **Windows via WSL2** (run `wsl --install` in PowerShell once, then do everything below inside the WSL shell; it behaves exactly like Linux). Native Windows shells are refused by the installer with the same guidance: the launch shim and daemon are Unix programs.

On macOS, Splice identifies sessions from launcher-written process records; sessions launched outside Splice remain unknown. Hosted MCP servers have no memory cap or OOM protection on macOS. The per-turn write bound still runs on macOS, without the kernel acknowledgement count.

| Dependency | Why | If missing |
| --- | --- | --- |
| **Java 21+** | the spliced daemon ships as a fat jar | nothing to do: the installer takes any Java 21+ on the machine, and on a machine with none it downloads Eclipse Temurin's Java 21 runtime for Splice alone ([below](#java)) |
| **Claude Code** | Splice wraps it; `claude` must resolve on PATH | `curl -fsSL https://claude.ai/install.sh \| bash` (the native installer; no Node needed) |
| **curl** + **bash** | the installer, and the launch shim, which is plain `sh` and `curl` | preinstalled almost everywhere |
| **perl** | the installer takes the lock `splice upgrade` holds, so an install and an upgrade never write the same files at once, and only perl can take that kind of lock from a shell | preinstalled on macOS, Debian and Ubuntu; elsewhere `sudo dnf install perl`, `sudo pacman -S perl`, `sudo zypper install perl` or your package manager's equivalent (a minimal container or Alpine image often has none). The installer needs a 64-bit Linux (x86-64 or aarch64) or macOS perl; with none it stops before it changes anything, and never installs without the lock |
| **seatd** (optional) | runs named seats and enables live model switching and Gemini in the Code tab | by default, the installer uses an existing copy or downloads the [verified bundle](#the-seatd-runtime) |
| **Bun** (optional) | runs [mods](modes-and-extensions.md) (`splice mod`) | [bun.sh](https://bun.sh); only mods need it |

You don't have to pre-check any of this: `install.sh` verifies every dependency up front and prints the exact fix for your machine's package manager. When you run `./install.sh` with both input and output attached to a terminal, it also offers to run each fix, with consent (the default is no). `splice doctor` re-verifies everything at any time.

## Install a release

```bash
curl -fsSL https://splice.torad.ai/download/install.sh | bash
```

`splice.torad.ai/download` is a Cloudflare Worker in front of an R2 bucket that holds every published release. `/download/install.sh` is the installer of the newest stable release, `/download/latest/<file>` redirects to that file in the newest stable release, `/download/v<version>/<file>` is one release (a published version never changes), and `/download/releases.json` is the list of releases that auto-update and `splice upgrade --check` read. Prereleases never become `latest`.

The installer puts the jar and the `splice-launch` shim in `~/.local/share/splice/`, links `splice` and your launch commands into `~/.local/bin` (make sure that is on your PATH), and runs `splice doctor`. A daemon that was already running stays on its old build until you restart it. When the installer replaces an existing install (a jar and a `splice.toml` were already there) and runs in a terminal, it asks whether to restart the daemon onto the new build now (default yes). The installer reads the configuration before suggesting a next step. A starter still needs `splice setup`, a remote-only machine gets `splice remote`, and an existing local configuration gets `splice setup --update` for optional features. Use `splice status` to check what the running gateway actually serves.

Both piped and interactive installs use a standalone `seatd` if available, otherwise they download and verify the platform bundle by default. To go without, run `curl -fsSL https://splice.torad.ai/download/install.sh | SPLICE_SEATD=no bash`. This choice is remembered. To change it, run `splice setup --update`.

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
3. **Download and verify.** It downloads the release's `sha256sums.txt`, then this platform's jar, checks its SHA-256, then `splice-launch` with the same check ([Verification](#verification)). On Linux x86-64 it also downloads the MCP hub pair, `splice-mcp-holder` and `splice-mcp-front`, when the release lists both, and verifies them the same way. The hub needs `systemd --user`; with no pair, the daemon runs MCP servers in its own process.
4. **Validate before anything goes live.** The candidate jar must answer `version` with `splice <version>`, and the jar and `splice-launch` must agree on both the shim generation and the release. A pair that does not match is refused with the launcher it needs. Before replacing anything it also asks the candidate `check-code-mode` and boots it in isolation with `check-boot` against a sanitized copy of your topology on scratch ports and state; a jar that cannot start or become healthy is refused with its reason and nothing is installed.
5. **Take the install lock, then replace atomically.** The installer takes `~/.local/share/splice/releases/.upgrade.lock`, the lock `splice upgrade` holds while it works. If an upgrade or another install holds it, the installer says so and stops before it changes anything; run it again when the other one is done. Then the previous jar, shim and hub pair are copied aside and the new files move into place. If any later step fails, or the install is stopped (Ctrl-C, a closed terminal, `kill`), the installer puts back the previous files, the `current` and `previous` links and the release folders, and says `previous installation restored`. When even that fails it keeps the copies and prints the exact `mv` commands that finish the restore by hand.
6. **Lay the install.** It runs the new jar's `splice init` (writes a starter `splice.toml` under `~/.config/splice/` when there is none, and the splice manager's folder) and `splice install` (links `splice` and every command your `splice.toml` names into `~/.local/bin`, on Linux lays Splice's systemd user units, and lays the bundled Splice plugin files). It then checks that `~/.local/bin/splice` exists and is not dangling, and rolls back otherwise.
7. **Record the release.** It keeps a pristine copy of this release under `~/.local/share/splice/releases/<version>/`, with `releases/current` pointing at it and the release that was current becoming `releases/previous`. The folder is built whole beside the others and renamed into place, and a failure here puts the install back as above. Once `releases/current` names the new release, it clears displaced copies and writes `~/.local/share/splice/managed-install` (the marker that lets auto-update replace this install). That is what [`splice upgrade --rollback`](upgrading-to-0.7.0.md#roll-back-to-064) goes back to.
8. **Check and offer.** It runs `splice doctor` (its findings are next steps with their fixes, never an installer failure), releases the install lock, and then offers the daemon restart.

The release folder serves these files: `splice.jar` (one jar for every platform, about 205 MB), one jar per platform at about 121-127 MB (`splice-linux-amd64.jar`, `splice-linux-aarch64.jar`, `splice-darwin-aarch64.jar`, `splice-windows-amd64.jar`), `splice-launch`, `install.sh`, `splice-mcp-holder`, `splice-mcp-front`, the four `seatd-0.4.1-<platform>.tar.gz` archives, `bom.cdx.json` (the software bill of materials), `dependency-licenses.json`, `LICENSE`, `THIRD_PARTY_NOTICES.md`, `THIRD_PARTY_LICENSES.txt`, `PROVENANCE.md` and `sha256sums.txt`. The installer takes your platform's own jar when the release lists it, and `splice.jar` otherwise (an Intel Mac, for one). Either way it lands as `~/.local/share/splice/splice.jar`.

A download is resumable: a try ends when the connection takes more than 30 seconds or no data arrives for `SPLICE_DOWNLOAD_STALL_S` seconds, and the installer resumes where it stopped. Three tries in a row that get no further end the install with how far it got. A server error (an HTTP 4xx or 5xx) ends it at once.

### Upgrading the Desktop launcher

Run `splice doctor` after installing or upgrading. If an unattended install could not download seatd, the gateway and terminal commands remain available. Run `SPLICE_SEATD=yes splice setup --update` to add it or override a previous opt-out. Use `SPLICE_SEATD=yes` during unattended installation to require the initial download. Verification failures never activate an unverified bundle.

If doctor identifies a separate seatd, Splice uses it and leaves its files alone. Back up the seatd database before the first upgrade from a version before 0.3.0. Use `seatd upgrade --check` and `seatd upgrade` for that installation. Follow the daemon restart guidance in doctor. Existing sessions keep the launcher they started with. Rolling Splice back does not undo a seatd database migration.

Use WSL2 for the Linux CLI on Windows. Native Windows and musl seatd binaries are unavailable. The Intel Mac gateway does not include the native Code Mode host. A successful installation by itself does not verify provider sign-in or Desktop integration.

### Installer environment variables

| Variable | Effect |
| --- | --- |
| `SPLICE_VERSION=vX.Y.Z` | install that release instead of `latest` |
| `SPLICE_JAVA=/path/to/java` | use this Java (it is tried first; a Java below 21 is skipped) |
| `SPLICE_NO_JAVA_DOWNLOAD=1` | stop and print the package command instead of downloading a Java runtime |
| `SPLICE_SHARE_DIR`, `SPLICE_BIN_DIR` | install somewhere other than `~/.local/share/splice` and `~/.local/bin` |
| `SPLICE_DOWNLOAD_STALL_S` | seconds without progress before a download try counts as stalled (default 60) |
| `SPLICE_NONINTERACTIVE=1` | never prompt, even in a terminal: fixes are only printed, a missing runtime still blocks activation if it cannot be installed, and the daemon is not restarted for you |
| `SPLICE_SEATD=yes` or `SPLICE_SEATD=no` | install seatd or skip the download, overriding the remembered answer |
| `SPLICE_RELEASE_BASE_URL=<url>` | download from this folder instead of `splice.torad.ai/download` (a mirror; it must hold `sha256sums.txt` and the files it lists). The `seatd` download and `splice upgrade` read the same variable |
| `SPLICE_JAR=/path/to.jar`, `SPLICE_SHIM=/path/to/splice-launch` | install a jar you already have instead of downloading one; the sibling `splice-launch` is found beside it, or fetched from the release the jar names |
| `SPLICE_CONFIG=/path/to/splice.toml` | the topology file the installer looks for when it chooses between the `splice setup` and `splice setup --update` hints |

### Java

The installer looks for Java 21 or newer: `SPLICE_JAVA`, the Java an earlier install linked, the `java` on your PATH, `JAVA_HOME`, macOS's `/usr/libexec/java_home`, and the folders JDKs install to (`/usr/lib/jvm`, `/Library/Java/JavaVirtualMachines`, Homebrew, SDKMAN, `~/.jdks`, mise, asdf). A Mac's `/usr/bin/java` is skipped, because it only forwards to another JDK. On a machine with none, it downloads Eclipse Temurin's Java 21 runtime (about 50 MB, from Adoptium's releases on GitHub), checks it against the sha256 pinned in `install.sh`, and unpacks it into `~/.local/share/splice/runtime/`. Only Splice runs it: the Java the installer chose is linked at `~/.local/share/splice/java`, which the launcher runs, and your PATH and system Java stay as they are.

The runtime download exists for Linux (x86-64 and aarch64) and macOS (Intel and Apple silicon). On a musl Linux (Alpine) or a processor Temurin does not build for, the installer stops and prints the package command for that machine. With `SPLICE_NO_JAVA_DOWNLOAD=1` it does the same on any machine.

A checkout build (below) needs a full JDK and does not take the downloaded runtime.

### Verification

**What is checked automatically.** Every file the installer or `splice upgrade` downloads from `https://splice.torad.ai/download` is hashed with SHA-256 and compared with its line in the release's `sha256sums.txt` (with zero runtime calls to `gh` or GitHub). A missing line, a mismatch, or a machine with neither `sha256sum` nor `shasum` aborts the install. The Java runtime is checked against the hash pinned inside `install.sh`, and the `seatd` archive against the hash pinned inside the jar. Maintainers verify the CI workflow's Sigstore build-provenance attestation (`gh attestation verify --signer-workflow torad-labs/splice/.github/workflows/release.yml`) before publishing any release bundle to `splice.torad.ai/download`.

**What fails closed.** A SHA-256 mismatch, a jar that does not answer `version`, a jar and shim that are not a pair, a hash tool that is missing, and a download that stops three tries in a row each end the install before anything goes live, and the previous jar and shim stay as they were.

The checksums come from the same download site as the installer, so they catch a corrupted or mismatched file. To verify a release by hand, pick the jar for your machine (`splice-linux-amd64.jar`, `splice-linux-aarch64.jar` or `splice-darwin-aarch64.jar`; `splice.jar` on an Intel Mac) and check it and the shim:

```bash
cd "$(mktemp -d)"
base=https://splice.torad.ai/download/v0.7.1
curl -fsSLO "$base/sha256sums.txt"
curl -fsSLO "$base/splice-linux-amd64.jar"
curl -fsSLO "$base/splice-launch"
for file in splice-linux-amd64.jar splice-launch; do
  grep " $file\$" sha256sums.txt | sha256sum -c -   # macOS: shasum -a 256 -c -
done
```

You must see exactly two lines, `splice-linux-amd64.jar: OK` (your jar's name) and `splice-launch: OK`. A file that `sha256sums.txt` does not list gets an error instead of an `OK`. To check what is already installed, hash the live jar and compare it with the line for your platform's jar in `sha256sums.txt` (the installed jar is a copy of the platform's jar, so its hash is the same):

```bash
sha256sum ~/.local/share/splice/splice.jar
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
| 5. Claude Desktop | Only where Desktop is installed and Splice doesn't run it yet (off, on the older Code-tab door, or with a configuration of your own applied in the regular app; never beside a managed one): turn on Claude (Splice) gateway mode with `splice desktop on`? (default yes; your regular Desktop stays as it is, and nothing opens the app) | what `splice desktop on` writes, then the managed `processWrapper` offer |
| 6. MCP | Share MCP servers between sessions, which uses less memory (default yes; not asked when `[daemon] mcp_share` is already set), then, only when there is something to bring in or `agy` or `codex` is present, an opt-in import of MCP servers you already have and a sync to the harnesses you pick | `[daemon] mcp_share`, the hub's systemd units when sharing is on, the Splice MCP registry and the harness files (backed up first). See [MCP hub and sync](mcp-hub-and-sync.md) |
| 7. Codex peer hooks | Only when `codex` is installed: install (default no) or migrate (default yes) the peer hooks in `~/.codex/hooks.json` | the hooks, with the old file kept as `hooks.json.bak` |
| 8. Modes | One yes/no for each mode that is off (default no); the two sample modes are never offered | `[modes.<name>] on = true`, then one daemon restart |
| 9. Automatic updates | Install new releases automatically? (default no; not asked once `splice.toml` has said it) | `[daemon] auto_update = true` |
| 10. seatd | Install seatd (Enter), go on without it, or stop. Only asked on a terminal without an existing choice or current copy. | after confirmation: your answer in `~/.splice/state/seatd.json` and the [verified bundle](#the-seatd-runtime) if requested |
| 11. Summary | Everything above in one list, then `Install now?` (default yes). No cancels with nothing written | the install below |

After confirmation, setup applies your seatd choice, links the commands, adds plans and configures the requested extras. It offers pending sign-ins before enabling Desktop. Optional live turns and `splice doctor` follow. Only a gateway serving terminal models gets a launch command as the main next step. A failed step is reported separately from saved changes. An empty selection can be deferred explicitly. A healthy installation alone doesn't prove a model can reply.

Your own `claude` and Claude Desktop stay on your personal account. Setup offers `splice desktop on` for an isolated Claude (Splice) gateway app beside your personal Desktop; run `splice desktop on --replace-default` yourself to put all of Claude Desktop on Splice instead. Your personal login is not a gateway account.

### `splice setup --update`

```bash
splice setup --update
```

`splice setup --update` is the checkup for an install that already exists. It asks nothing about the plans and heads you have, and offers only what this release can do that your install does not do yet. Run it after every upgrade (the upgrade's "What's new / action needed" list points to it), and again after you install Claude Desktop, `agy` or `codex` on a machine that already runs Splice. It needs an existing `splice.toml`; without one it says `Run splice setup first.` and exits 1. It asks these, skipping any that has nothing to offer:

1. **seatd.** Offers the download again on a terminal even if you declined earlier. Choosing **Go on without seatd** continues to the other offers.
2. **Upkeep.** Installs or refreshes the Antigravity shim where needed.
3. **Launchers** you do not have yet: `claude-splice` and the `Claude (Splice)` app.
4. **Claude (Splice) gateway mode** (`splice desktop on`), or a move off the older Code-tab door (default yes).
5. **Managed `processWrapper` policy**, when Claude Code's managed settings do not name both keys: install or merge it now (what `splice desktop wrapper --install` does, with a backup and `sudo` where needed), show the commands, or skip ([Claude Desktop](claude-desktop.md#managed-code-tab-launcher)).
6. **MCP import and harness sync.**
7. **Codex peer hooks**, installed or migrated.
8. **Modes** that are off. A running daemon restarts onto any you turn on.
9. **`[daemon] auto_update`.**
10. **`agy` readiness**, when `agy` is installed: `seatd`, the managed policy, the Gemini shim and `agy`'s sign-in, each reported as `ok` or `!`, with an offer to run `agy acp --login` and restart the daemon.

The one gap it only reports is systemd for the MCP hub, a program splice doesn't install: it prints what to do. It ends on `splice doctor` and a footer: `Up to date.`, or `N open items listed above.` when something was declined or failed. Without a terminal it asks nothing: it prints each gap, then `Run splice setup --update in a terminal to set these up.`, or `Nothing new to set up in what splice checked.` Running it again is safe, because each step only offers what is still missing.

## The seatd runtime

The gateway, ordinary terminal launches and Claude Desktop work without `seatd`. Splice leaves a standalone installation under your control.

| What needs `seatd` | Without it |
| --- | --- |
| `splice desktop on` | You can go on without the download. `--yes` only confirms the Desktop choice. |
| Native Gemini launcher and live switching in Code | Code starts Claude Code directly. Desktop can still send Gemini turns through the gateway, without the seat’s sign-in help or automatic peer attachment. |
| `splice launch claude` | Runs in this terminal, with a notice. `--direct` skips the notice. The console can still drive a session in tmux. |
| `splice session` or a launch with `--name`, `--detach`, `--brief` or `--json` | Needs a seat. Exits 1 and names `splice setup --update`. |
| `splice launch claude-desktop` | Opens the app and names the limitations, without prompting or downloading. |

See [Door and launchers](door-and-launchers.md) for `splice launch` and [Peers and harnesses](peers-and-harnesses.md) for the seat-backed peers.

**The version and where it comes from.** This release pins `seatd` 0.4.1 (`tools/release/seatd.json`, also bundled in the jar). The release workflow fetches the four reviewed archives from `https://github.com/torad-labs/seatd`, checks each against its pinned SHA-256, and republishes them beside the jar as `seatd-0.4.1-linux-x86_64.tar.gz`, `seatd-0.4.1-linux-aarch64.tar.gz`, `seatd-0.4.1-darwin-arm64.tar.gz` and `seatd-0.4.1-darwin-x86_64.tar.gz`, attested like every other release file. Installing downloads the archive for your platform from the release folder of the Splice you are running (`https://splice.torad.ai/download/v<version>/`, or `SPLICE_RELEASE_BASE_URL`), and streams it through the SHA-256 pinned in the jar. A mismatch installs nothing. On any other platform the install says `seatd is not available for <os> (<arch>)`.

**What the bundle contains.** The archive is checked against a fixed layout before anything is unpacked, and an archive with any other entry is refused (`did not match the expected release bundle layout`). It holds:

- `seatd`, the one program, plus `LICENSE` and `THIRD_PARTY_NOTICES.md`.
- Names that link to `seatd`: `seat`, `seatd-pipe`, `seatd-daemon`, `seatd-holder`, `seatd-attach`, `seatd-send`, `seatd-web` and `seatd-workflows`.
- On Linux, `libseatd_screen.so` and the service files `seatd.service`, `seatd-holder.service`, `seatd-web.service`, `seatd-agy-mirror.service` and `seatd-workflows.service`. On macOS, `libseatd_screen.dylib` and the launchd files `ai.torad.seatd.plist`, `ai.torad.seatd-holder.plist`, `ai.torad.seatd-web.plist` and `ai.torad.seatd-workflows.plist`. Splice installs the whole bundle, the daemon (`seatd-daemon`) included. What it leaves alone is the service files: it unpacks them and does not register them with systemd or launchd.

**Where it installs.** The files land in `~/.local/share/splice/seatd/<version>/` (or `seatd/` under `SPLICE_SHARE_DIR`), published with one rename so the folder is never half-written. Splice then links `~/.local/bin/seatd` and `~/.local/bin/seat` to it, but only when nothing is there or the link already points inside the `seatd/` folder; a file or link of yours is left alone. Splice keeps the current version and the newest older one, plus any older one that is still running, and removes the rest only when it can confirm they are unused. A lock file, `seatd/.install.lock`, stops two installs at once (`Another seatd install is running`).

**When a version is rebuilt.** Splice compares the reviewed platform archive checksum with the installed bundle’s receipt, not the executable’s checksum. A missing or different receipt triggers verification during an approved update. A failed verification leaves your launchers on the old bundle. A successful replacement keeps the previous `seatd` and `seatd-pipe` runnable under `seatd/.rollback/<version>-*/`. Normal launches neither download nor hash the bundle.

**Installation and upgrades.** `SPLICE_SEATD=yes` or `no` overrides the choice remembered in the state folder's `seatd.json`. A no skips downloads; it does not remove an existing installation.

| Path | What happens |
| --- | --- |
| `install.sh` | Uses a standalone or current copy, or installs the verified bundle by default. |
| `splice install` | Links commands without installing seatd. |
| `splice setup` and `splice desktop on` | Follow the saved answer. With none, ask in a terminal or install by default in a script. |
| `splice setup --update` | Asks again after a no on a terminal. For scripts: `SPLICE_SEATD=yes splice setup --update`. |
| `splice upgrade` and rollback | No seatd prerequisite. After activation, refresh an existing opted-in copy. Interactive upgrade offers seatd if you never answered. Set `SPLICE_SEATD=yes` to add it during manual upgrade aftercare. |

A failed download never installs an unchecked archive. An older usable copy stays in place. With no copy, choose **Try again**, **Go on without seatd** or **Stop**. An unattended install defers a missing download and prints the retry command. With no usable copy, an explicit `SPLICE_SEATD=yes` or a failed integrity check exits 4 and names `SPLICE_SEATD=no`. A misspelled option exits 1.

If the candidate cannot start on `splice.toml`, the installer offers the downloaded build's repair command and checks again before replacing anything. A piped install prints the terminal command and exits 4 instead. A setting that only switches off one part is reported even on a successful install.

#### Moving to seatd 0.3.0

Splice installs its own copy of `seatd` and points `~/.local/bin/seatd` at it. It never starts, stops or restarts a `seatd` daemon, and it does not touch `seatd`'s database, so three things are yours to do:

- **If you run a `seatd` daemon, back up its database before you restart it.** The 0.3.0 daemon rewrites `seatd.db` when it first starts, and an older daemon can't open it afterwards. Splice says so when it replaces an older copy, and `splice doctor` warns while an older daemon is still running under the new copy. [seatd's guide](https://github.com/torad-labs/seatd/blob/v0.3.0/docs/deployment.md#upgrading-or-restarting-the-daemon-without-losing-seats) has the commands. A daemon whose service names `~/.local/bin/seatd` moves to 0.3.0 at its next restart, a reboot included. One that names a version folder stays on that version until you change it.
- **If you installed `seatd` yourself, you can keep the version you have.** Splice leaves your copy alone, and Gemini in the Code tab goes on working through the managed launcher. Only a launcher of your own that runs `~/.local/lib/splice/gemini/claude` in place of `claude` needs `seatd` 0.3.0: that file now passes `--agy`, and an older `seatd` ends it with exit code 127.
- **If GPT runs on Codex CLI in the Code tab, it needs a running `seatd` daemon with Codex turned on in its profile.** With `seatd` 0.3.0 it stays on Claude Code otherwise. The guide has the lines to add to `harness-profiles.json`, which only the daemon reads.

Quit and reopen Claude Desktop once the new daemon runs. `splice upgrade --rollback` keeps `seatd` 0.3.0, because the older one can't open the new database. Gemini in the Code tab goes on working then too. A launcher of your own that runs `~/.local/lib/splice/gemini/claude` stops until you upgrade Splice again, because Splice 0.7.3 and older lay that file with the flag 0.3.0 removed.

**Check it.** Run `splice doctor` and look for `seatd` under **tools**. A missing or older copy is a warning, not a failed health check. Run `splice session list` to check that Splice can invoke it.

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

Inside a session, `/model` lists the models the gateway serves: by default the newest of each provider's model families plus the ones you configured, and an older model still runs when you name it ([Which models a provider lists](door-and-launchers.md#which-models-a-provider-lists-latest-all-none)). `splice status` shows the daemon, heads, ports and accounts.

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
| The installer | The candidate jar must boot and become healthy in isolation (`check-boot`) before the live install is touched; a failure says why and leaves everything as it was. A failed step puts the previous jar, shim and MCP hub pair back. A stalled download resumes where it stopped. A hub pair that cannot be installed leaves the daemon running MCP servers in its own process | `previous installation restored`; `the download of <url> stopped at <n> MB; resuming`; `warning: the MCP hub's binaries could not be installed` |
| `splice upgrade` | The target checks your config first. After activation, Splice automatically restores the old release only if the target does not serve or loses readiness. A new red health check asks whether you want to go back. Aftercare then lays what the new release needs: the Antigravity shim, the bundled plugin files, the MCP hub's units, and a `seatd` refresh when you opted in | `putting back <version>, since <version> failed its checks`; `aftercare` lines; the `What's new / action needed` list |
| Any launcher (`claude`, a head, `splice launch`) | With a broken edit, a launcher can still use this installation’s same-version daemon on its loaded settings. It warns and names `splice check-config --fix`. Otherwise it starts the daemon when none is running (through `splice.service` where that user unit serves this install), and replaces a stale daemon after an upgrade, but only after the new release's `check-config` accepts your `splice.toml`; a refusal leaves the running daemon up and prints every finding. A daemon that fails the version handshake shows the last lines of its boot log | `splice: starting…`; `splice: replacing stale daemon <old> with <new>…`; `the running <head> daemon was not stopped; fix splice.toml, then launch again`; `daemon failed version handshake`. It also warns, without stopping, when the installed launcher is older than the daemon expects or `splice.toml` changed after the daemon booted (`Run: splice restart`) |
| The supervised daemon (`splice.service`) | The launcher keeps the release rollback copy `install.sh` and `splice upgrade` publish. A daemon that crashes three times within five minutes is rolled back to `releases/previous` when the live jar and launcher still match `releases/current`; the failed release folder stays for diagnosis `previous` is removed so two bad builds cannot ping-pong, and the failed release is recorded in `<state>/upgrade-rejected` so auto-update doesn't install it again. A daemon that refuses `splice.toml` or the sockets systemd hands it exits 78 and is not counted as a crash: the installed release stays, and systemd tries again with backoff. A successor started by a reload that exits before handover leaves the older serving daemon alive. Other starts keep systemd's restart backoff | `release '<failed>' failed its boot 3 times within 300 seconds; rolled back the live install to release '<previous>'`, with `systemctl --user status splice.service`, `journalctl --user -u splice.service -n 50` and `splice upgrade --to v<fixed version>`; `the daemon refused its splice.toml or its sockets and did not start`; `the daemon started beside the serving one exited with status <code>; the serving daemon <pid> was left running` |
| A verb that hits a refused `splice.toml` | It prints every finding, then on a terminal offers the fix session (`check-config --fix`), backs up the file first, and runs the verb again once the file passes | `a fix session can repair this now; your file is backed up before its first change` |
| `splice setup`, `splice setup --update`, `splice desktop on`, `splice launch claude-desktop` | A numbered menu in place of a dead end: retry the `seatd` download, go without or stop; when your organization's managed configuration blocks Claude Desktop (including side-by-side profiles), use `splice launch claude` or show the blocking path; when no provider is configured, run `splice setup`; when the daemon will not start or the Desktop program is missing, retry, run terminal `claude` instead, or cancel; when `agy` is signed out, run `agy acp --login` and restart. Off a terminal each menu prints its options and takes none, so nothing blocks | `Choose` menus; a closing `Next steps: …` line |
| Managed Claude Code settings | `splice desktop wrapper --install` (also offered by setup and `desktop on`) merges `processWrapper` and `parentSettingsBehavior: "merge"` without touching other keys, backs the file up, and falls back to a `managed-settings.d/99-splice.json` drop-in or to the exact commands to run by hand | `Installed managed settings at <file> (using sudo)`; `Backed up previous managed settings to <file>` |
| `splice launch claude` | Without `seatd`, starts in this terminal unless you asked for a seat | Leave out seat flags or run `splice setup --update` |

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

`splice uninstall` removes every command link Splice made in `~/.local/bin` (a wrapped `claude` is put back on Claude Code unless you choose `--keep-claude`), and on Linux stops, disables and removes Splice's systemd user units. It also takes Splice's `/login` out of `~/.claude`, removes the bundled plugin and skill files it laid, puts Claude Desktop back as it was before `splice desktop on`, and removes the `Claude (Splice)` app launcher. It leaves the jar, your topology, keys, sign-ins and state on disk, so you can run the install one-liner again. To re-link a default install still on disk without downloading it again, run:

```bash
SPLICE_HEAD=splice ~/.local/share/splice/splice-launch install
```

`splice uninstall` does not stop `seatd` sessions or remove `seatd`. Before a clean reinstall, list and stop your seats, then remove the bundle and its two links:

```bash
splice session list
splice session stop <name>
trash ~/.local/bin/seatd ~/.local/bin/seat ~/.local/share/splice/seatd
```

Only remove `~/.local/bin/seatd` and `~/.local/bin/seat` when `ls -l` shows they point into `~/.local/share/splice/seatd/`.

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
