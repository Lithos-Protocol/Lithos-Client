#!/bin/bash
# Per-conjunct and per-fix evidence for the LithosDex V2 third audit: pool deletion, limit orders,
# Mew venues and the client fixes.
#
# Each run reverts its ids (pass3.pl), runs the spec holding the properties they guard, records
# every property that failed, and restores the sources. A failing negative names what the reverted
# check alone guarded; a failing positive shows the check is needed for valid spends to sign. A run
# that fails nothing means another check still refuses every negative it was paired with.
#
# Usage, from the repository root:   bash scripts/ld2-conjunct-evidence/pass3.sh <outputDir> [runId...]
set -u
HERE=$(cd "$(dirname "$0")" && pwd)
ROOT=$(cd "$HERE/../.." && pwd)
OUT=${1:?usage: pass3.sh <outputDir> [runId...]}
shift
mkdir -p "$OUT"
FILES="lithos-lib/src/main/resources/lithosdex/LD2_FRLiquidity.ergo
lithos-lib/src/main/resources/lithosdex/LD2_Vault.ergo
lithos-lib/src/main/resources/lithosdex/LD2_StreamOrder.ergo
lithos-lib/src/main/resources/lithosdex/LD2_SettlementLogic.ergo
app/transactions/batching/lithosdex/LD2ExternalOrders.scala
lithos-lib/src/main/scala/lithosdex/v2/LD2SettlementBuilder.scala"
KEEP=$(mktemp -d)
cd "$ROOT"
for f in $FILES; do mkdir -p "$KEEP/$(dirname "$f")"; cp "$f" "$KEEP/$f"; done
restore() { for f in $FILES; do cp "$KEEP/$f" "$ROOT/$f"; done; }
trap restore EXIT

FRL=contracts.specs.lithosdex.LD2FullRangeLiquiditySpec
LIMIT=contracts.specs.lithosdex.LD2LimitOrderSpec
MEW=contracts.specs.lithosdex.LD2MewVenueSpec
STEP2=transactions.batching.lithosdex.LD2Step2Spec
LOGIC=contracts.specs.lithosdex.LD2SettlementLogicSpec

# run id | ids | spec
RUNS="
P-lastRedeem|P-lastRedeem|$FRL
P-closeErg|P-closeErg|$FRL
P-closeX|P-closeX|$FRL
P-closeY|P-closeY|$FRL
P-closeYVault|P-closeYVault|$FRL
P-provBurn|P-provBurn|$FRL
P-poolBurn|P-poolBurn|$FRL
V-poolBurn|V-poolBurn|$FRL
P+V-poolBurn|P-poolBurn+V-poolBurn|$FRL
V-closeOp|V-closeOp|$FRL
S-floor|S-floor|$LIMIT
S-minFill|S-minFill|$LIMIT
S-keepsRest|S-keepsRest|$LIMIT
L-soldBy|L-soldBy|$LIMIT
L-mewOp|L-mewOp|$LOGIC
L-onePerTx|L-onePerTx|$MEW
L-mewFee|L-mewFee|$LOGIC
X-buyLitSizing|X-buyLitSizing|$LIMIT
X-ordersKept|X-ordersKept|$STEP2
"

SUMMARY="$OUT/summary.txt"
: > "$SUMMARY"
echo "$RUNS" | while IFS='|' read -r id ids spec; do
  [ -z "$id" ] && continue
  if [ $# -gt 0 ] && ! printf '%s\n' "$@" | grep -qx "$id"; then continue; fi
  restore
  log="$OUT/$id.log"
  if ! perl "$HERE/pass3.pl" "$ROOT" "$ids" > "$log" 2>&1; then
    echo "$id: REVERT NOT APPLIED: $(tail -1 "$log")" >> "$SUMMARY"
    continue
  fi
  timeout 1500 java -Xmx3G "-Dsbt.boot.directory=project/.sbt-boot" "-Dsbt.global.base=project/.sbt-global" \
    "-Dsbt.server.autostart=false" "-Dsbt.log.noformat=true" \
    -jar "C:/Program Files (x86)/sbt/bin/sbt-launch.jar" "testOnly $spec" >> "$log" 2>&1
  code=$?
  result=$(grep -E "Tests: succeeded" "$log" | tail -1 | sed 's/^\[info\] //')
  failed=$(grep -B0 -E "\*\*\* FAILED \*\*\*" "$log" | sed -E 's/^\[info\] *- //; s/ \*\*\* FAILED \*\*\*.*//' | paste -sd ';' -)
  compile=$(grep -m1 -E "^\[error\]" "$log")
  if [ $code -eq 124 ]; then result="did not finish within 1500 s"; fi
  echo "$id [$ids]: ${result:-NO RESULT}${failed:+ | failed: $failed}${compile:+ | first error: $compile}" >> "$SUMMARY"
done
restore
same=yes
for f in $FILES; do cmp -s "$KEEP/$f" "$ROOT/$f" || same=no; done
[ "$same" = yes ] && echo "sources restored" >> "$SUMMARY"
trap - EXIT
rm -rf "$KEEP"
cat "$SUMMARY"
