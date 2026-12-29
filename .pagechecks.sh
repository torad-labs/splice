# Builds the jar once, then runs each folder of page checks and reports its result and time.
bun install --frozen-lockfile >/dev/null 2>&1; bunx playwright install chromium >/dev/null 2>&1
./gradlew --console=plain -q :app:shadowJar || exit 1
mkdir -p out-checks
for d in ${1:-$(ls -d .campaign/checks/*/)}; do n=$(basename $d); s=$(date +%s)
  SPLICE_CHECK_NO_BUILD=1 bun test --reporter=junit --reporter-outfile=out-checks/$n.xml ./$d >out-checks/$n.log 2>&1; c=$?
  echo "$n exit=$c $(( $(date +%s) - s ))s $(grep -E '^ *[0-9]+ (pass|fail|skip)$' out-checks/$n.log | tr -s ' \n' ' ')"
done
