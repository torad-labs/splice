# Shared by the managed launcher and the by-name Gemini shim. A project host is
# also a Claude Code process, but its model selection belongs to the gateway.
active_pipe=""
gemini_env_model=""
if [ "${CLAUDE_CODE_ENTRYPOINT:-}" != local-agent ]; then
  if [ -f "$pipe" ] && [ -x "$pipe" ]; then
    active_pipe="$pipe"
  elif [ -f "$fallback_pipe" ] && [ -x "$fallback_pipe" ]; then
    active_pipe="$fallback_pipe"
  elif [ -n "${seatd_bin_dir:-}" ] && [ -f "$seatd_bin_dir/seatd" ] && [ -x "$seatd_bin_dir/seatd" ] &&
    [ -f "$seatd_bin_dir/seatd-pipe" ] && [ -x "$seatd_bin_dir/seatd-pipe" ]; then
    active_pipe="$seatd_bin_dir/seatd-pipe"
  fi

  # seatd's program selector reads argv, not ANTHROPIC_MODEL. Only materialize
  # a Gemini default if the caller hasn't picked a model explicitly.
  # An option that needs a value takes the next word whatever it is (ClaudeArgv's
  # table), so a --model there is that option's text.
  model=""
  takes=""
  for word in "$@"; do
    case "$takes" in
      model) model=$word; takes=""; continue ;;
      other) takes=""; continue ;;
    esac
    case "$word" in
      --) break ;;
      --model) takes=model ;;
      --model=*) model=${word#--model=} ;;
      --add-dir | --agent | --agents | --allowedTools | --allowed-tools | --append-system-prompt | --autocompact | \
        --betas | --debug-file | --disallowedTools | --disallowed-tools | --effort | --environment | \
        --fallback-model | --file | --input-format | --json-schema | --max-budget-usd | --mcp-config | -n | --name | \
        --output-format | --permission-mode | --permission-prompts | --plugin-dir | --plugin-url | \
        --remote-control-session-name-prefix | --session-id | --setting-sources | --settings | --system-prompt | \
        --system-prompt-snapshot | --tools) takes=other ;;
    esac
  done
  case "${model:-${ANTHROPIC_MODEL:-}}" in
    "$gemini_prefix"*)
      if [ -z "$model" ]; then gemini_env_model=$ANTHROPIC_MODEL; fi
      # Do not consume stream-json from stdin or read a gateway key during repair.
      if [ -z "$active_pipe" ] && [ -x "$splice_bin" ]; then
        active_pipe=$(SPLICE_STATE_DIR="$SPLICE_STATE_DIR" SPLICE_SHARE_DIR="$splice_share" \
          SPLICE_HEAD=splice "$splice_bin" desktop code-pipe </dev/null) || exit 1
      fi
      if [ ! -f "$active_pipe" ] || [ ! -x "$active_pipe" ]; then
        printf '%s\n' "$gemini_help" >&2
        exit 1
      fi
      ;;
  esac
fi
