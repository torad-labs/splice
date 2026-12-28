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
  model=""
  next_model=0
  for word in "$@"; do
    if [ "$next_model" = 1 ]; then model=$word; next_model=0; continue; fi
    case "$word" in
      --) break ;;
      --model) next_model=1 ;;
      --model=*) model=${word#--model=} ;;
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
