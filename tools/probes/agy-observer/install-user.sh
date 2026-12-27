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
ln -sfn "$(command -v bun)" "$base/bun"
install -m 600 ../agy-{cache,generation,measures,overview}.ts "$base/"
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
