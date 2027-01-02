# Nested transactions in QuickTx (CIP-118)

- **Status** Design recorded 2027-01-01. Experimental implementation for local devnets. Release blocked on M7b.
- **Risk** High. A missing change output can transfer assets to a batcher. An imported order can increase the sponsor's fees and collateral exposure.
- **Issue** [#766, Dijkstra readiness (W-M2)](https://github.com/bloxbean/cardano-client-lib/issues/766)
- **Modules** `quicktx`, `function`, `transaction-spec`, `ledger-cbor`, `txflow`, `core-api`, `backend`, `plutus`

## 1. Decision

Keep `Tx` as the authoring API. A participant builds and signs a sub-transaction independently.
A batcher combines signed sub-transactions, balances the complete transaction and signs it last.
The default allows fee sponsorship. Funding a trade requires separate, explicit authorization.

Use the same conservation equation for balanced payments, unbalanced orders and parent settlement.
A **target delta** describes how much of each asset a body leaves for the batch (positive) or
needs from it (negative). A sponsored payment defaults to zero. An order can declare a target
through `offer()` and `request()`. A parent may accept the opposite side of the combined orders
by authorizing the exact exchange. With fixed inputs and outputs, QuickTx derives the delta.

The examples in D2–D6 use the offline API. The application submits the signed parent bytes.
Sections 5–6 specify the target behavior, including future work. Section 8 records current
coverage and the release requirements from [transaction model ADR 0004](../../transaction-spec/adr/0004-dijkstra-in-the-transaction-model.md).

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

This design uses cardano-ledger `1445f59d` and the formal specification `15b60af6`. Dijkstra is
experimental. Recheck these rules at M7b against the release selected for the fork.

### D1. Scope of nested construction

QuickTx constructs and validates a batch supplied by the application. The application chooses
orders, prices, liquidity and counterparties. The stages below refer to section 8.

| Use case | Ledger capability | Target QuickTx support |
| --- | --- | --- |
| Fee sponsorship | One parent pays the ADA fee | Stage 1, balanced key payments with a local fee cap |
| Atomic swaps | Signed bodies can exchange value | Stage 2, complementary orders |
| Multi-party swaps | Conservation across the entire batch | Stage 2, any number of orders within ledger limits |
| Minimum ADA sponsorship | One body can fund value in another body's outputs | Stage 3, exact subsidy included before the child signs |
| DEX aggregation | Ordered children and optional parent liquidity | Stages 2–3 for key orders, stage 4 for supported scripts |
| Babel fees | A provider can receive tokens and pay ADA | Stage 3, exact token acceptance and separate fee authorization |
| Script sponsorship | Parent provides fees and collateral for all bodies | Stage 4, subject to local caps and evaluation |
| Script sharing | Eligible scripts can serve multiple bodies | Stage 4, including CIP-172 output scripts |
| Guarded settlement | A required parent guard can check the batch | Stage 4, approved guards only |
| Ordered ledger operations | Child state transitions precede the parent | Preserve order from stage 0. Defer state-dependent certificate and governance operations |
| Legacy parent scripts | Additional independent parent balance check | Stage 4, compatible batches only. No V1–V3 execution in children |

**Nesting and chaining.** Independent escrow claims can settle atomically in one submission.
Locking funds and spending the new output requires two submissions. A script in a newly created
output can be shared under CIP-172 without consuming or referencing that output.

## 3. Authoring API

### D2. Sponsor a transfer

```java
Tx payment = new Tx()
    .payToAddress(bobAddress, Amount.ada(10))
    .from(aliceAddress);

SignedSubTx signed = quickTxBuilder.composeSubTx(payment)
    .validTo(expirySlot)
    .withSigner(subSignerFrom(aliceAccount))
    .buildAndSign();

// The sponsor can run in a separate process.
SignedSubTx received = SignedSubTx.fromCbor(receivedBytes, expectedTxId, expectedCborHash);
byte[] signedParent = quickTxBuilder.composeBatch(received)
    .currentSlot(currentSlot)
    .feePayer(sponsorAddress)
    .maxFee(Amount.ada(1))
    .withSigner(sponsorSigner)
    .buildAndSign();
```

Alice's builder selects existing UTxOs, funds Bob's output and returns all change to Alice.
For a 15 ADA input, Alice gets 5 ADA back. The sponsor selects
a separate top-level input, pays the fee for the complete batch and receives its own change.
The sponsor sets a 1 ADA ceiling for this example. Every nested parent requires a local fee
limit, supplied on the context or by runtime policy. The limit is never inferred from the
children. Parent signers must support signing the exact encoded batch (section 5).

### D3. Express a swap without choosing UTxOs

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

### D4. Approve exact inputs and outputs

```java
Tx exact = new Tx()
    .collectFrom(List.of(aliceUtxo))
    .payToAddress(aliceAddress, List.of(
        Amount.ada(25), Amount.asset(xyzUnit, 50)));

var prepared = quickTxBuilder.composeSubTx(exact)
    .validTo(expirySlot)
    .prepareExact();

// Supply the intended exchange independently of the prepared transaction.
var expected = SubTxDelta.ZERO.offer(Amount.asset(xyzUnit, 100))
    .request(Amount.ada(20));
SignedSubTx sell = prepared.sign(subSignerFrom(aliceAccount), expected);
```

This alternative to the previous example fixes the entire input and output set. Skip automatic
selection, change insertion, output merging and minimum-ADA adjustments. Reject invalid outputs.
Resolve the input references and expose the frozen body, ID and `prepared.analyzeBalance()`
before signing. Allow `prepared.sign(signer)` only when every asset balances. For any nonzero
delta, require `sign(signer, expected)` and reject any mismatch before calling the signer.
Copying the computed delta into `expected` defeats this check. Omitting Alice's only output
would offer her entire 5 ADA and 150 XYZ to the batch. An independent check catches that error.
Always review the inputs, recipients, amounts, validity interval and guards, since the same
delta can pay a different recipient. Reject automatic offer/request selection in exact mode.

**Order lifetime.** QuickTx requires a finite `validTo` on every nonzero order, including
imports, even though the ledger permits an absent upper bound. Any batcher can use the order
while its signed conditions hold. Expose the input references and expiry on the signed artifact
for wallet tracking. Signing creates no on-chain lock. To cancel early, spend one of the inputs
in another confirmed transaction. Cancellation can race settlement. Removing a local order
does not revoke copies held elsewhere.

## 4. Batch settlement

Sum the actual deltas of the signed children per asset. The batcher supplies the ordered list.
QuickTx computes the remainder automatically. It does not discover counterparties or set prices.

| Signed body | Inputs | Outputs | ADA delta | XYZ delta |
| --- | --- | --- | ---: | ---: |
| Alice | 5 ADA + 150 XYZ | 25 ADA + 50 XYZ | −20 | +100 |
| Bob | 25 ADA | 5 ADA + 100 XYZ | +20 | −100 |
| Aggregate | 30 ADA + 150 XYZ | 30 ADA + 150 XYZ | 0 | 0 |

### D5. Match independently signed orders

```java
SignedSubTx buy = quickTxBuilder.composeSubTx(new Tx().from(bobAddress))
    .offer(Amount.ada(20))
    .request(Amount.asset(xyzUnit, 100))
    .validTo(expirySlot)
    .withSigner(subSignerFrom(bobAccount))
    .buildAndSign();

var batch = quickTxBuilder.composeBatch(sell, buy)
    .currentSlot(currentSlot)
    .feePayer(batcherAddress)
    .maxFee(Amount.ada(1));
BatchBalance report = batch.analyzeBalance();
byte[] signedParent = batch.withSigner(batcherSigner).buildAndSign();
```

Analysis needs a local payer and current slot. It reports ordered child deltas, their sum,
the validity intersection, the applicable fee ceiling if set and the required key and script guards.
Missing inputs, conflicting spends and incompatible intervals fail analysis. Never trust
amounts supplied alongside imported CBOR. The report excludes fee and collateral estimates.
Construction repeats the analysis and checks the actual fee and collateral before signing.

The default sponsorship policy requires a zero aggregate. Reject even a positive surplus,
including ADA that could cover the fee, unless the parent explicitly accepts and routes it.
This is a QuickTx policy. The ledger permits a wider range of exchanges in normal mode.

**Three-party swap.** Alice keeps her original order. Bob now requests ABC, and Charlie
supplies it for XYZ. Each row is an independent signed body with its own spending input.

| Body | Inputs | Outputs | ADA delta | XYZ delta | ABC delta |
| --- | --- | --- | ---: | ---: | ---: |
| Alice | 5 ADA + 150 XYZ | 25 ADA + 50 XYZ | −20 | +100 | 0 |
| Bob | 25 ADA | 5 ADA + 50 ABC | +20 | 0 | −50 |
| Charlie | 5 ADA + 50 ABC | 5 ADA + 100 XYZ | 0 | −100 | +50 |
| Aggregate | 35 ADA + 150 XYZ + 50 ABC | 35 ADA + 150 XYZ + 50 ABC | 0 | 0 | 0 |

`composeBatch(alice, bob, charlie)` uses the same sponsorship policy. Removing any row leaves
an unmatched exchange. The fee payer cannot fill it implicitly.

### D6. Let the parent take the other side

```java
Tx parent = new Tx()
    .from(providerAddress)
    .withChangeAddress(treasuryAddress);

byte[] signedParent = quickTxBuilder.composeBatch(sell)
    .currentSlot(currentSlot)
    .parent(parent)
    .settle(SubTxDelta.ZERO.offer(Amount.ada(20))
        .request(Amount.asset(xyzUnit, 100)))
    .feePayer(providerAddress)
    .maxFee(Amount.ada(1))
    .withSigner(providerSigner)
    .buildAndSign();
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

### Babel fees and minimum ADA sponsorship

Alice offers 10 XYZ for fee sponsorship. The provider accepts the tokens as compensation and
pays the ledger fee in ADA. One-sided terms use zero for the absent side.

```java
SignedSubTx order = quickTxBuilder.composeSubTx(new Tx().from(aliceAddress))
    .offer(Amount.asset(xyzUnit, 10))
    .validTo(expirySlot)
    .withSigner(subSignerFrom(aliceAccount))
    .buildAndSign();

byte[] signedParent = quickTxBuilder.composeBatch(order)
    .currentSlot(currentSlot)
    .settle(SubTxDelta.ZERO.request(Amount.asset(xyzUnit, 10)))
    .feePayer(providerAddress)
    .maxFee(Amount.ada(1))
    .withSigner(providerSigner)
    .buildAndSign();
```

From 5 ADA + 100 XYZ, Alice receives 5 ADA + 90 XYZ. From 10 ADA, the provider receives
9.7 ADA + 10 XYZ as change after an illustrative 0.3 ADA fee. The provider can route the
tokens to a separate output if it funds that output's minimum ADA.

**Variant with a subsidy.** Alice also sends 30 XYZ to Bob. Assume Bob's particular output
requires 2 ADA. Alice specifies 2 ADA + 30 XYZ in `payToAddress()` and adds `.request(Amount.ada(2))`
to her 10 XYZ offer. Her change is 5 ADA + 60 XYZ. The provider must now authorize
`SubTxDelta.ZERO.offer(Amount.ada(2)).request(Amount.asset(xyzUnit, 10))` and receives 7.7 ADA + 10 XYZ
after the same fee. The 2 ADA counts toward settlement, outside the fee cap. Compute minimum ADA
from the actual output and protocol parameters before signing. A parent cannot repair a signed
output below the minimum.

## 5. Implementation boundaries

### D7. Reuse intent processing and input selection

Keep `compose(tx1, tx2)` on its existing path. `composeSubTx(tx)` offers construction and signing
without submission, fees or collateral. `composeBatch(...)` creates a minimal parent.
Use `.parent(tx)` on that same context for explicit funding inputs or payment routes.

Share registry resolution, intent preparation and validation with `QuickTxBuilder`. Give each body
its own `TxBuilderContext`. Use one set of protocol parameters for the batch. Reject unsupported
fields, intents and extensions before signing, including any introduced during preparation.

- [AbstractTx.complete()](../src/main/java/com/bloxbean/cardano/client/quicktx/AbstractTx.java)
  retains its normal behavior. Child authoring opts into selection even when the only
  obligation comes from a target delta. The parent selects separately after reserving child inputs.
- [InputBuilders](../../function/src/main/java/com/bloxbean/cardano/client/function/helper/InputBuilders.java)
  derives funding from outputs, mint and an optional child delta. Retain
  existing wallet iterators, selection strategies, fixed input resolution and value arithmetic.
  Avoid artificial outputs or mint entries to represent a delta.
- Exact mode reuses payment conversion and fixed input resolution. It must work without a sender
  or change address. Bypass the normal output merging and minimum-ADA top-ups in `OutputBuilders`.
  Validate the resulting outputs instead.

### D8. Freeze twice and preserve the encoding

Keep `SubTransaction` as the mutable authoring model. Keep the immutable `SignedSubTx`
in `transaction-spec` so wallets and batchers can exchange it independently of QuickTx.
Defensively copy the encoded bytes and derive the child ID from the original body bytes.
A model re-encoding may produce a different ID, as explained in transaction model ADR 0004.

1. Resolve auxiliary data, script integrity and all other body-dependent hashes. Freeze the
   sub-body and sign its hash. Collect all participant witnesses before handing the child to
   the batcher. Reuse the byte-based `TransactionSigner` and `TransactionBytes` operations where
   supported. Provide an adapter for sub-body signing and leave the existing `TxSigner` contract intact.
2. `SignedSubTx.fromCbor` checks one complete three-item Dijkstra child using original spans
   from `ledger-cbor` and the strict sub-body rules planned for M7b. Reject forbidden fields,
   duplicate keys, inconsistent auxiliary data hashes and invalid supplied key signatures.
   This offline check cannot establish input ownership, unspent status or full script validity.
   QuickTx resolves inputs and scripts, checks witness coverage and verifies script integrity
   with the applicable language views and protocol parameters.
3. Embed each complete signed CBOR item unchanged under parent body key 23, in caller order.
   Use this encoding for fee estimation, evaluation, signing, persistence and submission.
   `TransactionBody.serialize()` currently rebuilds each child. Fee estimation also copies the
   mutable model. Use `TransactionBytes.withSignedSubTransactions` to splice the original items into the parent before estimating fees.
4. Freeze the parent after balancing. Its signature covers the ordered children, including
   their witnesses. Changing even a child witness requires a new parent signature. Accept only
   signers that preserve the frozen body. Verify the final bytes and submit those same bytes.

### D9. Admit only supported bodies

Apply the same rules to locally authored children and imported artifacts at the QuickTx
boundary, before reporting a delta or selecting parent funds. Reject unsupported features
with the child ID and field. A ledger-valid encoding alone does not establish support.

| Stage | Permitted child features |
| --- | --- |
| 0 | Offline encoding and signature checks only. No batch admission |
| 1 | Key-controlled spending inputs, plain ADA or multi-asset payment outputs, key witnesses, validity bounds and network ID. Require zero delta |
| 2–3 | Same fields, including exact and automatic nonzero orders subject to expiry and settlement checks |
| 4 | Add supported V4 spending, mint and burn, script witnesses, datums, redeemers, integrity hashes, reference inputs and scripts, guards and their arguments, with full accounting and evaluation |

Apply the same accounting restrictions to parent intents in a nested batch, allowing the
top-level fields needed for that stage. Reject withdrawals, certificates, votes, proposals,
treasury fields, direct deposits, balance intervals and any other unmodeled field until supported.
For example, 15 ADA in, 10 ADA out and a 5 ADA donation would appear to leave 5 ADA for the
batch under payment accounting. Reject the donation before that calculation.

### D10. Validate availability and reserve inputs

[UtxoSupplier.getTxOutput()](../../core-api/src/main/java/com/bloxbean/cardano/client/api/UtxoSupplier.java)
can return an already spent output. Initially resolve its address and confirm the exact
`(txId, index)` and value in that address's current UTxOs via `getPage()`, paging until found
or exhausted. Limit each inspection and final check to 100 uncached pages across the batch.
Reject oversized, repeated or inconsistent pages. Report unknown availability if the page limit
is reached. A backend with a direct unspent-by-reference query can use it instead. Report
spent or missing inputs separately from unknown availability (e.g. an incomplete query).
Require verified availability before parent signing and recheck before submission. Fail on
unknown status. For a pending predecessor, apply the dependency rules in D15. A later
competing spend can still cause submission to fail.

Require a nonempty spending set for every body, including the parent. Reject network mismatches,
incompatible validity windows, expired orders, duplicate child IDs and conflicting spends.
Exclude child spends from both `UtxoSelectionStrategy` and `UtxoSelector` during parent selection.
Check explicit inputs too. As a QuickTx policy, keep selected and explicit parent collateral
disjoint from all spending inputs, even where the [ledger permits overlap](https://github.com/IntersectMBO/cardano-ledger/blob/1445f59dc5d3544fe430a2f0bc2085c0298677b4/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/SubUtxoSpec.hs#L209-L226).
All inputs must exist before the batch. A body may reference an existing output another body
spends. No body may spend or reference an output created in the batch. See the
[ledger input tests](https://github.com/IntersectMBO/cardano-ledger/blob/1445f59dc5d3544fe430a2f0bc2085c0298677b4/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/SubUtxoSpec.hs#L121-L207).

### D11. Balance and verify the parent

Reuse the selection strategy, minimum ADA calculator and fee service behind the usual builders.
`SponsorBalance` owns a separate bounded loop because it must price the exact embedded bytes.
Today `FeeCalculators` can deduct fees from the largest output at the payer's address.
Track generated change by purpose throughout balancing. An authored payment to that same
address must remain intact. Keep child UTxOs out of parent signer estimation.

Estimate the complete encoded batch with placeholders only for outstanding parent witnesses.
Charge aggregate execution units and apply reference-script tiers to the combined byte count.
Within each body, count the union of spend and reference inputs. Sum across bodies without
deduplicating by script hash. Collateral alone incurs no reference-script fee. Even a key-based
spend can carry a reference script. Resolve its size or reject the input if unavailable.
See the [fee tests](https://github.com/IntersectMBO/cardano-ledger/blob/1445f59dc5d3544fe430a2f0bc2085c0298677b4/eras/dijkstra/impl/testlib/Test/Cardano/Ledger/Dijkstra/Imp/UtxoSpec.hs#L584-L785).

Apply `maxFee` to the full fee written in the parent. When collateral is required, also require
a locally authorized `maxCollateral`. Bound the actual ADA at risk (collateral inputs less
collateral return), verify that all collateral tokens return to the authorized owner and
check any declared total against that calculation. With no return, count the full collateral
input value. Validate the destination of any return.
Reject missing or exceeded limits before signing. Show both exposures separately. A higher
fee or collateral limit never increases settlement authority.

Iterate on mutable parent inputs, change, fee, collateral and evaluation until stable. Bound the
number of passes and fail on non-convergence. After any extension or callback, recheck settlement,
destinations, conservation, validity, size, budgets, limits and child bytes before signing.
Recheck the actual signed size, fee, limits and authorizations before submission. If the body
needs to change, require fresh parent signatures.

The payment equations do not cover every intent. When adding mint, burn, withdrawals, donations,
direct deposits and proposals, count their effects once. Certificate deposits and refunds require
the ordered batch and ledger state. Process child certificates in order, then parent certificates.
For example, registering the same new pool twice can incur only one deposit. Independently running
`DepositResolvers` on every body cannot establish final conservation. See the
[formal balance rules](https://github.com/IntersectMBO/formal-ledger-specifications/blob/15b60af624de190ad6c27841377a31dd227d0ec6/src/Ledger/Dijkstra/Specification/Utxo.lagda.md#L332-L382)
and [ledger accounting](https://github.com/IntersectMBO/cardano-ledger/blob/1445f59dc5d3544fe430a2f0bc2085c0298677b4/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs#L116-L156).

## 6. Scripts, plans and workflows

### D12. Prepare and evaluate Plutus V4 children

**Implemented subset.** Use `.scriptBudget(memory, steps)` per redeemer. A child may combine
V4 minting and spending, including reuse of a validator. Each spend requires a fixed input
and inline datum. Each child needs a key witness. Resolve V4 validators from inline witnesses,
existing reference inputs or scripts on new outputs. The parent uses `.withEvaluator(evaluator)`
and `.maxCollateral(amount)`. One separate ADA-only UTxO is at risk in full. The evaluator
must return usage for every `(childIndex, tag, index)` in the final batch. The parent has
a null child index.

**Parent scripts.** Use `Tx.mintAsset` with a single inline V3 or V4 policy. Use
`Tx.collectFrom(input, redeemer)` per fixed script input and `attachSpendingValidator` for
one inline V4 validator. Require matching payment credentials and inline datums. Approve the
inputs, validator, redeemers, mint, per-purpose budget and payment routes locally through
`.parent(tx, memory, steps)`. Account for spent and minted value in selection and independently
check conservation. Compute spending pointers from the sorted inputs after sponsor selection.
A V4 parent can combine spending, minting and guarding. Include each validator once and charge
each redeemer. Recompute the integrity hash whenever input selection changes. Keep a separate
guard approval and budget. Supplying requested tokens still requires exact settlement authority.

A V3 parent policy requires a zero aggregate child delta. Reject V3 mixed with V4 purposes
in that parent. V1–V2 policies and parent reference validators remain outside this subset.

**Sponsored escrow claim.** A child spends a 12 ADA escrow UTxO and pays 12 ADA to the
beneficiary. The participant resolves the validator by hash, uses the input's inline datum
and supplies the spending redeemer and any required key witnesses. The child balances at zero.
The sponsor supplies a separate input, the fee and collateral for the batch.

**Sponsored mint.** A child spends 5 ADA, mints one NFT under a V4 policy and returns 5 ADA
and the NFT to the issuer. Resolve the policy and supply its minting redeemer in that child.
Add the signed mint quantity to the consumed side, so the delta is zero.

These children can share a batch with a key payment, another independent claim using the same
validator, or a parent running its own V4 script. Resolve script material across the batch.
Each body owns its redeemers, applicable datum witnesses, language views, integrity hash and
required signatures. Include the parent's own execution in the fee and collateral calculations.

**Choosing budgets before signing.** A participant can supply a budget or estimate one in a
representative context with an approved margin. Neither guarantees success in the final order.
For position-sensitive scripts, the batcher and participants can agree on a candidate ordering,
evaluate the unsigned bodies together and finalize child budgets before collecting signatures.
If no supported evaluation path is available, reject the script batch.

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

### D13. Distinguish script visibility from settlement authority

| V4 script purpose | Visible transaction context |
| --- | --- |
| Child spending or minting | Its own body context and position in the batch |
| Child guarding | Its own body context, without the top-level guard's batch view |
| Parent spending or minting | The parent's own body context |
| Parent guarding | Parent context plus ordered child information and the arguments for that guard by body ID |

The [ledger constructs the additional view for top-level guarding](https://github.com/IntersectMBO/cardano-ledger/blob/1445f59dc5d3544fe430a2f0bc2085c0298677b4/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs#L798-L814).
Sharing a validator does not give a spending script access to another body's context.

**Key guard.** A child can call `.requireTopLevelKey(hash)`. The sponsor must call
`.approveKeyGuard(hash)` for that exact payment key. The current implementation requires
the payer to own that key.

**Script guard.** A child can instead call `.requireTopLevelScript(hash, argument)`.
The parent must explicitly supply `.approveScriptGuard(script, redeemer, memory, steps)`
with a matching V4 validator. The child argument stays in the signed body. The parent owns
the guarding redeemer and budget. Support one guard per child and at most one distinct key
and one distinct script across the batch. A key precedes the script in the parent guard list.

**Guarded royalty (future).** Alice signs an NFT sale before knowing the buyer. She includes the
royalty guard credential and a datum identifying the NFT, creator and required payment in
`required_top_level_guards` (key 24). The parent accepts the guard, includes its credential
in `guards` (key 14), resolves the script and supplies its own guarding redeemer and budget.
The guard checks payment to the creator across the completed batch and accounts for each sale
so that one payment cannot satisfy multiple royalties. For a fixed payment Alice can make
herself, an explicit child output is simpler.

`settle()` checks the parent's local spending authority. The signed guard requirement travels
with the child and the ledger enforces it even if another batcher assembles the transaction.

Check required top-level guards from both parent and children against the parent's ordered
guard set. Preserve each body's arguments. Key and native credentials require an absent datum.
Plutus credentials require one. Count key guards when indexing guarding redeemers. Reject
missing, unsupported or unauthorized guards before parent signing. See the
[guard checks](https://github.com/IntersectMBO/cardano-ledger/blob/1445f59dc5d3544fe430a2f0bc2085c0298677b4/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxow.hs#L325-L334)
and [datum rules](https://github.com/IntersectMBO/cardano-ledger/blob/1445f59dc5d3544fe430a2f0bc2085c0298677b4/eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Utxow.hs#L474-L508).

### D14. Keep TxPlan instructions separate from signed artifacts

Design each portable Java feature for equivalent TxPlan construction from the outset. Ordinary
`transaction` plans retain their meaning. Reuse existing payment, input, script and minting
intents. Modes distinguish a `sub_transaction` from a `nested_transaction`. Require
incompatible readers to reject the document, including when embedded in a flow.

An unsigned plan can resolve variables, select inputs, compute change and repeat evaluation.
For example, Alice's runtime resolves her wallet and signs the resulting order locally.

```yaml
mode: sub_transaction
transaction:
  - tx:
      from_ref: account://alice
balance:
  offer: [{unit: "<xyz-unit>", quantity: 100}]
  request: [{unit: lovelace, quantity: 20000000}]
context:
  valid_to_slot: 150000000
```

The parent plan references the resulting artifact and Bob's matching order in execution order.
The following placeholders stand for pinned values in an illustrative schema.

```yaml
mode: nested_transaction
sub_transactions:
  - signed_ref: store://orders/alice-sell
    expected_tx_id: "<alice-body-id>"
    expected_cbor_hash: "<alice-artifact-digest>"
  - signed_ref: store://orders/bob-buy
    expected_tx_id: "<bob-body-id>"
    expected_cbor_hash: "<bob-artifact-digest>"
context:
  fee_payer_ref: account://sponsor
  max_fee: 1000000  # lovelace
```

Verify the body ID and complete content digest on resolution. Different witnesses can leave
the body ID unchanged. A content-addressed reference can supply the digest. Preserve the original
bytes, fixed inputs and outputs, witnesses, validity bounds and budgets. Never substitute variables
inside signed content or regenerate a child from an authoring plan.

An imported plan grants no authority. Local policy selects approved resolvers and signers,
validates each artifact and independently approves spending, settlement, fees and collateral.
A plan can only tighten local limits. Require independent approval for nonzero exact terms
even when the document includes an expected delta.

For fixed orders use `balance: {exact: true}` and approve the delta outside the plan.
A parent's top-level `settle` uses the same `offer` and `request` arrays as the child's
`balance`. Local `.settle(...)` remains mandatory for nonzero settlement. Pin explicit
parent payments and change independently with `.parent(tx)`. For a parent mint or spend, pin the
per-redeemer budget as well. Use `script_budget: {memory: 100000, steps: 10000000}` in a child
or nested plan. A parent can cap exposure with `max_collateral: 3000000` in lovelace.
Either mode can constrain `required_top_level_key`. A child may instead specify
`required_top_level_script: {hash: "<script-hash>", argument_cbor: "<datum-hex>"}`.
The [TxPlan schema](../src/main/resources/schema/txplan-v1.schema.json) covers these fields.

### D15. Treat a nested transaction as one TxFlow submission

| Construction or execution mode | Submissions | Atomic across bodies or steps | Can consume a preceding output? |
| --- | --- | --- | --- |
| Ordinary `compose(tx1, tx2)` | One body, one submission | Yes | No |
| CIP-118 batch | Multiple bodies, one submission | Yes | Only from outside the batch |
| TxFlow `SEQUENTIAL` | One per transaction step | No | Yes, after confirmation |
| TxFlow `PIPELINED` | One per transaction step | No | Yes, from prior steps |
| TxFlow `BATCH` | Build all first, submit separately | No | Yes, from prior steps |

**Current integration.** `FlowExecutionContext.materializeSubTx` and `materializeBatch`
resolve completed predecessor outputs. For the other direction, capture a `BatchSnapshot`
before application submission. Its `materialize` method requires confirmation and a live output
at the exact parent or child ID and local index. This works with Java and YAML plans.

**Execution.** Use `FlowStep.withTxPlan` with a pinned nested plan or embed that
document under `transaction` in portable TxFlow v1. The runtime must opt in with
`FlowEngine.builder(backend).nestedTransactions(resolver, authorize)`. Require literal
pins, local approval and a current slot. A child alone cannot be a submission step.
Ordinary steps in the same flow also use Dijkstra encoding.

The existing [ChainingMode](../../txflow/src/main/java/com/bloxbean/cardano/client/txflow/ChainingMode.java)
controls submission order. Sequential execution waits for the parent to confirm with explicit
phase-two success. Pipelined execution submits each step before building the next. Batch execution
builds and signs every step before submitting any of them. Both chained modes submit in order,
check each returned ID and stop on an uncertain submission. An earlier accepted transaction
can still confirm. Keep its attempt available for recovery and reject automatic rollback rebuilds.

**Pending outputs.** Build each nested step against a snapshot of earlier signed effects.
Exclude prior spends and reserved collateral. Allow explicit inputs and address-based funding
from `fundsFrom` or a selected dependency. `needs` alone only establishes ordering. On inclusion
of a producer, use live UTxOs and require explicit phase-two success. A previously observed parent
that disappears requires reconciliation. A missing or spent output cannot be restored from
the local snapshot. Recheck the signed candidate before submission and expose successful
nested outputs to callers only after confirmation. Use sequential execution when an evaluator
cannot resolve pending inputs.

Use the producer's [named output selector](../../txflow/src/main/java/com/bloxbean/cardano/client/txflow/model/FlowOutputSelector.java)
to bind a child ID and local output index. For example, `settlement` binds `alice_change` to
Alice's child output 0. A consumer keeps `flow_output: {step: settlement, output: alice_change}`.
Resolve it to `aliceChildId#0` even when the parent also has output 0. Existing unqualified
index selectors continue to address the parent.

### D16. Recover by signed identity

`BatchSnapshot.capture(bytes).payload()` uses TxFlow's signed payload format. Persist it
before submitting. `BatchSnapshot.recover(payload, resolver)` checks the digest and transaction
ID, then reads children and reservations from the original bytes. `observe(backend)` looks up
the parent on each call. A missing record leaves the outcome unknown. A confirmed transaction
must report a block and explicit script validity. `consumedInputs` distinguishes spends from
collateral. For application-managed submission the application owns reservations and retries.

With a configured store the engine persists the original parent including ordered child bytes,
validity bounds and reservations before submission. It leases spending and collateral inputs
across active workflows that share the store. Recovery reacquires the recorded resources.
These leases end with the execution and cannot prevent external spends. The recovery
coordinator requires explicit inclusion and validity for batches. It leaves an unobserved
batch in `RECOVERY_REQUIRED` without resubmitting it. Rollback dependency checks include
the signed child IDs as well as the parent ID.
After signing and acquiring leases, the runner fetches a new slot and checks the
signed candidate again before submission. Reconcile an uncertain submission before retrying.
Only the application can initiate replay. After reconciliation, call
`snapshot.reauthorize(backend, approval)` with fresh local approval for the ordered children.
Reject an included transaction or an unknown backend result. For an absent parent, recheck
the current slot, live inputs, fees, collateral, script evaluation and signing authority.
`BatchContext.verifyForResubmission` reproduces the authorized candidate and verifies the
original signature and exact byte equality. A different selection or encoding requires a
fresh signature. Reauthorization returns the original bytes and never submits them.

| Operation | Bytes to preserve | Signatures required |
| --- | --- | --- |
| Resubmit identical transaction | Entire signed batch | Reuse all |
| Change parent or reorder children | Every retained child, byte for byte | Evaluate the new order and sign the new parent |
| Change a child body or budget | Unchanged siblings | Rebuild and re-sign the changed child, then sign the new parent |

On rollback, reverse the effects of the entire inclusion and reconcile dependent steps.
For a confirmed phase-2 failure, record only collateral consumption and any collateral return.
Do not expose normal parent or child outputs as settled. Reconcile the original orders before
reusing them, since a failed batch may leave their spending inputs available.

### D17. Defer optional nested aggregation in TxStream

Keep the existing payment-merging planner unchanged. Reject nested work items until a dedicated
planner can group immutable children by compatible validity, disjoint spends, size, execution
budgets and authorized settlement, fees and collateral. Track child IDs across retries and
rebatching and detect conflicting artifacts for the same ID. Never merge signed outputs.
Report invalid candidates individually
before submission and share the atomic outcome across all members after submission.

### Follow-up decisions

Decide separately whether TxFlow should produce signed artifacts or TxStream should aggregate
them.
D12–D13 apply regardless of the evaluator backend.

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

**Release gate.** [ADR 0003 M7b](../../transaction-spec/adr/0003-one-era-aware-ledger-cbor-reader.md)
remains a prerequisite under ADR 0004. Re-pin the ledger and conformance vectors to the
fork release, recheck the formal rules and verify strict Dijkstra decoding before shipping.
The local prototype uses a restricted field list, shared Conway shape checks and specific
checks for guards, V4 witnesses and reference scripts. Validation copies never participate in hashes
or signatures. Devnet acceptance cannot replace independent ledger conformance tests.

### Implementation status on 2027-01-02

| Stage | Verified scope | Remaining work |
| --- | --- | --- |
| T0–T1 | Offline signing, pinned bytes, key sponsorship, stale inputs, reference-script fees and devnet confirmation | Strict Dijkstra decoding and fork vectors |
| T2 | Automatic and exact swaps, request-only orders, expiry, two- and three-party netting | Wider ledger vectors |
| T3 | Exact parent exchange, routed payments and change, token compensation and ADA subsidy | Recheck against fork parameters |
| T4 | V4 spending, minting, burns and guard checks, shared validators, repeated pointers, combined parent scripts, V3 independent balance, existing references, CIP-172 and aggregate limits | Independent fork vectors and full V3 cost model verification |
| T5 | All three Java and YAML execution modes, mixed flows, leases, child bindings, cross-process recovery, explicit replay, live rollback and phase-two rejection | Confirm collateral consumption on a producer that includes phase-two-invalid transactions |
| T6 | Ordinary merging unchanged. Nested work items rejected | Optional dedicated planner deferred |

See [local devnet instructions](../README.md#run-the-nested-transaction-tests-on-yano)
and [YanoDijkstraIT](../src/it/java/com/bloxbean/cardano/client/quicktx/YanoDijkstraIT.java).
All 33 cases passed on a disposable Dijkstra devnet with JuLC. The tested build combined
[Yano #468](https://github.com/bloxbean/yano/pull/468) with
[#473](https://github.com/bloxbean/yano/pull/473),
[#474](https://github.com/bloxbean/yano/pull/474) and
[#475](https://github.com/bloxbean/yano/pull/475) at the revisions pinned in the devnet
instructions. The 32 cases that do not roll back the chain also passed on the shared devnet.
All 15 tests in the [three CBOR conformance gates](../../.github/workflows/cbor-conformance.yml)
passed with [dataset revision a5ce5c28](https://github.com/r2rationality/cardano-cbor-dataset/commit/a5ce5c28c8933ba85233d4989c0e3fe51a1d9d17).
These cover the existing reader and model. M7b still requires the final fork rules and vectors.

- A three-party exchange referenced an existing input spent by another child. The V4
  reference-input case left the script UTxO unspent. The CIP-172 new-output case also confirmed.
  A separate standalone V4 publication check reproduced [Yano #470](https://github.com/bloxbean/yano/issues/470)
  on #468 alone and confirmed on the combined build. The V3 policy confirmed with the
  [expected JuLC warning](https://github.com/bloxbean/yano/issues/471). The devnet inherits
  all 251 entries of the Conway V3 cost model. Verification against fork parameters remains open.
- A parent spent, minted and guarded with one V4 witness. Java and YAML produced identical bytes.
  In all three modes, a portable flow spent two parent escrow inputs alongside a child mint.
  A second flow rejected a competing lease and then spent a named child output. Mixed flows
  chained an ordinary payment through a nested step and back. Refusing the second approval
  left the first attempt signed in batch mode and submitted in pipelined mode.
- Retry tests changed the child order and replaced a single signed budget while preserving sibling
  bytes. A separate JVM submitted a stored signed batch and exited before recording the outcome.
  Recovery observed confirmation and refused replay. An isolated rollback removed two batches,
  including the child output that funded the second. Reauthorization of the dependent batch failed
  until the first batch reconfirmed. Both batches then confirmed with their original signed bytes.
- A failing guard stopped signing. Yano rejected an under-budget transaction at admission and
  a replacement confirmed using the original inputs. The [mempool policy](https://github.com/bloxbean/yano/blob/cbc59da55090d01662e42ce7d5eed24e83cc6d13/runtime/src/test/java/org/yanoproject/runtime/mempool/LedgerMempoolTest.java#L683-L701)
  prevents confirmed phase-two failure on this devnet. [SubTxPlanTest](../../txflow/src/test/java/com/bloxbean/cardano/client/txflow/exec/SubTxPlanTest.java)
  simulates that outcome through the runner and recovery coordinator. Only collateral is consumed
  and no normal outputs are exposed. A separate test advances the slot during signing and verifies
  that an expired batch never reaches the submission API.

### Acceptance criteria for the complete target

Develop TxPlan support alongside stages 1–4. For each supported portable capability, test
YAML round trips, rejection by incompatible readers and Java/plan equivalence given identical
inputs and parameters. Check backward compatibility of ordinary QuickTx, TxPlan and flow paths.

| Test group | Stage and scope | Acceptance evidence |
| --- | --- | --- |
| T0 | 0 · Encoding, signing and plan boundaries | Round-trip ledger-accepted CBOR whose model encoding differs. Reject invalid signatures, forbidden keys and substituted witnesses with the same body ID. |
| T1 | 1 · Sponsored key payments | Confirm on a Dijkstra devnet with byte-identical children. Reject pre-Dijkstra use, missing spending inputs, spent or unverified references, donations and missing or exceeded fee caps, including fees from scripts on spent inputs. |
| T2 | 2 · Automatic and exact orders | Match the two- and three-party examples. Check self-payment, request-only selection, unrelated tokens, zero change and minimum ADA. Reject forgotten change, mismatched approval, missing expiry, duplicate spends and same-batch chaining. |
| T3 | 3 · Parent settlement | Exercise Babel fees and explicit minimum ADA subsidy. Reject a one-lovelace mismatch, unexpected asset, implicit funding or changed destination. Preserve payments at the fee address and recheck after extensions. |
| T4 | 4 · V4 and guards | Sponsor spending and minting. Mix key and script children, shared validators and parent scripts. Test repeated pointers, reordered children, insufficient budgets, legacy balance, guard success and failure, aggregate limits, collateral caps and unsupported evaluators. Allow references to existing spends. |
| T5 | 5 · TxFlow | Consume a named child output. Recover exact signed bytes, reconcile uncertain submissions and test all three retry cases, phase-2 failure and rollback across body IDs. |
| T6 | 6 · Optional workflow extensions | Test deduplication across membership changes and unchanged payment merging. Specify evidence for artifact-producing steps if adopted in the follow-up ADR. |

## 9. Decisions on review questions

1. Keep `offer` and `request` optional. They express net amounts for automatic selection.
   Balanced payments omit both. Fixed orders derive the delta and require independent approval.
2. Use explicit local values for exchange, recipients, fees, guards and collateral. An
   application may apply its own policy before calling these methods. Defer a callback API.
3. Start with exact settlement and one funding key. A separately signed counter-order lets
   another party sponsor the fee. Revisit bounded terms when a concrete routing policy exists.
4. Accept byte-preserving signers and verify their results. The local account adapter is
   tested. Require equivalent byte-preservation tests for each additional wallet adapter.
5. Keep ADA subsidies explicit. The participant must include sufficient ADA in each output
   before signing. Automatic suggestions may be added later without granting funding authority.

## Revision history

- **2026-12-25** Initial proposal for sponsorship, order construction and parent settlement.
- **2026-12-30** Added target deltas, exact parent authorization, encoding and ledger constraints.
- **2026-12-31** Addressed [reviewer1](https://github.com/bloxbean/cardano-client-lib/pull/787#issuecomment-8228160437)
  and [reviewer2](https://github.com/bloxbean/cardano-client-lib/pull/787#issuecomment-8247204105)
  feedback on signing, sponsor limits, import checks, use cases and integration boundaries.
- **2027-01-01** Recorded the offline API, portable terms, V4 execution, parent scripts, sequential TxFlow, explicit replay, devnet rollback evidence and release gates.
- **2027-01-01** Extended nested TxFlow execution to pipelined and batch modes with pending output checks, mixed payments and recovery of partial submissions.
- **2027-01-02** Recorded acceptance on the combined Yano build and the standalone V4 publication check.
