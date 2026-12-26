# A server the daemon answers itself goes through the relay, a few megabytes where the Java bridge takes far more. The
# relay starts this again, marked, for any other server. A machine without Perl goes on to the bridge below.
if [ "${SPLICE_MCP_BRIDGE:-}" != java ] && [ "$#" -eq 1 ]; then
  perl_bin=$(command -v perl 2>/dev/null || :)
  if [ -z "$perl_bin" ] && [ -x /usr/bin/perl ]; then perl_bin=/usr/bin/perl; fi
  if [ -n "$perl_bin" ] && "$perl_bin" -MJSON::PP -MTime::HiRes -e 1 2>/dev/null; then
    exec "$perl_bin" "$relay" "$port" "$key_file" "$1" "$0" "$1"
  fi
fi
