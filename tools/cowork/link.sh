#!/bin/sh
# Hands Claude Desktop a link, never at the cost of one that runs and doesn't answer: link.sh LOCK GATE COMMAND...
# LOCK is SingletonLock in Desktop's profile, GATE a file every sender of links shares, COMMAND what starts Desktop with
# the link. Every link to Desktop goes through here; a caller adds no rule of its own.
#
# Measured on 20.3155.1, December 27, 2026: a second start ends a Desktop that doesn't answer, and every chat in it, 20 s
# after it began. One ended sooner leaves its link in the queue, and Desktop takes it once it answers. The queue holds
# six; the start after those takes the lock over and runs beside the first.
#
# So links go one at a time, none while another waits there, and one that isn't taken in 10 s is ended. A start that
# holds the lock itself is the Desktop now, and runs on as this very process.
#
# A link that was never handed over ends with 75: ask again. A systemd unit of Type=notify is ready once its link goes.
lock=$1 gate=$2
shift 2
now() { date +%s; }
running() { held=$(readlink "$lock"); pid=${held##*-}; [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null; }
queued() { ss -Hxl | awk -v at="$(readlink -f "${lock%Lock}Socket")" '$5 == at { n = $3 } END { exit !n }'; }
unanswered() { echo "Claude Desktop ($pid) isn't answering, and another link waits there; this one was not sent" >&2; exit 75; }

until=$(($(now) + 10))
exec 9>"$gate"
flock -w 10 9 || { running; unanswered; }
while running && queued; do [ "$(now)" -lt $until ] || unanswered; sleep 1; done
link=$$
(
  until=$(($(now) + 10))
  while [ "$(now)" -lt $until ] && kill -0 $link 2>/dev/null && { ! running || [ "$pid" != $link ]; }; do sleep 1; done
  if kill -0 $link 2>/dev/null && running && [ "$pid" != $link ]; then kill -KILL $link; fi
) &
if [ -n "$NOTIFY_SOCKET" ]; then
  systemd-notify --ready || exit 75
  unset NOTIFY_SOCKET
fi
exec "$@" 9>&-
