#!/usr/bin/env bash
# tools/e2e/docker/no-java.sh — prove install.sh on a clean Linux machine with NO Java anywhere
# (not on PATH and not under /usr/lib/jvm):
#   1. SPLICE_NO_JAVA_DOWNLOAD=1 exits non-zero with a clear Java 21+ error and package-manager fix.
#   2. Default release-style install auto-fetches Eclipse Temurin 21 JRE (verifying its pinned
#      SHA-256), links ~/.local/share/splice/java, completes install, and runs `splice version`
#      under `env -i PATH=/usr/bin:/bin`.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../../.." && pwd)"
source "$ROOT/tools/e2e/docker/release-assets.sh"
IMAGE="splice-e2e-nojava:local"
JAR=""
SHIM=""
BUILD=1

while [ $# -gt 0 ]; do
  case "$1" in
    --jar) JAR="$2"; shift 2 ;;
    --shim) SHIM="$2"; shift 2 ;;
    --no-build) BUILD=0; shift ;;
    -h | --help)
      sed -n '2,/^set -euo pipefail/{ /^set -euo pipefail/!p; }' "$0"
      exit 0
      ;;
    *) echo "no-java.sh: unknown arg $1" >&2; exit 2 ;;
  esac
done

[ -n "$JAR" ] && [ -n "$SHIM" ] || { echo "no-java.sh: --jar and --shim are required" >&2; exit 2; }
[ -f "$JAR" ] || { echo "no-java.sh: jar not found: $JAR" >&2; exit 2; }
[ -f "$SHIM" ] || { echo "no-java.sh: shim not found: $SHIM" >&2; exit 2; }
command -v docker >/dev/null || { echo "no-java.sh: docker is required" >&2; exit 2; }

HOST_UID="$(id -u)"
[ "$HOST_UID" != 0 ] || { echo "no-java.sh: run as a non-root user" >&2; exit 2; }

ART="$(mktemp -d "${TMPDIR:-/tmp}/splice-nojava-artifacts.XXXXXX")"
cleanup() { rm -rf "$ART"; }
trap cleanup EXIT

cp "$JAR" "$ART/splice.jar"
cp "$SHIM" "$ART/splice-launch"
cp "$ROOT/install.sh" "$ART/install.sh"
chmod 0755 "$ART"
chmod 0644 "$ART"/*

if [ "$BUILD" = 1 ] || ! docker image inspect "$IMAGE" >/dev/null 2>&1; then
  echo "no-java.sh: building $IMAGE"
  build_client_image "$ROOT" -q --target nojava --build-arg "UID=$HOST_UID" -t "$IMAGE" >/dev/null
fi

echo "no-java.sh: verifying no-Java error path and Temurin auto-fetch inside $IMAGE"
docker run --rm -v "$ART:/artifacts:ro" "$IMAGE" /bin/bash -euo pipefail -c '
  if command -v java >/dev/null 2>&1; then
    echo "no-java.sh: unexpected java on PATH: $(command -v java)" >&2
    exit 1
  fi
  if compgen -G "/usr/lib/jvm/*/bin/java" >/dev/null; then
    echo "no-java.sh: unexpected java under /usr/lib/jvm" >&2
    exit 1
  fi

  # 1. Opt-out path: clear actionable error naming Java 21+ and apt fix.
  set +e
  refused="$(env -i HOME="$HOME" PATH=/usr/bin:/bin \
    SPLICE_NO_JAVA_DOWNLOAD=1 \
    SPLICE_JAR=/artifacts/splice.jar \
    SPLICE_SHIM=/artifacts/splice-launch \
    /bin/bash /artifacts/install.sh </dev/null 2>&1)"
  rc=$?
  set -e
  if [ "$rc" -eq 0 ]; then
    echo "no-java.sh: expected SPLICE_NO_JAVA_DOWNLOAD=1 to fail without Java" >&2
    printf "%s\n" "$refused" >&2
    exit 1
  fi
  grep -q "no Java 21+ found" <<<"$refused" || {
    echo "no-java.sh: missing no-Java message" >&2
    printf "%s\n" "$refused" >&2
    exit 1
  }
  grep -q "openjdk-21-jre-headless" <<<"$refused" || {
    echo "no-java.sh: missing Linux package fix" >&2
    printf "%s\n" "$refused" >&2
    exit 1
  }
  echo "no-java.sh: SPLICE_NO_JAVA_DOWNLOAD=1 refused cleanly with actionable fix"

  # 2. Default path: downloads pinned Eclipse Temurin 21 JRE, links ~/.local/share/splice/java, runs splice.
  env -i HOME="$HOME" PATH=/usr/bin:/bin \
    SPLICE_JAR=/artifacts/splice.jar \
    SPLICE_SHIM=/artifacts/splice-launch \
    /bin/bash /artifacts/install.sh </dev/null

  link="$HOME/.local/share/splice/java"
  [ -L "$link" ] || { echo "no-java.sh: missing java symlink at $link" >&2; exit 1; }
  target="$(readlink "$link")"
  case "$target" in
    "$HOME/.local/share/splice/runtime/"*"/bin/java") ;;
    *) echo "no-java.sh: unexpected java symlink target: $target" >&2; exit 1 ;;
  esac
  ls -la "$link"
  env -i HOME="$HOME" PATH=/usr/bin:/bin "$HOME/.local/bin/splice" version
'
