# These origins, file paths and the companion are supplied by the install, not by Desktop.
on_door() {
  case "${1%/}" in
    "http://127.0.0.1:$port/door"|"http://localhost:$port/door"|"http://[::1]:$port/door"|\
    "http://127.0.0.1:$port/desktop"|"http://localhost:$port/desktop"|"http://[::1]:$port/desktop") return 0 ;;
    *) return 1 ;;
  esac
}
# Claude (Splice) on another machine's door is on this machine's relay, which takes the desktop key on loopback and
# sends the other machine `splice-lan` in its place.
on_relay() {
  case "${1%/}" in
    "http://127.0.0.1:$port/remote-door"|"http://localhost:$port/remote-door"|"http://[::1]:$port/remote-door") return 0 ;;
    *) return 1 ;;
  esac
}
# One value of an option that decides which MCP servers this launch gets.
note_option() {
  case "$1" in
    --mcp-config) case "$2" in *'"splice-peers"'*) own_peers=1 ;; esac ;;
    --setting-sources) case ",$2," in *[,\ ]user[,\ ]*) user_settings=1 ;; *) user_settings=0 ;; esac ;;
  esac
}
if [ "${CLAUDE_SPLICE_DESKTOP:-}" = 1 ]; then
  unset XDG_CONFIG_HOME CHROME_DESKTOP CLAUDE_SPLICE_DESKTOP CLAUDE_CODE_DISABLE_EXPERIMENTAL_BETAS
fi
# gemini-route.sh selected the companion or a direct gateway launch before any key is read.
if [ -n "$gemini_env_model" ]; then
  program=$1
  shift
  set -- "$program" "--model=$gemini_env_model" "$@"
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
  if on_door "${ANTHROPIC_BASE_URL:-}" || on_relay "${ANTHROPIC_BASE_URL:-}"; then
    case "${CLAUDE_CODE_HOST_AUTH_ENV_VAR:-}" in
      ANTHROPIC_API_KEY) IFS= read -r ANTHROPIC_API_KEY <"$desktop_key"; export ANTHROPIC_API_KEY ;;
      *) IFS= read -r ANTHROPIC_AUTH_TOKEN <"$desktop_key"; export ANTHROPIC_AUTH_TOKEN ;;
    esac
  fi
fi
if on_relay "${ANTHROPIC_BASE_URL:-}"; then
  [ -n "${CLAUDE_CODE_PROMPT_CACHE_TTL:-}" ] || export CLAUDE_CODE_PROMPT_CACHE_TTL=1h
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
  # splice.toml's [daemon] client_scripts: the mod that runs GPT's scripts here, and leave to start one. Every call a
  # script makes still meets this session's own permissions.
  if [ -n "${script_mod:-}" ] && [ -d "$script_mod" ] && [ "$#" -ge 1 ]; then
    program=$1
    shift
    set -- "$program" "--allowedTools=mcp__splice-scripts__run" "--plugin-dir=$script_mod" "$@"
  fi
  # Which servers the caller's own options ask for or leave out. The words after `--` are the prompt.
  ask_hub=1
  user_settings=1
  own_peers=0
  option=
  for word in "$@"; do
    case "$word" in
      --) break ;;
      --strict-mcp-config|--bare|--safe-mode) ask_hub=0; option= ;;
      --mcp-config|--setting-sources) option=$word ;;
      --mcp-config=*|--setting-sources=*) note_option "${word%%=*}" "${word#*=}"; option= ;;
      -*) option= ;;
      *)
        note_option "$option" "$word"
        # --mcp-config takes every word up to the next option, --setting-sources only one.
        [ "$option" = --mcp-config ] || option=
        ;;
    esac
  done
  # The MCP hub's addresses for this session's servers, one word to a line. They stand in for the copies Claude Code
  # would start for itself, and with no answer it starts those. This process is the session's own: exec keeps it.
  if [ "$ask_hub" = 1 ] && [ "$user_settings" = 1 ] && [ -n "${mcp_url:-}" ] && [ "$#" -ge 1 ]; then
    hub_words=$(curl -q -s -f --noproxy '*' -m 3 -X POST -H "@$auth_file" --data-urlencode "launch=$$" \
      --data-urlencode "cwd=$PWD" --data-urlencode "config=${CLAUDE_CONFIG_DIR:-}" --data-urlencode "claude=$1" \
      "$mcp_url" 2>/dev/null) || hub_words=
    case "$hub_words" in *'"splice-peers"'*) own_peers=1 ;; esac
    program=$1
    shift
    while IFS= read -r word; do
      [ -z "$word" ] || set -- "$word" "$@"
    done <<EOF
$hub_words
EOF
    set -- "$program" "$@"
  fi
  if [ "$own_peers" = 0 ] && [ -n "${peer_mcp:-}" ] && [ "$#" -ge 1 ]; then
    program=$1
    shift
    set -- "$program" "--mcp-config=$peer_mcp" "$@"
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
