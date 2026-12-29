// These are independent observations in fresh private user managers. A refusal is not recovery,
// a full service replacement is not rolling handover, and a recut is not a published predecessor.
import { afterAll, beforeAll, test } from "bun:test";
import { assertCiIsolationPrerequisites, detectLinuxCapabilities } from "../src/matrix/cell-runner.ts";
import { journey, ownsJourney, unavailable } from "../src/matrix/journey-results.ts";
import { SupervisorCells, hubPair, type CellOptions } from "./systemd-cell.ts";
import { previousStableDir } from "./systemd-releases.ts";

const isolation = "linux-systemd";
const supported = detectLinuxCapabilities().canPrivateSystemdUser;
const prior = supported && previousStableDir();
const hub = supported && process.arch === "x64" ? hubPair() : undefined;
let cells: SupervisorCells;

beforeAll(() => {
  if (supported) cells = new SupervisorCells();
}, 60_000);
// Removing the shared release bundle can exceed Bun’s five-second hook default on loaded workers.
afterAll(() => cells?.cleanup(), 60_000);

function scenario(id: string, title: string, script: string, options: CellOptions = {}, missing?: string) {
  if (!ownsJourney(id)) return;
  const reason = supported ? missing : "Requires Linux bubblewrap, private network, systemd --user and D-Bus";
  if (reason && process.platform === "linux") unavailable(id, isolation, reason);
  test.skipIf(Boolean(reason))(id + " " + title, async () => {
    await journey(id, isolation, () => cells.run(script, options));
  }, 300_000);
}

scenario("H4a", "CLI restart hands over the same listeners while the first reply is still streaming", String.raw`
boot "$LATEST_URL" "$A" "$FP_A"
ln -s "$STATE" "$HOME/state-alias"
for tag in handover1 dec12 symlink; do
  original=$PID
  launcher=$MAIN
  listeners=$LISTENERS
  chat -p "SCENARIO:stream-hold:$tag" >"$OUT/$tag.out" 2>"$OUT/$tag.err" &
  client=$!
  await_file "$HOLDS/$tag.started"
  await_file "$HOLDS/$tag.visible"
  test -s "$OUT/$tag.out"
  kill -0 "$client"
  case "$tag" in
    handover1) splice restart ;;
    dec12) SPLICE_STATE_DIR="$STATE" splice restart ;;
    symlink) SPLICE_STATE_DIR="$HOME/state-alias" SPLICE_CONTROL_PORT=3096 splice restart ;;
  esac </dev/null >"$OUT/$tag-restart.log" 2>&1
  serving "$A" "$FP_A"
  test "$PID" != "$original"
  test "$MAIN" = "$launcher"
  test "$LISTENERS" = "$listeners"
  successor=$PID

  # This is a new client, not a request queued behind the original.
  turn "$HELLO" -p "successor-$tag"
  serving "$A" "$FP_A"
  test "$PID" = "$successor"
  kill -0 "$original"
  kill -0 "$client"
  reply "$OUT/$tag.out" "Chunk-1"
  test ! -e "$HOLDS/$tag.release"
  touch "$HOLDS/$tag.release"
  wait "$client"
  reply "$OUT/$tag.out" "Chunk-1 Stream survived handover ($tag). END"
  gone "$original"
  serving "$A" "$FP_A"
  test "$PID" = "$successor"
done
`, { legacy: true });

scenario("H4a.gemini", "CLI restart hands over a live Desktop Gemini stream and resumes the chat on the successor", String.raw`
boot "$LATEST_URL" "$A" "$FP_A"
"$SPLICE_BUN" "$GEMINI_DRIVER"
`, { antigravity: true });

const stale = String.raw`
# Install the real launcher over a running, incompatible launcher. The installer must not restart it.
boot "$B_URL" "$B" "$FP_B"
original=$PID
launcher=$MAIN
listeners=$LISTENERS
install_release "$LATEST_URL"
test "$(splice version)" = "splice $A"
unchanged() {
  serving "$B" "$FP_B"
  test "$PID" = "$original"
  test "$MAIN" = "$launcher"
  test "$LISTENERS" = "$listeners"
}
unchanged
`;
const replaced = String.raw`
serving "$A" "$FP_A"
test "$PID" != "$original"
test "$MAIN" != "$launcher"
# An unqualified shutdown followed by Restart=always also changes both PIDs.
test "$(systemctl --user show -p NRestarts --value splice.service)" = 0
test "$LISTENERS" = "$listeners"
gone "$original"
`;

scenario("H4a.stale", "foreign CLI and wrapper collisions refuse; the unit's own state and port replace the unit", stale + String.raw`
mkdir "$HOME/foreign"
# Even a copied bearer must not let a different root stop the owner.
cp "$STATE/mgmt-key" "$HOME/foreign/"
for port in "" "SPLICE_CONTROL_PORT=3096"; do
  # Unquoted: the first pass names no port at all.
  set -- env "SPLICE_STATE_DIR=$HOME/foreign" $port
  if "$@" splice restart </dev/null >"$OUT/refusal.log" 2>&1; then
    fail "foreign restart succeeded: $*"
  fi
  grep -Fq ":3096" "$OUT/refusal.log"
  unchanged
  if "$@" claude-splice --model "$MODEL" -p collision >"$OUT/refusal.log" 2>&1; then
    fail "foreign launcher succeeded: $*"
  fi
  grep -Fq ":3096" "$OUT/refusal.log"
  unchanged
done
# Claude Desktop exports the running daemon's own state and port to every session: they name nothing new.
SPLICE_STATE_DIR="$STATE" SPLICE_CONTROL_PORT=3096 turn "$HELLO" -p stale-replacement
` + replaced, { legacy: true, distinct: true });

scenario("H4a.queued", "a symlinked-state wrapper replacement serves a request queued in the kernel", stale + String.raw`
ln -s "$STATE" "$HOME/state-alias"
# Hold the replacement at start-pre. No JVM can accept until the head request is actually queued.
cat >"$DROPIN/queue.conf" <<EOF
[Service]
ExecStartPre=/bin/sh -c 'touch "$OUT/starting"; until test -f "$OUT/continue"; do sleep .05; done'
EOF
systemctl --user daemon-reload
SPLICE_STATE_DIR="$HOME/state-alias" chat -p symlink-replacement >"$OUT/wrapper.out" 2>"$OUT/wrapper.err" &
wrapper=$!
await_file "$OUT/starting"
gone "$original"
ANTHROPIC_BASE_URL=http://127.0.0.1:3104 ANTHROPIC_AUTH_TOKEN="$(cat "$STATE/mgmt-key")" \
  "$WIRE" --model mock-chat -p queued >"$OUT/queued.out" 2>"$OUT/queued.err" &
queued=$!
observed=no
for _ in $(seq 1 150); do
  # The head (3104) has one connection awaiting accept AND unread bytes from the client.
  if awk '$2=="0100007F:0C20" {
      if ($4=="0A" && $5 ~ /:00000001$/) queued=1
      if ($4=="01" && $5 !~ /:00000000$/) data=1
    } END {exit !(queued && data)}' /proc/net/tcp; then
    observed=yes
    break
  fi
  sleep .05
done
test "$observed" = yes || fail "no request queued on the head listener"
test "$(systemctl --user show -p SubState --value splice.service)" = start-pre
kill -0 "$queued"
touch "$OUT/continue"
wait "$queued"
reply "$OUT/queued.out" "$HELLO"
wait "$wrapper"
reply "$OUT/wrapper.out" "$HELLO"
` + replaced, { legacy: true, distinct: true });

const baseline = String.raw`
boot "$LATEST_URL" "$A" "$FP_A"
original=$PID
launcher=$MAIN
listeners=$LISTENERS
remember
`;
const retained = String.raw`
serving "$A" "$FP_A"
test "$(readlink "$RELEASES/current")" = "$A"
cmp "$SHARE/splice-launch" "$SHARED/splice-launch"
cmp "$SHARE/splice.jar" "$SHARED/splice.jar"
recall
`;
for (const sockets of [true, false]) {
  const suffix = sockets ? "" : ".nonsocket";
  const mode = sockets ? "inherited listeners" : "self-bound listeners";
  scenario("H4b.reject" + suffix, mode + ": invalid archive refused before activation", baseline + String.raw`
if SPLICE_RELEASE_BASE_URL="$BROKEN_URL" splice upgrade --to v99.9.9 --now </dev/null >"$OUT/reject.log" 2>&1; then
  fail "invalid archive accepted"
fi
for asset in sha256sums.txt splice.jar splice-launch; do
  grep -Fxq "GET /v99.9.9/$asset" "$OUT/mocks-requests.log"
done
grep -Fq "candidate jar failed validation" "$OUT/reject.log"
test ! -e "$RELEASES/99.9.9"
test ! -L "$RELEASES/previous"
` + retained + String.raw`
test "$PID" = "$original"
test "$MAIN" = "$launcher"
test "$LISTENERS" = "$listeners"
`, { sockets });

  scenario("H4b.auto" + suffix, mode + ": manager launches the valid broken B, upgrade alone restores A", baseline + String.raw`
# Different launcher generations force a real start (a HUP would not run ExecStartPre).
# The failure belongs only to this guest. The start hook fires only when the manager is about to launch the
# downloaded, byte-identical candidate B as the selected release; only a manager sets INVOCATION_ID.
cat >"$OUT/start" <<EOF
#!/bin/sh
if test "$SHARE/splice.jar" -ef "$RELEASES/$B/splice.jar" && test "\$(readlink "$RELEASES/current")" = "$B" &&
   cmp -s "$SHARED/candidate.jar" "$SHARE/splice.jar"; then
  echo "$B \$INVOCATION_ID" >>"$OUT/launched"
  exit 42
fi
EOF
cat >"$OUT/stopped" <<'EOF'
#!/bin/sh
if test -f "$1/launched"; then echo "$SERVICE_RESULT" >>"$1/results"; fi
EOF
cat >"$DROPIN/fail-b.conf" <<EOF
[Unit]
StartLimitIntervalSec=300
StartLimitBurst=3
[Service]
RestartSec=100ms
ExecStartPre=/bin/sh "$OUT/start"
ExecStopPost=/bin/sh "$OUT/stopped" "$OUT"
EOF
systemctl --user daemon-reload
if upgrade_b; then fail "failed start reported success"; fi
# The manager itself launched B at least once, and the failure it recorded is the hook's exit. Whether the
# manager reached its start limit before the product restored A is transient and is not asserted.
test -s "$OUT/launched"
while read -r version invocation; do
  test "$version" = "$B"
  test -n "$invocation"
done <"$OUT/launched"
grep -Fxq exit-code "$OUT/results"
grep -Fq "putting back" "$OUT/upgrade.log"
grep -Fq "restarted, serving $A" "$OUT/upgrade.log"
test ! -L "$RELEASES/previous"
# Do not use a launcher to probe recovery: it could start the missing daemon.
systemctl --user is-active --quiet splice.service
` + retained + String.raw`
test "$PID" != "$original"
gone "$original"
`, { sockets, distinct: true });

  scenario("H4b.manual" + suffix, mode + ": B serves a turn before explicit rollback", baseline + String.raw`
upgrade_b
serving "$B" "$FP_B"
test "$PID" != "$original"
candidate=$PID
test "$(readlink "$RELEASES/current")" = "$B"
test "$(readlink "$RELEASES/previous")" = "$A"
turn "$HELLO" -p "B is live"
splice upgrade --rollback </dev/null >"$OUT/rollback.log" 2>&1
test "$(readlink "$RELEASES/previous")" = "$B"
` + retained + String.raw`
test "$PID" != "$candidate"
gone "$candidate"
`, { sockets, distinct: true });
}

const continuity = (mixedPair: string) => String.raw`
boot "$PREV_URL" "$PREV" "$FP_PREV"
original=$PID
remember
turn "Remembered. END" --session-id "$OTHER" -p "SCENARIO:remember:$OTHER_NONCE"
install_release "$LATEST_URL"
splice restart </dev/null >"$OUT/restart-upgrade.log" 2>&1
serving "$A" "$FP_A"
test "$PID" != "$original"
gone "$original"
` + mixedPair + String.raw`
recall
turn "Recall:$OTHER_NONCE. END" --resume "$OTHER" -p "SCENARIO:recall"
turn "No history. END" --session-id "$FRESH" -p "SCENARIO:recall"
`;
// The published predecessor's own launcher, byte for byte, now beside the candidate's jar: a pair no release ships.
// The launcher demands its own gateway version of the daemon, so a user running it must be refused rather than
// served a different build's answer. Refusal is not the end: the candidate must still serve, with both sessions
// intact, through its own launcher. A recut has no older launcher, so this runs only for the published stable.
const mixedPair = String.raw`
mkdir "$HOME/old-shim"
cp "$SHARED/previous-launch" "$HOME/old-shim/claude-splice"
chmod 755 "$HOME/old-shim/claude-splice"
grep -Fxq "SPLICE_GATEWAY_VERSION=\"$PREV\"" "$HOME/old-shim/claude-splice"
cmp "$SHARED/previous-launch" "$HOME/old-shim/claude-splice"
if cmp -s "$SHARE/splice-launch" "$HOME/old-shim/claude-splice"; then fail "installed launcher is the old one"; fi
cmp "$SHARE/splice.jar" "$SHARED/splice.jar"
listeners=$LISTENERS
# grep fails when the log cannot be read and when it holds none: the remembered turns above must be in it.
upstream() { grep -c '^POST /chat/' "$OUT/mocks-requests.log"; }
turns=$(upstream) || fail "the remembered turns are not in the upstream's log"
if "$HOME/old-shim/claude-splice" --model "$MODEL" --resume "$SID" -p "SCENARIO:recall" \
    >"$OUT/mixed.out" 2>"$OUT/mixed.err"; then
  fail "old launcher served a turn from the candidate's daemon"
fi
test ! -s "$OUT/mixed.out" || fail "refused launch still produced a reply"
grep -Fq "$A" "$OUT/mixed.err"
test "$(upstream)" = "$turns" || fail "refused launch still reached the upstream"
# The refusal may restart the daemon through its unit, but it never leaves another build or a second owner serving.
serving "$A" "$FP_A"
test "$LISTENERS" = "$listeners"
cmp "$SHARE/splice.jar" "$SHARED/splice.jar"
cmp "$SHARE/splice-launch" "$SHARED/splice-launch"
test "$(readlink "$RELEASES/current")" = "$A"
`;
scenario("H6a", "published previous stable to candidate: resume only the selected history, old launcher refused", continuity(mixedPair),
  { previous: "stable" }, prior ? undefined : "SPLICE_E2E_PREVIOUS_STABLE_DIR not supplied");
scenario("H6a.recut", "same-version recut: different serving fingerprint, isolated histories", continuity(""),
  { previous: "recut" });

scenario("hub", "a real HTTP request activates the installed MCP front", String.raw`
install_release "$LATEST_URL"
cp "$SHARED/splice-mcp-front" "$SHARED/splice-mcp-holder" "$SHARE/"
chmod 755 "$SHARE/splice-mcp-front" "$SHARE/splice-mcp-holder"
splice install --all </dev/null >"$OUT/hub-install.log" 2>&1
test -f "$UNITS/splice-mcp-front.socket"
test -f "$UNITS/splice-mcp-front.service"
systemctl --user daemon-reload
systemctl --user enable --now splice-mcp-front.socket
systemctl --user stop splice-mcp-front.service
test "$(systemctl --user show -p ActiveState --value splice-mcp-front.service)" = inactive
systemctl --user is-active --quiet splice-mcp-front.socket
before=$(listener 3095)

# Negative control: an active socket alone is not a serving front. With the backing service unable to start,
# the same request must get no HTTP answer at all, while the socket keeps its listener.
front="$HOME/.config/systemd/user/splice-mcp-front.service.d"
mkdir -p "$front"
printf '[Service]\nExecStartPre=/bin/false\n' >"$front/unavailable.conf"
systemctl --user daemon-reload
if curl -sS -m 3 -o /dev/null http://127.0.0.1:3095/mcp/probe 2>/dev/null; then
  fail "the front answered while its service could not start"
fi
if systemctl --user is-active --quiet splice-mcp-front.service; then fail "front active despite its failing start"; fi
systemctl --user is-active --quiet splice-mcp-front.socket
test "$(listener 3095)" = "$before"
# Repair, then let the service take the connection the failed attempt left queued, so that the request below is
# the only thing that can start it again.
rm -f "$front/unavailable.conf"
systemctl --user daemon-reload
systemctl --user reset-failed splice-mcp-front.service splice-mcp-front.socket
systemctl --user start splice-mcp-front.service
# 3095 is 0C17; the listener row's receive queue counts connections not yet accepted.
queue_empty() { awk '$2=="0100007F:0C17" && $4=="0A" && $5 ~ /:00000000$/ {ok=1} END {exit !ok}' /proc/net/tcp; }
for _ in $(seq 1 200); do queue_empty && break; sleep .05; done
queue_empty || fail "the connection queued during the outage was never taken"
systemctl --user stop splice-mcp-front.service
sleep 2
test "$(systemctl --user show -p ActiveState --value splice-mcp-front.service)" = inactive || fail "front restarted without a request"
systemctl --user is-active --quiet splice-mcp-front.socket
test "$(listener 3095)" = "$before"
idle=$(systemctl --user show -p InvocationID --value splice-mcp-front.service)

# The front checks the bearer before dispatching. A bare request must get its HTTP refusal.
test "$(curl -sS -m 10 -o /dev/null -w '%{http_code}' http://127.0.0.1:3095/mcp/probe)" = 401
systemctl --user is-active --quiet splice-mcp-front.service
test "$(systemctl --user show -p InvocationID --value splice-mcp-front.service)" != "$idle"
pid=$(systemctl --user show -p MainPID --value splice-mcp-front.service)
test "/proc/$pid/exe" -ef "$SHARE/splice-mcp-front"
test "$(listener 3095)" = "$before"
owns "$pid" 3095 "$before"
`, { hub }, hub ? undefined : "Requires native Linux x64 MCP front and holder");

scenario("systemd.uninstall", "user override survives reinstall; uninstall retires managed units and listeners", String.raw`
boot "$LATEST_URL" "$A" "$FP_A"
# How many listeners a port has. A table that cannot be read fails here, and is not a closed port.
listening() {
  awk -v p=":$(printf '%04X' "$1")$" '$4=="0A" && $2 ~ p {n++} END {print n+0}' /proc/net/tcp /proc/net/tcp6
}
for port in 3096 3104 3105; do test "$(listening "$port")" = 1; done
frag=$(systemctl --user show -p FragmentPath --value splice.service)
test "$frag" = "$UNITS/splice.service"
if grep -rE '@ADDRESS@|@NAME@' "$UNITS"; then fail "unrendered socket unit"; fi
override="$HOME/.config/systemd/user/splice.service"
cp "$frag" "$override"
echo "# user customization" >>"$override"
splice install --all </dev/null >"$OUT/reinstall.log" 2>&1
grep -Fq "overrides splice's splice.service" "$OUT/reinstall.log"
grep -Fxq "# user customization" "$override"
mv "$override" "$HOME/override.saved"
systemctl --user daemon-reload
splice uninstall --all </dev/null >"$OUT/uninstall.log" 2>&1
for unit in splice.service $SOCKETS; do
  if systemctl --user is-active --quiet "$unit"; then fail "$unit still active"; fi
  test ! -e "$UNITS/$unit"
done
for port in 3096 3104 3105; do
  count=$(listening "$port") || fail "cannot read who listens on port $port"
  test "$count" = 0 || fail "port $port still listening"
done
`);

// Emit unavailable rows before preserving the existing Linux CI prerequisite failure.
assertCiIsolationPrerequisites(process.platform === "linux");
