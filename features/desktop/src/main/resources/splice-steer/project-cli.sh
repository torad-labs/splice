#!/bin/sh
# Seatd stores the launch argv. Read the desktop door key only in the worker, never in that argv.
set -eu
state=$1
export CLAUDE_CONFIG_DIR="$2" CLAUDE_CODE_PROJECT_DIR_NAME=session CLAUDE_CODE_ENTRYPOINT=local-agent
export ANTHROPIC_BASE_URL="$3"
unset ANTHROPIC_API_KEY CLAUDE_CODE_OAUTH_TOKEN CLAUDE_CODE_OAUTH_REFRESH_TOKEN
ANTHROPIC_AUTH_TOKEN=$(cat "$state/desktop-key")
export ANTHROPIC_AUTH_TOKEN
exec "$4" --print --verbose --input-format stream-json --output-format stream-json \
  --replay-user-messages --plugin-dir "$state/project-owner" --model "$5" --resume "$6"
