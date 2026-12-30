# Nested transactions in QuickTx (CIP-118)

- **Status** Proposed for discussion on 2026-12-25, revised 2026-12-30
- **Issue** [#766, Dijkstra readiness (W-M2)](https://github.com/bloxbean/cardano-client-lib/issues/766)
- **Modules** `quicktx`, `function`, `transaction-spec`, `ledger-cbor`

## 1. Decision under discussion

Keep `Tx` as the authoring API. A participant builds and signs a sub-transaction independently.
A batcher combines signed sub-transactions, balances the complete transaction and signs it last.
The default allows fee sponsorship. Funding a trade requires separate, explicit authorization.

Use one change calculation for balanced payments, unbalanced orders and parent settlement.
A **target delta** describes how much of each asset a body leaves for the batch (positive) or
needs from it (negative). A sponsored payment defaults to zero. An order can declare a target
through `offer()` and `request()`. A parent may accept the opposite side of the combined orders
by authorizing the exact exchange. With fixed inputs and outputs, QuickTx derives the delta.

All examples show proposed APIs. This ADR covers the design part of W-M2. The implementation
dependency on M7b in [transaction model ADR 0004](../../transaction-spec/adr/0004-dijkstra-in-the-transaction-model.md)
remains in place.

## 2. Context

Today `QuickTxBuilder.compose(tx1, tx2)` applies both sets of intents to one transaction body.
Both signers commit to that body. This remains useful and must keep its current behavior.

Under [CIP-118](https://github.com/cardano-foundation/CIPs/blob/f5edbd86a704225b7782cf172bec9e90e385dd11/CIP-0118/README.md), each participant
can instead sign its own inputs and outputs before knowing the other participants. A sub-transaction
has its own body hash and witnesses. It can leave a surplus or deficit and cannot be submitted on its
own. The top-level transaction includes the ordered sub-transactions and covers the fee and any
required collateral. The ledger checks value preservation across the batch.

CCL already represents this structure with `SubTransaction` and `TransactionBody.subTransactions`.
The [Dijkstra CDDL](https://github.com/IntersectMBO/cardano-ledger/blob/1445f59dc5d3544fe430a2f0bc2085c0298677b4/eras/dijkstra/impl/cddl/data/dijkstra.cddl#L831-L858)
omits fee, collateral inputs, collateral return, total collateral, children and starting account
balance intervals from a sub-body. The nested entry points require Dijkstra and select its encoding
explicitly. Ordinary composition keeps its current era selection.

This proposal uses cardano-ledger `1445f59d` and the formal specification `15b60af6`. Dijkstra is
experimental. Recheck these rules at M7b against the release selected for the fork.

## 3. Proposed API

### Sponsor a transfer

```java
Tx payment = new Tx()
    .payToAddress(bobAddress, Amount.ada(10))
    .from(aliceAddress);

SignedSubTx signed = quickTxBuilder.composeSubTx(payment)
    .validTo(expirySlot)
    .withSigner(subSignerFrom(aliceAccount))
    .buildAndSign();

// The sponsor can run in a separate process.
SignedSubTx received = SignedSubTx.fromCbor(signed.toCbor());
TxResult result = quickTxBuilder.composeBatch(received)
    .feePayer(sponsorAddress)
    .withSigner(sponsorSigner)
    .completeAndWait();
```

Alice's builder selects existing UTxOs, funds Bob's output and returns all change to Alice.
For a 15 ADA input, Alice gets 5 ADA back. The sponsor selects
a separate top-level input, pays the fee for the complete batch and receives its own change.
Here and below, parent signers must support signing the exact encoded batch (section 5).

### Express a swap without choosing UTxOs

```java
SignedSubTx sell = quickTxBuilder.composeSubTx(new Tx().from(aliceAddress))
    .offer(Amount.asset(xyzUnit, 100))
    .request(Amount.ada(20))
    .validTo(expirySlot)
    .withSigner(subSignerFrom(aliceAccount))
    .buildAndSign();
```

Here `xyzUnit` identifies the asset by policy ID and asset name. The offer leaves 100 XYZ available
to the batch. The request means the body's outputs must contain 20 ADA more than its inputs.
`payToAddress()` still determines who receives an explicit payment. The rest goes to change.
Neither term creates a payment intent or a ledger field.

For payments, compute the following separately in lovelace and each native asset.

```text
target delta     = offered − requested
selection target = positive part of (explicit outputs + target delta)
change           = selected inputs − explicit outputs − target delta
actual delta     = selected inputs − all final outputs
```

With a 5 ADA + 150 XYZ input, QuickTx returns 25 ADA + 50 XYZ to Alice. If Alice also specifies
a 20 ADA payment to herself, the remaining change is 5 ADA + 50 XYZ. Her total stays the same.
An explicit payment to someone else changes who receives the value without changing the delta.

Select at least one spending input even when the selection target is zero. Preserve unrelated
assets and omit zero change. If change falls below minimum ADA, select more inputs and recompute
the whole bundle. Check each output's minimum ADA and value size. Fail if no valid change can
be built or the actual delta differs from the target. With fixed `collectFrom()` inputs, never
silently add another input.

### Supply exact inputs and outputs

```java
Tx exact = new Tx()
    .collectFrom(List.of(aliceUtxo))
    .payToAddress(aliceAddress, List.of(
        Amount.ada(25), Amount.asset(xyzUnit, 50)));

var prepared = quickTxBuilder.composeSubTx(exact)
    .validTo(expirySlot)
    .prepareExact();

// An automated signer can also check terms supplied independently by the caller.
var expected = SubTxDelta.offer(Amount.asset(xyzUnit, 100))
    .request(Amount.ada(20));
SignedSubTx sell = prepared.sign(subSignerFrom(aliceAccount), expected);
```

This alternative to the previous example fixes the entire input and output set. Skip automatic
selection, change insertion, output merging and minimum-ADA adjustments. Reject invalid outputs.
Resolve the input references and expose the frozen body, ID and `prepared.analyzeBalance()`
before signing. A signer reviewing the actual inputs, recipients, amounts, validity interval and
guards can call `prepared.sign(signer)`. The optional expected delta above adds a per-asset check
for unattended signing. The same delta can pay a different recipient, so always check destinations.
Reject combining exact mode with automatic offer/request selection.

An offer is executable by any batcher that satisfies the signed terms. An expiry limits the
window for inclusion. Where a specific settlement rule must run, require a top-level guard and
reject the request if guard support is unavailable. Preparing an offer does not lock an input on chain.

## 4. Batch settlement

Sum the actual deltas of the signed children per asset. The batcher supplies the ordered list.
QuickTx computes the remainder automatically. It does not discover counterparties or set prices.

| Signed body | Inputs | Outputs | ADA delta | XYZ delta |
| --- | --- | --- | ---: | ---: |
| Alice | 5 ADA + 150 XYZ | 25 ADA + 50 XYZ | −20 | +100 |
| Bob | 25 ADA | 5 ADA + 100 XYZ | +20 | −100 |
| Aggregate | 30 ADA + 150 XYZ | 30 ADA + 150 XYZ | 0 | 0 |

### Match two offers

```java
SignedSubTx buy = quickTxBuilder.composeSubTx(new Tx().from(bobAddress))
    .offer(Amount.ada(20))
    .request(Amount.asset(xyzUnit, 100))
    .validTo(expirySlot)
    .withSigner(subSignerFrom(bobAccount))
    .buildAndSign();

var batch = quickTxBuilder.composeBatch(sell, buy);
BatchBalance report = batch.analyzeBalance();
TxResult result = batch.feePayer(batcherAddress)
    .withSigner(batcherSigner)
    .complete();
```

Analysis needs no signer. Report each delta, aggregate surplus and deficit, input availability,
conflicting spends, the intersection of validity intervals and required guards. An unresolved
input prevents a complete balance. Never trust amounts supplied alongside imported CBOR.

The default sponsorship policy requires a zero aggregate. Reject even a positive surplus,
including ADA that could cover the fee, unless the parent explicitly accepts and routes it.
This is a QuickTx policy. The ledger permits a wider range of exchanges in normal mode.

### Let the parent take the other side

```java
Tx parent = new Tx()
    .from(providerAddress)
    .withChangeAddress(treasuryAddress);

TxResult result = quickTxBuilder.compose(parent)
    .withSubTx(sell)
    .settle(SubTxDelta.offer(Amount.ada(20))
        .request(Amount.asset(xyzUnit, 100)))
    .feePayer(providerAddress)
    .withSigner(providerSigner)
    .complete();
```

Here the batch contains only Alice's sell order. The provider authorizes its own side of the
exchange independently of the analysis report. Before selecting parent funds, require exact
equality in every asset, treating omitted assets as zero.

```text
authorized parent delta + aggregate child delta = 0
parent change = parent inputs − explicit parent outputs + aggregate child delta − fee
```

The parent supplies 20 ADA and receives 100 XYZ. Given a 50 ADA parent input and an illustrative
0.3 ADA fee, the treasury output contains 29.7 ADA + 100 XYZ. This includes the provider's remaining
ADA. To keep the provider's remaining ADA separate, specify a `payToAddress()` output for the
treasury with the 100 XYZ and its required minimum ADA, then return change to the provider.

| Control | Responsibility |
| --- | --- |
| `from()` or `collectFrom()` | Choose the parent funding source or specific inputs. |
| `payToAddress()` | Route a specified amount to a recipient. |
| `withChangeAddress()` | Route all remaining parent change, including surplus tokens. |
| `feePayer()` | Pay the network fee. This alone authorizes no trade deficit. |
| `settle()` | Authorize the exact net exchange independently of fees and ordinary parent payments. |

Attaching children, choosing a funding source or setting a fee payer grants no settlement
authority. Check the exchange against the child deltas and verify the final parent outputs and
destinations. Returning XYZ already owned by the provider cannot count as newly received XYZ.

Initially use one provider that also pays the fee for direct settlement. An independent provider
can sign Bob's counter-order instead and let a separate sponsor pay the fee on the matched batch.
This costs another body, input and witness but keeps the two parties' change independent.

**Legacy mode restricts settlement.** When the parent executes Plutus V1–V3, the ledger also
requires the parent to balance independently. For payments, the children must then balance each
other. Reject direct settlement of a nonzero remainder even if the provider approves it.
See the [ledger checks](https://github.com/IntersectMBO/cardano-ledger/blob/1445f59dc5d3544fe430a2f0bc2085c0298677b4/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxo.hs#L393-L412).

## 5. Implementation boundaries

### Reuse intent processing and input selection

Keep `compose(tx1, tx2)` on its existing path. `composeSubTx(tx)` offers construction and signing
without submission, fees or collateral. `composeBatch(...)` creates a minimal parent and uses
the same batch implementation as `compose(parent).withSubTx(...)`.

Share registry resolution, intent preparation and validation with `QuickTxBuilder`. Give each body
its own `TxBuilderContext`. Use one set of protocol parameters for the batch. Reject unsupported
fields, intents and extensions before signing, including any introduced during preparation.

- [AbstractTx.complete()](../src/main/java/com/bloxbean/cardano/client/quicktx/AbstractTx.java)
  currently skips input selection when no intent builds an output. Run selection for an order
  with only a target delta and for a parent with only settlement or fee obligations.
- [InputBuilders](../../function/src/main/java/com/bloxbean/cardano/client/function/helper/InputBuilders.java)
  derives funding from outputs and mint. Extract the calculation in section 3 while retaining
  existing wallet iterators, selection strategies, fixed input resolution and value arithmetic.
  Avoid artificial outputs or mint entries to represent a delta.
- Exact mode reuses payment conversion and fixed input resolution. It must work without a sender
  or change address. Bypass the normal output merging and minimum-ADA top-ups in `OutputBuilders`.
  Validate the resulting outputs instead.

### Freeze twice and preserve the encoding

Keep `SubTransaction` as the mutable authoring model. Put the proposed immutable `SignedSubTx`
in `transaction-spec` so wallets and batchers can exchange it independently of QuickTx.
Defensively copy the encoded bytes and derive the child ID from the original body bytes.
A model re-encoding may produce a different ID, as explained in transaction model ADR 0004.

1. Resolve auxiliary data, script integrity and all other body-dependent hashes. Freeze the
   sub-body and sign its hash. Collect all participant witnesses before handing the child to
   the batcher. Reuse the byte-based `TransactionSigner` and `TransactionBytes` operations where
   supported. Provide an adapter for sub-body signing and leave the existing `TxSigner` contract intact.
2. On import, require a complete Dijkstra sub-transaction with the correct three-item shape.
   Validate allowed fields, duplicate keys, hashes and witnesses, including coverage of resolved
   inputs. A generic top-level decode cannot establish sub-body validity. Use the original spans
   from `ledger-cbor` and the strict Dijkstra decoding rules planned for M7b.
3. Embed each complete signed CBOR item unchanged under parent body key 23, in caller order.
   Use this encoding for fee estimation, evaluation, signing, persistence and submission.
   `TransactionBody.serialize()` currently rebuilds each child. Fee estimation also copies the
   mutable model. Both paths need a way to use the preserved items.
4. Freeze the parent after balancing. Its signature covers the ordered children, including
   their witnesses. Changing even a child witness requires a new parent signature. Accept only
   signers that preserve the frozen body. Verify the final bytes and submit those same bytes.

### Validate availability and reserve inputs

[UtxoSupplier.getTxOutput()](../../core-api/src/main/java/com/bloxbean/cardano/client/api/UtxoSupplier.java)
can return an already spent output. Distinguish a known value from verified membership in the
current UTxO set. Report unknown availability during analysis. Require an unspent check before
parent signing and fail clearly if the backend cannot provide one. A later competing spend can
still cause submission to fail.

Require a nonempty spending set for every body, including the parent. Reject network mismatches,
incompatible validity windows, expired orders, duplicate child IDs and conflicting spends.
Exclude child spends from both `UtxoSelectionStrategy` and `UtxoSelector` during parent selection.
Check explicit inputs too. Keep references and collateral distinct.
All inputs must exist before the batch. A body may reference an existing output another body
spends. No body may spend or reference an output created in the batch. See the
[ledger input tests](https://github.com/IntersectMBO/cardano-ledger/blob/1445f59dc5d3544fe430a2f0bc2085c0298677b4/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/SubUtxoSpec.hs#L121-L207).

### Balance and verify the parent

Use the fee, change and collateral helpers behind `ScriptBalanceTxProviders` selectively.
Today `FeeCalculators` can deduct fees from the largest output at the payer's address.
Track generated change by purpose throughout balancing. An authored payment to that same
address must remain intact. Keep child UTxOs out of parent signer estimation.

Estimate the complete encoded batch with placeholders only for outstanding parent witnesses.
Charge aggregate execution units and apply reference-script tiers to the combined byte count.
Within each body, count the union of spend and reference inputs. Sum across bodies without
deduplicating by script hash. Collateral alone incurs no reference-script fee. Even a key-based
spend can carry a reference script. Resolve its size or reject the input if unavailable.
See the [fee tests](https://github.com/IntersectMBO/cardano-ledger/blob/1445f59dc5d3544fe430a2f0bc2085c0298677b4/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/UtxoSpec.hs#L584-L785).

Iterate on mutable parent inputs, change, fee, collateral and evaluation until stable. Bound the
number of passes and fail on non-convergence. After any extension or callback, recheck settlement,
destinations, conservation, validity, size, budgets and child bytes before signing. Check the actual
signed size and fee before submission. If the body needs to change, require fresh parent signatures.

The payment equations do not cover every intent. When adding mint, burn, withdrawals, donations,
direct deposits and proposals, count their effects once. Certificate deposits and refunds require
the ordered batch and ledger state. Process child certificates in order, then parent certificates.
For example, registering the same new pool twice can incur only one deposit. Independently running
`DepositResolvers` on every body cannot establish final conservation. See the
[formal balance rules](https://github.com/IntersectMBO/formal-ledger-specifications/blob/15b60af624de190ad6c27841377a31dd227d0ec6/src/Ledger/Dijkstra/Specification/Utxo.lagda.md#L332-L382)
and [ledger accounting](https://github.com/IntersectMBO/cardano-ledger/blob/1445f59dc5d3544fe430a2f0bc2085c0298677b4/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs#L116-L156).

## 6. Later integrations

### Plutus V4, guards and evaluators

- Require a batch-capable evaluator for Plutus. A child can require evaluation and parent
  collateral even when the parent has no redeemers. Key results by body scope, redeemer tag and
  index. The existing `EvaluationResult` has only tag and index for identification. Reject missing,
  duplicate or ambiguous results. Keep ordinary evaluators usable for ordinary transactions.
- Plutus V1–V3 cannot execute in a child. V4 exposes the [child's position](https://github.com/IntersectMBO/cardano-ledger/blob/1445f59dc5d3544fe430a2f0bc2085c0298677b4/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs#L626-L629).
  Evaluate the final ordering and verify execution fits each signed budget. Never rewrite a
  signed budget, even when evaluation reports lower usage. An insufficient budget requires the
  participant to rebuild and sign again.
- Resolve scripts across the batch, including scripts carried by newly created outputs under
  [CIP-172](https://github.com/cardano-foundation/CIPs/blob/f5edbd86a704225b7782cf172bec9e90e385dd11/CIP-0172/README.md).
  This requires no reference input to the new output. Keep spending datums, redeemers and script
  integrity hashes local to their bodies. Reject incompatible frozen witnesses.
- Check required top-level guards from both parent and children against the parent's ordered
  guard set. Preserve each body's arguments. Key and native credentials require an absent datum,
  Plutus credentials require one. Count key guards when indexing guarding redeemers. Resolve
  witnesses and parent redeemers only for guards the sponsor accepts. See the
  [guard checks](https://github.com/IntersectMBO/cardano-ledger/blob/1445f59dc5d3544fe430a2f0bc2085c0298677b4/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxow.hs#L325-L334)
  and [datum rules](https://github.com/IntersectMBO/cardano-ledger/blob/1445f59dc5d3544fe430a2f0bc2085c0298677b4/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxow.hs#L474-L508).

### TxPlan, TxFlow and TxStream

- **TxPlan** should distinguish authoring instructions from ordered references to signed CBOR.
  Use an explicit version or mode that incompatible readers reject. Never replay a plan to
  reconstruct a signed child. A portable plan can propose terms. Local policy must authorize funding.
- **TxFlow** should model one submission and one confirmation per batch. Reserve all spends and
  identify each pending output by its own body ID and local index. Persist the original signed
  payload and effective validity window. Reconcile uncertain submissions and roll back all effects
  together. For phase-2 failure, apply collateral effects only. Use separate flow steps for chained spends.
- **TxStream** should opt into nested aggregation separately from the existing payment-merging
  planner. Track child IDs across retries and changes in batch membership.

## 7. Alternatives and trade-offs

- **Exact construction only** would leave multi-asset change and minimum ADA to each caller.
  Keep automatic selection. A single `withBalance(terms)` is an alternative to the two fluent
  methods. Both can use the same calculation without adding order-specific intents to `Tx`.
- **Bounded settlement** through `maxContribution()` and `minReceive()` could allow better prices.
  Start with exact terms to make every asset and destination auditable. Defer bounds, separate
  funding pools and use of child surpluses for fees until their routing rules are defined.
- **Mutable children only** would save a copy but lose the original encoding on some round trips.
  Keeping immutable bytes costs memory and requires support throughout parent construction.

## 8. Rollout and acceptance tests

| Stage | Scope | Evidence required |
| --- | --- | --- |
| 0 | Encoding and signing | Preserve a ledger-accepted child whose model re-encoding differs through fee estimation, signing and submission. Reject invalid witnesses, forbidden keys and changed child bytes. |
| 1 | Sponsored key payments | Confirm a batch on a Dijkstra devnet. Test a spent historical output, a spend carrying a reference script and missing parent or child inputs. Reject pre-Dijkstra use. Ordinary composition fixtures stay unchanged. |
| 2 | Automatic and exact orders | Exercise both sides of the swap, explicit self-payment, request-only selection, unrelated tokens, exact zero change and minimum ADA. Reject duplicate spends and same-batch chaining. Allow a reference to another body's existing spend. |
| 3 | Exact parent settlement | Reject a one-lovelace mismatch, unexpected asset, fee-only authorization and altered destination. Preserve explicit payments at the fee payer's address. Recheck after extensions. |
| 4 | Plutus V4 and guards | Test legacy balance, child-only redeemers, identical pointers in two bodies, reordered children, guard indices, missing datums, aggregate limits, collateral and unsupported evaluators. |
| 5 | Plans and orchestration | Round-trip terms and signed references. Test recovery, rebatching, phase-2 failure and rollback with multiple body IDs. |

## 9. Questions for review

1. Do `offer()` and `request()` make net amounts clear enough alongside explicit payments, or would one balance argument be clearer?
2. Should unattended exact signing always require independent expected terms or a policy callback?
3. Is exact parent settlement sufficient initially? Which use cases need bounds or a separate fee payer within the parent?
4. Should `SignedSubTx` live in `transaction-spec`? Which wallet adapters can guarantee byte preservation?
5. What backend contract should establish unspent status, and how should sponsors cap fee and collateral exposure?
