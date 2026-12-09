#!/bin/bash
# Per-conjunct evidence for the LithosDex V2 settlement logic and chained-order contracts.
#
# For each run below, revert its conjuncts (mutations.pl), run the spec holding the negatives they
# guard, record every property that failed with the clue naming its negative, and restore the
# contracts. A loosened conjunct can only let a negative sign, so a failing property's clue names
# the negative that conjunct alone guarded. A run that fails nothing means another check still
# refuses every negative it was paired with.
#
# Usage, from the repository root:   bash scripts/ld2-conjunct-evidence/run.sh <outputDir> [runId...]
set -u
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
OUT=${1:?usage: run.sh <outputDir> [runId...]}
shift
mkdir -p "$OUT"
DIR="$ROOT/lithos-lib/src/main/resources/lithosdex"
KEEP=$(mktemp -d)
cp "$DIR/LD2_SettlementLogic.ergo" "$DIR/LD2_ChainOrder.ergo" "$DIR/LD2_Settlement.ergo" "$KEEP/"
restore() { cp "$KEEP/LD2_SettlementLogic.ergo" "$KEEP/LD2_ChainOrder.ergo" "$KEEP/LD2_Settlement.ergo" "$DIR/"; }
trap restore EXIT

CHAIN=contracts.specs.lithosdex.LD2ChainSpec
LOGIC=contracts.specs.lithosdex.LD2SettlementLogicSpec
SINGLETON=contracts.specs.lithosdex.LD2SettlementSingletonSpec

# run id | mutations | spec
RUNS="
succOk|L-succOk|$CHAIN
offPairAuction|L-offPairAuction|$CHAIN
succOk+offPairAuction|L-succOk+L-offPairAuction|$CHAIN
paidBack|L-paidBack|$CHAIN
named|L-named|$CHAIN
surplusIds|L-surplusIds|$CHAIN
ergPaid|L-ergPaid|$CHAIN
rollOwed|L-rollOwed|$CHAIN
auctions|L-auctions|$CHAIN
maxDrop|L-maxDrop|$CHAIN
holdsShares|L-holdsShares|$CHAIN
sSigned|L-sSigned|$CHAIN
distinctSurplus|L-distinctSurplus|$CHAIN
hopRecord|L-hopRecord|$CHAIN
exactHoldings|C-exactHoldings|$CHAIN
hopRecord+exactHoldings|L-hopRecord+C-exactHoldings|$CHAIN
distinctPath|C-distinctPath|$CHAIN
exitCancel|C-exitCancel|$CHAIN
exitAmount|C-exitAmount|$CHAIN
exitTag|C-exitTag|$CHAIN
exitTokens|C-exitTokens|$CHAIN
exitExpiry|C-exitExpiry|$CHAIN
initChain|L-initChain|$LOGIC
initSurplus|L-initSurplus|$LOGIC
initHeight|L-initHeight|$LOGIC
batchHeight|L-batchHeight|$LOGIC
plainRefuses|L-plainRefuses|$CHAIN
plainDeposit|L-plainDeposit|$CHAIN
plainRefuses+plainDeposit|L-plainRefuses+L-plainDeposit|$CHAIN
opKnown|G-opKnown|$SINGLETON
"

SUMMARY="$OUT/summary.txt"
: > "$SUMMARY"
cd "$ROOT"
echo "$RUNS" | while IFS='|' read -r id muts spec; do
  [ -z "$id" ] && continue
  if [ $# -gt 0 ] && ! printf '%s\n' "$@" | grep -qx "$id"; then continue; fi
  restore
  log="$OUT/$id.log"
  if ! perl "$HERE/mutations.pl" "$DIR" "$muts" > "$log" 2>&1; then
    echo "$id: MUTATION NOT APPLIED: $(tail -1 "$log")" >> "$SUMMARY"
    continue
  fi
  java -Xmx3G "-Dsbt.boot.directory=project/.sbt-boot" "-Dsbt.global.base=project/.sbt-global" \
    "-Dsbt.server.autostart=false" "-Dsbt.log.noformat=true" \
    -jar "C:/Program Files (x86)/sbt/bin/sbt-launch.jar" "testOnly $spec" >> "$log" 2>&1
  result=$(grep -E "Tests: succeeded" "$log" | tail -1 | sed 's/^\[info\] //')
  flipped=$(grep -A1 -E "\*\*\* FAILED \*\*\*" "$log" | grep -vE "FAILED|^--" | sed 's/^\[info\]   //' | paste -sd ';' -)
  echo "$id [$muts]: ${result:-NO RESULT}${flipped:+ | flipped: $flipped}" >> "$SUMMARY"
done
restore
cmp -s "$KEEP/LD2_SettlementLogic.ergo" "$DIR/LD2_SettlementLogic.ergo" &&
  cmp -s "$KEEP/LD2_ChainOrder.ergo" "$DIR/LD2_ChainOrder.ergo" &&
  cmp -s "$KEEP/LD2_Settlement.ergo" "$DIR/LD2_Settlement.ergo" && echo "contracts restored" >> "$SUMMARY"
trap - EXIT
rm -rf "$KEEP"
cat "$SUMMARY"
