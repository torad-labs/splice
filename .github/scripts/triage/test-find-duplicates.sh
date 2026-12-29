#!/usr/bin/env bash
# Red-green fixture test for find-duplicates.sh.
#
# Serves synthetic issue data through a stub `gh` on PATH, so the test runs
# offline with zero network calls. Asserts that a known-duplicate pair scores
# above the threshold and a known-distinct pair scores below it, that the comment
# lists per-candidate scores, and that the optional label is skipped when it does
# not exist. Phase 2 generates a payload above the kernel argv ceiling and proves
# the duplicate is still detected via file transport.
set -euo pipefail

dir="$(cd "$(dirname "$0")" && pwd)"
tmpdir="$(mktemp -d)"
trap 'rm -rf "$tmpdir"' EXIT

mkdir -p "$tmpdir/bin"

cat > "$tmpdir/bin/gh" <<'GH'
#!/usr/bin/env bash
# Synthetic gh for offline testing of find-duplicates.sh, the same one in every phase:
#   GH_ISSUES_FILE     when set, the open issues it lists instead of the pair below
#   GH_VIEW_FAILS      when set, `gh issue view` fails
#   GH_COMMENT_FAILS   when set, `gh issue comment` fails
case "$1" in
  issue)
    case "$2" in
      view)
        if [ -n "${GH_VIEW_FAILS:-}" ]; then exit 1; fi
        echo '{"number":1,"title":"Daemon crashes on startup","body":"When I start the splice daemon, it crashes with a segfault. This happens every time on Ubuntu 24.04 with the latest release."}'
        ;;
      list)
        if [ -n "${GH_ISSUES_FILE:-}" ]; then cat "$GH_ISSUES_FILE"; exit 0; fi
        echo '[{"number":2,"title":"Daemon crashes on startup","body":"When I start the splice daemon, it crashes with a segfault. This happens every time on Ubuntu 24.04 with the latest release!","labels":[]},{"number":3,"title":"Add dark mode to web UI","body":"Please add a dark theme for the web UI.","labels":[]}]'
        ;;
      comment)
        if [ -n "${GH_COMMENT_FAILS:-}" ]; then exit 1; fi
        shift 2
        body=""
        while [[ $# -gt 0 ]]; do
          case "$1" in
            --body) body="$2"; shift 2 ;;
            *) shift ;;
          esac
        done
        printf '%s' "$body" > "$GH_COMMENT_FILE"
        ;;
      edit)
        shift 2
        label=""
        while [[ $# -gt 0 ]]; do
          case "$1" in
            --add-label) label="$2"; shift 2 ;;
            *) shift ;;
          esac
        done
        printf '%s' "$label" > "$GH_LABEL_FILE"
        ;;
    esac
    ;;
  label)
    # potential-duplicate label does not exist in this fixture.
    echo '[]'
    ;;
esac
exit 0
GH
chmod +x "$tmpdir/bin/gh"
export PATH="$tmpdir/bin:$PATH"

# ---------------------------------------------------------------------------
# Phase 1: duplicate pair with comfortable headroom, distinct pair, scores, label.
# ---------------------------------------------------------------------------

mkdir -p "$tmpdir/phase1"

export GH_COMMENT_FILE="$tmpdir/phase1/comment.txt"
export GH_LABEL_FILE="$tmpdir/phase1/label.txt"

bash "$dir/find-duplicates.sh" 1

body="$(cat "$GH_COMMENT_FILE")"

if ! grep -q '#2' <<<"$body"; then
  echo "FAIL: expected duplicate candidate #2 in comment body" >&2
  echo "$body" >&2
  exit 1
fi

if ! grep -Eq 'score [0-9]+\.[0-9]+' <<<"$body"; then
  echo "FAIL: expected per-candidate scores in comment body" >&2
  echo "$body" >&2
  exit 1
fi

if grep -q '#3' <<<"$body"; then
  echo "FAIL: did not expect distinct candidate #3 in comment body" >&2
  echo "$body" >&2
  exit 1
fi

if [ -s "$GH_LABEL_FILE" ]; then
  echo "FAIL: label should not be added because potential-duplicate label does not exist" >&2
  cat "$GH_LABEL_FILE" >&2
  exit 1
fi

# ---------------------------------------------------------------------------
# Phase 2: payload above the 131,072-byte argv ceiling with a planted duplicate.
# ---------------------------------------------------------------------------

mkdir -p "$tmpdir/phase2"

bun - "$tmpdir/phase2/issues.json" <<'TS'
const targetTitle = "Daemon crashes on startup";
const targetBody = "When I start the splice daemon, it crashes with a segfault. This happens every time on Ubuntu 24.04 with the latest release.";

const issues: object[] = [];
// 199 realistic, distinct filler issues (~800 bytes each).
for (let i = 1; i < 200; i++) {
  if (i === 142) continue;
  const lorem = "Lorem ipsum dolor sit amet, consectetur adipiscing elit. ";
  issues.push({
    number: 1000 + i,
    title: `Filler issue ${i} about component behavior`,
    body:
      `This is a long description for issue ${i} that is intentionally unrelated to the daemon ` +
      `startup crash. It discusses configuration parsing, dependency resolution, logging output, ` +
      `and platform-specific behavior on various operating systems. ` +
      lorem.repeat(6) + `End of body for issue ${i}.`,
    labels: [],
  });
}
// Planted verbatim duplicate of the target (number 142, as specified in the plan).
issues.push({ number: 142, title: targetTitle, body: targetBody, labels: [] });

await Bun.write(Bun.argv[2]!, JSON.stringify(issues));
TS

bytes=$(wc -c < "$tmpdir/phase2/issues.json")
if [ "$bytes" -le 131072 ]; then
  echo "FAIL: payload shrank below argv ceiling (131072 bytes), got $bytes" >&2
  exit 1
fi

export GH_COMMENT_FILE="$tmpdir/phase2/comment.txt"
export GH_LABEL_FILE="$tmpdir/phase2/label.txt"
export GH_ISSUES_FILE="$tmpdir/phase2/issues.json"

bash "$dir/find-duplicates.sh" 1

body2="$(cat "$GH_COMMENT_FILE")"

if ! grep -q '#142' <<<"$body2"; then
  echo "FAIL: expected planted verbatim duplicate #142 in big-payload comment body" >&2
  echo "$body2" >&2
  exit 1
fi

if [ -s "$GH_LABEL_FILE" ]; then
  echo "FAIL: label should not be added in big-payload phase (potential-duplicate label does not exist)" >&2
  cat "$GH_LABEL_FILE" >&2
  exit 1
fi

# ---------------------------------------------------------------------------
# Red probes: verify the test is sensitive to broken thresholds / broken view.
# ---------------------------------------------------------------------------

probe_dir="$tmpdir/probes"
mkdir -p "$probe_dir"
cp "$dir/similarity.ts" "$probe_dir/similarity.ts"

# Probe 1: threshold 0.0 -> candidate #3 (distinct) also gets flagged.
cp "$dir/find-duplicates.sh" "$probe_dir/find-duplicates-threshold-0.sh"
sed -i 's/^SIMILARITY_THRESHOLD=0.8$/SIMILARITY_THRESHOLD=0.0/' "$probe_dir/find-duplicates-threshold-0.sh"
export GH_COMMENT_FILE="$probe_dir/comment-0.txt"
export GH_LABEL_FILE="$probe_dir/label-0.txt"
export GH_ISSUES_FILE=""
bash "$probe_dir/find-duplicates-threshold-0.sh" 1
probe_body="$(cat "$GH_COMMENT_FILE")"
if ! grep -q '#3' <<<"$probe_body"; then
  echo "FAIL: red probe threshold 0.0 did not flag distinct candidate #3" >&2
  echo "$probe_body" >&2
  exit 1
fi

# Probe 2: threshold 1.1 -> no candidate gets flagged (no comment file).
cp "$dir/find-duplicates.sh" "$probe_dir/find-duplicates-threshold-11.sh"
sed -i 's/^SIMILARITY_THRESHOLD=0.8$/SIMILARITY_THRESHOLD=1.1/' "$probe_dir/find-duplicates-threshold-11.sh"
export GH_COMMENT_FILE="$probe_dir/comment-11.txt"
export GH_LABEL_FILE="$probe_dir/label-11.txt"
bash "$probe_dir/find-duplicates-threshold-11.sh" 1
if [ -e "$GH_COMMENT_FILE" ]; then
  echo "FAIL: red probe threshold 1.1 should not have written a comment file" >&2
  exit 1
fi

# Probe 3: broken `gh issue view` -> no comment posted.
export GH_COMMENT_FILE="$probe_dir/comment-broken.txt"
export GH_LABEL_FILE="$probe_dir/label-broken.txt"
GH_VIEW_FAILS=1 bash "$dir/find-duplicates.sh" 1
if [ -e "$GH_COMMENT_FILE" ]; then
  echo "FAIL: red probe broken view should not have written a comment file" >&2
  exit 1
fi

# A comment that did not go through is warned about and never reported as posted.
GH_COMMENT_FAILS=1 bash "$dir/find-duplicates.sh" 1 2> "$tmpdir/comment-fails.err"
if ! grep -q 'failed to comment on issue #1' "$tmpdir/comment-fails.err" || grep -q 'comment posted' "$tmpdir/comment-fails.err"; then
  echo "FAIL: a failed comment must be warned about and not reported as posted" >&2
  cat "$tmpdir/comment-fails.err" >&2
  exit 1
fi

echo "PASS: duplicate candidate scored >= threshold, distinct candidate < threshold, scores present, big-payload duplicate detected, red probes sensitive, failed comment not claimed"