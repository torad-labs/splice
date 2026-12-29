#!/usr/bin/env bash
# Install the passive local collector. --prometheus adds an isolated loopback TSDB.
set -euo pipefail
cd "$(dirname "$0")"
case "${1:-}" in
  ""|--prometheus) ;;
  *) printf 'Usage: %s [--prometheus]\n' "$0" >&2; exit 2;;
esac
umask 077
base="$HOME/.local/share/splice-agy-observer"
state="$HOME/.local/state/splice-agy-observer"
units="$HOME/.config/systemd/user"
mkdir -p "$base" "$state" "$units"
./install-commands.sh
# One file with everything the collector imports, so it needs no checkout once installed.
bun build --target=bun --outfile="$base/agy-cache.js" ../agy-cache.ts
rm -f "$base"/agy-{cache,measures,overview}.ts
services=(splice-agy-observer.service)
if [[ ${1:-} == --prometheus ]]; then
  promtool check config prometheus.yml
  install -m 600 prometheus.yml "$base/"
  services+=(splice-agy-prometheus.service)
fi
install -m 600 "${services[@]}" "$units/"
systemctl --user daemon-reload
systemctl --user enable "${services[@]}"
systemctl --user restart "${services[@]}"
