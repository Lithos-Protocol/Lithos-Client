#!/bin/bash
# Per-check evidence for the chained-order routing fee in LD2_SettlementLogic.
#
# Each run reverts one check (routing-fee.pl), runs LD2ChainSpec, records every property that failed
# and restores the source. A failing negative names what the reverted check alone guarded; a failing
# positive shows the check is needed for valid spends to sign. The control run reverts nothing.
#
# Usage, from the repository root:   bash scripts/ld2-conjunct-evidence/routing-fee.sh <outputDir> [runId...]
set -u
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
OUT=${1:?usage: routing-fee.sh <outputDir> [runId...]}
shift
mkdir -p "$OUT"
FILE="lithos-lib/src/main/resources/lithosdex/LD2_SettlementLogic.ergo"
KEEP=$(mktemp)
cd "$ROOT"
cp "$FILE" "$KEEP"
restore() { cp "$KEEP" "$ROOT/$FILE"; }
trap restore EXIT

RUNS="control W-allLegs F-negative F-divisor S-high S-low G-holdback G-advances G-fraction R-legacy R-v2
L-slope L-floor L-part L-reversed T-rollup C-rollupAdvance D-maxDrop"

SUMMARY="$OUT/summary.txt"
: > "$SUMMARY"
for id in $RUNS; do
  if [ $# -gt 0 ] && ! printf '%s\n' "$@" | grep -qx -- "$id"; then continue; fi
  restore
  log="$OUT/$id.log"
  : > "$log"
  if [ "$id" != control ] && ! perl "$HERE/routing-fee.pl" "$ROOT" "$id" > "$log" 2>&1; then
    echo "$id: REVERT NOT APPLIED: $(tail -1 "$log")" >> "$SUMMARY"
    continue
  fi
  timeout 1500 java -Xmx3G -Dfile.encoding=UTF-8 "-Dsbt.boot.directory=project/.sbt-boot" "-Dsbt.global.base=project/.sbt-global" \
    "-Dsbt.server.autostart=false" "-Dsbt.log.noformat=true" \
    -jar "C:/Program Files (x86)/sbt/bin/sbt-launch.jar" "testOnly contracts.specs.lithosdex.LD2ChainSpec" >> "$log" 2>&1
  result=$(grep -E "Tests: succeeded" "$log" | tail -1 | sed 's/^\[info\] //')
  failed=$(grep -A1 -E "\*\*\* FAILED \*\*\*" "$log" | grep -v '^--' | sed -E 's/^\[info\] *-? *//; s/ \*\*\* FAILED \*\*\*.*//' | cut -c1-160 | paste -sd '~' - | sed 's/~/ => /g')
  echo "$id: ${result:-NO RESULT}${failed:+ | $failed}" >> "$SUMMARY"
done
restore
cmp -s "$KEEP" "$ROOT/$FILE" && echo "source restored" >> "$SUMMARY"
trap - EXIT
rm -f "$KEEP"
cat "$SUMMARY"
