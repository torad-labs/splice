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

# has_tty — true when /dev/tty can be opened for interactive prompts even under piped `curl ... | bash`,
# unless SPLICE_NONINTERACTIVE=1 disables prompts.
has_tty() {
  [ "${SPLICE_NONINTERACTIVE:-0}" != 1 ] && [ -r /dev/tty ] && [ -w /dev/tty ] && (: </dev/tty) 2>/dev/null
}

# read_prompt <prompt> — reads one answer into PROMPT_REPLY from stdin on a TTY or /dev/tty when piped to a terminal.
PROMPT_REPLY=""
read_prompt() {
  local prompt="$1"
  PROMPT_REPLY=""
  if [ "${SPLICE_NONINTERACTIVE:-0}" = 1 ]; then
    return 1
  elif [ -t 0 ] && [ -t 1 ]; then
    printf '%s' "$prompt"
    read -r PROMPT_REPLY || return 1
  elif [ -t 1 ] && has_tty; then
    printf '%s' "$prompt" >/dev/tty
    read -r PROMPT_REPLY </dev/tty || return 1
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
        if bash -c "$fix"; then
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
    "sudo dnf install -y" | "sudo zypper install -y") echo "$PKG java-21-openjdk-headless" ;;
    "sudo pacman -S --noconfirm") echo "$PKG ${flavor}21-openjdk" ;;
    "brew install") echo "brew install --cask temurin@21" ;;
    *) echo "install Java 21+ from https://adoptium.net" ;;
  esac
}

# runtime_fix <package> <fallback-url> — package-manager one-liner, or the project URL.
runtime_fix() {
  if [ -n "$PKG" ]; then echo "$PKG $1"; else echo "install $1 from $2"; fi
}

echo "splice: checking this machine's prerequisites…"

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

# pick_java — the first candidate that runs as Java 21 or newer; nothing when none does.
pick_java() {
  local j
  while IFS= read -r j; do
    if [ -n "$j" ] && [ -x "$j" ] && [ "$(java_major "$j")" -ge 21 ]; then
      printf '%s\n' "$j"
      return 0
    fi
  done < <(java_candidates)
  return 0
}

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
  fi
}
check_runtime curl "this installer's release downloads need it" \
  "$(runtime_fix curl https://curl.se)"
check_runtime claude "splice wraps Claude Code — install it before launching a head" \
  "curl -fsSL https://claude.ai/install.sh | bash"
if [ "$RUNTIME_GAPS" -gt 0 ]; then
  echo "splice: $RUNTIME_GAPS runtime dependency gap(s) noted — the install continues; fix them"
  echo "splice: before launching (splice doctor re-checks everything and prints each fix)."
fi
JAR_DST="${SHARE_DIR}/splice.jar"
SHIM_SRC="${REPO_ROOT:+${REPO_ROOT}/app/src/main/dist/bin/splice-launch}"
# The MCP hub's holder and front (docs/specs/mcp-hub.md) run under systemd --user, so they ship for Linux
# x86_64 only. They are optional: with no pair beside the jar the daemon keeps its in-process MCP path.
HUB_PLATFORM=0
if [ "$(uname -s)" = Linux ] && [ "$(uname -m)" = x86_64 ]; then HUB_PLATFORM=1; fi
HUB_TMP_DIR=""
HUB_INSTALLED=0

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
cleanup() {
  rm -f "$JAR_TMP" "$SHIM_TMP"
  [ "$KEEP_BACKUPS" = 1 ] || rm -f "$JAR_BACKUP" "$SHIM_BACKUP"
  [ -z "$HUB_TMP_DIR" ] || [ "$KEEP_BACKUPS" = 1 ] || rm -rf "$HUB_TMP_DIR"
  [ -z "$SUMS_TMP" ] || rm -f "$SUMS_TMP"
  [ -z "${JAVA_FETCH_TMP:-}" ] || rm -rf "$JAVA_FETCH_TMP"
}
trap cleanup EXIT

# platform_jar — the name a release gives this platform's own jar: splice-linux-amd64.jar, splice-linux-aarch64.jar or
# splice-darwin-aarch64.jar. Prints nothing where no code-mode isolate is published for the platform (an Intel Mac),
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

# gh_attestation_gap — empty when gh can verify a build provenance attestation (installed and
# signed in), else why not: "is not installed", "is not signed in", or "did not answer gh auth
# status within 20 s" when the check timed out (timeout exits 124), which says nothing about
# sign-in. Asked once per run.
GH_GAP_KNOWN=0
GH_GAP=""
gh_attestation_gap() {
  if [ "$GH_GAP_KNOWN" = 0 ]; then
    GH_GAP_KNOWN=1
    if ! command -v gh >/dev/null 2>&1; then
      GH_GAP="is not installed"
    elif command -v timeout >/dev/null 2>&1; then
      local rc=0
      timeout 20 gh auth status >/dev/null 2>&1 || rc=$?
      case $rc in
        0) ;;
        124) GH_GAP="did not answer gh auth status within 20 s" ;;
        *) GH_GAP="is not signed in" ;;
      esac
    else
      gh auth status >/dev/null 2>&1 || GH_GAP="is not signed in"
    fi
  fi
  printf '%s' "$GH_GAP"
}

# verify_attestation <file> <asset-name> <release-base> — binds a remote release artifact to this
# repository's GitHub Actions build provenance whenever gh can check it, and refuses when the check
# fails. Without a signed-in gh the install continues on the sha256 match alone (V4-217: a first
# install needs no GitHub account) and the end of the run prints the command that verifies it later.
# The attestation cannot guard `curl … | bash` on its own anyway: install.sh comes from the same
# release, so whoever could swap the jar could swap the check. Local file:// mirrors are acceptance
# fixtures assembled from the current checkout and cannot have a GitHub attestation.
PROVENANCE_DEFERRED=""
ATTESTATION_FALLBACK_ACCEPTED=0
is_missing_attestation() {
  printf '%s' "$1" | grep -Eiq 'no attestations? found|no matching attestations?|404 not found'
}
verify_attestation() {
  local file="$1" name="$2" release_base="$3" gap att_out rc
  case "$release_base" in
    file://*)
      echo "splice: local release base — skipping Sigstore attestation for ${name} (dev/acceptance artifact)" >&2
      return 0
      ;;
  esac
  gap="$(gh_attestation_gap)"
  if [ -n "$gap" ]; then
    echo "splice: ${name}: build provenance not checked here, gh ${gap}"
    PROVENANCE_DEFERRED="$gap"
    return 0
  fi
  echo "splice: verifying build provenance attestation for ${name}"
  rc=0
  att_out="$(gh attestation verify "$file" --repo torad-labs/splice 2>&1)" || rc=$?
  if [ "$rc" = 0 ]; then
    echo "${name} attestation: OK"
    return 0
  fi
  # Cloudflare-only (--dist) releases have verified SHA-256 sums without a GitHub attestation record.
  # A forged signature, digest mismatch, empty error (acceptance stub), or SPLICE_REQUIRE_ATTESTATION=1 still hard-fails.
  if [ "${SPLICE_REQUIRE_ATTESTATION:-0}" != 1 ] && is_missing_attestation "$att_out"; then
    echo "splice: warning: no GitHub build attestation found for ${name} (Cloudflare-only release); SHA-256 matched sha256sums.txt" >&2
    if [ "$ATTESTATION_FALLBACK_ACCEPTED" != 1 ]; then
      if read_prompt "splice: continue installing using verified SHA-256? [Y/n] "; then
        case "$PROMPT_REPLY" in
          n | N | no | NO)
            echo "splice: aborted — attestation required by user" >&2
            exit 1
            ;;
        esac
      fi
      ATTESTATION_FALLBACK_ACCEPTED=1
    fi
    PROVENANCE_DEFERRED="no attestation published for this Cloudflare-only release"
    return 0
  fi
  [ -z "$att_out" ] || printf '%s\n' "$att_out" >&2
  echo "splice: attestation verification FAILED for ${name} — aborting" >&2
  exit 1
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

# fetch_java — download, check and unpack this platform's runtime, and set JAVA_BIN to its java. A runtime this release already
# unpacked is taken as it is. Exits with the fix when this platform has none, or when the archive holds no java.
JAVA_FETCH_TMP=""
fetch_java() {
  local spec archive home java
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
  mkdir -p "$JAVA_RUNTIMES"
  JAVA_FETCH_TMP="$(mktemp -d "${JAVA_RUNTIMES}/.fetch.XXXXXX")"
  download "${TEMURIN_BASE}/${archive}" "$JAVA_FETCH_TMP/$archive"
  printf '%s  %s\n' "${spec##* }" "$archive" >"$JAVA_FETCH_TMP/sha256sums.txt"
  verify_sum "$JAVA_FETCH_TMP/$archive" "$JAVA_FETCH_TMP/sha256sums.txt" "$archive"
  mkdir "$JAVA_FETCH_TMP/unpacked"
  tar -xzf "$JAVA_FETCH_TMP/$archive" -C "$JAVA_FETCH_TMP/unpacked"
  if [ ! -d "$JAVA_FETCH_TMP/unpacked/${TEMURIN_RELEASE}-jre" ]; then
    echo "splice: the Java archive holds no ${TEMURIN_RELEASE}-jre folder; install Java 21+ yourself: $(java_fix)" >&2
    exit 1
  fi
  rm -rf "$home"
  mv "$JAVA_FETCH_TMP/unpacked/${TEMURIN_RELEASE}-jre" "$home"
  rm -rf "$JAVA_FETCH_TMP"
  JAVA_FETCH_TMP=""
  if [ ! -x "$java" ] || [ "$(java_major "$java")" -lt 21 ]; then
    echo "splice: the downloaded Java at $java does not run; install Java 21+ yourself: $(java_fix)" >&2
    exit 1
  fi
  JAVA_BIN="$java"
}

if [ -z "$JAVA_BIN" ]; then
  fetch_java
  echo "splice: ✓ java $(java_major "$JAVA_BIN") ($JAVA_BIN)"
fi
if [ -z "${SPLICE_JAVA:-}" ] && [ "$JAVA_BIN" = "$(command -v java 2>/dev/null)" ]; then
  # The java on PATH runs splice; a link left by an earlier install, which no longer runs, would stand in front of it.
  if [ -L "$JAVA_LINK" ]; then rm -f "$JAVA_LINK"; fi
elif [ "$JAVA_BIN" != "$JAVA_LINK" ]; then
  ln -sfn "$JAVA_BIN" "$JAVA_LINK"
  echo "splice: splice runs on $JAVA_BIN (linked at $JAVA_LINK)"
fi

# 1. Obtain the jar. Prefer an explicit SPLICE_JAR, else build from the checkout, else (release
#    mode) download from splice.torad.ai/download — the repo intentionally ships no binaries. Releases
#    have been served there since Oct 31, 2026: /download/latest/ follows the newest stable release,
#    and /download/v<version>/ holds each release as published.
RELEASE_SITE="https://splice.torad.ai/download"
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
  # ONE JAR PER PLATFORM (Nov 12, 2026). splice.jar holds the code-mode isolate of all four platforms, about 476 MB;
  # a release also lists each platform's own jar, about 210 MB. This platform's is taken when the release lists it. A
  # release before that, and a platform with no jar of its own, take splice.jar as every install did.
  JAR_ASSET="splice.jar"
  PLATFORM_JAR="$(platform_jar)"
  if [ -n "$PLATFORM_JAR" ] && grep -Eq "[[:space:]]${PLATFORM_JAR//./\\.}\$" "$SUMS_TMP"; then
    JAR_ASSET="$PLATFORM_JAR"
  fi
  JAR_URL="${RELEASE_BASE}/${JAR_ASSET}"
  echo "splice: downloading $JAR_URL"
  download "$JAR_URL" "$JAR_TMP"
  echo "splice: verifying sha256 against $SUMS_URL"
  verify_sum "$JAR_TMP" "$SUMS_TMP" "$JAR_ASSET"

  # A checksum binds the asset to sha256sums.txt; the attestation independently binds the
  # candidate bytes to this repository's release workflow.
  verify_attestation "$JAR_TMP" "$JAR_ASSET" "$RELEASE_BASE"

  # The launch shim is a release asset too — without it every wrapper symlink dangles.
  SHIM_URL="${RELEASE_BASE}/splice-launch"
  echo "splice: downloading $SHIM_URL"
  download "$SHIM_URL" "$SHIM_TMP"
  verify_sum "$SHIM_TMP" "$SUMS_TMP" splice-launch
  verify_attestation "$SHIM_TMP" splice-launch "$RELEASE_BASE"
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
  verify_attestation "$SHIM_TMP" splice-launch "$RELEASE_BASE"
  SHIM_SRC="$SHIM_TMP"
fi

# 1b. The MCP hub's pair, from wherever the jar came from: the jar's siblings, the checkout's build, or the
#     release, verified like the jar. Half a pair is no pair: the front and holder ship and run together.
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
      verify_attestation "$HUB_TMP_DIR/$asset" "$asset" "$RELEASE_BASE"
    fi
  done
  if [ ! -f "$HUB_TMP_DIR/splice-mcp-holder" ] || [ ! -f "$HUB_TMP_DIR/splice-mcp-front" ]; then
    rm -f "$HUB_TMP_DIR/splice-mcp-holder" "$HUB_TMP_DIR/splice-mcp-front"
  fi
fi

JAR_VERSION_OUTPUT="$("$JAVA_BIN" -jar "$JAR_TMP" version)"
case "$JAR_VERSION_OUTPUT" in
  "splice "*) ;;
  *) echo "splice: candidate jar failed validation: ${JAR_VERSION_OUTPUT:-<empty>}" >&2; exit 1 ;;
esac

# The launcher and the jar are version-locked (the launcher refuses a daemon whose release is not its
# own, and one that serves an older shim generation), so a pair that does not match on both is refused
# here, before anything goes live, rather than found at the first launch.
WANT_SHIM="$(jar_shim "$JAR_TMP")"
HAVE_SHIM="$(shim_marker "$SHIM_SRC")"
WANT_RELEASE="$(jar_release "$JAR_TMP")"
HAVE_RELEASE="$(release_marker "$SHIM_SRC")"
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
  echo "splice:   fix: add  export SPLICE_JAVA=\"$JAVA_BIN\"  to your shell rc and re-run with it set," \
    "or install a release whose launcher is shim-${LINKED_JAVA_SHIM} or newer" >&2
  exit 1
fi

# 2. Atomically replace each live artifact only after every download/validation succeeded.
# A failed install leaves the previous working jar and shim untouched.
if [ "$SHIM_SRC" != "$SHIM_TMP" ]; then
  install -m 0755 "$SHIM_SRC" "$SHIM_TMP"
else
  chmod 0755 "$SHIM_TMP"
fi
chmod 0644 "$JAR_TMP"
SHIM_DST="${SHARE_DIR}/splice-launch"
HAD_JAR=0
HAD_SHIM=0
if [ -f "$JAR_DST" ]; then
  cp -p "$JAR_DST" "$JAR_BACKUP"
  HAD_JAR=1
fi
if [ -f "$SHIM_DST" ]; then
  cp -p "$SHIM_DST" "$SHIM_BACKUP"
  HAD_SHIM=1
fi

# restore_previous_artifacts — put the previous jar and shim back, or remove the candidates when there
# were none. Every move and removal is checked (V4-299): under `set -e` the first failed move ended the
# script with no line of its own, and the EXIT trap then deleted the backups. Each step that fails is
# added to RESTORE_BY_HAND, one command per line, and the function returns non-zero.
RESTORE_BY_HAND=""
restore_previous_artifacts() {
  RESTORE_BY_HAND=""
  if [ "$HAD_JAR" = 1 ]; then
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
  if [ "$HUB_INSTALLED" = 1 ]; then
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
  if restore_previous_artifacts; then
    echo "splice: $1; previous installation restored" >&2
  else
    KEEP_BACKUPS=1
    echo "splice: $1; the previous installation could NOT be restored. Finish it by hand:" >&2
    printf '%s' "$RESTORE_BY_HAND" >&2
  fi
  exit 1
}

if ! mv -f "$JAR_TMP" "$JAR_DST" || ! mv -f "$SHIM_TMP" "$SHIM_DST"; then
  roll_back "failed to commit candidate artifacts"
fi

# 2b. The hub pair, when there is one, moved in like the jar after the installed pair is copied aside. A pair
#     that cannot go in leaves none, so the daemon takes its in-process MCP path rather than run an older pair
#     beside this jar. A running front or holder keeps its own file through the move.
if [ -n "$HUB_TMP_DIR" ] && [ -f "$HUB_TMP_DIR/splice-mcp-holder" ]; then
  for asset in splice-mcp-holder splice-mcp-front; do
    chmod 0755 "$HUB_TMP_DIR/$asset"
    [ ! -f "$SHARE_DIR/$asset" ] || cp -p "$SHARE_DIR/$asset" "$HUB_TMP_DIR/$asset.previous"
  done
  HUB_INSTALLED=1
  if ! mv -f "$HUB_TMP_DIR/splice-mcp-holder" "$SHARE_DIR/splice-mcp-holder" ||
    ! mv -f "$HUB_TMP_DIR/splice-mcp-front" "$SHARE_DIR/splice-mcp-front"; then
    rm -f "$SHARE_DIR/splice-mcp-holder" "$SHARE_DIR/splice-mcp-front"
    HUB_INSTALLED=0
    echo "splice: warning: the MCP hub's binaries could not be installed; splice runs MCP servers in-process" >&2
  fi
fi

# run_jar <jar> <args…> — the jar's verbs that touch an install, in THIS script's home and dirs. The
# jar resolves its dirs from the JVM's user.home, which the JDK reads from the passwd entry rather
# than $HOME, so under a HOME of its own (a container, a CI job, a demo home) `init` and `install
# --all` wrote into the passwd home while step 4 checked $BIN_DIR, and doctor checked that other
# install (V4-231, 2026-09-25). `version` reads only the jar, so it runs bare.
run_jar() {
  SPLICE_BIN_DIR="$BIN_DIR" SPLICE_SHARE_DIR="$SHARE_DIR" "$JAVA_BIN" -Duser.home="$HOME" -jar "$@"
}

# Snapshot whether a splice.toml already existed before `init` materializes one for new installs.
CONFIG_FILE="${SPLICE_CONFIG:-${XDG_CONFIG_HOME:-$HOME/.config}/splice/splice.toml}"
HAD_CONFIG=0
[ -f "$CONFIG_FILE" ] && HAD_CONFIG=1

# 3. Materialize the topology + atomically link the wrapper commands (+ the `splice` command).
# A CLI/preflight failure rolls the jar and shim back as one installation generation.
if ! run_jar "$JAR_DST" init ||
  ! SPLICE_JAR="$JAR_DST" run_jar "$JAR_DST" install --all; then
  roll_back "command installation failed"
fi

# 3b. A running hub front takes the new binary by reload (USR2), never a restart, which would drop every session's
#     MCP connection (the host supervisor's contract, Oct 12). `splice init` above already wrote its settings file.
if [ "$HUB_INSTALLED" = 1 ] && command -v systemctl >/dev/null 2>&1 &&
  systemctl --user is-active --quiet splice-mcp-front.service 2>/dev/null; then
  systemctl --user reload splice-mcp-front.service ||
    echo "splice: warning: splice-mcp-front.service did not reload; it keeps its old binary until it next starts" >&2
fi

# 4. Fail loudly rather than report success when nothing actually landed. `install --all`
#    always links the `splice` admin command itself, so its absence means the install failed
#    (counting arbitrary symlinks would false-pass on unrelated tools already in BIN_DIR).
if [ ! -L "$BIN_DIR/splice" ] || [ ! -e "$BIN_DIR/splice" ]; then
  roll_back "install failed — $BIN_DIR/splice missing or dangling"
fi
# 4a. The managed-install marker (UpgradeLayout's MANAGED_MARKER): this script laid the install down, so the daemon's
#     updater may replace it when [daemon] auto_update = true. A jar copied into place by hand never carries it.
printf 'install.sh\n' > "${SHARE_DIR}/managed-install" ||
  echo "splice: warning: could not write ${SHARE_DIR}/managed-install; auto-update leaves this install alone" >&2
# 4b. Keep a PRISTINE copy of this release under releases/<version>/ for `splice upgrade`: it is
#     what rollback repoints at, and what the upgrade compares the live launch shim against so a
#     local edit (a host that patches the launcher does so AFTER this script) is kept rather than
#     overwritten. Best effort: an install never fails for want of its own archive copy.
JAR_VERSION="${JAR_VERSION_OUTPUT#splice }"
RELEASE_DIR="${SHARE_DIR}/releases/${JAR_VERSION}"
CURRENT_LINK="${SHARE_DIR}/releases/current"
# The release that was current becomes `previous`, so the first `splice upgrade --rollback` after
# an install.sh run has somewhere to go instead of skipping a version (review 2026-09-14).
# `ln -sfn` into a REAL directory named previous succeeds by linking inside it, so the link is
# read back: a pointer that did not land is said, and the archive stays best effort (review 2026-09-14).
link_previous() {
  ln -sfn "$1" "${SHARE_DIR}/releases/previous" || true
  if [ "$(readlink "${SHARE_DIR}/releases/previous" 2>/dev/null)" != "$1" ]; then
    echo "splice: warning: ${SHARE_DIR}/releases/previous is not a link to $1 (something else is in its way);" \
      "splice upgrade --rollback has no target until it is removed" >&2
    return 1
  fi
}
if [ -L "$CURRENT_LINK" ] && [ "$(readlink "$CURRENT_LINK")" != "$JAR_VERSION" ]; then
  link_previous "$(readlink "$CURRENT_LINK")" || true
elif [ ! -L "$CURRENT_LINK" ] && [ "$HAD_JAR" = 1 ]; then
  # A flat install (before 0.4.0) is being replaced: its jar and shim are still in hand as the
  # backups, so record them under their version and make them `previous` — otherwise the first
  # install.sh run that introduces releases/ leaves nothing to roll back to (review 2026-09-14).
  OLD_VERSION="$("$JAVA_BIN" -jar "$JAR_BACKUP" version 2>/dev/null | sed -n 's/^splice //p' | head -1)"
  if [ -n "$OLD_VERSION" ] && [ "$OLD_VERSION" != "$JAR_VERSION" ] &&
    grep -Eq '^(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)\.(0|[1-9][0-9]*)([-+][0-9A-Za-z.-]+)?$' <<<"$OLD_VERSION"; then
    OLD_DIR="${SHARE_DIR}/releases/${OLD_VERSION}"
    if mkdir -p "$OLD_DIR" && cp -p "$JAR_BACKUP" "$OLD_DIR/splice.jar" &&
      { [ "$HAD_SHIM" != 1 ] || cp -p "$SHIM_BACKUP" "$OLD_DIR/splice-launch"; } &&
      link_previous "$OLD_VERSION"; then
      echo "splice: previous release $OLD_VERSION kept at $OLD_DIR (splice upgrade --rollback target)"
    fi
  fi
fi
# The jar lands by a sibling copy and a rename, never a copy over splice.jar: after `splice upgrade` the live jar is a
# link to it, so a running daemon may hold it open, and the JVM reads its classes from the file it opened.
if mkdir -p "$RELEASE_DIR" &&
  cp -p "$JAR_DST" "$RELEASE_DIR/.splice.jar.$$" && mv -f "$RELEASE_DIR/.splice.jar.$$" "$RELEASE_DIR/splice.jar" &&
  cp -p "$SHIM_DST" "$RELEASE_DIR/splice-launch" &&
  { [ "$HUB_INSTALLED" != 1 ] || { cp -p "$SHARE_DIR/splice-mcp-holder" "$SHARE_DIR/splice-mcp-front" "$RELEASE_DIR/"; }; } &&
  ln -sfn "$JAR_VERSION" "$CURRENT_LINK"; then
  echo "splice: release copy kept at $RELEASE_DIR (splice upgrade --rollback target)"
else
  echo "splice: WARNING — could not keep a release copy under $RELEASE_DIR; splice upgrade will record the live copy" >&2
fi
rm -f "$JAR_BACKUP" "$SHIM_BACKUP"

if [ "$HAD_JAR" = 1 ]; then
  echo "splice: a splice that is already running keeps the old build until it restarts; run:  splice restart"
fi

echo
echo "splice: installed  (jar: $JAR_DST)"
if [ -n "$PROVENANCE_DEFERRED" ]; then
  echo "splice: sha256 matched the release's sha256sums.txt; build provenance was not checked (gh ${PROVENANCE_DEFERRED})."
  echo "splice: to verify it later, with gh installed and signed in:"
  echo "  gh attestation verify $JAR_DST --repo torad-labs/splice"
  echo "  gh attestation verify $SHIM_DST --repo torad-labs/splice"
  if [ "$HUB_INSTALLED" = 1 ]; then
    echo "  gh attestation verify $SHARE_DIR/splice-mcp-holder --repo torad-labs/splice"
    echo "  gh attestation verify $SHARE_DIR/splice-mcp-front --repo torad-labs/splice"
  fi
fi

# 5. Verify, don't assume: run the same checkup a user would. Its findings are NEXT STEPS
#    (a missing API key is expected before `splice add openrouter`), never an installer failure —
#    everything above already validated the artifacts that this script is responsible for.
echo
echo "splice: verifying the install (splice doctor)…"
if SPLICE_JAR="$JAR_DST" run_jar "$JAR_DST" doctor; then
  :
else
  echo
  echo "splice: the ✗/! checks above are next steps with their fixes — the install itself landed."
fi

# The installed jar owns the explanation, the prompt and the consent record.
# When piped (`curl ... | bash`) with a live /dev/tty, attach stdin to /dev/tty so interactive consent works;
# fall back to --show under SPLICE_NONINTERACTIVE=1 or when no controlling terminal is available.
seatd_offer=(offer-seatd-pipe)
seatd_rc=0
if [ "${SPLICE_NONINTERACTIVE:-0}" != 1 ] && [ -t 0 ] && [ -t 1 ]; then
  SPLICE_JAR="$JAR_DST" run_jar "$JAR_DST" "${seatd_offer[@]}" || seatd_rc=$?
elif [ "${SPLICE_NONINTERACTIVE:-0}" != 1 ] && [ -t 1 ] && has_tty; then
  SPLICE_JAR="$JAR_DST" run_jar "$JAR_DST" "${seatd_offer[@]}" </dev/tty || seatd_rc=$?
else
  seatd_offer+=(--show)
  SPLICE_JAR="$JAR_DST" run_jar "$JAR_DST" "${seatd_offer[@]}" || seatd_rc=$?
fi
if [ "$seatd_rc" != 0 ]; then
  echo "splice: to add seatd later, run: splice setup --update"
fi

# Offer to restart an already-running daemon for existing users on an interactive terminal.
if [ "$HAD_CONFIG" = 1 ] && [ "$HAD_JAR" = 1 ]; then
  if read_prompt "splice: restart the running splice daemon onto the new build now? [Y/n] "; then
    case "$PROMPT_REPLY" in
      "" | y | Y | yes | YES)
        SPLICE_JAR="$JAR_DST" run_jar "$JAR_DST" restart ||
          echo "splice: run 'splice restart' when ready to switch the running daemon onto the new build"
        ;;
    esac
  fi
fi

# A command left linked to the shim after its head was renamed or removed (`install --all` links
# the topology's commands and never prunes one) is doctor's row above, with the rm that clears it:
# only the topology knows whether a head still claims a name. The hardcoded claudeor notice that
# stood here told an operator whose topology names `command = "claudeor"` to delete a working
# head (2026-09-23).

if [ "$HAD_CONFIG" = 1 ]; then
  NEXT_CMD="splice setup --update"
  NEXT_HINT="# pick up new features and check existing settings"
else
  NEXT_CMD="splice setup"
  NEXT_HINT="# connect the plan you pay for"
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
