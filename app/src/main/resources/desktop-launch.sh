# These origins, file paths and the companion are supplied by the install, not by Desktop.
on_door() {
  case "${1%/}" in
    "http://127.0.0.1:$port/door"|"http://localhost:$port/door"|"http://[::1]:$port/door"|\
    "http://127.0.0.1:$port/desktop"|"http://localhost:$port/desktop"|"http://[::1]:$port/desktop") return 0 ;;
    *) return 1 ;;
  esac
}
if [ "${CLAUDE_SPLICE_DESKTOP:-}" = 1 ]; then
  unset XDG_CONFIG_HOME CHROME_DESKTOP CLAUDE_SPLICE_DESKTOP CLAUDE_CODE_DISABLE_EXPERIMENTAL_BETAS
fi
# Resolve seatd-pipe dynamically if an external install was removed or added after this script was laid.
active_pipe=""
if [ -n "${pipe:-}" ] && [ -f "$pipe" ] && [ -x "$pipe" ]; then
  active_pipe="$pipe"
elif [ -n "${fallback_pipe:-}" ] && [ -f "$fallback_pipe" ] && [ -x "$fallback_pipe" ]; then
  active_pipe="$fallback_pipe"
elif [ -n "${seatd_bin_dir:-}" ] && [ -f "$seatd_bin_dir/seatd" ] && [ -x "$seatd_bin_dir/seatd" ] &&
  [ -f "$seatd_bin_dir/seatd-pipe" ] && [ -x "$seatd_bin_dir/seatd-pipe" ]; then
  active_pipe="$seatd_bin_dir/seatd-pipe"
fi
# Hooks need one owner for the session, not a new one for each callback.
if [ -n "$active_pipe" ]; then
  export SPLICE_STATE_DIR
  export SPLICE_CONTROL_PORT="$port"
  if [ -r /proc/sys/kernel/random/uuid ]; then
    IFS= read -r SPLICE_FOREGROUND_OWNER </proc/sys/kernel/random/uuid
  else
    # A per-launch identity, not an authorization token. Bash 3 on macOS supplies RANDOM.
    SPLICE_FOREGROUND_OWNER=$(/bin/bash -c 'printf "%08x-%04x-4%03x-%04x-%04x%04x%04x" \
      "$$" "$RANDOM" "$((RANDOM & 4095))" "$((32768 | (RANDOM & 16383)))" "$RANDOM" "$RANDOM" "$RANDOM"')
  fi
  export SPLICE_FOREGROUND_OWNER
fi
if [ "${CLAUDE_CODE_PROVIDER_MANAGED_BY_HOST:-}" = 1 ] && [ -r "$desktop_key" ]; then
  if on_door "${ANTHROPIC_BEDROCK_MANTLE_BASE_URL:-}" && [ -z "${AWS_BEARER_TOKEN_BEDROCK:-}" ]; then
    IFS= read -r AWS_BEARER_TOKEN_BEDROCK <"$desktop_key"
    export AWS_BEARER_TOKEN_BEDROCK
  fi
  if on_door "${ANTHROPIC_BASE_URL:-}"; then
    case "${CLAUDE_CODE_HOST_AUTH_ENV_VAR:-}" in
      ANTHROPIC_API_KEY) IFS= read -r ANTHROPIC_API_KEY <"$desktop_key"; export ANTHROPIC_API_KEY ;;
      *) IFS= read -r ANTHROPIC_AUTH_TOKEN <"$desktop_key"; export ANTHROPIC_AUTH_TOKEN ;;
    esac
  fi
fi
# Claude Desktop 19.9903.1 pins Claude Code 2.1.345, which emits server_policy_ask_only=false ("own_hook") when
# any PermissionRequest hook exists (ignoring its matcher), causing Desktop to prompt on every start_session even in
# bypassPermissions mode. Anthropic fixed this in 2.1.346; prefer an installed 2.1.346..2.1.375 binary when Desktop
# specifically asks for 2.1.345 (Desktop accepts patch_numbers_past_asked <= 30 from processWrapper).
if [ "$#" -ge 1 ]; then
  case "$1" in
    */claude-code/2.1.345/*/claude)
      cc_versions="${XDG_DATA_HOME:-$HOME/.local/share}/claude/versions"
      best_cc=""
      best_patch=345
      if [ -d "$cc_versions" ]; then
        for cand in "$cc_versions"/2.1.*; do
          [ -f "$cand" ] && [ -x "$cand" ] || continue
          base=${cand##*/}
          case "$base" in
            2.1.*) patch=${base#2.1.} ;;
            *) continue ;;
          esac
          case "$patch" in
            ''|0*|*[!0-9]*) continue ;;
          esac
          if [ "$patch" -gt "$best_patch" ] && [ "$patch" -le 375 ]; then
            best_patch=$patch
            best_cc=$cand
          fi
        done
      fi
      if [ -n "$best_cc" ]; then
        shift
        set -- "$best_cc" "$@"
      fi
      ;;
  esac
fi
apply_windows=0
perl_bin=
if on_door "${ANTHROPIC_BEDROCK_MANTLE_BASE_URL:-}" || on_door "${ANTHROPIC_BASE_URL:-}"; then
  if [ -f "$windows" ] && [ -x "$code_launch" ]; then
    perl_bin=$(command -v perl 2>/dev/null || :)
    if [ -z "$perl_bin" ] && [ -x /usr/bin/perl ]; then perl_bin=/usr/bin/perl; fi
    if [ -n "$perl_bin" ] && "$perl_bin" -MJSON::PP -e 1 2>/dev/null; then
      apply_windows=1
    fi
  fi
  [ -n "${CLAUDE_CODE_PROMPT_CACHE_TTL:-}" ] || export CLAUDE_CODE_PROMPT_CACHE_TTL=1h
  # splice.toml's [desktop] code_config_dir: a door session's own Claude Code folder, whatever Desktop inherited.
  if [ -n "${code_config_dir:-}" ]; then export CLAUDE_CONFIG_DIR="$code_config_dir"; fi
  if [ -n "${peer_mcp:-}" ] && [ "$#" -ge 1 ]; then
    case "$*" in
      *'"splice-peers"'*) ;;
      *)
        program=$1
        shift
        set -- "$program" "--mcp-config=$peer_mcp" "$@"
        ;;
    esac
  fi
fi
if [ -n "$active_pipe" ]; then
  if [ "$apply_windows" = 1 ]; then
    exec "$perl_bin" "$code_launch" "$windows" "$active_pipe" --program desktop --harness-map "$harness_map" --extra-settings "$hooks" -- "$@"
  fi
  exec "$active_pipe" --program desktop --harness-map "$harness_map" --extra-settings "$hooks" "$@"
fi
if [ "$apply_windows" = 1 ]; then exec "$perl_bin" "$code_launch" "$windows" -- "$@"; fi
exec "$@"
