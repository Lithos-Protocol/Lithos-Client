# LithosDex V2 Code Review Issues

- **Date:** 2026-12-04
- **Branch:** `LithosDex-v2`
- **Reviewed range:** `60153409..79ba7f8b` (all Part 1 ErgoScript contracts, `lithos-lib` V2 modules, and `app/` client/candidate integration), with line references matching the post-styling pass.
- **Scope note:** No functionality was changed during the styling pass. All 400 tests across 23 verification suites passed with byte-for-byte identical transaction sizes and evaluator costs.

## Summary

| ID | Severity | Area | Summary | Location |
|---|---|---|---|---|
| V2-01 | **High (Security)** | ErgoScript (`Op 3`) | Unauthenticated peer positions in `LD2_ArbClose` allow rebate dilution toward zero | `lithos-lib/src/main/resources/lithosdex/LD2_ArbClose.ergo:124-187` |
| V2-02 | **High (Security)** | ErgoScript (`Op 2`) | `ContinueCustomer` does not verify producer co-spend authorization | `lithos-lib/src/main/resources/lithosdex/LD2_ProtectedSwap.ergo:121-130` |
| V2-03 | **Medium (Bug)** | Off-chain custody | Manual `LD2Custody.refresh` fails when `Fee < bounty < Fee + UTXO.MIN_CHANGE` | `lithos-lib/src/main/scala/lithosdex/v2/LD2Custody.scala:373-386` |
| V2-04 | **Medium (DoS / Bug)** | Discovery & maintenance | `v2Positions` 16-box `Desc` scan is dust-DoSable, starves aged CL refresh, and lacks caching/error isolation | `app/api/LDPoolIndex.scala:139-155`, `app/transactions/engine/execution/LD2Execution.scala:368-378` |
| V2-05 | **Medium (Bug)** | Mint refund | `LD2Execution.finishMint(..., refund = true)` checks `owner` tree instead of `refund` key and rejects non-UTF-8 metadata | `app/transactions/engine/execution/LD2Execution.scala:315-326` |
| V2-06 | **Medium (Bug)** | Direct swap adapter | `DexPoolExecution.swapV2Hub` / `swapV2Position` sign at `parent.getHeight` instead of upcoming height (and are unwired) | `app/transactions/engine/execution/DexPoolExecution.scala:53-98` |
| V2-07 | **Low (Operational)** | Candidate flush | `CandidateBuilder` caps V2 flush ask at 1s while `LD2CandidateFlush` uses full `Batcher.buildBudgetMs` | `app/mining/CandidateBuilder.scala:528-533`, `app/tasks/StartMiningServer.scala:142` |
| V2-08 | **Low (Concurrency / Gaps)** | Candidate arb | `LD2ArbSource` hold-vs-deadline race, non-`@volatile` cache, one-sided (`soldLit = true`) search, and missing `withNodeMinimums` | `app/transactions/batching/lithosdex/LD2ArbSource.scala:52,149-208` |
| V2-09 | **Low (Edge case)** | Public router | `LD2Routes.select` treats empty single-sided CL leg (`reserveOut == 0`) as `Long.MaxValue` cap | `lithos-lib/src/main/scala/lithosdex/v2/LD2Routes.scala:36-41` |
| V2-10 | **Low (Hardening)** | Contracts & client | Defensive checks in `LD2_ArbClose`, empty-string `requireBigInt`, missing returned box IDs, provision refresh builder, and brittle beacon output index | Multiple (see details below) |

---

## High Severity (Security)

### V2-01 · Unauthenticated peer positions in `LD2_ArbClose` allow LP rebate dilution

- **Location:** `lithos-lib/src/main/resources/lithosdex/LD2_ArbClose.ergo` lines 124–187
- **Finding:** When `LD2_ArbClose` folds over `lotMembers` (`CTX(20)`), it checks `memberInBox.tokens(0) == memberOutBox.tokens(0)`, `memberInBox.propositionBytes == memberOutBox.propositionBytes`, `CTX(0) == 3`, and `CTX(20) == lotMembers`, then reads `memberPolicy`, `memberPendingRent`, and `memberOffsets` directly from `memberInBox`. It never verifies that `memberInBox` is guarded by an authentic V2 hub or CL guard script.
- **Attack trace:**
  1. Suppose a victim V2 hub has a profitable arbitrage opportunity against the V1 venue (for example, selling 100 LIT from the hub for a large surplus, 60% of which belongs to the LP as pending ERG rebate).
  2. A malicious producer includes a fake peer box `memberInBox` guarded by P2PK or `sigmaProp(true)` holding 2 units of any arbitrary 32-byte token and forged registers (with `lpRebateBps = 0` and an arbitrarily low `requiredBaseProceeds`).
  3. The fake peer supplies an extra `lot_fake` of producer-owned LIT into the same V1 venue spend. Because of AMM price impact, selling `lot_victim + lot_fake` lowers the venue's average price (`netProceeds / totalLotSize`) down toward `requiredBaseProceeds / lot_victim`.
  4. `apportionedProceeds` for the victim drops to roughly `requiredBaseProceeds`, driving the victim's `surplusProceeds` and `lpRebate` toward zero while the fake peer absorbs the surplus.
  5. The producer can then unwind `lot_fake` against the V1 venue in the very next transaction of the same block (paying only 2× venue fee on `lot_fake` to capture the victim LP's rebate).
- **Recommended fix:** Pin the authentic V2 hub guard hash and CL guard hash into `LD2_ArbClose` (requiring every `memberInBox` to match one of those hashes — or for hub, `CONST_POOL_NFT` + hub guard, and for CL, CL guard), validate peer `memberPolicy(1)` bounds, and verify peer successors transition to `Closed` (or bind a sealed roster hash).

### V2-02 · `ContinueCustomer` (Op 2) lacks producer co-spend authorization

- **Location:** `lithos-lib/src/main/resources/lithosdex/LD2_ProtectedSwap.ergo` lines 121–130
- **Finding:** On Op 1 (`CONST_OPEN == true`, lines 101–103) and Op 3 (`LD2_ArbClose`, lines 83–85), the contract requires at least one distinct input matching `nextProducerHash` (`producerCoSpent` / `producerAuthorized`). On Op 2 (`CONST_OPEN == false`, `ContinueCustomer`), lines 121–130 check `sessionMeta(0) == HEIGHT && sessionMeta(1) == 1L && producerHash.size == 32` and the proven parent anchor, but omit the producer co-spend check entirely.
- **Impact:** If an `Active` session box is ever observable in a same-height mempool or candidate race, an unauthorized spender can execute Op 2 continuations at the protected Lithos fee tier (bypassing public surge) or execute zero-amount no-op spends without the producer's key.
- **Related Milestone 3 note:** On Op 1 (`LD2_ProtectedSwap.ergo:89,106`), `openerBox` (`CTX(14)`) is currently checked only for `openerBox.id != SELF.id`. Ensure the Milestone 3 order-consumer work binds opener provenance, bid escrow, and priority-fill rules before production pinning.
- **Recommended fix:** Add `INPUTS.exists { (inputBox: Box) => inputBox.id != SELF.id && blake2b256(inputBox.propositionBytes) == producerHash }` to the `CONST_OPEN == false` branch of `LD2_ProtectedSwap.ergo`.

---

## Medium Severity (Functional & DoS)

### V2-03 · Manual `LD2Custody.refresh` fails for intermediate rent bounties

- **Location:** `lithos-lib/src/main/scala/lithosdex/v2/LD2Custody.scala` lines 373–386
- **Finding:** `LD2Custody.refresh` sets `bountyNanoErg = math.min(rentBuffer - minRent, MaxBounty)` and `Plan.erg = math.max(MinerFee - bountyNanoErg, 0L)`.
- **Failure trace:** When `MinerFee < bountyNanoErg < MinerFee + UTXO.MIN_CHANGE` (for example, `rentBuffer - minRent = 1,000,001` nanoERG), `Plan.erg` evaluates to `0L`, so `LD2Execution.reserveSignAndBroadcast` supplies zero wallet funding inputs. `TxBuilder.buildTx(MinerFee, change)` then leaves `bountyNanoErg - MinerFee` (`1` nanoERG) as change, which is below Ergo's minimum box value and fails transaction building.
- **Context:** `LD2Execution.maintain` avoids this by filtering `rent - floor >= minerFee + UTXO.MIN_CHANGE`, but manual `POST /dex/v2/hub/refresh` and `POST /dex/v2/positions/:positionId/refresh` hit `LD2Custody.refresh` directly.
- **Recommended fix:** Either cap `bountyNanoErg` to `MinerFee` when `MinerFee < bountyNanoErg && bountyNanoErg < MinerFee + UTXO.MIN_CHANGE` (exact zero-change self-funded refresh), or reserve wallet funding so change is at least `UTXO.MIN_CHANGE`.

### V2-04 · CL discovery (`LDPoolIndex.v2Positions`) dust-DoS, aged-refresh starvation, and uncached RPC fan-out

- **Locations:** `app/api/LDPoolIndex.scala` lines 139–155; `app/transactions/engine/execution/LD2Execution.scala` lines 368–378
- **Findings:**
  1. **Guard-address dust DoS:** `v2Positions` fetches only the newest 16 unspent boxes (`Paging(0, 17)`, `SortDirection.Desc`) at the shared CL guard address. Because anyone can send dust boxes to a public ErgoTree address, 16 dust boxes (~0.016 ERG total) push all genuine CL positions off the first page, breaking `/dex/v2/pools`, auto-routed `/dex/v2/swap`, and scheduled CL refresh (`truncated = true`, 0 positions returned).
  2. **Aged-position refresh starvation:** Even without an attacker, boxes eligible for 2-year renewal (525,601+ blocks old) sit at the *oldest* end of the `Desc` index and will never be returned by `v2Positions` once more than 16 CL positions exist, preventing `LD2Execution.maintain(..., refresh = true)` from ever renewing them.
  3. **Uncached per-box RPCs and fail-all `.get`:** `LDDeployments.verifyV2Position` performs up to 2 node HTTP calls per candidate box (up to 33 calls per request) with no mint-provenance cache (even though confirmed mint provenance is immutable!), and calling `.get` inside `.filter` causes a single box lookup error to fail the entire scan.
  4. **Dead `.distinct`:** `LD2Swaps.Pool` is a `final class` without value equality, so `.distinct` on line 152 uses reference equality and does nothing.
- **Recommended fix:** Cache confirmed CL mint-provenance verdicts by `positionTokenId` (matching V1's `verdicts` cache in `LDPoolIndex`), filter out obviously malformed boxes before querying the node, isolate per-box verification failures, track verified CL positions in a background index (or scan `SortDirection.Asc` for refresh sweeps), and deduplicate by `positionTokenId`.

### V2-05 · `LD2Execution.finishMint(..., refund = true)` validates the wrong key and depends on UTF-8 metadata

- **Location:** `app/transactions/engine/execution/LD2Execution.scala` lines 315–326
- **Finding:** `LD2_CLMint.ergo` stores `(ownerScriptBytes, refundProp)` in `R7` and evaluates `R7._2` (`refundProp`) on Op 1 (refund). However, `LD2Execution.finishMint` checks `wallet.signableTrees(mintTerms.owner.ergoTreeHex)` (`R7._1`), and unconditionally invokes `LD2Genesis.clTerms(clContracts, requestBox)` first, which throws if `R8` metadata is not valid UTF-8.
- **Impact:** A mint request created with a distinct refund key vs. owner script (or with non-UTF-8 raw EIP-4 bytes) will be misclassified or blocked from refunding through `/dex/v2/positions/mint/:requestId/refund`.
- **Recommended fix:** Parse `R7` directly on the refund path without requiring UTF-8 decoding of `R8`, and verify that `wallet` can sign `R7._2` (`refundProp`).

### V2-06 · `DexPoolExecution.swapV2Hub` / `swapV2Position` sign at confirmed height instead of upcoming height

- **Location:** `app/transactions/engine/execution/DexPoolExecution.scala` lines 53–98
- **Finding:** Unlike `LD2Execution.withUpcomingContext` (which wraps contexts in `LD2CandidateContext.upcoming` so `ctx.getHeight == parentHeight + 1`), `DexPoolExecution.executeV2DirectSwap` runs directly on `parent`'s `BlockchainContext`. After a confirmed protected close (`pool.session.head == parentHeight`), it rejects public swaps until another block is mined. Additionally, neither `swapV2Hub` nor `swapV2Position` is currently wired to any caller or route.
- **Recommended fix:** Wrap `ctx` with `LD2CandidateContext.upcoming(ctx, wallet.p2pk.getPublicKeyGE)` if these adapters are retained, or remove them if `LD2Execution.swap` supersedes them.

---

## Low Severity (Operational, Concurrency & Hardening)

### V2-07 · Mismatched candidate flush ask timeout vs. actor build budget

- **Locations:** `app/mining/CandidateBuilder.scala` lines 528–533; `app/tasks/StartMiningServer.scala` lines 137–146
- **Finding:** `CandidateBuilder` caps the ask timeout for `lithosdexV2Flush` at `min(sourceDeadlineMs, 1000ms)`, while `StartMiningServer` constructs `LD2CandidateFlush` with `Batcher.buildBudgetMs(config)` (up to 75% of `blockTxTimeout`). A slow flush build can continue working past the 1s collection timeout after `CandidateBuilder` has already marked it late.
- **Recommended fix:** Pass `math.min(Batcher.buildBudgetMs(config), 1000L)` (or a dedicated capped budget) to `LD2CandidateFlush`.

### V2-08 · `LD2ArbSource` deadline hold race, cache visibility, and pilot limitations

- **Location:** `app/transactions/batching/lithosdex/LD2ArbSource.scala` lines 41, 52, 149–208
- **Findings:**
  1. **Hold-then-drop race (lines 203–207):** If `until` expires after `allocation.holdForCandidate(until.timeLeft)` succeeds and before `Some(readyBundle).filter(_ => until.hasTimeLeft())`, the method returns `None` while the producer UTXO remains held for the candidate (`finally allocation.release()` is a no-op once held). Either return `Some(readyBundle)` once held or check remaining margin before calling `holdForCandidate`.
  2. **Non-`@volatile` `cachedBundle` (line 52):** `cachedBundle` is a plain `var` mutated across worker executions; marking it `@volatile` ensures safe cross-thread publication.
  3. **One-directional search & missing checks (lines 149–164, 188–200):** `LD2ArbSource` currently only checks `soldLit = true` (selling hub LIT for V1 ERG), does not verify `legacyPool.simSwap(...).isExecutable` before reading `.amountOut`, and does not pass the signed tx through `Batcher.withNodeMinimums` (unlike `LD2CandidateFlush`).
  4. **Compiler warning (line 41):** `private final case class PreparedSnapshot` inside class `LD2ArbSource` triggers a Scala 2.12 unchecked-outer warning; moving it to the companion object eliminates the warning.

### V2-09 · `LD2Routes.select` maps an empty CL output side to `Long.MaxValue`

- **Location:** `lithos-lib/src/main/scala/lithosdex/v2/LD2Routes.scala` lines 36–41
- **Finding:** For a single-sided CL position with `availableOut == 0`, `swapFor(0L, ...)` returns `None`, which `.fold(Long.MaxValue)(_.amountIn)` converts into `Long.MaxValue` instead of `0L`. Because `pool.quote` returns `None` on each iteration this does not cause a wrong route, but it wastes chunk evaluations; distinguishing `availableOut <= 0L => 0L` makes intent and bounds cleaner.

### V2-10 · Additional hardening & API consistency items

- **`LD2_ArbClose.ergo` defensive checks & hardcoded fee:** Unlike Ops 0–2, `LD2_ArbClose.ergo` does not explicitly assert `sessionMeta.size == 3`, `lockedLpShares >= 0L`, `pendingAndRent(0..1) >= 0L`, rent buffer floors, or CL `virtualOffsets` bounds, and requires `feeOutputBox.value == CONST_MINER_FEE` (exact `Parameters.MinFee`) on ERG-proceeds closes.
- **Empty string in `LD2Execution.requireBigInt`:** `app/transactions/engine/execution/LD2Execution.scala:516-520` checks `rawDigits.length <= 40 && rawDigits.forall(_.isDigit)`, which accepts `""` and falls through to `BigInt("")` throwing `NumberFormatException("Zero length BigInteger")` (still mapped to HTTP 400 via `IllegalArgumentException`, but checking `rawDigits.nonEmpty` gives a cleaner error message). Also consider capping JSON array length on `"fees"` / `"policy"` before mapping.
- **Incomplete returned box IDs on V2 write responses:** `LD2Execution.hubOperation` and `positionOperation` return named successor box IDs for `deposit`, `resize`, `claim`, and `mint`, but omit `poolBoxId` / `vaultBoxId` on `flush`, `refresh`, `redeem`, and CL `resize`/`configure`/`sweep`/`refresh`, despite `docs/LITHOSDEX_V2_PART1.md` advising clients to chain off returned box IDs.
- **No off-chain renewal builder/scheduler for V2 provisions (`LD2_Provision_3Y`):** Hub and CL pool renewal are wired into `LD2Custody.refresh` and `LD2Execution.maintain`, but no builder or scheduler exists yet for renewing aged V2 hub provision boxes after 788,400 blocks.
- **Fragile beacon output indexing in `CandidateTxBuilder.buildGenesis`:** `app/mining/CandidateTxBuilder.scala:299` extracts `beaconOutput` via `sTx.getOutputsToSpend.get(sTx.getOutputsToSpend.size() - 1)`, which implicitly relies on `buildTx(0, ...)` never appending a fee or change box after `proofOfSpend`. Matching the gate script / collateral token (or indexing `trailing.size`) would be more resilient.
