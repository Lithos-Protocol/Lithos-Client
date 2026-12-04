# LithosDex V2 ERG/LIT implementation record

Branch `LithosDex-v2`, based on `60153409`. Part 1 starts with an offline prototype of public swaps for the full-range hub and independent CL positions. The prototype compiles its guards in the test harness. Only Op 0 can reduce to true under these pins.

## Wire format for the public-swap prototype

X is nanoERG and Y is raw LIT. Spot price is raw Y per raw X. Both box types hold `value = realX + pendingX + rentBuffer`. Their LIT balance is `realY + pendingY`. Swaps preserve the rent buffer and count neither the buffer nor pending fees as tradable liquidity. A CL box omits LIT exactly when its total LIT balance is zero.

| Field | Hub | CL position |
|---|---|---|
| Tokens | Singleton pool NFT, LIT balance, remaining provision supply, in that order | Two units of position token, followed by optional LIT |
| R4 | `Long` locked LP. Live supply is `Long.MaxValue - R4` with a floor of 1,000,000 shares | `Coll[Long]` of six fields `[publicNum, lithosNum, externalBps, firstFeeLpBps, arbRebateBps, minRentReserve]` |
| R5 | `Coll[Long]` of six fields `[publicNum, lithosNum, externalBps, cowBps, firstFeeLpBps, arbRebateBps]` | `(BigInt, BigInt)` virtual offsets, both positive |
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
- **Refresh bounty source (Kirat, 2026-12-04).** Pay a permissionless bounty from the separate rent buffer. The prototype uses the third R6 item to hold that buffer, leaving R9 empty. A future refresh that pays `bounty` must reduce `value` and `rentBuffer` by the same amount, preserving real reserves and pending fees. Both public-swap scripts enforce the buffer partition and prevent a swap from modifying it. The buffer floor, replenishment, refresh age boundary, value of the bounty and the treatment of Active/Closed sessions are pending.

## Part 1 coverage

| Specification | Feature | Status and verification |
|---|---|---|
| General §§3.1, 4, 6, 7.3, 9 and ERG/LIT §§3, 4.1–4.2, 8 | Public hub, full-range reserves, 45 bps fixture with 15 bps externalized, fee-per-share accounting | Op 0 prototype. Check both directions, zero-output and overflow handling, fee rounding, pending and accumulator preservation, and reserve and rent constraints. |
| General §§3.1, 4, 6, 7.3, 9 and ERG/LIT §§3, 4.2, 8 | CL public swap, shifted offsets, position-specific fees, optional LIT balance | Op 0 prototype. Check both directions, single-sided output with and without pending LIT, and re-entry from a box without a LIT token entry. |
| General §§3.2–3.4, 7.1–7.2, 12 and ERG/LIT §§4.3, 7 | Pin dispatch, context-indexed successors, legacy slot 0 composition | Signing fixture with legacy V1, V2 hub and two CL boxes in one transaction. Protected ops and admin ops use rejecting pins. Distinct successor tokens are required even for CL boxes with the same guard. |
| General §§3.1, 6.1, 7.3 and ERG/LIT §4.1 | Hub genesis, provisions, deposit, redeem, flush, resize and claims | Pending. Reuse V1 entitlement arithmetic and checkpoint ordering. Decide D7 before connecting the V2 vault. |
| General §§3.1, 6.2, 7.2–7.3, 9 and ERG/LIT §4.2 | CL mint provenance, owner EIP-4 unit, proportional resize, sweep, policy and range changes, Extinguish | Pending. Signing fixtures currently supply position tokens directly. Tests still need actual mint transactions, owner authorization, full burn and tagged payouts. |
| General §§3.1, 5.2, 7.3, 13.2 and ERG/LIT §7 | Refresh and storage-rent sizing | Buffer partition modeled. Refresh validation, bounty and serialized rent sizing are pending. |
| General §§5.1–5.5, 7.3, 9, 12 and ERG/LIT §§4.4–4.5, 7–8 | Protected open and continue, CoW midpoint, priority fee, arb and close | Pending. Reserve interfaces for proof, opener, venue, producer and attributed payouts. Verify parent and beacon lineage, bid ceiling and no-trade close. |
| General §§3.5, 5.6, 9, 12–13.4 and ERG/LIT §§4.3, 7–8 | Discovery, wallet flows, routing and candidate integration | Pending. Cover V1 coexistence, CL mint verification, position and dust caps, bounded proof cache, byte and cost budgets, split and skip, selection and build deadlines, refresh and flush scheduling. |
| General §§4.2, 7.2, 8, 12–13 and ERG/LIT §§4.3–4.5, 7–8 | General pools, spokes and independent order contracts | Subsequent scope. Retain the op, identity, successor, session, opener and payout interfaces. Order consumers can enforce thresholds, expiry and refunds independently of the pools. |

## Open policy and architecture decisions

| Decision | Status |
|---|---|
| D1 · Genesis holding-box authentication | Open. Pin the holding hash or read it from NFT-authenticated emission config. |
| D2 · LP arbitrage rebate | Open. Pending asset fees and reserve compounding have different effects on the quote. |
| D3 · CL extraction | Decided above. Confirm how the UI presents implied range movement before exposing presets. |
| D4 · CL owner unit custody | Open. Decide whether non-exit owner operations return the unit to the same owner script. |
| D5 · Surge fee | Open. The six-field hub draft has no surge slots. The public-swap prototype uses the base fee only. |
| D6 · External venue profit | Open. Decide whether allowed venue scripts must be pinned and how the base proceeds, shared costs and net payouts are attributed. |
| D7 · Vault indexing | Open. Decide whether standalone flush keeps the slot-0 convention or the V2 vault uses a pool context index. |
| D8 · ERG/token and token/token templates | Open. The prototype exercises ERG/LIT. Compare shared and separate templates by serialized size and evaluator cost. |

The 30 bps Lithos tier, 0 or 5 bps CoW charge, 7,500 bps LP share of `firstFee` and 6,000 bps LP arb rebate are candidate settings. The CL fixture's 75 bps public tier is an example. The production setup still needs rent sizing, policy and mint bounds, provision and vault floors, deterministic route tie-breaking, proof and route caps, flush thresholds and refresh scheduling. Formal audit and deployment each require separate authorization.

## Verification

61 tests passed across the V2 arithmetic and signing suites and the legacy curve and swap suites. The verification used Java 17 with `-Dfile.encoding=UTF-8` and the mock node on loopback.

```powershell
sbt "set Test / fork := false" "testOnly pricing.LD2SwapMathSpec pricing.SwapCurveSpec contracts.specs.lithosdex.LD2PoolPublicSwapSpec contracts.specs.lithosdex.LDSwapSpec"
```

The mixed fixture signed a legacy V1 swap at slot 0, the V2 hub swap and two CL swaps in a single transaction, with one wallet funding input. It also rejected exchanging the two CL successor outputs.

| Direction | Signed bytes | Evaluator cost | Signing time |
|---|---:|---:|---:|
| ERG → LIT | 6,845 | 34,825 | 12.24 ms |
| LIT → ERG | 6,842 | 34,827 | 7.62 ms |

Signing times are one observation per direction. Candidate churn, allocation, peak memory, worst-case transaction budgets and node acceptance remain pending.
