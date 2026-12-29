#!/usr/bin/env bash
# tools/e2e/docker/drift-matrix.sh — real pinned @anthropic-ai/claude-code convention-drift & Mod UI
# rehearsal inside the offline Docker container (`run.sh --scenario drift-matrix`).
#
# Exercises real Claude Code (never a stub) across the stateful user drift cases:
#   1. Dual-root legacy `~/.claude-codex/state` (holding mgmt-key) beside an empty `~/.splice/state`
#      ("A DIRECTORY IS NOT STATE") -> adopted in place, real `claude-splice -p` door turn succeeds.
#   2. Shipped TypeScript `mods/example` (`reviews`) Mod running on Bun + real `SPLICE_LABEL_REVIEW`
#      `claude-splice -p` turn -> real Claude Code executes the `SessionStart` hook -> MCP Apps
#      `POST /api/mods/reviews/render` (#1021) renders `1 open review`.
#   3. Desktop Code-tab isolated `CLAUDE_CONFIG_DIR` door launch (#1001) with real Claude Code.
#   4. Custom `XDG_CONFIG_HOME` + `[daemon] state_dir = "~/tilde-state"` tilde expansion end-to-end.
set -uo pipefail

RECEIPT_KIND="splice-drift-matrix-e2e"
RECEIPT_LABEL="DRIFT-MATRIX E2E"
source "$(dirname "${BASH_SOURCE[0]}")/lib.sh"
trap finish EXIT

echo "drift-matrix e2e: user=$(id -un) home=$HOME artifacts=$ARTIFACTS"

step "Claude Code version matches the splice tested pin" client_version_receipt

# ── 1. Loopback mock upstreams ────────────────────────────────────────────────────────────────────
step "mock upstreams up" start_mocks
read_mock_ports
export_mock_env

# ── 2. Seed dual-root state (`~/.claude-codex/state/mgmt-key` + empty `~/.splice/state`) ─────────
seed_dual_root() {
  mkdir -p "$HOME/.claude-codex/state" "$HOME/.splice/state" "$HOME/work"
  chmod 0700 "$HOME/.claude-codex" "$HOME/.claude-codex/state"
  printf '%s\n' "docker-dual-root-adopted-mgmt-key-0123456789" > "$HOME/.claude-codex/state/mgmt-key"
  chmod 0600 "$HOME/.claude-codex/state/mgmt-key"
  write_topology
}
step "seed dual-root ~/.claude-codex/state with mgmt-key beside empty ~/.splice/state" seed_dual_root

# ── 3. Install release artifacts & boot daemon adopting legacy state root ─────────────────────────
step "install.sh from artifacts" install_step
step "daemon cold start on adopted ~/.claude-codex/state" cold_start

verify_dual_root_adopted() {
  [ ! -e "$HOME/.splice/state/mgmt-key" ] || { echo "empty ~/.splice/state minted a competing mgmt-key!"; return 1; }
  [ "$(cat "$HOME/.claude-codex/state/mgmt-key")" = "docker-dual-root-adopted-mgmt-key-0123456789" ] || {
    echo "adopted mgmt-key changed"; return 1;
  }
  local doc
  doc="$(splice doctor 2>&1 | strip_ansi)"
  printf '%s\n' "$doc"
  grep -Fq ".claude-codex" <<<"$doc" || { echo "doctor did not report adopted .claude-codex state root"; return 1; }
}
step "dual-root adoption keeps legacy mgmt-key and mints none in empty ~/.splice/state" verify_dual_root_adopted

# ── 4. Real @anthropic-ai/claude-code turn through `claude-splice` door + TypeScript Mod UI (#1021) ─
real_claude_mod_ui_turn() {
  local mod_copy="$HOME/mods-workspace/example" out render
  cp -R "$REPO/mods" "$HOME/mods-workspace"
  splice mod install "$mod_copy" </dev/null || return 1

  for _ in $(seq 1 60); do
    if curl_mgmt -fsS "http://127.0.0.1:$CONTROL_PORT/api/mods" |
       bun -e 'const j = JSON.parse(await Bun.stdin.text()); const m = (j.mods ?? []).find((x)=>x.name==="reviews"); process.exit(m && m.state==="running" ? 0 : 1);'; then
      break
    fi
    sleep 0.1
  done

  out="$(cd "$HOME/work" && \
    SPLICE_LABEL_REVIEW="Docker Real Claude Review" \
    DISABLE_AUTOUPDATER=1 DISABLE_TELEMETRY=1 DISABLE_ERROR_REPORTING=1 \
    CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1 \
    timeout 120 claude-splice -p "Say END." --output-format text </dev/null 2>&1)" || {
    printf '%s\n' "$out"; return 1;
  }
  printf '%s\n' "$out"
  grep -Eq 'ok after auth|END' <<<"$out" || { echo "unexpected claude-splice reply"; return 1; }

  for _ in $(seq 1 50); do
    render="$(curl_mgmt -fsS -X POST -H 'Content-Type: application/json' \
      --data '{"surface":"desktop","slot":{"kind":"view","uri":"ui://reviews/board"},"width":720,"theme":"light"}' \
      "http://127.0.0.1:$CONTROL_PORT/api/mods/reviews/render")" || return 1
    grep -Fq "Docker Real Claude Review" <<<"$render" && break
    sleep 0.1
  done
  printf '%s\n' "$render" | head -c 500
  grep -Fq "1 open review" <<<"$render" || { echo "MCP Apps ui.render missing '1 open review'"; return 1; }
  grep -Fq "Docker Real Claude Review" <<<"$render" || { echo "MCP Apps ui.render missing review title"; return 1; }
  splice mod remove reviews </dev/null
}
step "real Claude Code fires SessionStart hook into TypeScript Mod and renders MCP Apps view (#1021)" real_claude_mod_ui_turn

# ── 5. Real Claude Code isolated CLAUDE_CONFIG_DIR door launch (#1001) ────────────────────────────
isolated_config_dir_door_turn() {
  local iso="$HOME/.claude-code-tab-door" out
  mkdir -p "$iso"
  out="$(cd "$HOME/work" && \
    CLAUDE_CONFIG_DIR="$iso" \
    DISABLE_AUTOUPDATER=1 DISABLE_TELEMETRY=1 DISABLE_ERROR_REPORTING=1 \
    CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1 \
    timeout 120 claude-splice -p "Isolated config dir check. Say END." --output-format text </dev/null 2>&1)" || {
    printf '%s\n' "$out"; return 1;
  }
  printf '%s\n' "$out"
  grep -Eq 'ok after auth|END' <<<"$out" || return 1
  [ -d "$iso/projects" ] || { echo "real Claude Code did not write projects/ inside isolated CLAUDE_CONFIG_DIR ($iso)"; ls -la "$iso"; return 1; }
}
step "door launch preserves custom CLAUDE_CONFIG_DIR with real Claude Code (#1001)" isolated_config_dir_door_turn

# ── 6. Custom XDG_CONFIG_HOME + `[daemon] state_dir = "~/tilde-state"` with real Claude Code ──────
custom_xdg_and_tilde_state() {
  pkill -u "$(id -un)" -f 'splice.jar daemon' || true
  for _ in $(seq 1 60); do pgrep -u "$(id -un)" -f 'splice.jar daemon' >/dev/null || break; sleep 0.2; done

  local xdg="$HOME/.custom-xdg" out
  mkdir -p "$xdg/splice"
  {
    printf '[daemon]\nstate_dir = "~/tilde-state"\n'
    grep -v '^\[daemon\]$' "$HOME/.config/splice/splice.toml"
  } > "$xdg/splice/splice.toml"
  chmod 0600 "$xdg/splice/splice.toml"

  out="$(cd "$HOME/work" && \
    XDG_CONFIG_HOME="$xdg" \
    DISABLE_AUTOUPDATER=1 DISABLE_TELEMETRY=1 DISABLE_ERROR_REPORTING=1 \
    CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC=1 \
    timeout 120 claude-splice -p "XDG + tilde state check. Say END." --output-format text </dev/null 2>&1)" || {
    printf '%s\n' "$out"; return 1;
  }
  printf '%s\n' "$out"
  grep -Eq 'ok after auth|END' <<<"$out" || { echo "unexpected claude-splice reply"; return 1; }
  [ -f "$HOME/tilde-state/mgmt-key" ] || { echo "daemon did not expand ~/tilde-state/mgmt-key!"; return 1; }

  # Stop custom daemon and restart default so finish() collects default daemon.log cleanly.
  pkill -u "$(id -un)" -f 'splice.jar daemon' || true
  for _ in $(seq 1 60); do pgrep -u "$(id -un)" -f 'splice.jar daemon' >/dev/null || break; sleep 0.2; done
  splice restart </dev/null
}
step "custom XDG_CONFIG_HOME and ~/tilde-state expansion boot and serve real Claude Code" custom_xdg_and_tilde_state
