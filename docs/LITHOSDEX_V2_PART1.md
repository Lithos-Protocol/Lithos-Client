# LithosDex V2 ERG/LIT implementation record

Branch `LithosDex-v2`, based on `60153409`. The offline pool milestone covers public swaps (Op 0), liquidity and owner operations (Op 4), and renewal (Op 5). Supplying a protected configuration to `LD2Contracts` also pins open (Op 1), continuation (Op 2), and atomic close (Op 3). The offline custody contract set still supports rejecting pins for those three operations.

## Wire format

X is nanoERG and Y is raw LIT. Spot price is raw Y per raw X. Both box types hold `value = realX + pendingX + rentBuffer`. Their LIT balance is `realY + pendingY`. Swaps preserve the rent buffer and count neither the buffer nor pending fees as tradable liquidity. A CL box omits LIT exactly when its total LIT balance is zero.

| Field | Hub | CL position |
|---|---|---|
| Tokens | Singleton pool NFT, LIT balance, remaining provision supply, in that order | Two units of position token, followed by optional LIT |
| R4 | `Long` locked LP. Live supply is `Long.MaxValue - R4` with a floor of 1,000,000 shares | `Coll[Long]` of six fields `[publicNum, lithosNum, externalBps, firstFeeLpBps, arbRebateBps, minRentReserve]` |
| R5 | `Coll[Long]` of nine fields `[publicNum, lithosNum, externalBps, cowShareBps, firstFeeLpBps, arbRebateBps, surgeSlopeBps, surgeMaxTotalBps, surgeThresholdBps]` | `(BigInt, BigInt)` virtual offsets, both positive |
| R6 | `Coll[Long]` of three fields `[pendingX, pendingY, rentBuffer]` | Same as hub |
| R7 | `(BigInt, BigInt)` fee-per-share accumulators at scale `10^27` | `Coll[Long]` of three fields `[sessionHeight, phase, winningBid]` |
| R8 | `(Coll[Long], Coll[Byte])` holding `[sessionHeight, phase, winningBid]` and the producer hash | `Coll[Byte]` producer hash |
| R9 | Absent | Absent |

`CTX_OP(0)` is a `Byte`, `CTX_SUCC_IDX(1)` an `Int`, and `CTX_LOGIC(64)` the serialized SigmaProp value bytes. The guard pins the hash of those value bytes in the six-element op table. The hub and CL guards use the same dispatcher with different pins. A public swap requires `sessionHeight < HEIGHT` and preserves the session. The selected output must retain the input's guard and identity token. The hub also preserves the locked LP amount and remaining provision supply. CL preserves both virtual offsets. Both preserve policy and update only tradable reserves and pending fees, plus the hub accumulators.

The fixtures use separate hub identity and provision token IDs for V2, a 0.01 ERG hub rent floor, a 0.05 ERG CL policy floor and a 2 ERG rent buffer. The CL public-swap prototype accepts positive virtual offsets up to `Long.MaxValue²` to leave room for the signed 256-bit products. These are prototype bounds. Production rent and virtual-offset limits still need verification.

## Integer arithmetic and decisions

- **Hub and CL quotes.** With `D = 10,000`, `A = amountIn * feeNum`, and shifted reserves `Rin = realIn + virtualIn`, `Rout = realOut + virtualOut`, a payout `out` must satisfy `out * (Rin * D + A) <= Rout * A`. Exact input floors the quotient and caps the payout at the real output balance. Exact output ceilings `out * Rin * D / ((Rout - out) * feeNum)` and allows the last real output unit only if the remaining shifted reserve is positive. Quotes reject zero payouts and amounts that exceed a `Long`.
- **CL pending fees (D3, Kirat, 2026-12-04).** Floor `feeIn = amountIn * externalFeeBps / (2 * D)` first. The second fee is `min(midRealOut, floor(feeIn * midShiftedOut / midShiftedIn))` after the gross swap and before extraction. Hub uses the same calculation with zero offsets. Both asset directions use identical rounding. The off-chain quote and both public swap scripts implement this rule. `LD2SwapMathSpec` and `LD2PoolPublicSwapSpec` cover shifted fees and single-sided edges.
- **Rounding and range.** Exact ratio preservation assumes proportional extraction without integer rounding or the real-balance cap. With a positive input fee and no cap, flooring the output-side fee leaves less than one extra output unit in reserves relative to the continuous ratio. At the cap the difference can be larger. For `t = amountIn / (shiftedIn + amountIn)`, the gross swap raises the product by a factor of at least `1 / (1 - totalFee * t)`. Each shifted side retains at least `1 - externalFee * t / 2` after extraction, so the final product cannot decrease when the external fee is at most the total fee. The public-swap prototypes require this ordering under both configured tiers. The fee split targets 30 bps retained on the hub and 15 bps externalized. Actual integer fees and product growth vary by trade. CL offsets stay fixed across swaps, so if the shifted product grows, the implied bounds `Vy²/k` and `k/Vx²` move. Fixed price endpoints would need different state or transition rules.
- **Refresh bounty source (Kirat, 2026-12-04).** Pay a permissionless bounty from the separate rent buffer in the third R6 item. Both refresh scripts require `creationHeight < HEIGHT - 525600`, a successor created in `(HEIGHT - 1000, HEIGHT]`, and an idle pool. Deduct up to 0.01 ERG, or fund a larger buffer in the same renewal. The change to `value` must equal the change to the buffer. The production storage-rent floor and replenishment schedule remain open.
- **V2 hub provisions.** Permissionless renewal opens when the provision box is more than 788,400 blocks old, about three years at the target block interval. It preserves the owner, shares and fee checkpoints and requires the successor to retain at least the input's value. The provision logic hash changes the provision guard and the hub guard that pins it. Boxes already created under the earlier V2 prototype keep their original rules.
- **Protected-session activation (Kirat, 2026-12-04).** A miner may leave a position idle and use the public tier. Opening requires an authentic Lithos genesis and an untouched parent-state pool. Once opened, the Active state is limited to protected continuation and `ArbAndClose`, and Closed freezes the position until the next height. Public swaps cannot tell from an omitted data input whether a block contains a Lithos genesis.
- **Protected pricing and CoW (Kirat, 2026-12-04).** The ERG/LIT hub uses a 45 bps base fee in public and protected swaps, with 15 bps targeted for balanced externalization. A matched amount clears at the proven parent midpoint and pays half the protected curve fee. On the hub that is 22.5 bps. Each side pays in its own matched asset into pending balances, and the hub accrues both fees per share. The pool checks declared matched totals and exact fees. Independent order consumers still need to enforce their share of those totals, limits, priority and refunds.
- **Configurable surge (Kirat, 2026-12-04).** Public hub swaps can charge a surcharge proportional to impact beyond a configured input-reserve threshold, capped at a total fee. The off-chain and on-chain formulas apply it in weighted-input units so quotes remain monotone through the threshold. The hub seed disables surge with slope `0` pending a launch decision. Tests exercise a 1,000 bps slope, 200 bps maximum total fee and 500 bps threshold.

## Part 1 coverage

| Specification | Feature | Status and verification |
|---|---|---|
| General §§3.1, 4, 6, 7.3, 9 and ERG/LIT §§3, 4.1–4.2, 8 | Public hub, full-range reserves, 45 bps fixture with 15 bps externalized, fee-per-share accounting | Op 0 prototype. Check both directions, zero-output and overflow handling, fee rounding, pending and accumulator preservation, and reserve and rent constraints. |
| General §§3.1, 4, 6, 7.3, 9 and ERG/LIT §§3, 4.2, 8 | CL public swap, shifted offsets, position-specific fees, optional LIT balance | Op 0 prototype. Check both directions, single-sided output with and without pending LIT, and re-entry from a box without a LIT token entry. |
| General §§3.2–3.4, 7.1–7.2, 12 and ERG/LIT §§4.3, 7 | Pin dispatch, context-indexed successors, legacy slot 0 composition | The original Op 0 signing fixture composes legacy V1, the V2 hub and two CL boxes. The offline contract set also pins Ops 4 and 5. Distinct successor tokens are required even for CL boxes with the same guard. |
| General §§3.1, 6.1, 7.3 and ERG/LIT §4.1 | Hub genesis, provisions, deposit, redeem, flush, resize and claims | Offline signing covers all paths. The provision records live accumulators on deposit. Resize flushes and settles the old shares before recording the new size. Redeem requires a current checkpoint so withdrawing principal preserves fee entitlement. |
| General §§3.1, 6.2, 7.2–7.3, 9 and ERG/LIT §4.2 | CL mint provenance, owner EIP-4 unit, proportional resize, sweep, policy and range changes, Extinguish | Offline signing uses the funded mint request, verifies owner metadata, checks the tagged sweep and exit, and requires all three units to burn on exit. Verified client discovery is pending. |
| General §§3.1, 5.2, 7.3, 13.2 and ERG/LIT §7 | Refresh and storage-rent sizing | Both pools sign after the age threshold, deduct a bounty only from the buffer, and preserve tradable and pending assets. Production rent sizing and client scheduling are pending. |
| General §§5.1–5.5, 7.3, 9, 12 and ERG/LIT §§4.4–4.5, 7–8 | Protected open and continue, CoW midpoint, priority fee, arb and close | Offline signing covers the parent root, sibling beacon and holding proof, bid accounting, continuation, and closing against the authenticated V1 ERG/LIT venue. Both sides of a mixed hub and CL close sign. ERG proceeds deduct the native fee once, while the producer sponsors the native fee when proceeds are LIT. Independent order consumers and their multi-order bid ceiling fixtures remain open. |
| General §§3.5, 5.6, 9, 12–13.4 and ERG/LIT §§4.3, 7–8 | Discovery, wallet flows, routing and candidate integration | Authenticated hub and CL reads, direct-swap execution adapters, a bounded parent proof cache, and opt-in canonical hub `OpenArb` collection are wired. The latter uses `batching.arb.lithosdexV2.poolNft`, `vaultNft` and `provisionToken` when the existing arb stage is enabled. Client routes, wallet custody orchestration, protected customer-order selection, multi-position candidate discovery, and production budgets and latency remain open. |
| General §§4.2, 7.2, 8, 12–13 and ERG/LIT §§4.3–4.5, 7–8 | General pools, spokes and independent order contracts | Subsequent scope. Retain the op, identity, successor, session, opener and payout interfaces. Order consumers can enforce thresholds, expiry and refunds independently of the pools. |

## Open policy and architecture decisions

| Decision | Status |
|---|---|
| D1 · Genesis holding-box authentication | Kirat chose the NFT-authenticated emission config. Bind the holding box and the authentic current-height beacon to outputs of the same genesis transaction. |
| D2 · LP arbitrage rebate | Kirat chose pending fees in the proceeds asset. |
| D3 · CL extraction | Decided above. Confirm how the UI presents implied range movement before exposing presets. |
| D4 · CL owner unit custody | Kirat chose to return the unit to the same owner script on resize, fee sweep and reconfiguration. Extinguish burns it. |
| D5 · Surge fee | Kirat chose configurable public surge. The three parameters extend hub R5 to nine elements. Activation values remain open. |
| D6 · External venue profit | Kirat restricted `ArbAndClose` to authenticated LithosDex venues. The existing miner arbitrage path remains available for other venues. |
| D7 · Vault indexing | Kirat chose a V2 pool context index for flush and resize. Both contracts verify the same vault input and successor. |
| D8 · ERG/token and token/token templates | Open. The prototype exercises ERG/LIT. Compare shared and separate templates by serialized size and evaluator cost. |

The 7,500 bps LP share of `firstFee` and 6,000 bps LP arb rebate are still candidate settings. The CL fixture's 75 bps public tier is an example. Production setup still needs rent sizing, final mint and discovery bounds, provision and vault floors, flush thresholds and refresh scheduling. Formal audit and deployment each require separate authorization.

## Verification

66 tests passed across the V2 custody, arithmetic and composition suites and the legacy curve and swap suites. The verification used Java 17 with `-Dfile.encoding=UTF-8` and the mock node on loopback.

```powershell
sbt "set Test / fork := false" "testOnly pricing.LD2SwapMathSpec pricing.SwapCurveSpec contracts.specs.lithosdex.LD2PoolPublicSwapSpec contracts.specs.lithosdex.LD2OfflinePoolSpec contracts.specs.lithosdex.LDSwapSpec"
```

The mixed fixture signed a legacy V1 swap at slot 0, the V2 hub swap and two CL swaps in a single transaction, with one wallet funding input. It also rejected exchanging the two CL successor outputs.

| Direction | Signed bytes | Evaluator cost | Signing time |
|---|---:|---:|---:|
| ERG → LIT | 6,845 | 34,825 | 12.24 ms |
| LIT → ERG | 6,842 | 34,827 | 7.62 ms |

Signing times are one observation per direction. Candidate churn, allocation, peak memory, worst-case transaction budgets and node acceptance remain pending.

The protected-pools checkpoint passed 133 tests across the custody, pricing, signing, V1 regression, proof decoder and candidate-builder suites. With the new hub wire layout, the public split used 7,019 bytes and cost 35,241 for ERG input, or 7,016 bytes and 35,243 for LIT input. The protected close with the authenticated legacy venue, one hub and one CL position used 8,710 bytes and cost 37,582 when the proceeds were ERG, or 8,672 bytes and 37,506 when the proceeds were LIT.

```powershell
sbt 'set Test / fork := false' 'testOnly contracts.specs.lithosdex.LD2ProtectedPoolSpec contracts.specs.lithosdex.LD2PoolPublicSwapSpec contracts.specs.lithosdex.LD2OfflinePoolSpec contracts.specs.lithosdex.LDSwapSpec pricing.LD2SwapMathSpec pricing.SwapCurveSpec node.NodeHttpBoundsSpec mining.CandidateBuilderSpec'
```

## Wrapped candidate milestone

`LD2ArbSource` prepares the hub, vault, venue, emission config and proof on the arb worker. It checks the Appkit header ID before collecting the snapshot and checks the node tip again before publishing. The close uses the actual holding and beacon outputs provided by `CandidateTxBuilder.buildGenesis`. Only a confirmed input at the exact producer script can authorize the co-spend. Ordinary arb and admitted DEX work get first use of their inputs. If candidate correspondence omits the protected close, the existing bounded retry removes that transaction and rebuilds with the other bundles.

`LD2ArbSourceSpec` signs the wrapped close against the UTXO proof for the fixture parent, exercises a tip move during proof fetching and skips a venue spent by another candidate bundle. The node-response fixture in `LithosPoolSpec` verifies omission and the next request. The wrapped fixture covers one canonical hub lot sold for ERG against the pinned legacy venue. Full-node acceptance, other protected order consumption and production load measurements are separate qualification work.

## Client milestone

Set `lithosdex-v2.client.enabled = true` for the V2 routes. The hub uses the same explicit `batching.arb.lithosdexV2.poolNft`, `.vaultNft` and `.provisionToken` as the protected candidate source. Client routes can run with the arb stage disabled. CL discovery requires a confirmed issuance from the matching `LD2_CLMint` tree. A mint funded through the client returns a request box ID which can be executed or refunded. The resulting position is discoverable once issuance confirms.

All amounts, offsets, shares and policy fields in the examples below are decimal strings in raw units. Wallet writes use the existing `api_key` header and return the node submission outcome. Chain dependent follow-up operations should use the returned box IDs after an accepted outcome.

| Route | Parameters and result |
|---|---|
| `GET /dex/v2/pools` | Authenticated hub and bounded CL discovery, with an execution height and `truncated` flag. |
| `GET /dex/v2/pools/{poolId}` | Read a specific deployment or CL identity by token ID. Returns its current box ID, reserves, pending fees, rent buffer, policy and public eligibility. |
| `POST /dex/v2/swap/check` | `tokenIn` is `ERG` or the LIT ID. Supply `amountIn` and optionally up to four `poolIds`. Returns exact input, expected output and ordered legs with their current box IDs. |
| `POST /dex/v2/swap` | Same quote inputs plus `minOutput` and the quote's ordered `expectedPoolBoxIds`. Executes the selected legs atomically or reports the changed route. |
| `GET /dex/v2/hub/provisions/{boxId}` | Read provision shares, current principal, fees accrued through the hub accumulator and checkpoint status. |
| `POST /dex/v2/hub/{operation}` | `deposit` and `resize` take `shares`. `resize`, `claim` and `redeem` use `provisionBoxId`. All hub writes that spend the hub box use `expectedPoolBoxId`. `flush` moves both pending assets to the vault and `refresh` renews the hub. Redeem requires a current checkpoint, advanced through flush and claim as necessary. |
| `POST /dex/v2/positions/mint` | Fund a request with `realX`, `realY`, `virtualX`, `virtualY`, `rentBuffer`, the six `policy` fields in R4 order, EIP-4 `name` and `description`. |
| `POST /dex/v2/positions/mint/{requestId}/execute` or `/refund` | Complete funded issuance or return the request's funds under its refund key. |
| `POST /dex/v2/positions/{positionId}/{operation}` | `resize` uses the new `virtualX` as its proportional scale. `configure` takes `virtualX`, `virtualY` and the first five policy fields as `fees`. `sweep`, `exit` and `refresh` use the position's current terms. All five operations require `expectedPoolBoxId`. |

The client scans one page of 16 CL candidates and reads one extra entry to detect truncation. Explicit IDs allow targeting positions outside that page. Automated selection considers at most four authenticated pools and 32 regular allocation steps plus positions that hit a real-reserve edge. It compares the split with valid single-pool quotes and stops each CL leg at its executable edge. These client limits are provisional and independent of the script's eight-lot protected close limit.

Configure `lithosdex-v2.maintenance.interval` to at least one minute and set a positive `minPendingNanoErg` or `minPendingRawLit` in that section to enable wallet-funded flushes. Set `lithosdex-v2.maintenance.refresh = true` to sweep aged hub or CL boxes whose rent bounty covers the fee and a change output. The refresh check runs on its own `maintenance.refreshInterval` schedule, which defaults to 24 hours. Each pass offers at most one maintenance transaction. Maintenance uses the DEX worker and existing wallet reservation and broadcast paths.

279 tests passed across 17 suites. The run covered the wrapped close, candidate omission and fallback, hub and CL wallet signing, post-close public execution, wallet reservation and V1 regressions, and the V2 HTTP API-key boundary. The wrapped close measured 6,476 signed bytes and 26,998 evaluator cost in `LD2ArbSourceSpec`. The run log is `work/lithosdex-v2-tmp/milestones-verification-r2.log`.

## Candidate flushes

Set `stratum.candidate.sources.lithosdexV2Flush.enabled = true` to enable the candidate-only V2 hub flush. It uses the canonical deployment IDs at `batching.arb.lithosdexV2`. It works with arbitrage and mempool maintenance independently enabled or disabled.

The source offers at most one fee-free flush for a confirmed idle hub with pending ERG or LIT. The vault update advances both fee checkpoints, and the transaction spends only the hub and vault. It skips the offer when it observes a mempool spend of either input and uses the candidate budget left after other work, including arbitrage and the holding top-up. A protected close takes priority when it spends the hub. A later candidate can flush the accrued fees once the hub is idle and both inputs are available.

The V1 option `batching.lithosdex.autoFlush` appends a fee-free flush to a candidate order run. V2 candidate flushes and scheduled fee-paying mempool flushes have separate settings.
