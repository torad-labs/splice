#!/usr/bin/env bash
# Shared by Docker and private Linux supervisor journeys. Source with set -euo pipefail.
# The published source must be older, not today's jar copied into an earlier version slot.
previous_stable() {
  local shim=$1 candidate core
  candidate=$(sed -nE 's/^SPLICE_GATEWAY_VERSION="([^"]+)"$/\1/p' "$shim")
  [[ $candidate =~ ^([0-9]+\.[0-9]+\.[0-9]+)([-+][0-9A-Za-z.+-]+)?$ ]] ||
    { echo "::error::invalid candidate gateway version ($candidate)"; exit 1; }
  core=${BASH_REMATCH[1]}
  curl -fsSL https://splice.torad.ai/download/releases.json |
    jq -er --arg core "$core" '
      def triplet: split(".") | map(tonumber);
      ($core | triplet) as $candidate
      | [ .[]
          | select(.draft == false and .prerelease == false)
          | .tag_name
          | select(type == "string" and
              test("^v(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)\\.(0|[1-9][0-9]*)$"))
          | {tag: ., v: (ltrimstr("v") | triplet)}
          | select(.v < $candidate) ]
      | max_by(.v) | .tag // error("no stable release older than candidate")
    '
}

legacy_tag() { [[ "$1" =~ ^v0\.[0-3]\. ]]; }

manifest_lists() { # manifest basename
  awk -v name="$2" '$2 == name || $2 == "*" name { found=1 } END { exit !found }' "$1"
}

verify_asset() { # dir basename — reject absent, malformed or duplicate entries
  local sum
  sum=$(awk -v name="$2" '
    $2 == name || $2 == "*" name { n++; hash=$1; fields=NF }
    END { if (n != 1 || fields != 2 || length(hash) != 64 || hash ~ /[^a-fA-F0-9]/) exit 1; print hash }
  ' "$1/sha256sums.txt") || { echo "run.sh: expected one SHA-256 for $2 in $1/sha256sums.txt" >&2; return 1; }
  # BSD sha256sum requires a manifest file with -c; compare the one selected digest directly.
  local actual
  actual=$(sha256sum "$1/$2") || return 1
  [[ ${actual%% *} == "$(printf '%s' "$sum" | tr 'A-F' 'a-f')" ]] ||
    { echo "run.sh: SHA-256 mismatch for $2" >&2; return 1; }
}

release_jar_asset() { # dir — these Docker images use Linux amd64
  if manifest_lists "$1/sha256sums.txt" splice-linux-amd64.jar; then
    printf '%s\n' splice-linux-amd64.jar
  else
    printf '%s\n' splice.jar
  fi
}

fetch_release() { # tag dest
  local tag="$1" dest="$2" base="https://splice.torad.ai/download/$1" status asset
  local -a files
  echo "run.sh: downloading release $tag"
  status=$(curl -sSL -w '%{http_code}' -o "$dest/sha256sums.txt" "$base/sha256sums.txt")
  case "$status" in
    200)
      files=("$(release_jar_asset "$dest")" splice-launch install.sh)
      if manifest_lists "$dest/sha256sums.txt" splice-mcp-holder; then
        manifest_lists "$dest/sha256sums.txt" splice-mcp-front ||
          { echo "run.sh: $tag advertises only half of the MCP hub pair" >&2; return 1; }
        files+=(splice-mcp-holder splice-mcp-front)
      elif manifest_lists "$dest/sha256sums.txt" splice-mcp-front; then
        echo "run.sh: $tag advertises only half of the MCP hub pair" >&2; return 1
      fi
      for asset in "${files[@]}"; do
        curl -fsSL "$base/$asset" -o "$dest/$asset"
        verify_asset "$dest" "$asset"
      done
      ;;
    404)
      legacy_tag "$tag" || { echo "run.sh: no CDN manifest for $tag ($base)" >&2; return 1; }
      echo "run.sh: $tag predates CDN hosting; using its GitHub release"
      rm -f "$dest/sha256sums.txt"
      base="https://github.com/torad-labs/splice/releases/download/$tag"
      curl -fsSL "$base/sha256sums.txt" -o "$dest/sha256sums.txt"
      for asset in splice.jar splice-launch install.sh; do
        curl -fsSL "$base/$asset" -o "$dest/$asset"
        verify_asset "$dest" "$asset"
      done
      ;;
    *) echo "run.sh: $base/sha256sums.txt returned HTTP $status" >&2; return 1 ;;
  esac
  chmod 0755 "$dest"; chmod 0644 "$dest"/*
}

# Docker's client images are Linux amd64. Use the release pin, not the
# candidate's (as yet unpublished) release or a second version in the image.
build_client_image() {
  local root=$1 pin url digest
  shift
  pin="$root/tools/release/seatd.json"
  url=$(jq -er '.urlTemplate | strings' "$pin")
  url=${url//\{repository\}/$(jq -er .repository "$pin")}
  url=${url//\{version\}/$(jq -er .version "$pin")}
  url=${url//\{asset\}/$(jq -er '.platforms["linux-x86_64"].asset' "$pin")}
  digest=$(jq -er '.platforms["linux-x86_64"].sha256' "$pin")
  [[ $url = https://* && $digest =~ ^[a-f0-9]{64}$ ]] || return 1
  docker build --build-arg "SEATD_URL=$url" --build-arg "SEATD_SHA256=$digest" "$@" "$root/tools/e2e/docker"
}
