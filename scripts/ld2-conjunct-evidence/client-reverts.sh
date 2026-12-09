#!/bin/bash
# Revert each client fix of the LithosDex V2 second audit alone, run the spec holding its regression,
# record what failed, and restore the sources. A fix whose regression still passes with the fix
# reverted is not shown to be needed by that test.
#
# Usage, from the repository root:   bash scripts/ld2-conjunct-evidence/client-reverts.sh <outputDir> [revertId...]
set -u
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
OUT=${1:?usage: client-reverts.sh <outputDir> [revertId...]}
shift
mkdir -p "$OUT"
FILES="app/transactions/batching/lithosdex/LD2ArbSource.scala
app/transactions/batching/lithosdex/LD2FeeCollection.scala
app/transactions/batching/lithosdex/LD2OrderDiscovery.scala
lithos-lib/src/main/scala/lithosdex/v2/LD2Chains.scala
lithos-lib/src/main/scala/lithosdex/v2/LD2ChainPlanner.scala
lithos-lib/src/main/scala/lithosdex/v2/LD2Settlement.scala"
KEEP=$(mktemp -d)
cd "$ROOT"
for f in $FILES; do mkdir -p "$KEEP/$(dirname "$f")"; cp "$f" "$KEEP/$f"; done
restore() { for f in $FILES; do cp "$KEEP/$f" "$ROOT/$f"; done; }
trap restore EXIT

APP=transactions.batching.lithosdex.LD2ChainAppSpec
ARB=transactions.batching.lithosdex.LD2ArbSourceSpec
CHAIN=contracts.specs.lithosdex.LD2ChainSpec

# revert id | spec | seconds before the run counts as not finishing
RUNS="
K4-everyHop|$APP|900
K4-root|$APP|900
K6-window|$APP|900
K6-height|$APP|900
K6-refuse|$APP|900
K2-signs|$APP|900
K5-rank|$APP|900
K5-known|$APP|900
K7-groups|$ARB|900
K3-mempool|$APP|900
K8-minLeg|$APP|900
K9-feeKeep|$APP|900
K9-auctionKeep|$APP|900
K9-paging|$APP|900
K1-amounts|$CHAIN|900
K8-steps|$APP|1500
"

SUMMARY="$OUT/summary.txt"
: > "$SUMMARY"
echo "$RUNS" | while IFS='|' read -r id spec limit; do
  [ -z "$id" ] && continue
  if [ $# -gt 0 ] && ! printf '%s\n' "$@" | grep -qx "$id"; then continue; fi
  restore
  log="$OUT/$id.log"
  if [ "$id" = "K3-mempool" ]; then
    # The mempool read as it was before the first pass: one window of 64 outputs in transaction order.
    git show HEAD:app/transactions/batching/lithosdex/LD2OrderDiscovery.scala > app/transactions/batching/lithosdex/LD2OrderDiscovery.scala
    echo "reverted K3-mempool: LD2OrderDiscovery as committed" > "$log"
  elif ! perl "$HERE/client-reverts.pl" "$ROOT" "$id" > "$log" 2>&1; then
    echo "$id: REVERT NOT APPLIED: $(tail -1 "$log")" >> "$SUMMARY"
    continue
  fi
  timeout "$limit" java -Xmx3G "-Dsbt.boot.directory=project/.sbt-boot" "-Dsbt.global.base=project/.sbt-global" \
    "-Dsbt.server.autostart=false" "-Dsbt.log.noformat=true" \
    -jar "C:/Program Files (x86)/sbt/bin/sbt-launch.jar" "testOnly $spec" >> "$log" 2>&1
  code=$?
  result=$(grep -E "Tests: succeeded" "$log" | tail -1 | sed 's/^\[info\] //')
  failed=$(grep -A1 -E "\*\*\* FAILED \*\*\*" "$log" | grep -vE "^--" | sed 's/^\[info\] *//' | paste -sd ' ' -)
  compile=$(grep -m1 -E "^\[error\]" "$log")
  if [ $code -eq 124 ]; then result="did not finish within ${limit} s"; fi
  echo "$id: ${result:-NO RESULT}${failed:+ | $failed}${compile:+ | first error: $compile}" >> "$SUMMARY"
done
restore
same=yes
for f in $FILES; do cmp -s "$KEEP/$f" "$ROOT/$f" || same=no; done
[ "$same" = yes ] && echo "sources restored" >> "$SUMMARY"
trap - EXIT
rm -rf "$KEEP"
cat "$SUMMARY"
