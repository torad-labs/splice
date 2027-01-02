#!/usr/bin/env bash
# splice installer (P5-INST) — no binaries in the repo; fetches the release jar to
# ~/.local/share/splice/, installs the launch shim, and links wrapper commands.
# Platforms: Linux and macOS natively; Windows via WSL2 (native shells are refused with guidance).
# Every dependency is checked up front with the exact per-machine fix; on an interactive terminal
# the installer offers to run package-manager fixes itself (always with consent, never silently).
# Usage:
#   ./install.sh                 # from a checkout: build the jar, install from it
#   SPLICE_JAR=/path/to.jar ./install.sh   # prebuilt jar; sibling splice-launch is auto-detected
#   SPLICE_JAR=/path/to.jar SPLICE_SHIM=/path/to/splice-launch ./install.sh
#   curl -fsSL https://splice.torad.ai/download/install.sh | bash   # release mode: downloads from splice.torad.ai/download
#   SPLICE_VERSION=v0.4.0 bash install.sh                   # release mode, pinned to one release
#   curl -fsSL .../install.sh | bash -s -- --check [--json]  # what that release would change here; installs nothing
#   SPLICE_SEATD=yes|no         install seatd or go without it, overriding the remembered answer
set -euo pipefail

SHARE_DIR="${SPLICE_SHARE_DIR:-$HOME/.local/share/splice}"
BIN_DIR="${SPLICE_BIN_DIR:-$HOME/.local/bin}"
SCRIPT_SOURCE="${BASH_SOURCE[0]-}"
REPO_ROOT=""
if [ -n "$SCRIPT_SOURCE" ]; then
  SOURCE_ROOT="$(cd "$(dirname "$SCRIPT_SOURCE")" && pwd)"
  if [ -f "${SOURCE_ROOT}/settings.gradle.kts" ]; then
    REPO_ROOT="$SOURCE_ROOT"
  fi
fi

# ── Platform + dependency preflight ────────────────────────────────────────────────────────────
# The launch shim and daemon are Unix programs: Linux (including WSL2) and macOS are supported;
# a native Windows shell gets pointed at WSL2 instead of failing later with something cryptic.
case "$(uname -s)" in
  Linux | Darwin) ;;
  MINGW* | MSYS* | CYGWIN*)
    echo "splice: native Windows shells are not supported — the launch shim and daemon target Unix." >&2
    echo "splice: install WSL2 (PowerShell:  wsl --install ), open the WSL shell, and re-run this" >&2
    echo "splice: installer inside it — everything then works exactly as on Linux." >&2
    exit 1
    ;;
  *)
    echo "splice: unsupported platform '$(uname -s)' — Linux, macOS, and Windows/WSL2 are supported" >&2
    exit 1
    ;;
esac

# The package-manager prefix for this machine, if one is recognized (empty otherwise).
PKG=""
if command -v apt-get >/dev/null 2>&1; then PKG="sudo apt-get install -y"
elif command -v dnf >/dev/null 2>&1; then PKG="sudo dnf install -y"
elif command -v pacman >/dev/null 2>&1; then PKG="sudo pacman -S --noconfirm"
elif command -v zypper >/dev/null 2>&1; then PKG="sudo zypper install -y"
elif command -v brew >/dev/null 2>&1; then PKG="brew install"
fi

agent_env() {
  [ -n "${CLAUDECODE:-}${CLAUDE_CODE_ENTRYPOINT:-}${ANTIGRAVITY_AGENT:-}${CODEX_CI:-}${CODEX_SANDBOX:-}${CODEX_THREAD_ID:-}${SEATD_SEAT:-}" ]
}

if [ -z "${SPLICE_NONINTERACTIVE:-}" ] && agent_env; then
  export SPLICE_NONINTERACTIVE=1
  if [ -t 0 ] && [ -t 1 ]; then
    echo "splice: running non-interactively in an agent session (skipping prompts)"
  fi
fi

interactive() {
  [ "${SPLICE_NONINTERACTIVE:-0}" != 1 ] && [ -t 0 ] && [ -t 1 ]
}

# read_prompt <prompt> — reads one answer into PROMPT_REPLY when both stdin and stdout are terminals,
# unless SPLICE_NONINTERACTIVE=1 disables prompts. Piped installs (`curl ... | bash`) never block on /dev/tty.
PROMPT_REPLY=""
read_prompt() {
  local prompt="$1"
  PROMPT_REPLY=""
  if interactive; then
    printf '%s' "$prompt"
    read -r PROMPT_REPLY || return 1
  else
    return 1
  fi
}

# offer_fix <name> <fix-command> — print the exact fix; on an interactive terminal offer to run
# it now (explicit consent, default No; non-interactive installs only print). Returns 0 when the fix ran ok.
offer_fix() {
  local name="$1" fix="$2"
  echo "splice:   fix: $fix"
  if read_prompt "splice:   run that now to install ${name}? [y/N] "; then
    case "$PROMPT_REPLY" in
      y | Y | yes | YES)
        if bash -o pipefail -c "$fix"; then
          echo "splice:   $name installed"
          return 0
        fi
        echo "splice:   installing $name failed — run the fix above manually, then re-run" >&2
        ;;
    esac
  fi
  return 1
}

# java_fix — Java 21+ install command for this machine (JDK for checkout builds, JRE otherwise).
java_fix() {
  local flavor="jre"
  [ -z "$REPO_ROOT" ] || flavor="jdk"
  case "$PKG" in
    "sudo apt-get install -y") echo "$PKG openjdk-21-${flavor}-headless" ;;
    "sudo dnf install -y" | "sudo zypper install -y")
      if [ "$flavor" = jdk ]; then echo "$PKG java-21-openjdk-devel"; else echo "$PKG java-21-openjdk-headless"; fi ;;
    "sudo pacman -S --noconfirm") echo "$PKG ${flavor}21-openjdk" ;;
    "brew install") echo "brew install --cask temurin@21" ;;
    *) echo "install Java 21+ from https://adoptium.net" ;;
  esac
}

# runtime_fix <package> <fallback-url> — package-manager one-liner, or the project URL.
runtime_fix() {
  if [ -n "$PKG" ]; then echo "$PKG $1"; else echo "install $1 from $2"; fi
}

# Java 21+ is the one HARD requirement — the installer itself runs the jar. Everything else is
# a runtime dependency: verified here with its fix (and an offer to install), re-checked by
# `splice doctor` at the end, but never a reason to abort an otherwise-working install.
#
# ANY JAVA 21, OR SPLICE'S OWN (Nov 13, 2026). People installing with `curl … | bash` met a wall: a piped install
# cannot ask, so a machine with no Java 21 stopped with a package command to run by hand, and it stopped again where
# the default java stayed 11 or 17 after that, or where a Mac's Homebrew JDK sat behind an older one. The installer
# now takes the first Java 21 or newer the machine has, wherever it is, and on a machine with none it downloads Eclipse
# Temurin's Java 21 runtime for splice alone (SPLICE_NO_JAVA_DOWNLOAD=1 stops it there and prints the fix instead). The
# one it takes is linked at $SHARE_DIR/java, which the launcher runs (shim-26); the java on PATH is never changed.
JAVA_LINK="${SHARE_DIR}/java"
JAVA_RUNTIMES="${SHARE_DIR}/runtime"
# The first launcher that runs the link; an older one runs SPLICE_JAVA or the java on PATH, and nothing else.
LINKED_JAVA_SHIM=26
# Temurin's Java 21 runtime release, pinned with each platform's sha256 as Adoptium's API lists it and as Adoptium's
# sums beside each archive on GitHub read. A new pin is a reviewed change to these lines and temurin_archive's.
TEMURIN_RELEASE="jdk-21.0.13+9"
TEMURIN_BASE="https://github.com/adoptium/temurin21-binaries/releases/download/jdk-21.0.13%2B9"

# java_major <java> — the feature release a java reports (21 for 21.0.13), 0 when it does not run.
java_major() {
  local said major
  if ! said="$("$1" -version 2>&1)"; then
    echo 0
    return 0
  fi
  major="$(printf '%s\n' "$said" | sed -nE 's/.*version "([0-9]+).*/\1/p' | head -1)"
  case "$major" in '' | *[!0-9]*) major=0 ;; esac
  echo "$major"
}

# java_candidates — every java this machine may have, one per line, in the order the launcher takes them: the one
# SPLICE_JAVA names, the one an earlier install linked, the one on PATH, then where JDKs are installed. A Mac's
# /usr/bin/java is skipped: it only forwards to the JDK java_home picks, and with none it opens an install dialog.
java_candidates() {
  local j
  [ -z "${SPLICE_JAVA:-}" ] || printf '%s\n' "$SPLICE_JAVA"
  printf '%s\n' "$JAVA_LINK"
  if j="$(command -v java 2>/dev/null)" && { [ "$(uname -s)" != Darwin ] || [ "$j" != /usr/bin/java ]; }; then
    printf '%s\n' "$j"
  fi
  [ -z "${JAVA_HOME:-}" ] || printf '%s\n' "$JAVA_HOME/bin/java"
  if [ -x /usr/libexec/java_home ] && j="$(/usr/libexec/java_home -v 21+ 2>/dev/null)"; then
    printf '%s\n' "$j/bin/java"
  fi
  for j in /usr/lib/jvm/*/bin/java /Library/Java/JavaVirtualMachines/*/Contents/Home/bin/java \
    /opt/homebrew/opt/openjdk*/bin/java /usr/local/opt/openjdk*/bin/java \
    "$HOME"/.sdkman/candidates/java/*/bin/java "$HOME"/.jdks/*/bin/java \
    "$HOME"/.local/share/mise/installs/java/*/bin/java "$HOME"/.asdf/installs/java/*/bin/java; do
    printf '%s\n' "$j"
  done
}

# pick_java — the first candidate that runs as Java 21 or newer, by its full path; nothing when none does. A relative
# SPLICE_JAVA names a file from the folder the installer runs in, and the link at $JAVA_LINK is read from $SHARE_DIR.
pick_java() {
  local j
  while IFS= read -r j; do
    if [ -n "$j" ] && [ -x "$j" ] && [ "$(java_major "$j")" -ge 21 ]; then
      case "$j" in
        /*) ;;
        *) j="$(cd "$(dirname "$j")" && pwd)/${j##*/}" ;;
      esac
      printf '%s\n' "$j"
      return 0
    fi
  done < <(java_candidates)
  return 0
}

resolve_java() {
  JAVA_BIN="$(pick_java)"
  if [ -n "$JAVA_BIN" ]; then
    echo "splice: ✓ java $(java_major "$JAVA_BIN") ($JAVA_BIN)"
  elif [ -n "$REPO_ROOT" ] && [ -z "${SPLICE_JAR:-}" ] || [ "${SPLICE_NO_JAVA_DOWNLOAD:-0}" = 1 ]; then
    # A checkout builds the jar, which takes a whole JDK; a runtime downloaded for splice is only a JRE.
    echo "splice: ✗ no Java 21+ found — the splice daemon runs on the JVM (Java 21+)"
    if ! offer_fix "Java 21" "$(java_fix)"; then
      echo "splice: Java 21+ is required to continue — install it and re-run" >&2
      exit 1
    fi
    JAVA_BIN="$(pick_java)"
    [ -n "$JAVA_BIN" ] || { echo "splice: Java 21+ is still not found — open a new shell and re-run" >&2; exit 1; }
  else
    echo "splice: no Java 21+ on this machine; splice will download its own (Eclipse Temurin $TEMURIN_RELEASE)"
  fi
}

# perl is the one tool that can take the lock `splice upgrade` holds (take_lock, below), so, like Java, it is a hard
# requirement: without it the install would write the live jar beside a running upgrade.
require_perl() {
  if command -v perl >/dev/null 2>&1 && command -v mkfifo >/dev/null 2>&1; then
    echo "splice: ✓ perl"
  else
    echo "splice: ✗ perl (or mkfifo) not found — the installer takes the lock splice upgrade takes, and only perl can"
    if ! offer_fix "perl" "$(runtime_fix perl https://www.perl.org)"; then
      echo "splice: perl is required to continue — install it and re-run" >&2
      exit 1
    fi
    if ! command -v perl >/dev/null 2>&1 || ! command -v mkfifo >/dev/null 2>&1; then
      echo "splice: perl is still not found — open a new shell and re-run" >&2
      exit 1
    fi
  fi
}

RUNTIME_GAPS=0
check_runtime() {
  local cmd="$1" why="$2" fix="$3"
  if command -v "$cmd" >/dev/null 2>&1; then
    echo "splice: ✓ $cmd"
    return 0
  fi
  echo "splice: ✗ $cmd not found — $why"
  if ! offer_fix "$cmd" "$fix"; then
    RUNTIME_GAPS=$((RUNTIME_GAPS + 1))
  elif ! command -v "$cmd" >/dev/null 2>&1; then
    echo "splice:   $cmd is still not found on PATH" >&2
    RUNTIME_GAPS=$((RUNTIME_GAPS + 1))
  fi
}
check_runtimes() {
  check_runtime curl "this installer's release downloads need it" \
    "$(runtime_fix curl https://curl.se)"
  check_runtime claude "splice runs Claude Code — install it before running claude" \
    "curl -fsSL https://claude.ai/install.sh | bash"
  if [ "$RUNTIME_GAPS" -gt 0 ]; then
    echo "splice: $RUNTIME_GAPS runtime dependency gap(s) noted — the install continues; fix them"
    echo "splice: before launching (splice doctor re-checks everything and prints each fix)."
  fi
}
JAR_DST="${SHARE_DIR}/splice.jar"
SHIM_SRC="${REPO_ROOT:+${REPO_ROOT}/app/src/main/dist/bin/splice-launch}"
# The MCP hub's holder and front (docs/specs/mcp-hub.md) run under systemd --user, so they ship for Linux
# x86_64 only. They are optional: with no pair beside the jar the daemon keeps its in-process MCP path.
HUB_PLATFORM=0
if [ "$(uname -s)" = Linux ] && [ "$(uname -m)" = x86_64 ]; then HUB_PLATFORM=1; fi
HUB_TMP_DIR=""
HUB_INSTALLED=0
HUB_MUTATED=0

prepare_temps() {
  mkdir -p "$SHARE_DIR" "$BIN_DIR"
  JAR_TMP="$(mktemp "${SHARE_DIR}/.splice.jar.XXXXXX")"
  SHIM_TMP="$(mktemp "${SHARE_DIR}/.splice-launch.XXXXXX")"
  JAR_BACKUP="$(mktemp "${SHARE_DIR}/.splice.jar.backup.XXXXXX")"
  SHIM_BACKUP="$(mktemp "${SHARE_DIR}/.splice-launch.backup.XXXXXX")"
  rm -f "$JAR_BACKUP" "$SHIM_BACKUP"
  SUMS_TMP=""
  # Set by roll_back when the previous installation could not be put back: the backups are then the
  # only copy of it, so the EXIT trap leaves them for the operator (V4-299).
  KEEP_BACKUPS=0
  # Set once the live install is being changed and cleared when the change is complete or has been put back. An exit
  # in between (a command that failed under `set -e`, a signal) puts the previous installation back by itself, so no
  # way of stopping leaves a live jar without the release state that names it.
  MUTATING=0
  trap cleanup EXIT
}
cleanup() {
  # A second signal while the install is being put back must not stop the put-back halfway.
  trap '' INT TERM HUP QUIT
  if [ "$MUTATING" = 1 ]; then
    MUTATING=0
    if restore_previous_artifacts; then
      echo "splice: the install stopped before it finished; previous installation restored" >&2
    else
      KEEP_BACKUPS=1
      echo "splice: the install stopped before it finished and the previous installation could NOT be restored." \
        "Finish it by hand:" >&2
      printf '%s' "$RESTORE_BY_HAND" >&2
    fi
  fi
  rm -f "$JAR_TMP" "$SHIM_TMP"
  [ "$KEEP_BACKUPS" = 1 ] || rm -f "$JAR_BACKUP" "$SHIM_BACKUP"
  [ -z "$HUB_TMP_DIR" ] || [ "$KEEP_BACKUPS" = 1 ] || rm -rf "$HUB_TMP_DIR"
  [ -z "$SUMS_TMP" ] || rm -f "$SUMS_TMP"
  [ -z "${JAVA_FETCH_TMP:-}" ] || rm -rf "$JAVA_FETCH_TMP"
  remove_staging
  release_lock
}

# ── One writer to the install at a time ────────────────────────────────────────────────────────
# `splice upgrade` holds a Java file lock on releases/.upgrade.lock for the whole of its work (UpgradeLock.kt), and this
# script writes the same live jar, launcher and release links, so it takes THAT lock: a POSIX record lock, the one kind
# Java's FileChannel.tryLock takes and the one kind a shell has no command for. A small perl process takes it (perl's
# fcntl, with the platform's own struct flock), holds it for as long as this script runs, and goes with it: the lock is
# released when the helper exits, which it does the moment this script does, however it ends. Where the helper cannot
# take the lock (no perl, a platform whose struct flock is not known, a 32-bit perl) the install stops before it
# changes anything. The layouts known are the 64-bit Linux ones of x86_64 and aarch64 (the kernel's generic struct, which
# musl and glibc share) and macOS's (BSD order); a layout guessed for another platform could lock the wrong bytes and
# still say "locked", so any other platform is unsupported; the alternative is writing beside a running upgrade.
# The helper prints one word: locked, busy (another process holds the lock), unsupported or error.
LOCK_FILE="${SHARE_DIR}/releases/.upgrade.lock"
LOCK_HELPER='
use strict;
use warnings;
use Config;
use Fcntl qw(O_WRONLY O_CREAT F_SETLK F_WRLCK SEEK_SET);
$| = 1;
my ($path) = @ARGV;
my $parent = getppid();
my $whole_file;
if ($Config{ivsize} != 8 || $Config{ptrsize} != 8) {
  print "unsupported\n";
  exit 2;
} elsif ($^O eq "linux" && $Config{archname} =~ /^(x86_64|aarch64)-/) {
  $whole_file = pack("s s x4 q q l x4", F_WRLCK, SEEK_SET, 0, 0, 0);
} elsif ($^O eq "darwin") {
  $whole_file = pack("q q l s s", 0, 0, 0, F_WRLCK, SEEK_SET);
} else {
  print "unsupported\n";
  exit 2;
}
sysopen(my $fh, $path, O_WRONLY | O_CREAT, 0644) or do { print "error\n"; exit 3; };
if (!fcntl($fh, F_SETLK, $whole_file)) {
  print(($!{EAGAIN} || $!{EACCES}) ? "busy\n" : "error\n");
  exit 1;
}
$SIG{INT} = $SIG{HUP} = $SIG{QUIT} = "IGNORE";
$SIG{TERM} = sub { exit 0 };
print "locked\n";
while (getppid() == $parent) { select(undef, undef, undef, 0.25); }
'
LOCK_PID=""
LOCK_DIR=""
LOCK_REPLY=""

# take_lock — sets LOCK_REPLY to what the helper said; returns 0 only when it said locked.
take_lock() {
  LOCK_REPLY=""
  mkdir -p "${SHARE_DIR}/releases" || return 1
  LOCK_DIR="$(mktemp -d "${SHARE_DIR}/.splice-lock.XXXXXX")" || return 1
  mkfifo "${LOCK_DIR}/reply" || return 1
  perl -e "$LOCK_HELPER" "$LOCK_FILE" </dev/null >"${LOCK_DIR}/reply" 2>/dev/null &
  LOCK_PID=$!
  # The helper opens the pipe for writing only once this read opens it, and a perl that could not start closes it.
  read -r LOCK_REPLY <"${LOCK_DIR}/reply" || LOCK_REPLY=""
  if [ "$LOCK_REPLY" = locked ]; then return 0; fi
  release_lock
  return 1
}

# release_lock — the helper ends and with it the lock, before this returns.
release_lock() {
  local pid="$LOCK_PID"
  LOCK_PID=""
  if [ -n "$pid" ]; then
    if kill "$pid" 2>/dev/null; then :; fi
    if wait "$pid" 2>/dev/null; then :; fi
  fi
  [ -z "$LOCK_DIR" ] || rm -rf "$LOCK_DIR"
  LOCK_DIR=""
}

# ── Release state: slots and links ─────────────────────────────────────────────────────────────
# A slot is a folder under releases/ holding one complete build, and `current` and `previous` are links naming slots.
# A slot appears whole, by one rename of a staged folder. A slot that is replaced is renamed aside first and kept until
# the install is complete, and a link is read back after it is written. A failure anywhere puts every link, slot and
# live file back as it was (undo_publication, then restore_previous_artifacts).
REL="${SHARE_DIR}/releases"
CURRENT_LINK="${REL}/current"
PREVIOUS_LINK="${REL}/previous"
NL=$'\n'
ORIG_CURRENT=""
ORIG_PREVIOUS=""
MOVED_CURRENT=0
MOVED_PREVIOUS=0
ORIG_JAVA_LINK=""
MOVED_JAVA_LINK=0
JAVA_STAGED_HOME=""
JAVA_TARGET_HOME=""
JAVA_TARGET_BIN=""
JAVA_HOME_ASIDE=""
JAVA_HOME_INSTALLED=""
STAGING_DIRS=()     # staging folders to remove at exit
MADE_SLOTS=()       # slots this run created
SET_ASIDE_DIRS=()   # displaced copies of slots this run replaced (paired by index with SET_ASIDE_SLOTS)
SET_ASIDE_SLOTS=()  # original slot paths for SET_ASIDE_DIRS

# by_hand <command> — one more command the operator runs to finish a put-back that failed.
by_hand() {
  RESTORE_BY_HAND="${RESTORE_BY_HAND}  $1${NL}"
}

# pointer_state <link> — link:<target>, none, or other (something that is not a link is in the way).
pointer_state() {
  if [ -L "$1" ]; then
    printf 'link:%s' "$(readlink "$1")"
  elif [ -e "$1" ]; then
    printf 'other'
  else
    printf 'none'
  fi
}

# set_pointer <current|previous> <slot> — the link names the slot, read back. Only a link, or nothing, is replaced.
set_pointer() {
  local link="${REL}/$1"
  [ "$(pointer_state "$link")" != other ] || return 1
  case "$1" in
    current) MOVED_CURRENT=1 ;;
    previous) MOVED_PREVIOUS=1 ;;
  esac
  ln -sfn "$2" "$link" || return 1
  [ "$(readlink "$link")" = "$2" ]
}

# plain_slot_name <name> — one folder name, no path in it.
plain_slot_name() {
  case "$1" in
    '' | */* | .*) return 1 ;;
  esac
}

# slot_matches <dir> <jar> <launcher|""> <holder|""> <front|""> — <dir> already holds exactly these files. A file not
# named is not compared, so extras a slot carries (splice-launch.edited, a hub pair) are not a difference.
slot_matches() {
  [ -d "$1" ] && [ ! -L "$1" ] || return 1
  cmp -s "$2" "$1/splice.jar" || return 1
  [ -z "$3" ] || cmp -s "$3" "$1/splice-launch" || return 1
  [ -z "$4" ] || cmp -s "$4" "$1/splice-mcp-holder" || return 1
  [ -z "$5" ] || cmp -s "$5" "$1/splice-mcp-front" || return 1
}

# publish_slot <slot> <jar> <launcher|""> <holder|""> <front|""> — <slot> comes to hold these files, whole. A slot that
# already holds them is left alone. Otherwise the slot is built beside it, from a copy of what it holds so that extras
# survive, checked, and swapped in by renames; the folder it replaces is kept aside, never rewritten in place.
publish_slot() {
  local slot="$1" stage aside
  if slot_matches "$@"; then return 0; fi
  if [ -L "$slot" ] || { [ -e "$slot" ] && [ ! -d "$slot" ]; }; then return 1; fi
  stage="$(mktemp -d "${REL}/.staging-install.XXXXXXXX")" || return 1
  STAGING_DIRS+=("$stage")
  if [ -d "$slot" ]; then cp -Rp "$slot/." "$stage/" || return 1; fi
  cp -p "$2" "$stage/splice.jar" || return 1
  [ -z "$3" ] || cp -p "$3" "$stage/splice-launch" || return 1
  [ -z "$4" ] || cp -p "$4" "$stage/splice-mcp-holder" || return 1
  [ -z "$5" ] || cp -p "$5" "$stage/splice-mcp-front" || return 1
  slot_matches "$stage" "$2" "$3" "$4" "$5" || return 1
  if [ -e "$slot" ]; then
    aside="${REL}/.displaced-install.$$.${RANDOM}${RANDOM}"
    while [ -e "$aside" ]; do
      aside="${REL}/.displaced-install.$$.${RANDOM}${RANDOM}"
    done
    # Record the displaced copy BEFORE renaming so a signal between renames still puts it back.
    SET_ASIDE_DIRS+=("$aside")
    SET_ASIDE_SLOTS+=("$slot")
    mv "$slot" "$aside" || return 1
    mv "$stage" "$slot" || return 1
  else
    MADE_SLOTS+=("$slot")
    mv "$stage" "$slot" || return 1
  fi
}

# saved_hub_source <asset> — the hub program the install being replaced had, or nothing.
saved_hub_source() {
  if [ -n "$HUB_TMP_DIR" ] && [ -f "$HUB_TMP_DIR/$1.previous" ]; then
    printf '%s' "$HUB_TMP_DIR/$1.previous"
  elif [ "$HUB_MUTATED" != 1 ] && [ -f "$SHARE_DIR/$1" ]; then
    printf '%s' "$SHARE_DIR/$1"
  fi
}

# remove_staging — the staged folders still there (a slot that was swapped in is no longer at its staging path).
remove_staging() {
  local i=0 dir
  while [ "$i" -lt "${#STAGING_DIRS[@]}" ]; do
    dir="${STAGING_DIRS[$i]}"
    [ -z "$dir" ] || rm -rf "$dir"
    i=$((i + 1))
  done
  STAGING_DIRS=()
}

# prune_releases — remove old release folders and stale debris under releases/ that neither `current` nor `previous`
# points to, matching UpgradeLayout.prunable. Runs only after commit (MUTATING=0) so a failed install never drops a
# slot before rollback can restore it.
prune_releases() {
  local keep_current="" keep_previous="" entry name pid
  if [ -L "$CURRENT_LINK" ]; then keep_current="$(readlink "$CURRENT_LINK")"; fi
  if [ -L "$PREVIOUS_LINK" ]; then keep_previous="$(readlink "$PREVIOUS_LINK")"; fi
  plain_slot_name "$keep_current" || return 0
  for entry in "$REL"/* "$REL"/.*; do
    [ -e "$entry" ] || continue
    [ ! -L "$entry" ] || continue
    [ -d "$entry" ] || continue
    name="${entry##*/}"
    case "$name" in
      . | .. | current | previous) continue ;;
    esac
    if [ "$name" = "$keep_current" ] || { [ -n "$keep_previous" ] && [ "$name" = "$keep_previous" ]; }; then
      continue
    fi
    case "$name" in
      .staging-*)
        pid="${name#.staging-}"
        case "$pid" in
          '' | *[!0-9]*) ;;
          *) if kill -0 "$pid" 2>/dev/null; then continue; fi ;;
        esac
        ;;
    esac
    rm -rf "$entry" || echo "splice: warning: could not remove old release $entry" >&2
  done
}

# settle_publication — the install is whole: the slots it replaced are not needed back, older unreferenced releases are
# pruned, and nothing is left to undo.
settle_publication() {
  local i=0 aside
  while [ "$i" -lt "${#SET_ASIDE_DIRS[@]}" ]; do
    aside="${SET_ASIDE_DIRS[$i]}"
    if [ -n "$aside" ] && [ -e "$aside" ]; then
      rm -rf "$aside" ||
        echo "splice: warning: could not remove $aside; the next install or splice upgrade removes it" >&2
    fi
    i=$((i + 1))
  done
  if [ -n "$JAVA_HOME_ASIDE" ] && [ -e "$JAVA_HOME_ASIDE" ]; then
    rm -rf "$JAVA_HOME_ASIDE" ||
      echo "splice: warning: could not remove $JAVA_HOME_ASIDE" >&2
  fi
  prune_releases
  SET_ASIDE_DIRS=()
  SET_ASIDE_SLOTS=()
  MADE_SLOTS=()
  MOVED_CURRENT=0
  MOVED_PREVIOUS=0
  JAVA_HOME_ASIDE=""
  JAVA_HOME_INSTALLED=""
  MOVED_JAVA_LINK=0
}

# restore_link <path> <pointer_state it had>
restore_link() {
  local link="$1" target="${2#link:}"
  case "$2" in
    link:*)
      if ln -sfn "$target" "$link" && [ "$(readlink "$link")" = "$target" ]; then return 0; fi
      by_hand "ln -sfn '$target' '$link'" ;;
    none) rm -f "$link" || by_hand "rm -f '$link'" ;;
  esac
}

# undo_publication — links, then replaced slots, then slots this run created, then Java link/runtime, put back or
# removed. Each step that fails is added to RESTORE_BY_HAND.
undo_publication() {
  local i aside slot
  if [ "$MOVED_PREVIOUS" = 1 ]; then restore_link "$PREVIOUS_LINK" "$ORIG_PREVIOUS"; fi
  if [ "$MOVED_CURRENT" = 1 ]; then restore_link "$CURRENT_LINK" "$ORIG_CURRENT"; fi
  MOVED_PREVIOUS=0
  MOVED_CURRENT=0
  i=$((${#SET_ASIDE_DIRS[@]} - 1))
  while [ "$i" -ge 0 ]; do
    aside="${SET_ASIDE_DIRS[$i]}"
    slot="${SET_ASIDE_SLOTS[$i]}"
    if [ -n "$aside" ] && [ -n "$slot" ] && [ -e "$aside" ]; then
      if rm -rf "$slot" && mv "$aside" "$slot"; then :; else
        by_hand "rm -rf '$slot' && mv '$aside' '$slot'"
      fi
    fi
    i=$((i - 1))
  done
  SET_ASIDE_DIRS=()
  SET_ASIDE_SLOTS=()
  i=$((${#MADE_SLOTS[@]} - 1))
  while [ "$i" -ge 0 ]; do
    slot="${MADE_SLOTS[$i]}"
    if [ -n "$slot" ] && { [ -e "$slot" ] || [ -L "$slot" ]; }; then
      rm -rf "$slot" || by_hand "rm -rf '$slot'"
    fi
    i=$((i - 1))
  done
  MADE_SLOTS=()
  if [ "$MOVED_JAVA_LINK" = 1 ]; then
    restore_link "$JAVA_LINK" "$ORIG_JAVA_LINK"
    MOVED_JAVA_LINK=0
  fi
  if [ -n "$JAVA_HOME_ASIDE" ] && [ -e "$JAVA_HOME_ASIDE" ]; then
    if rm -rf "$JAVA_TARGET_HOME" && mv "$JAVA_HOME_ASIDE" "$JAVA_TARGET_HOME"; then :; else
      by_hand "rm -rf '$JAVA_TARGET_HOME' && mv '$JAVA_HOME_ASIDE' '$JAVA_TARGET_HOME'"
    fi
    JAVA_HOME_ASIDE=""
    JAVA_HOME_INSTALLED=""
  elif [ -n "$JAVA_HOME_INSTALLED" ] && [ -e "$JAVA_HOME_INSTALLED" ]; then
    rm -rf "$JAVA_HOME_INSTALLED" || by_hand "rm -rf '$JAVA_HOME_INSTALLED'"
    JAVA_HOME_INSTALLED=""
  fi
}


# platform_jar — the name a release gives this platform's own jar: splice-linux-amd64.jar, splice-linux-aarch64.jar or
# splice-darwin-aarch64.jar. Prints nothing where no native code-mode host is published for the platform (an Intel Mac),
# which then takes splice.jar, the jar of all four.
platform_jar() {
  local system machine
  case "$(uname -s)" in
    Linux) system=linux ;;
    Darwin) system=darwin ;;
    *) return 0 ;;
  esac
  case "$(uname -m)" in
    x86_64 | amd64) machine=amd64 ;;
    arm64 | aarch64) machine=aarch64 ;;
    *) return 0 ;;
  esac
  if [ "${system}-${machine}" != darwin-amd64 ]; then
    echo "splice-${system}-${machine}.jar"
  fi
}

# verify_sum <file> <sums-file> <asset-name> — sha256 must match the published entry.
verify_sum() {
  local file="$1" sums="$2" name="$3" line expected actual escaped_name
  escaped_name="${name//./\.}"
  if ! line="$(grep -E "[[:space:]]${escaped_name}\$" "$sums")"; then
    echo "splice: no ${name} entry in sha256sums.txt — aborting" >&2
    exit 1
  fi
  if command -v sha256sum >/dev/null 2>&1; then
    expected="$(echo "$line" | awk '{print $1}')"
    actual="$(sha256sum "$file" | awk '{print $1}')"
  elif command -v shasum >/dev/null 2>&1; then
    expected="$(echo "$line" | awk '{print $1}')"
    actual="$(shasum -a 256 "$file" | awk '{print $1}')"
  else
    echo "splice: no sha256sum or shasum available — cannot verify ${name} integrity" >&2
    exit 1
  fi
  if [ "$expected" != "$actual" ]; then
    echo "splice: sha256 verification FAILED for ${name} (expected $expected, got $actual)" >&2
    exit 1
  fi
  echo "${name}: OK"
}

# download <url> <file> — one release file. The 0.4.0 jar is about 473 MB, so curl gets no limit on the whole
# transfer: a try ends only when its connect takes over 30 s or no data arrives for DOWNLOAD_STALL_S seconds. A try
# that ends early is resumed where it stopped (-C -). That is safe because every downloaded file is then checked
# against sha256sums.txt by verify_sum and refused on any mismatch, so a resume can never install wrong bytes. Tries go
# on while each ends further into the file than any before it; DOWNLOAD_TRIES in a row that get no further end the
# install with where it stopped and how to retry. A server that cannot resume (curl exit 33) starts the file over, and
# one that also drops at the same place every time brings data on every try without getting further, so it ends too.
DOWNLOAD_STALL_S="${SPLICE_DOWNLOAD_STALL_S:-60}"
DOWNLOAD_TRIES=3
download_mb() {
  awk -v b="$1" 'BEGIN { printf "%.1f MB", b / 1000000 }'
}
download() {
  local url="$1" out="$2" meter="-s" got=0 have=0 furthest=0 rc=0 fruitless=0
  [ ! -t 2 ] || meter="-#"
  while :; do
    rc=0
    got="$(curl -fSL "$meter" --connect-timeout 30 --speed-limit 1 --speed-time "$DOWNLOAD_STALL_S" \
      -C - -w '%{size_download}' -o "$out" "$url")" || rc=$?
    case "$got" in '' | *[!0-9]*) got=0 ;; esac
    have=$((have + got))
    [ "$rc" != 0 ] || return 0
    # 22: the server answered with an HTTP error; 37: a file:// release has no such file. Neither gets better by asking again.
    if [ "$rc" = 22 ] || [ "$rc" = 37 ]; then
      echo "splice: $url is not there to download (curl exit $rc, its error is above); check the release address, then run the installer again" >&2
      exit 1
    fi
    if [ "$rc" = 33 ]; then
      : >"$out"
      have=0
      got=0
      echo "splice: the server cannot resume $url; starting it over" >&2
    fi
    if [ "$have" -gt "$furthest" ]; then
      furthest=$have
      fruitless=0
    else
      fruitless=$((fruitless + 1))
    fi
    if [ "$fruitless" -ge "$DOWNLOAD_TRIES" ]; then
      if [ "$rc" = 28 ]; then
        echo "splice: downloading $url stalled at $(download_mb "$furthest"): no data for ${DOWNLOAD_STALL_S}s, $DOWNLOAD_TRIES tries in a row; check the connection, then run the installer again" >&2
      else
        echo "splice: downloading $url failed at $(download_mb "$furthest") (curl exit $rc), $DOWNLOAD_TRIES tries in a row got no further; check the connection, then run the installer again" >&2
      fi
      exit 1
    fi
    [ "$rc" = 33 ] || echo "splice: the download of $url stopped at $(download_mb "$have") (curl exit $rc); resuming" >&2
    if command -v sleep >/dev/null 2>&1; then sleep 2; fi
  done
}

# shim_marker <launcher> — the launcher's SPLICE_SHIM_VERSION, the version it shares with the jar's
# `shim-version` (InstallShim.kt reads the same line; a 0.3.x bash launcher spells it without
# `const`). Empty when the file is missing or carries none.
shim_marker() {
  [ -f "$1" ] || return 0
  sed -nE '/^(const )?SPLICE_SHIM_VERSION ?= ?"[^"]*";?$/{s/^[^"]*"([^"]*)".*$/\1/p;q;}' "$1"
}

# release_marker <launcher> — the launcher's SPLICE_GATEWAY_VERSION, the release its handshake demands of
# the daemon, character for character. Two releases can share a shim generation (0.4.0-beta.2 and 0.4.0
# are both shim-21), so the shim marker alone does not make a pair. Empty when missing or unmarked.
release_marker() {
  [ -f "$1" ] || return 0
  sed -nE '/^(const )?SPLICE_GATEWAY_VERSION ?= ?"[^"]*";?$/{s/^[^"]*"([^"]*)".*$/\1/p;q;}' "$1"
}

# jar_release <jar> — the release the jar's daemon reports (its `version` verb: `splice <release>`).
# Empty when the jar cannot say.
jar_release() {
  local said
  if said="$("$JAVA_BIN" -jar "$1" version 2>/dev/null)"; then printf '%s\n' "$said" | awk '/^splice / { print $2; exit }'; fi
}

# jar_shim <jar> — the launcher version the jar needs (its `shim-version` verb). Empty when the jar
# cannot say, which no launcher pairs with: the check before the commit refuses it by name.
jar_shim() {
  local named
  if named="$("$JAVA_BIN" -jar "$1" shim-version 2>/dev/null)"; then printf '%s' "$named"; fi
}

# 0. Java. On a machine with no Java 21+, splice's own runtime: this platform's Temurin JRE, checked against its pinned
#    sha256 and unpacked under $JAVA_RUNTIMES. Then the java chosen is linked at $JAVA_LINK for the launcher, unless it
#    is the java on PATH, which the launcher runs when no link is there.

# temurin_archive — this platform's Temurin JRE archive and its sha256, or nothing where splice takes none: a CPU
# Temurin does not build for, or a musl Linux (Alpine), which the glibc JRE does not run on.
temurin_archive() {
  local musl
  for musl in /lib/ld-musl-*; do
    [ ! -e "$musl" ] || return 0
  done
  case "$(uname -s)/$(uname -m)" in
    Linux/x86_64 | Linux/amd64)
      echo "OpenJDK21U-jre_x64_linux_hotspot_21.0.13_9.tar.gz a535a1df9c6284d9618872984e026ae0352d1f7e9e0605425c0e6114f47351dd" ;;
    Linux/aarch64 | Linux/arm64)
      echo "OpenJDK21U-jre_aarch64_linux_hotspot_21.0.13_9.tar.gz b1734db7ade49c3f6acc6ae06233b8c2dd90e3e2f00f67000ae1c972aaa64d8c" ;;
    Darwin/x86_64)
      echo "OpenJDK21U-jre_x64_mac_hotspot_21.0.13_9.tar.gz c909674b1c10c261b9a3fb7e9c0efebd303e33f88a4fe84be7135b5e2d711f89" ;;
    Darwin/arm64)
      echo "OpenJDK21U-jre_aarch64_mac_hotspot_21.0.13_9.tar.gz 225bab0a09491ef06835488cd942f5d2befa9a0410a2484f0c8bbcf7506ec09a" ;;
  esac
}

# fetch_java — download, check and unpack this platform's runtime into a staging folder (never touching live
# $JAVA_RUNTIMES or $JAVA_LINK until the install lock is held). A runtime this release already unpacked is taken as it
# is. Exits with the fix when this platform has none, or when the archive holds no java.
JAVA_FETCH_TMP=""
fetch_java() {
  local spec archive home java staged_home staged_java
  spec="$(temurin_archive)"
  if [ -z "$spec" ]; then
    echo "splice: ✗ there is no Java 21 runtime splice can download for $(uname -s) $(uname -m)" >&2
    echo "splice:   fix: $(java_fix), then re-run" >&2
    exit 1
  fi
  archive="${spec%% *}"
  home="${JAVA_RUNTIMES}/${TEMURIN_RELEASE}-jre"
  java="$home/bin/java"
  [ "$(uname -s)" != Darwin ] || java="$home/Contents/Home/bin/java"
  if [ -x "$java" ] && [ "$(java_major "$java")" -ge 21 ]; then
    JAVA_BIN="$java"
    return 0
  fi
  echo "splice: downloading Java 21 for splice (Eclipse Temurin ${TEMURIN_RELEASE}, about 50 MB) into $JAVA_RUNTIMES"
  echo "splice:   only splice runs it; the java on your PATH, if any, stays as it is"
  JAVA_FETCH_TMP="$(mktemp -d "${SHARE_DIR}/.splice-java.XXXXXX")"
  download "${TEMURIN_BASE}/${archive}" "$JAVA_FETCH_TMP/$archive"
  printf '%s  %s\n' "${spec##* }" "$archive" >"$JAVA_FETCH_TMP/sha256sums.txt"
  verify_sum "$JAVA_FETCH_TMP/$archive" "$JAVA_FETCH_TMP/sha256sums.txt" "$archive"
  mkdir "$JAVA_FETCH_TMP/unpacked"
  tar -xzf "$JAVA_FETCH_TMP/$archive" -C "$JAVA_FETCH_TMP/unpacked"
  staged_home="$JAVA_FETCH_TMP/unpacked/${TEMURIN_RELEASE}-jre"
  if [ ! -d "$staged_home" ]; then
    echo "splice: the Java archive holds no ${TEMURIN_RELEASE}-jre folder; install Java 21+ yourself: $(java_fix)" >&2
    exit 1
  fi
  staged_java="$staged_home/bin/java"
  [ "$(uname -s)" != Darwin ] || staged_java="$staged_home/Contents/Home/bin/java"
  if [ ! -x "$staged_java" ] || [ "$(java_major "$staged_java")" -lt 21 ]; then
    echo "splice: the downloaded Java at $staged_java does not run; install Java 21+ yourself: $(java_fix)" >&2
    exit 1
  fi
  JAVA_STAGED_HOME="$staged_home"
  JAVA_TARGET_HOME="$home"
  JAVA_TARGET_BIN="$java"
  JAVA_BIN="$staged_java"
}

# commit_java — install any staged Java runtime and update $JAVA_LINK under the shared writer lock.
commit_java() {
  if [ -n "$JAVA_STAGED_HOME" ]; then
    mkdir -p "$JAVA_RUNTIMES" || roll_back "could not create $JAVA_RUNTIMES"
    if [ -x "$JAVA_TARGET_BIN" ] && [ "$(java_major "$JAVA_TARGET_BIN")" -ge 21 ]; then
      JAVA_BIN="$JAVA_TARGET_BIN"
    else
      if [ -e "$JAVA_TARGET_HOME" ] || [ -L "$JAVA_TARGET_HOME" ]; then
        JAVA_HOME_ASIDE="${JAVA_RUNTIMES}/.displaced-java.$$.${RANDOM}${RANDOM}"
        while [ -e "$JAVA_HOME_ASIDE" ]; do
          JAVA_HOME_ASIDE="${JAVA_RUNTIMES}/.displaced-java.$$.${RANDOM}${RANDOM}"
        done
        mv "$JAVA_TARGET_HOME" "$JAVA_HOME_ASIDE" || roll_back "could not replace $JAVA_TARGET_HOME"
      fi
      JAVA_HOME_INSTALLED="$JAVA_TARGET_HOME"
      mv "$JAVA_STAGED_HOME" "$JAVA_TARGET_HOME" || roll_back "could not install Java runtime at $JAVA_TARGET_HOME"
      JAVA_BIN="$JAVA_TARGET_BIN"
    fi
    JAVA_STAGED_HOME=""
  fi
  if [ -z "${SPLICE_JAVA:-}" ] && [ "$JAVA_BIN" = "$(command -v java 2>/dev/null)" ]; then
    # The java on PATH runs splice; a link left by an earlier install, which no longer runs, would stand in front of it.
    if [ -L "$JAVA_LINK" ]; then
      MOVED_JAVA_LINK=1
      rm -f "$JAVA_LINK" || roll_back "could not clear stale $JAVA_LINK"
    fi
  elif [ "$JAVA_BIN" != "$JAVA_LINK" ]; then
    MOVED_JAVA_LINK=1
    ln -sfn "$JAVA_BIN" "$JAVA_LINK" && [ "$(readlink "$JAVA_LINK")" = "$JAVA_BIN" ] ||
      roll_back "could not link Java at $JAVA_LINK"
    echo "splice: splice runs on $JAVA_BIN (linked at $JAVA_LINK)"
  fi
}

ensure_java() {
  if [ -z "$JAVA_BIN" ]; then
    fetch_java
    echo "splice: ✓ java $(java_major "$JAVA_BIN") (${JAVA_TARGET_BIN:-$JAVA_BIN})"
  fi
}

# 1. Obtain the jar. Prefer an explicit SPLICE_JAR, else build from the checkout, else (release
#    mode) download from splice.torad.ai/download — the repo intentionally ships no binaries. Releases
#    have been served there since Oct 31, 2026: /download/latest/ follows the newest stable release,
#    and /download/v<version>/ holds each release as published.
RELEASE_SITE="https://splice.torad.ai/download"

# fetch_release_jar <file> — this platform's jar of the release this run names (SPLICE_RELEASE_BASE_URL, else the
# release SPLICE_VERSION pins, else the newest), checked against its published sum. Leaves RELEASE_BASE and SUMS_TMP
# for the files fetched after it.
fetch_release_jar() {
  if [ -n "${SPLICE_RELEASE_BASE_URL:-}" ]; then
    RELEASE_BASE="${SPLICE_RELEASE_BASE_URL%/}"
  elif [ -n "${SPLICE_VERSION:-}" ]; then
    RELEASE_BASE="${RELEASE_SITE}/v${SPLICE_VERSION#v}"
  else
    RELEASE_BASE="${RELEASE_SITE}/latest"
  fi
  SUMS_URL="${RELEASE_BASE}/sha256sums.txt"
  SUMS_TMP="$(mktemp)"
  download "$SUMS_URL" "$SUMS_TMP"
  # ONE JAR PER PLATFORM (Nov 12, 2026). splice.jar holds the pinned native code-mode host of all four platforms;
  # a release also lists each platform's own jar with only that host. This platform's is taken when the release lists it.
  # A release before that, and a platform with no jar of its own, take splice.jar as every install did.
  JAR_ASSET="splice.jar"
  PLATFORM_JAR="$(platform_jar)"
  if [ -n "$PLATFORM_JAR" ] && grep -Eq "[[:space:]]${PLATFORM_JAR//./\\.}\$" "$SUMS_TMP"; then
    JAR_ASSET="$PLATFORM_JAR"
  fi
  JAR_URL="${RELEASE_BASE}/${JAR_ASSET}"
  echo "splice: downloading $JAR_URL"
  download "$JAR_URL" "$1"
  echo "splice: verifying sha256 against $SUMS_URL"
  verify_sum "$1" "$SUMS_TMP" "$JAR_ASSET"
}

# --check: what installing this release would change on this machine, asked of the release itself (its own
# `splice upgrade --check`), with nothing installed. The jar is fetched and checked in a temp folder of its own, which
# is removed when this ends; the share folder and the command folder are not touched, and no Java is downloaded. What
# this script says goes to stderr, so stdout holds what the release answered: with --json, the plan alone.
check_only() {
  JAVA_BIN="$(pick_java)"
  if [ -z "$JAVA_BIN" ]; then
    echo "splice: --check asks the release itself what it would change, and that takes Java 21+; none was found" >&2
    echo "splice: nothing was installed. Install Java 21+ and run this again, or run the installer without --check:" >&2
    echo "splice: it downloads a Java runtime for splice alone" >&2
    exit 1
  fi
  CHECK_DIR="$(mktemp -d "${TMPDIR:-/tmp}/splice-check.XXXXXX")"
  SUMS_TMP=""
  trap 'rm -rf "$CHECK_DIR"; [ -z "$SUMS_TMP" ] || rm -f "$SUMS_TMP"' EXIT
  if [ -n "${SPLICE_JAR:-}" ]; then
    cp "$SPLICE_JAR" "$CHECK_DIR/splice.jar"
  elif [ -n "$REPO_ROOT" ]; then
    echo "splice: in a checkout, --check needs a built jar to ask: SPLICE_JAR=<jar> ./install.sh --check" >&2
    exit 1
  else
    fetch_release_jar "$CHECK_DIR/splice.jar" >&2
  fi
  run_jar "$CHECK_DIR/splice.jar" upgrade --check "$@"
}

obtain_jar() {
  if [ -n "${SPLICE_JAR:-}" ]; then
    echo "splice: installing jar from $SPLICE_JAR"
    cp "$SPLICE_JAR" "$JAR_TMP"
    if [ -n "${SPLICE_SHIM:-}" ]; then
      SHIM_SRC="$SPLICE_SHIM"
    else
      # The first launcher at hand that pairs with this jar: the bundle's own, the checkout's, the one
      # already installed. None pairs → empty, and the release's own launcher is fetched below. The
      # installed one was once reused unchecked, which put a newer jar beside an older launcher. A pair
      # shares both the shim generation and the release: the launcher's handshake refuses any daemon
      # whose release is not its own.
      WANT_SHIM="$(jar_shim "$JAR_TMP")"
      WANT_RELEASE="$(jar_release "$JAR_TMP")"
      PAIRED=""
      for candidate in "$(dirname "$SPLICE_JAR")/splice-launch" "$SHIM_SRC" "${SHARE_DIR}/splice-launch"; do
        if [ -n "$WANT_SHIM" ] && [ -n "$WANT_RELEASE" ] && [ "$(shim_marker "$candidate")" = "$WANT_SHIM" ] \
          && [ "$(release_marker "$candidate")" = "$WANT_RELEASE" ]; then
          PAIRED="$candidate"
          break
        fi
      done
      SHIM_SRC="$PAIRED"
    fi
  elif [ -n "$REPO_ROOT" ]; then
    echo "splice: building the fat jar (./gradlew :app:shadowJar)…"
    if [ "$HUB_PLATFORM" = 1 ] && [ -d "${REPO_ROOT}/integrations/mcp-hub" ]; then
      ( cd "${REPO_ROOT}" && ./gradlew -q :app:shadowJar \
        :integrations-mcp-hub:linkHolderReleaseExecutableLinuxX64 :integrations-mcp-hub:linkFrontReleaseExecutableLinuxX64 )
    else
      ( cd "${REPO_ROOT}" && ./gradlew -q :app:shadowJar )
    fi
    BUILT="${REPO_ROOT}/app/build/libs/app-all.jar"
    [ -f "$BUILT" ] || { echo "splice: build produced no fat jar at $BUILT" >&2; exit 1; }
    cp "$BUILT" "$JAR_TMP"
  else
    fetch_release_jar "$JAR_TMP"

    # The launch shim is a release asset too — without it every wrapper symlink dangles.
    SHIM_URL="${RELEASE_BASE}/splice-launch"
    echo "splice: downloading $SHIM_URL"
    download "$SHIM_URL" "$SHIM_TMP"
    verify_sum "$SHIM_TMP" "$SUMS_TMP" splice-launch
    SHIM_SRC="$SHIM_TMP"
  fi

  # A standalone prebuilt JAR can bootstrap its matching release shim when it has no sibling.
  if [ ! -f "$SHIM_SRC" ]; then
    JAR_VERSION="$(jar_release "$JAR_TMP")"
    [ -n "$JAR_VERSION" ] || { echo "splice: prebuilt jar has no readable splice version" >&2; exit 1; }
    RELEASE_BASE="${SPLICE_RELEASE_BASE_URL:-${RELEASE_SITE}/v${JAR_VERSION}}"
    SUMS_TMP="$(mktemp)"
    download "${RELEASE_BASE}/sha256sums.txt" "$SUMS_TMP"
    download "${RELEASE_BASE}/splice-launch" "$SHIM_TMP"
    verify_sum "$SHIM_TMP" "$SUMS_TMP" splice-launch
    SHIM_SRC="$SHIM_TMP"
  fi

  # The launcher is checked and installed from this one copy. The one picked may be the installed launcher, which a
  # running upgrade can replace before this script holds the lock.
  if [ "$SHIM_SRC" != "$SHIM_TMP" ]; then
    install -m 0755 "$SHIM_SRC" "$SHIM_TMP"
  fi
}

# 1b. The MCP hub's pair, from wherever the jar came from: the jar's siblings, the checkout's build, or the
#     release, verified like the jar. Half a pair is no pair: the front and holder ship and run together.
fetch_hub_pair() {
  if [ "$HUB_PLATFORM" = 1 ]; then
    HUB_TMP_DIR="$(mktemp -d "${SHARE_DIR}/.splice-mcp.XXXXXX")"
    for asset in splice-mcp-holder splice-mcp-front; do
      if [ -n "${SPLICE_JAR:-}" ]; then
        hub_src="$(dirname "$SPLICE_JAR")/$asset"
        [ ! -f "$hub_src" ] || cp "$hub_src" "$HUB_TMP_DIR/$asset"
      elif [ -n "$REPO_ROOT" ]; then
        hub_src="${REPO_ROOT}/integrations/mcp-hub/build/bin/linuxX64/${asset#splice-mcp-}ReleaseExecutable/${asset}.kexe"
        [ ! -f "$hub_src" ] || cp "$hub_src" "$HUB_TMP_DIR/$asset"
      elif [ -n "$SUMS_TMP" ] && grep -Eq "[[:space:]]${asset}\$" "$SUMS_TMP"; then
        download "${RELEASE_BASE}/${asset}" "$HUB_TMP_DIR/$asset"
        verify_sum "$HUB_TMP_DIR/$asset" "$SUMS_TMP" "$asset"
      fi
    done
    if [ ! -f "$HUB_TMP_DIR/splice-mcp-holder" ] || [ ! -f "$HUB_TMP_DIR/splice-mcp-front" ]; then
      rm -f "$HUB_TMP_DIR/splice-mcp-holder" "$HUB_TMP_DIR/splice-mcp-front"
    fi
  fi
}

validate_candidate() {
  JAR_VERSION_OUTPUT="$("$JAVA_BIN" -jar "$JAR_TMP" version)"
  case "$JAR_VERSION_OUTPUT" in
    "splice "*) ;;
    *) echo "splice: candidate jar failed validation: ${JAR_VERSION_OUTPUT:-<empty>}" >&2; exit 1 ;;
  esac

  # The launcher and the jar are version-locked (the launcher refuses a daemon whose release is not its
  # own, and one that serves an older shim generation), so a pair that does not match on both is refused
  # here, before anything goes live, rather than found at the first launch.
  WANT_SHIM="$(jar_shim "$JAR_TMP")"
  HAVE_SHIM="$(shim_marker "$SHIM_TMP")"
  WANT_RELEASE="$(jar_release "$JAR_TMP")"
  HAVE_RELEASE="$(release_marker "$SHIM_TMP")"
  if [ -z "$WANT_SHIM" ] || [ "$HAVE_SHIM" != "$WANT_SHIM" ] || [ -z "$WANT_RELEASE" ] || [ "$HAVE_RELEASE" != "$WANT_RELEASE" ]; then
    echo "splice: the launcher $SHIM_SRC is ${HAVE_SHIM:-unmarked} for release ${HAVE_RELEASE:-<unmarked>}," \
      "but this jar needs ${WANT_SHIM:-a launcher it did not name} for release ${WANT_RELEASE:-<unnamed>};" \
      "install the launcher built with this jar (SPLICE_SHIM=<path>)" >&2
    exit 1
  fi

  # A release whose launcher is older than shim-${LINKED_JAVA_SHIM} never runs the link above, so where the Java this
  # install chose is neither SPLICE_JAVA nor the java on PATH, that release would land and then fail to start its daemon.
  # Refused here, before anything goes live, with the fix.
  HAVE_SHIM_NUMBER="${HAVE_SHIM#shim-}"
  case "$HAVE_SHIM_NUMBER" in '' | *[!0-9]*) HAVE_SHIM_NUMBER=0 ;; esac
  if [ "$HAVE_SHIM_NUMBER" -lt "$LINKED_JAVA_SHIM" ] && [ -z "${SPLICE_JAVA:-}" ] \
    && [ "$JAVA_BIN" != "$(command -v java 2>/dev/null)" ]; then
    echo "splice: release ${WANT_RELEASE}'s launcher ($HAVE_SHIM) runs only SPLICE_JAVA or the java on PATH," \
      "and the java on PATH is not Java 21+" >&2
    echo "splice:   fix: add  export SPLICE_JAVA=\"${JAVA_TARGET_BIN:-$JAVA_BIN}\"  to your shell rc and re-run with it set," \
      "or install a release whose launcher is shim-${LINKED_JAVA_SHIM} or newer" >&2
    exit 1
  fi

  # A BUILD MADE FOR ANOTHER MACHINE (Dec 15, 2026). A jar built on a Mac without -Psplice.allPlatforms=true holds the
  # code-mode host of that Mac alone. Installed on a Linux server it passed every check here and every doctor row, and
  # from the next turn each tool call on the ChatGPT provider failed. The jar answers for itself (`check-code-mode`, the
  # readiness a turn asks, against this machine's splice.toml):
  #   exit 3  splice.toml turns code mode on and this jar lacks the host a build for this machine holds. Refused here,
  #           before anything goes live, like a launcher that does not pair: the install it would replace keeps working.
  #   exit 0  with a line when there is something to know and nothing to refuse: no provider has code mode on yet, or no
  #           build holds a host for this machine at all (an Intel Mac), where this jar is as good as any.
  #   other   a jar from before this verb cannot say, and installs as it always did.
  CODE_MODE_EXIT=0
  CODE_MODE_SAID="$("$JAVA_BIN" -Duser.home="$HOME" -jar "$JAR_TMP" check-code-mode 2>/dev/null </dev/null)" || CODE_MODE_EXIT=$?
  if [ "$CODE_MODE_EXIT" = 3 ]; then
    printf '%s\n' "$CODE_MODE_SAID" >&2
    echo "splice: nothing was installed" >&2
    exit 1
  elif [ "$CODE_MODE_EXIT" = 0 ] && [ -n "$CODE_MODE_SAID" ]; then
    printf '%s\n' "$CODE_MODE_SAID"
  fi

  # The candidate jar boots in isolation before anything live is replaced (safety audit, phase 1): the jar itself runs
  # `check-boot`, which boots this build in a scratch home/state/config on free loopback ports from a sanitized copy of
  # the person's topology, waits for the child's own /health to answer ok, then removes the scratch tree.
  #   exit 3  splice.toml refuses boot (printed findings; the build cannot start).
  #   exit 1  the candidate daemon exited or never became healthy.
  #   exit 0  the candidate booted healthy in isolation.
  #   exit 2  a jar from before this verb cannot say, and installs as it always did.
  boot_check
}

boot_check() {
  local check_exit=0 said fix_exit=0
  said="$(run_jar "$JAR_TMP" check-boot 2>/dev/null </dev/null)" || check_exit=$?
  if [ "$check_exit" = 2 ]; then return 0; fi
  if [ -n "$said" ]; then printf '%s\n' "$said"; fi
  if [ "$check_exit" = 0 ] && [[ "$said" != *"splice: off:"* ]]; then return 0; fi
  if [ "$check_exit" = 3 ] || [ "$check_exit" = 0 ]; then
    if [ "$#" = 0 ] && read_prompt "splice: fix splice.toml now? It is backed up first. [Y/n] "; then
      case "$PROMPT_REPLY" in
        ""|y|Y|yes|YES|Yes)
          run_jar "$JAR_TMP" check-config --fix || fix_exit=$?
          if [ "$fix_exit" != 0 ]; then echo "splice: some settings still need attention" >&2; fi
          boot_check checked
          return ;;
      esac
    fi
    if [ "$check_exit" = 0 ]; then return 0; fi
    echo "splice: nothing was installed. To repair splice.toml, run the installer in a terminal:" >&2
    echo "  bash <(curl -fsSL https://splice.torad.ai/download/install.sh)" >&2
    if ! interactive; then exit 4; fi
  else
    echo "splice: the candidate jar failed its isolated boot check (exit $check_exit)" >&2
    echo "splice: nothing was installed" >&2
  fi
  exit 1
}

seatd_step() {
  local result=0
  if interactive; then
    SPLICE_JAR="$JAR_TMP" run_jar "$JAR_TMP" install-seatd || result=$?
  else
    SPLICE_JAR="$JAR_TMP" run_jar "$JAR_TMP" install-seatd </dev/null || result=$?
  fi
  case "$result" in
    0|2) return 0 ;; # An older pinned release has no such command.
    *) echo "splice: nothing was installed" >&2; exit "$result" ;;
  esac
}

# 1c. From here to the end of the change this script is the one writer to the install: it holds the lock `splice upgrade`
#     holds. Taken after the downloads, so a long fetch does not keep an upgrade out, and before the first look at the
#     live files, which a writer that got in between would change under it.
acquire_lock() {
  if ! take_lock; then
    case "$LOCK_REPLY" in
      busy)
        echo "splice: another splice install or upgrade is running (it holds ${LOCK_FILE}); wait for it, then run the installer again" >&2 ;;
      unsupported)
        echo "splice: this machine's perl cannot take the lock splice upgrade holds (a 64-bit Linux or macOS perl can);" \
          "nothing was installed, because writing beside a running upgrade could leave the install half replaced" >&2 ;;
      *)
        echo "splice: could not take the install lock ${LOCK_FILE} (is perl working, and is ${SHARE_DIR} writable?); nothing was installed" >&2 ;;
    esac
    exit 1
  fi
}

# 2. Atomically replace each live artifact only after every download/validation succeeded.
# A failed install leaves the previous working jar and shim untouched.
prepare_commit() {
  chmod 0755 "$SHIM_TMP"
  chmod 0644 "$JAR_TMP"
  SHIM_DST="${SHARE_DIR}/splice-launch"
  HAD_JAR=0
  HAD_SHIM=0
  # After `splice upgrade` the live jar is a link into its release folder; a put-back restores the link, not a copy of it.
  JAR_LINK=""
  if [ -f "$JAR_DST" ]; then
    cp -p "$JAR_DST" "$JAR_BACKUP"
    HAD_JAR=1
    if [ -L "$JAR_DST" ]; then JAR_LINK="$(readlink "$JAR_DST")"; fi
  fi
  if [ -f "$SHIM_DST" ]; then
    cp -p "$SHIM_DST" "$SHIM_BACKUP"
    HAD_SHIM=1
  fi
}

# restore_previous_artifacts — put the previous jar and shim back, or remove the candidates when there
# were none. Every move and removal is checked (V4-299): under `set -e` the first failed move ended the
# script with no line of its own, and the EXIT trap then deleted the backups. Each step that fails is
# added to RESTORE_BY_HAND, one command per line, and the function returns non-zero.
RESTORE_BY_HAND=""
restore_previous_artifacts() {
  RESTORE_BY_HAND=""
  # The release links and slots first, then the live files they describe.
  undo_publication
  rm -f "$SHARE_DIR/splice.jsa"
  if [ "$HAD_JAR" = 1 ] && [ -n "$JAR_LINK" ]; then
    # The live jar was a link into its release folder (after `splice upgrade`); a copy of it is not the same install.
    if ln -s "$JAR_LINK" "${JAR_DST}.restore.$$" && mv -f "${JAR_DST}.restore.$$" "$JAR_DST"; then :; else
      by_hand "ln -sfn '$JAR_LINK' '$JAR_DST'"
    fi
  elif [ "$HAD_JAR" = 1 ]; then
    mv -f "$JAR_BACKUP" "$JAR_DST" || RESTORE_BY_HAND="${RESTORE_BY_HAND}  mv -f '$JAR_BACKUP' '$JAR_DST'
"
  else
    rm -f "$JAR_DST" || RESTORE_BY_HAND="${RESTORE_BY_HAND}  rm -f '$JAR_DST'
"
  fi
  if [ "$HAD_SHIM" = 1 ]; then
    mv -f "$SHIM_BACKUP" "$SHIM_DST" || RESTORE_BY_HAND="${RESTORE_BY_HAND}  mv -f '$SHIM_BACKUP' '$SHIM_DST'
"
  else
    rm -f "$SHIM_DST" || RESTORE_BY_HAND="${RESTORE_BY_HAND}  rm -f '$SHIM_DST'
"
  fi
  # The hub pair goes back with the jar it was installed beside, from the copies step 2b kept.
  if [ "$HUB_MUTATED" = 1 ]; then
    for asset in splice-mcp-holder splice-mcp-front; do
      if [ -f "$HUB_TMP_DIR/$asset.previous" ]; then
        mv -f "$HUB_TMP_DIR/$asset.previous" "$SHARE_DIR/$asset" ||
          RESTORE_BY_HAND="${RESTORE_BY_HAND}  mv -f '$HUB_TMP_DIR/$asset.previous' '$SHARE_DIR/$asset'
"
      else
        rm -f "$SHARE_DIR/$asset" || RESTORE_BY_HAND="${RESTORE_BY_HAND}  rm -f '$SHARE_DIR/$asset'
"
      fi
    done
  fi
  [ -z "$RESTORE_BY_HAND" ]
}

# roll_back <what failed> — restore the previous installation, say which outcome actually happened,
# and exit 1. A restore that failed keeps the backups and names the commands that finish it by hand.
roll_back() {
  # A signal while the install is being put back must not stop the put-back halfway (the EXIT trap would then drop the backups).
  trap '' INT TERM HUP QUIT
  MUTATING=0
  if restore_previous_artifacts; then
    echo "splice: $1; previous installation restored" >&2
  else
    KEEP_BACKUPS=1
    echo "splice: $1; the previous installation could NOT be restored. Finish it by hand:" >&2
    printf '%s' "$RESTORE_BY_HAND" >&2
  fi
  exit 1
}

# record_archive — one more isolated boot, of the release's own copy, leaves the class archive the launcher hands to java
# so each later start is faster. Java 21 takes an archive only while the jar it was recorded from is still at that path,
# so it is recorded from the release folder, which keeps its name, and never from the staged download. A build from
# before the archive leaves none, and splice starts as it did.
record_archive() {
  echo "splice: preparing faster daemon starts…"
  SPLICE_BOOT_ARCHIVE="$RELEASE_DIR/splice.jsa" run_jar "$RELEASE_DIR/splice.jar" check-boot >/dev/null 2>&1 </dev/null || :
  if [ -s "$RELEASE_DIR/splice.jsa" ]; then
    ln "$RELEASE_DIR/splice.jsa" "$SHARE_DIR/splice.jsa" 2>/dev/null || rm -f "$SHARE_DIR/splice.jsa"
  fi
}

commit_artifacts() {
  ORIG_JAVA_LINK="$(pointer_state "$JAVA_LINK")"
  MUTATING=1
  commit_java
  if ! mv -f "$JAR_TMP" "$JAR_DST" || ! mv -f "$SHIM_TMP" "$SHIM_DST"; then
    roll_back "failed to commit candidate artifacts"
  fi
  # The class archive belongs to one jar: the old one goes with the jar it was recorded from (record_archive).
  rm -f "$SHARE_DIR/splice.jsa"

  # 2b. The hub pair, when there is one, moved in like the jar after the installed pair is copied aside. A pair
  #     that cannot go in leaves none, so the daemon takes its in-process MCP path rather than run an older pair
  #     beside this jar. A running front or holder keeps its own file through the move.
  if [ -n "$HUB_TMP_DIR" ] && [ -f "$HUB_TMP_DIR/splice-mcp-holder" ]; then
    for asset in splice-mcp-holder splice-mcp-front; do
      chmod 0755 "$HUB_TMP_DIR/$asset"
      [ ! -f "$SHARE_DIR/$asset" ] || cp -p "$SHARE_DIR/$asset" "$HUB_TMP_DIR/$asset.previous"
    done
    HUB_MUTATED=1
    HUB_INSTALLED=1
    if ! mv -f "$HUB_TMP_DIR/splice-mcp-holder" "$SHARE_DIR/splice-mcp-holder" ||
      ! mv -f "$HUB_TMP_DIR/splice-mcp-front" "$SHARE_DIR/splice-mcp-front"; then
      rm -f "$SHARE_DIR/splice-mcp-holder" "$SHARE_DIR/splice-mcp-front"
      HUB_INSTALLED=0
      echo "splice: warning: the MCP hub's binaries could not be installed; splice runs MCP servers in-process" >&2
    fi
  elif [ -n "$HUB_TMP_DIR" ]; then
    # This jar ships no pair: the installed pair goes with the jar it ran beside, and comes back with it.
    for asset in splice-mcp-holder splice-mcp-front; do
      [ ! -f "$SHARE_DIR/$asset" ] || cp -p "$SHARE_DIR/$asset" "$HUB_TMP_DIR/$asset.previous"
    done
    HUB_MUTATED=1
    rm -f "$SHARE_DIR/splice-mcp-holder" "$SHARE_DIR/splice-mcp-front" ||
      roll_back "could not retire the installed MCP hub binaries"
  fi
}

# run_jar <jar> <args…> — the jar's verbs that touch an install, in THIS script's home and dirs. The
# jar resolves its dirs from the JVM's user.home, which the JDK reads from the passwd entry rather
# than $HOME, so under a HOME of its own (a container, a CI job, a demo home) `init` and `install
# --all` wrote into the passwd home while step 4 checked $BIN_DIR, and doctor checked that other
# install (V4-231, 2026-09-25). `version` reads only the jar, so it runs bare.
run_jar() {
  SPLICE_BIN_DIR="$BIN_DIR" SPLICE_SHARE_DIR="$SHARE_DIR" "$JAVA_BIN" -Duser.home="$HOME" -jar "$@"
}

install_commands() {
  # Snapshot whether a splice.toml already existed before `init` materializes one for new installs.
  CONFIG_FILE="${SPLICE_CONFIG:-${XDG_CONFIG_HOME:-$HOME/.config}/splice/splice.toml}"
  # Match ConfigPaths.topology for a literal ~/ selector supplied by a launcher.
  case "${SPLICE_CONFIG:-}" in
    "~/"*) CONFIG_FILE="$HOME/${SPLICE_CONFIG#\~/}" ;;
  esac
  HAD_CONFIG=0
  [ -f "$CONFIG_FILE" ] && HAD_CONFIG=1

  # 3. Materialize the topology + atomically link the wrapper commands (+ the `splice` command).
  # A CLI/preflight failure rolls the jar and shim back as one installation generation.
  run_jar "$JAR_DST" init || roll_back "initialization failed"
  local linked=0
  if [ "${SPLICE_NONINTERACTIVE:-}" = 1 ]; then
    SPLICE_JAR="$JAR_DST" run_jar "$JAR_DST" install --all </dev/null || linked=$?
  else
    SPLICE_JAR="$JAR_DST" run_jar "$JAR_DST" install --all || linked=$?
  fi
  case "$linked" in
    0|4) ;;
    *) roll_back "command installation failed" ;;
  esac

  # A working command belonging to someone else is left alone until they choose to replace it.
  if [ ! -e "$BIN_DIR/splice" ]; then
    roll_back "install failed — $BIN_DIR/splice missing or dangling"
  fi
}

# 3b. A running hub front takes the new binary by reload (USR2), never a restart, which would drop every session's
#     MCP connection (the host supervisor's contract, Oct 12). `splice init` already wrote its settings file. It runs
#     after the commit point: a put-back restores the files, and cannot take a reloaded front back to its old binary.
reload_hub_front() {
  if [ "$HUB_INSTALLED" = 1 ] && command -v systemctl >/dev/null 2>&1 &&
    systemctl --user is-active --quiet splice-mcp-front.service 2>/dev/null; then
    systemctl --user reload splice-mcp-front.service ||
      echo "splice: warning: splice-mcp-front.service did not reload; it keeps its old binary until it next starts" >&2
  fi
}

# 4a. Record this build under releases/<version>/ for `splice upgrade`: it is what rollback repoints at, and what the
#     upgrade compares the live launch shim against so a local edit (a host that patches the launcher does so AFTER this
#     script) is kept rather than overwritten. The slots and the two links change together or not at all: where any step
#     fails the previous installation is put back whole (restore_previous_artifacts), the live jar included.
publish_release() {
  JAR_VERSION="${JAR_VERSION_OUTPUT#splice }"
  RELEASE_DIR="${REL}/${JAR_VERSION}"
  ORIG_CURRENT="$(pointer_state "$CURRENT_LINK")"
  ORIG_PREVIOUS="$(pointer_state "$PREVIOUS_LINK")"
  LIVE_HOLDER=""
  LIVE_FRONT=""
  if [ "$HUB_INSTALLED" = 1 ]; then
    LIVE_HOLDER="${SHARE_DIR}/splice-mcp-holder"
    LIVE_FRONT="${SHARE_DIR}/splice-mcp-front"
  fi
  mkdir -p "$REL" || roll_back "could not create $REL"
  # The release that was current becomes `previous`, so the first `splice upgrade --rollback` after an install.sh run
  # has somewhere to go instead of skipping a version (review 2026-09-14).
  PREVIOUS_SLOT=""
  PREVIOUS_REQUIRED=0
  PREVIOUS_NOTE=""
  # The published version can stay the same while its bytes change. Snapshot the live pair,
  # not just its version string. A repeat of identical bytes must not replace previous.
  saved=""
  old_release=""
  if [ "$HAD_JAR" = 1 ]; then old_release="$(jar_release "$JAR_BACKUP")"; fi
  current_slot=""
  if [ -L "$CURRENT_LINK" ]; then current_slot="$(readlink "$CURRENT_LINK")"; fi
  same_version_slot=0
  if [ ! -L "$CURRENT_LINK" ] || [ "$current_slot" = "$JAR_VERSION" ] ||
    [[ "$current_slot" == "${JAR_VERSION}+rollback."* || "$current_slot" == "${JAR_VERSION}.rollback."* ]]; then
    same_version_slot=1
  fi
  if [ "$old_release" = "$JAR_VERSION" ] && [ "$same_version_slot" = 1 ]; then
    same=0
    cmp -s "$JAR_BACKUP" "$JAR_DST" || same=$?
    case "$same" in
      0)
        # A reinstall after rollback must not overwrite the other build's archive.
        if [[ "$current_slot" == "${JAR_VERSION}+rollback."* || "$current_slot" == "${JAR_VERSION}.rollback."* ]] &&
          [[ "$current_slot" != */* ]]; then
          RELEASE_DIR="${REL}/${current_slot}"
        fi ;;
      1)
        [ "$HAD_SHIM" = 1 ] || roll_back "could not preserve the previous jar and launcher"
        echo "splice: replacing a different build of ${JAR_VERSION}. Restore its jar and launcher with splice upgrade --rollback." >&2
        prefix="${JAR_VERSION}+rollback."
        [[ "$JAR_VERSION" != *+* ]] || prefix="${JAR_VERSION}.rollback."
        saved="$(mktemp -d "${REL}/${prefix}XXXXXXXX")" || roll_back "could not stage the rollback copy"
        MADE_SLOTS+=("$saved")
        rm -rf "$saved" || roll_back "could not stage the rollback copy"
        publish_slot "$saved" "$JAR_BACKUP" "$SHIM_BACKUP" "$(saved_hub_source splice-mcp-holder)" \
          "$(saved_hub_source splice-mcp-front)" || roll_back "could not preserve the previous jar and launcher"
        PREVIOUS_SLOT="${saved##*/}"
        PREVIOUS_REQUIRED=1
        ;;
      *) roll_back "could not compare installed and candidate jars" ;;
    esac
  elif [ -L "$CURRENT_LINK" ] && [ "$current_slot" != "$JAR_VERSION" ]; then
    # Only a whole slot is a rollback target; a current link that names none leaves `previous` as it was.
    if plain_slot_name "$current_slot" && [ -f "${REL}/${current_slot}/splice.jar" ] &&
      [ -f "${REL}/${current_slot}/splice-launch" ]; then
      PREVIOUS_SLOT="$current_slot"
    else
      echo "splice: warning: ${CURRENT_LINK} names no complete release ($current_slot); previous is left as it was" >&2
    fi
  elif [ ! -L "$CURRENT_LINK" ] && [ "$HAD_JAR" = 1 ]; then
    # A flat install (before 0.4.0) is being replaced: its jar and shim are still in hand as the
    # backups, so record them under their version and make them `previous` — otherwise the first
    # install.sh run that introduces releases/ leaves nothing to roll back to (review 2026-09-14).
    OLD_VERSION="$old_release"
    if [ "$HAD_SHIM" != 1 ]; then
      # A rollback target is a jar and its launcher (UpgradeLayout.record keeps both).
      echo "splice: warning: the install being replaced has no launcher, so it is no rollback target; previous is left as it was" >&2
    elif [ -n "$OLD_VERSION" ] && [ "$OLD_VERSION" != "$JAR_VERSION" ] &&
      grep -Eq '^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)([-+][0-9A-Za-z.-]+)?$' <<<"$OLD_VERSION"; then
      OLD_DIR="${REL}/${OLD_VERSION}"
      publish_slot "$OLD_DIR" "$JAR_BACKUP" "$SHIM_BACKUP" "" "" ||
        roll_back "could not record the previous release $OLD_VERSION"
      PREVIOUS_SLOT="$OLD_VERSION"
      PREVIOUS_NOTE="splice: previous release $OLD_VERSION kept at $OLD_DIR (splice upgrade --rollback target)"
    fi
  fi
  publish_slot "$RELEASE_DIR" "$JAR_DST" "$SHIM_DST" "$LIVE_HOLDER" "$LIVE_FRONT" ||
    roll_back "could not record the new release under $RELEASE_DIR"
  # `ln -sfn` into a REAL directory named previous would succeed by linking inside it, so set_pointer refuses to replace
  # anything but a link and reads each link back. A `previous` that cannot be set is said, and the install goes on
  # without it, except where it is the only copy of the build being replaced.
  if [ -n "$PREVIOUS_SLOT" ]; then
    if set_pointer previous "$PREVIOUS_SLOT"; then
      [ -z "$PREVIOUS_NOTE" ] || echo "$PREVIOUS_NOTE"
    elif [ "$PREVIOUS_REQUIRED" = 1 ]; then
      roll_back "could not select the previous build for rollback"
    else
      echo "splice: warning: ${PREVIOUS_LINK} is not a link to $PREVIOUS_SLOT (something else is in its way);" \
        "splice upgrade --rollback has no target until it is removed" >&2
    fi
  fi
  rm -f "$RELEASE_DIR/splice.jsa"
  set_pointer current "${RELEASE_DIR##*/}" || roll_back "could not select the new release"
  # Commit point: current now names the new release, so the install is whole. Clear MUTATING before deleting displaced
  # copies or backups so a signal during settlement never rolls back into deleted state.
  MUTATING=0
  echo "splice: release copy kept at $RELEASE_DIR (splice upgrade --rollback target)"
  settle_publication
  reload_hub_front
  record_archive
  # 4b. The managed-install marker (UpgradeLayout's MANAGED_MARKER): this script laid the install down, so the daemon's updater may replace it when
  #     [daemon] auto_update = true. A jar copied into place by hand never carries it.
  printf 'install.sh\n' > "${SHARE_DIR}/managed-install" ||
    echo "splice: warning: could not write ${SHARE_DIR}/managed-install; auto-update leaves this install alone" >&2
  rm -f "$JAR_BACKUP" "$SHIM_BACKUP"
  if [ -n "${JAVA_FETCH_TMP:-}" ]; then
    rm -rf "$JAVA_FETCH_TMP"
    JAVA_FETCH_TMP=""
  fi

  if [ "$HAD_JAR" = 1 ]; then
    echo "splice: a splice that is already running keeps the old build until it restarts; run:  splice restart"
  fi

  echo
  echo "splice: installed ${JAR_VERSION} (jar: $JAR_DST)"
}

managed_mac_launcher() {
  local app="$1" marker="$1/Contents/.splice-managed"
  [ ! -L "$app" ] && [ ! -L "$app/Contents" ] && [ ! -L "$marker" ] && [ -f "$marker" ] &&
    awk 'NF { ok=($0 == "managed by splice"); exit } END { exit !ok }' "$marker"
}

# 5. Verify, don't assume: run the same checkup a user would. Its findings are NEXT STEPS
#    (a missing API key is expected before `splice add openrouter`), never an installer failure —
#    everything above already validated the artifacts that this script is responsible for.
post_install() {
  echo
  echo "splice: verifying the install (splice doctor)…"
  if SPLICE_JAR="$JAR_DST" run_jar "$JAR_DST" doctor; then
    :
  else
    echo
    echo "splice: the ✗/! checks above are next steps with their fixes — the install itself landed."
  fi

  _interactive_tty=0
  if interactive; then _interactive_tty=1; fi
  # On upgrades, refresh managed launchers, plugins, shims, and hub units identically to `splice upgrade`.
  # The candidate already settled the seatd choice before publication.
  if [ "$HAD_JAR" = 1 ]; then
    if ! SPLICE_JAR="$JAR_DST" run_jar "$JAR_DST" upgrade --aftercare --auto --skip-seatd; then
      echo "splice: post-install maintenance did not finish; run 'splice setup --update' to check" >&2
    fi
  fi
  # Release the shared writer lock before interactive post-install prompts.
  release_lock

  # Offer to restart an already-running daemon for existing users on an interactive terminal.
  # Piped/non-interactive upgrades intentionally leave a live daemon running until `splice restart` or the next wrapper handover.
  if [ "$HAD_CONFIG" = 1 ] && [ "$HAD_JAR" = 1 ] && [ "$_interactive_tty" = 1 ]; then
    if read_prompt "splice: restart the running splice daemon onto the new build now? [Y/n] "; then
      case "$PROMPT_REPLY" in
        "" | y | Y | yes | YES)
          SPLICE_JAR="$JAR_DST" run_jar "$JAR_DST" restart ||
            echo "splice: run 'splice restart' when ready to switch the running daemon onto the new build"
          ;;
      esac
    fi
  fi

  # Offer Claude Desktop support when Desktop is detected and not already on Splice (with upfront reassurance).
  # Piped/non-interactive installs pass --show so they never block on stdin.
  desktop_offer=(offer-desktop)
  if ! interactive; then
    desktop_offer+=(--show)
  fi
  if ! SPLICE_JAR="$JAR_DST" run_jar "$JAR_DST" "${desktop_offer[@]}"; then
    echo "splice: Desktop setup did not finish. Check local models with splice status before retrying."
  fi

  # Offer to move every app's MCP servers into Splice, on an install that already has a configuration: a new one is
  # asked by `splice setup`, which it runs next. Says nothing when there is nothing to move.
  if [ "$HAD_CONFIG" = 1 ]; then
    mcp_offer=(mcp move --offer)
    [ "$_interactive_tty" = 1 ] || mcp_offer+=(--show)
    if ! SPLICE_JAR="$JAR_DST" run_jar "$JAR_DST" "${mcp_offer[@]}"; then
      echo "splice: not every app's MCP servers were moved; run 'splice mcp move' to finish"
    fi
  fi

  # A command an earlier release left linked to the shim is doctor's row above, with the rm that clears it:
  # only the topology knows whether a command is still claimed. The hardcoded claudeor notice that stood here
  # told an operator whose topology names `command = "claudeor"` to delete a working command (2026-09-23).

  # The installer itself creates a starter. Ask the same topology reader as setup,
  # including after a previous install was interrupted or an interactive offer completed.
  if ! NEXT_CMD="$(SPLICE_JAR="$JAR_DST" run_jar "$JAR_DST" setup --next)"; then
    NEXT_CMD="splice doctor"
  fi
  case "$NEXT_CMD" in
    "splice setup") NEXT_HINT="# connect a local provider; no local models configured yet" ;;
    "splice remote") NEXT_HINT="# check saved remote commands; these are terminal-only" ;;
    "splice setup --update") NEXT_HINT="# review optional features; splice status shows available models" ;;
    *) NEXT_CMD="splice doctor"; NEXT_HINT="# check the configuration before launching" ;;
  esac

  if [ -L "$BIN_DIR/claude-splice" ] && [ "$(readlink "$BIN_DIR/claude-splice" 2>/dev/null)" = "$SHIM_DST" ] &&
    [ -e "$BIN_DIR/claude-splice" ]; then
    echo
    echo "splice: claude-splice is installed ($BIN_DIR/claude-splice): a shortcut for Claude Code on Splice"
    echo "        with your existing settings, MCPs, skills, and projects while leaving your default claude,"
    echo "        ~/.claude/settings.json, ~/.claude.json, and personal skills untouched."
  fi
  _mac_apps_dir="${SPLICE_MAC_APPLICATIONS_DIR:-/Applications}"
  if [ "$(uname -s)" = Darwin ] && { [ -d "$_mac_apps_dir/Claude.app" ] || [ -d "$HOME/Applications/Claude.app" ]; }; then
    if managed_mac_launcher "$_mac_apps_dir/Claude (Splice).app" ||
      managed_mac_launcher "$HOME/Applications/Claude (Splice).app"; then
      echo "splice: Claude (Splice) is installed in Applications. Its gateway needs local models."
      echo "        Your regular Claude Desktop stays untouched."
    else
      echo "splice: once local models are available, run 'splice desktop on' to install Claude (Splice)"
      echo "        in Applications (your regular Claude Desktop stays untouched)."
    fi
  elif [ "$(uname -s)" = Linux ] && { command -v claude-desktop >/dev/null 2>&1 || [ -x /usr/bin/claude-desktop ] || [ -x /opt/Claude/claude-desktop ]; }; then
    _linux_desktop_entry="${XDG_DATA_HOME:-$HOME/.local/share}/applications/ai.torad.claude-splice.desktop"
    if [ -f "$_linux_desktop_entry" ] && grep -q '^# Managed by splice$' "$_linux_desktop_entry" 2>/dev/null; then
      echo "splice: Claude (Splice) app shortcut installed. Its gateway needs local models."
      echo "        Your regular Claude Desktop stays untouched."
    else
      echo "splice: once local models are available, run 'splice desktop on' to install the Claude (Splice)"
      echo "        app launcher (your regular Claude Desktop stays untouched)."
    fi
  fi

  case ":$PATH:" in
    *":$BIN_DIR:"*)
      echo
      echo "Next:  ${NEXT_CMD}     ${NEXT_HINT}"
      echo "       (splice doctor checks the install and prints the fix for anything wrong)"
      ;;
    *)
      echo
      echo "Add $BIN_DIR to your PATH (export PATH=\"$BIN_DIR:\$PATH\"), then run:  ${NEXT_CMD}"
      echo "(splice doctor checks the install and prints the fix for anything wrong)"
      ;;
  esac
}

main() {
  if [ "${1:-}" = "--check" ]; then
    shift
    check_only "$@"
    return
  fi
  echo "splice: checking this machine's prerequisites…"
  resolve_java
  require_perl
  check_runtimes
  prepare_temps
  ensure_java
  obtain_jar
  fetch_hub_pair
  validate_candidate
  acquire_lock
  # Use the candidate's own pin, under the writer lock, before replacing any running Splice files.
  seatd_step
  prepare_commit
  commit_artifacts
  install_commands
  publish_release
  post_install
}

# Run only when executed (including `curl ... | bash`, where BASH_SOURCE is empty). Sourcing defines the
# stage helpers without installing anything.
if [ -z "${BASH_SOURCE[0]-}" ] || [ "${BASH_SOURCE[0]}" = "$0" ]; then
  main "$@"
fi
