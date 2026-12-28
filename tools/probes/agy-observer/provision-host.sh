#!/usr/bin/env bash
# Run as the host administrator on the machine using the system Prometheus and a provisioned Grafana folder.
set -euo pipefail
cd "$(dirname "$0")"
config=/etc/prometheus/prometheus.yml
dest=/var/lib/grafana/dashboards
[[ -f "$config" && -d "$dest" && ! -L "$config" ]]
if ! grep -Eq '^[ ]*- job_name: splice-agy$' "$config"; then
  # The small machine config ends with scrape_configs. Do not append to a different YAML section.
  [[ $(grep '^[a-z_]*:' "$config" | tail -1) == 'scrape_configs:' ]]
  backup=$(mktemp /etc/prometheus/.agy-backup.XXXXXX)
  staged=$(mktemp /etc/prometheus/.agy-staged.XXXXXX)
  trap 'rm -f "$staged"' EXIT
  cp -p "$config" "$backup"
  cp -p "$config" "$staged"
  printf '\n' >> "$staged"
  sed -n '/^  - job_name: splice-agy$/,$p' prometheus.yml >> "$staged"
  promtool check config "$staged"
  cmp -s "$backup" "$config"
  mv "$staged" "$config"
  if ! systemctl reload prometheus; then
    mv "$backup" "$config"
    systemctl reload prometheus
    exit 1
  fi
  printf 'Saved previous Prometheus configuration at %s\n' "$backup"
fi
install -m 644 agy-cache.json "$dest/.agy-cache.next"
mv "$dest/.agy-cache.next" "$dest/agy-cache.json"
