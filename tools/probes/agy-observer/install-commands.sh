#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
umask 077
base="$HOME/.local/share/splice-agy-observer"
bin="$HOME/.local/bin"
mkdir -p "$base" "$bin"
ln -sfn "$(command -v bun)" "$base/bun"
install -m 600 ../agy-{generation,initiators,usage}.ts ../splice-status.ts "$base/"
for command in agy-usage splice-status; do
  if [[ -e "$bin/$command" || -L "$bin/$command" ]] && ! cmp -s "$command" "$bin/$command"; then
    printf 'Kept existing %s. Run %s/%s instead.\n' "$bin/$command" "$PWD" "$command" >&2
  else
    install -m 700 "$command" "$bin/$command"
  fi
done
