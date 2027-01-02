## QuickTx Module (cardano-client-quicktx)

Simple high-level API for creating and sending transactions. The QuickTx module provides two main approaches for transaction building:

1. Use the **direct API** to build payments and script transactions with `Tx`.
2. Use **TxPlan YAML** to describe transactions in a portable document.

## QuickTx API Usage

### Basic Transaction Building

Create transactions using the fluent API:

```java
// Simple payment transaction
Tx tx = new Tx()
    .from("addr_test1_sender")
    .payToAddress("addr_test1_receiver", Amount.ada(5));

// Script transaction with datum
Tx spend = new Tx()
    .from(senderAddress)
    .collectFrom(scriptUtxo, redeemer)
    .attachSpendingValidator(validator)
    .payToContract(contractAddress, Amount.ada(10), datum);
```

### Using QuickTxBuilder

Build and submit transactions:

```java
QuickTxBuilder builder = new QuickTxBuilder(backendService);

TxResult result = builder
    .compose(tx)
    .feePayer("addr_test1_fee_payer")
    .withSigner(SignerProviders.signerFrom(account))
    .completeAndWait();
```

### Offline Dijkstra children

The [nested transaction API](adr/nested-transactions.md) is experimental and intended for local
devnets. Start with a plain payment funded by a payment key. It uses the configured UTxO
supplier and protocol parameters to select inputs and return change. An exact payment needs no
change output. The child pays no fee and cannot be submitted independently.

```java
Tx payment = new Tx().from(alice.baseAddress()).payToAddress(bobAddress, Amount.ada(10));
TxPlan plan = TxPlan.subTransaction(payment).validTo(expirySlot);
SignedSubTx child = builder.composeSubTx(plan)
    .withSigner(SignerProviders.subSignerFrom(alice))
    .buildAndSign();
```

For direct use, `builder.composeSubTx(payment).validTo(expirySlot)` builds the same child.
Use `TxPlan.from(plan.toYaml())` to restore the unsigned instructions. A portable plan can also
use a local account reference. Resolve it with `.withSignerRegistry(registry)` and supply the
byte signer explicitly. A fixed `collect_from` input is looked up by hash and index even if the
Java caller supplied a UTxO with values.

```yaml
mode: sub_transaction
context:
  valid_to_slot: 150000000
transaction:
  - tx:
      from_ref: account://alice
      intents:
        - type: payment
          address: addr_test1_receiver
          amounts:
            - unit: lovelace
              quantity: 10000000
```

With TxFlow, `FlowExecutionContext.materializeSubTx(plan, flow, result)` resolves named
`flow_output` inputs from a completed flow into a fresh plan. A child cannot be a standalone
submission step or a TxStream work item.

Exchange the signed bytes separately from the plan. Use
`SignedSubTx.fromCbor(bytes, expectedTxId, expectedCborHash)` with independently pinned values.
The ID identifies the original body, while the CBOR hash also covers witnesses. Import checks
signatures and a restricted set of encodings. It cannot establish ownership, balance
or unspent status.

### Offline fee sponsorship

A sponsor can assemble a Dijkstra parent when signed children balance in aggregate. Supply the current slot, the fee payer and the local fee ceiling explicitly.
The builder returns the signed CBOR bytes. Keep those bytes unchanged.

```java
byte[] batch = builder.composeBatch(child)
    .currentSlot(currentSlot)
    .feePayer(sponsor.baseAddress())
    .maxFee(Amount.ada(1))
    .withSigner(bytes -> TransactionSigner.INSTANCE.sign(bytes, sponsor.hdKeyPair()))
    .buildAndSign();
```

The builder checks the children against the local UTxO supplier, selects separate sponsor
inputs, returns all change to the payer and prices the encoded batch with one sponsor witness.
The parent inherits the intersection of the validity windows. When an input carries a
reference script, configure a script supplier, the Dijkstra fee tiers and
`.maxRefScriptSizePerTx(bytes)` with the network's protocol parameter 35. The build fails
if script size or input availability cannot be established. Use a supplier that reports the
current UTxOs, including reference script hashes, and supports paging by exact address.
Each batch inspection and final input check allows 100 uncached pages across all addresses.
Exhausting that limit means availability is unknown and stops signing.

For a portable plan, pin each signed artifact in order. Only the runtime resolves the
references. A plan can tighten the fee limit and constrain the payer. It cannot authorize
either on its own.

```java
TxPlan plan = TxPlan.nestedTransaction(SignedSubTxRef.of("store://alice", child))
    .feePayer(sponsor.baseAddress())
    .maxFee(BigInteger.valueOf(500000));

String yaml = plan.toYaml();
byte[] batch = builder.composeBatch(TxPlan.from(yaml), approvedStore::readBytes)
    .currentSlot(currentSlot)
    .feePayer(sponsor.baseAddress())
    .maxFee(Amount.ada(1))
    .withSigner(bytes -> TransactionSigner.INSTANCE.sign(bytes, sponsor.hdKeyPair()))
    .buildAndSign();
```

The YAML below uses illustrative hashes. Replace both with the values pinned for the artifact.

```yaml
mode: nested_transaction
sub_transactions:
  - signed_ref: store://alice
    expected_tx_id: "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    expected_cbor_hash: "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
context:
  fee_payer: addr_test1_sponsor
  max_fee: 500000
```

A plan may supply one `tx` with only `collect_from` inputs to fix the sponsor UTxOs.
Use `FlowExecutionContext.materializeBatch(plan, flow, result)` to resolve named inputs from
a completed TxFlow before calling `composeBatch`. The builder independently checks the live
UTxOs. A fee cap alone authorizes no settlement.

### Orders and parent settlement

A positive delta leaves value for the other bodies. A negative delta requests value from them.
Omit both terms for a balanced child. For an order with automatic selection and change, use
a finite expiry and specify the intended exchange independently of any explicit payments.

```java
TxPlan order = TxPlan.subTransaction(new Tx().from(alice.baseAddress()))
    .offer(Amount.asset(xyzUnit, 100))
    .request(Amount.ada(20))
    .validTo(expirySlot);
SignedSubTx sell = builder.composeSubTx(TxPlan.from(order.toYaml()))
    .withSigner(SignerProviders.subSignerFrom(alice)).buildAndSign();
```

For fixed inputs and outputs, use `TxPlan.subTransaction(tx).exact().validTo(expirySlot)`
with `builder.composeSubTx(plan).prepareExact()`. Supply only `collectFrom` and payment
intents. Review the frozen bytes and `analyzeBalance()`. Call `sign(signer, expectedDelta)`
with independently approved terms. Exact mode adds no change or minimum ADA.

If a buyer signs an offsetting order, pass both children to `composeBatch(sell, buy)`.
The sponsor pays only the fee. To accept Alice's offer directly, the provider must approve
the opposite net amounts in addition to the fee.

```java
SubTxDelta terms = SubTxDelta.ZERO.offer(Amount.ada(20)).request(Amount.asset(xyzUnit, 100));
var batch = builder.composeBatch(sell).currentSlot(currentSlot)
    .feePayer(provider.baseAddress()).maxFee(Amount.ada(1));
BatchBalance report = batch.analyzeBalance();
byte[] signed = batch.settle(terms)
    .withSigner(SignerProviders.subSignerFrom(provider)).buildAndSign();
```

Use `.parent(tx)` to approve specific parent inputs, payments or a different change address.
The provider also pays the fee. A nested plan's `.settle(terms)` constrains the exchange.
It cannot replace local approval. In YAML use top-level `balance` for the child and `settle`
for the parent, each with arrays of `offer` and/or `request` amounts. Fixed orders use
`balance: {exact: true}`.

### Plutus scripts and guards

A child can spend fixed script inputs with inline datums and mint under V4 policies.
Include a signing key input. Use `.scriptBudget(memory, steps)` before signing. This budget
applies to **each** redeemer. A validator can serve several purposes. Supply it inline,
through `Tx.readFrom(...)` on an existing UTxO or on a new output under CIP-172.
A new output carrying a script needs no reference input.

The parent requires `.withEvaluator(evaluator)` and a local cap such as
`.maxCollateral(Amount.ada(3))`. The entire selected ADA-only collateral UTxO is at risk.
The evaluator receives the final ordered batch. Return one usage per body, redeemer tag
and index. A null child index identifies the parent. Missing, duplicate or over-budget
results stop signing. See [YanoDijkstraIT](src/it/java/com/bloxbean/cardano/client/quicktx/YanoDijkstraIT.java)
for a Yano adapter.

| Child requirement | Local parent approval |
| --- | --- |
| `.requireTopLevelKey(hash)` | `.approveKeyGuard(hash)` for the sponsor payment key |
| `.requireTopLevelScript(hash, argument)` | `.approveScriptGuard(script, redeemer, memory, steps)` for the matching V4 script |

Each child may require one guard. A batch may combine one key guard and one script guard.
In YAML use `required_top_level_key` or `required_top_level_script: {hash: "...", argument_cbor: "..."}`,
`script_budget: {memory: 100000, steps: 10000000}` and `max_collateral` in lovelace.

A parent can mint under one inline V3 or V4 policy. Use `Tx.mintAsset(script, asset, redeemer)`
and approve the exact intent and budget with `.parent(tx, memory, steps)`. For a portable plan,
use `.addTransaction(tx).scriptBudget(memory, steps)` and repeat local approval at runtime.
Use explicit payments to route minted assets. A V3 parent must balance independently.
A V4 parent may supply an approved child request through `.settle(terms)`. It can also spend
fixed inputs with inline datums under one inline V4 validator. Repeat `collectFrom` for additional
inputs. The budget applies to each spend and mint separately. A script guard has its own approval
and budget. The same V4 validator can serve all three purposes.

```java
Tx claim = new Tx()
    .collectFrom(escrowInput, redeemer)
    .attachSpendingValidator(validator)
    .payToAddress(beneficiary, Amount.ada(12));
TxPlan plan = TxPlan.nestedTransaction(SignedSubTxRef.of("store://payment", child))
    .addTransaction(claim).scriptBudget(100_000, 10_000_000);

byte[] signed = builder.composeBatch(TxPlan.from(plan.toYaml()), approvedStore::readBytes)
    .parent(claim, 100_000, 10_000_000)
    .currentSlot(currentSlot).feePayer(sponsor.baseAddress())
    .maxFee(Amount.ada(1)).maxCollateral(Amount.ada(3))
    .withEvaluator(evaluator).withSigner(SignerProviders.subSignerFrom(sponsor))
    .buildAndSign();
```

The local `claim` must come from the approver. Check the expected inputs, redeemers, validator
and recipients independently of any plan received from another party. A V3 parent policy cannot
be combined with V4 spending or guarding in that parent.

### Nested transactions in TxFlow

A nested step submits the whole signed batch once. Use a pinned `nested_transaction` plan
in `FlowStep.withTxPlan` or under the step's `transaction` in portable TxFlow v1 YAML.

```java
var step = FlowStep.builder("settlement")
    .withTxPlan(TxPlan.nestedTransaction(SignedSubTxRef.of("store://alice", child)))
    .bindOutput("alice_change", FlowOutputSelector.child(child.getTxId(), 1))
    .build();
var flow = TxFlow.builder("payments").withChainingMode(ChainingMode.PIPELINED)
    .addStep(step).build();
var engine = FlowEngine.builder(backend).executor(workers).maintenanceExecutor(maintenance)
    .store(store)
    .nestedTransactions(approvedStore::readBytes, (id, batch) -> batch
        .feePayer(sponsor.baseAddress()).maxFee(Amount.ada(1))
        .withSigner(SignerProviders.subSignerFrom(sponsor)))
    .build();
var result = engine.executeSync(FlowExecutionRequest.builder(flow).build());
```

Use the child's actual local output index. The example assumes payment at index 0 and change
at 1. In YAML use `select: {child_id: "<child-id>", output_index: 1}`. Omitting `child_id`
selects a parent output. Use `flow_output: {step: settlement, output: alice_change}` in a later
step to spend that exact output. Use `fundsFrom("settlement")` for automatic selection by
address. A `needs` relationship alone only orders the steps.

Choose the mode with `withChainingMode` in Java or `spec.execution.mode` in YAML.

| Mode | When the next step starts |
| --- | --- |
| `SEQUENTIAL` (default) | After confirmation and explicit phase-two success of the nested parent |
| `PIPELINED` | After the preceding submission is accepted with its expected transaction ID |
| `BATCH` | During the build phase. All steps must sign before the first submission |

Each nested step is atomic. TxFlow submits steps separately in order, so an earlier step can
confirm even if a later one fails. In both faster modes, the engine can build against pending
outputs from earlier signed transactions. It publishes nested outputs only after confirmation
and phase-two success. Use sequential mode if a script evaluator requires confirmed inputs.
Ordinary payments in a flow with nested steps also use Dijkstra encoding.

If a submission is uncertain, reconcile the stored attempts before retrying. Pipelined and
batch flows with nested steps reject automatic rollback rebuilds. TxStream rejects nested
work items.

### TxFlow recovery

The engine records signed bytes and input reservations before submission when a store is
configured. If submission is uncertain, `engine.recover(...)` checks the signed identity and
requires an explicit on-chain outcome. An absent batch requires reconciliation. There is no
automatic replay. Keep the original bytes and recheck availability, expiry and approvals.

For application-managed submission, use `BatchSnapshot.capture(signed)` from TxFlow.
Persist `snapshot.payload()` and reserve `snapshot.reservations()` before submission. Verify stored bytes on restart with
`BatchSnapshot.recover(payload, resolver)`. An inline payload accepts a null resolver.
A missing parent leaves the outcome unknown. Reconcile it before retrying.
For confirmed transactions, `consumedInputs(backend)` returns normal spends on success
or collateral alone on phase-two failure.

For an explicitly approved retry after reconciliation, supply a fresh context with the original
ordered children and current local terms. For example, a payment sponsor can reuse the signatures
without providing any signing keys.

```java
var approval = builder.composeBatch(child)
    .feePayer(sponsor.baseAddress()).maxFee(Amount.ada(1));
byte[] replay = snapshot.reauthorize(backend, approval);
```

This checks the inclusion status, current slot, live inputs, terms, limits and signatures.
For scripts, supply the evaluator and collateral cap again. Reauthorization returns the original
bytes without submitting them. If input selection or any encoded detail changes, sign a new parent.
A missing transaction alone cannot establish that an earlier submission failed.

```java
var bindings = Map.of("alice_change", new TransactionInput(sell.getTxId(), 0));
TxPlan resolved = snapshot.materialize("settlement", bindings, nextPlan, backend);
```

The next plan uses `flow_output: {step: settlement, output: alice_change}`. Bind the actual
output index within the selected child or parent. The snapshot checks confirmation and current
availability. Keep tracking rollbacks and competing spends.

#### Run the nested transaction tests on Yano

The pre23 release drops transactions that use an existing V4 reference script during block
selection. The tested build combines [Yano #468](https://github.com/bloxbean/yano/pull/468)
with [#473](https://github.com/bloxbean/yano/pull/473) for standalone V4 publication,
[#474](https://github.com/bloxbean/yano/pull/474) for V3 cost model checks and
[#475](https://github.com/bloxbean/yano/pull/475) for skipped epochs. To reproduce it,
use Java 25 in a fresh Yano checkout and build the pinned revisions below.

```sh
git fetch origin refs/pull/468/head refs/pull/473/head refs/pull/474/head refs/pull/475/head
git switch --detach cbc59da55090d01662e42ce7d5eed24e83cc6d13
git merge --no-ff --no-edit d14b94248916a04b2609b0a3447291bcdb2a3cc0
git merge --no-ff --no-edit 9ee9e3d67c8a513750b69a4c302a19002fa25e1e
git merge --no-ff --no-edit 84e890725a3a909d224ddad8c396bebe6c107066
./gradlew :app:quarkusBuild
devnet=$(mktemp -d)
cp -R app/build/yano.jar app/config "$devnet/"
cd "$devnet"
```

Start the Dijkstra devnet with JuLC. The HTTP API listens on loopback. Yano also needs
a free node port (17337 below) for block production.

```sh
java -Xmx768m -Dquarkus.profile=devnet-dijkstra -Dquarkus.http.host=127.0.0.1 \
  -Dquarkus.http.port=17070 -Dyano.server.port=17337 \
  -Dyano.block-producer.script-evaluator=julc -jar yano.jar
```

Once Yano is producing blocks, run the following from the CCL root in another terminal
with Java 17. Use `--rerun` to run against the current chain even if Gradle has cached a result.

```sh
YANO_DIJKSTRA_PORT=17070 ./gradlew :quicktx:integrationTest --tests '*YanoDijkstraIT' --rerun
```

The rollback test rewinds the entire node and replays two dependent batches in order.
Use a separate disposable devnet with fresh chain state for this test. For example, run the full suite against a second node on port 17071.

```sh
YANO_DIJKSTRA_PORT=17071 YANO_DIJKSTRA_DISPOSABLE=true ./gradlew :quicktx:integrationTest --tests '*YanoDijkstraIT' --rerun
```

The tests skip when `YANO_DIJKSTRA_PORT` is unset. Each case waits for the mempool to
catch up around epoch boundaries and keeps explicit expiry slots within the current epoch.
The tests fund fresh accounts through the local faucet and use the Blockfrost backend
to submit the exact signed bytes and check confirmed parent and child IDs, fees and UTxOs.
They cover a two-child YAML plan, an externally encoded
child with reversed body keys, and the fee for a reference script on a spent input. The
script test uses the devnet limit of 204,800 bytes. A competing spend test verifies
that Yano rejects the whole stale batch and that the unaffected child can still settle
with its original signature. The suite also covers a token swap, an ADA subsidy in exchange
for tokens, both guard types, combined spending and minting, V3 and V4 parent minting, changed
budgets, reordered children, CIP-172 and YAML flows with named child outputs in all three modes.
The pipelined and batch cases also mix ordinary payments with nested steps and refuse a second
approval to check which transactions reached the network.
It also checks a three-party exchange, V4 burns, a failing guard, parent escrow claims, recovery
after a submitting JVM exits and rejection of a transaction with an insufficient script budget.
Yano rejects phase-two-invalid transactions at admission. Confirmed collateral loss is covered
by the simulated backend in `SubTxPlanTest`.
The existing V4 reference-input test publishes the script in a child output, confirms a
second batch that uses it, and checks that the script-bearing UTxO remains unspent.
Stop Yano with Ctrl+C when done.

### Stake deposit refunds

When deregistering a stake address, supply the deposit paid at registration in lovelace if the network's
`keyDeposit` has changed. For example, if the original deposit was 2 ADA and the current deposit is 3 ADA,
pass 2,000,000 lovelace.

```java
Tx tx = new Tx()
    .deregisterStakeAddress(account.stakeAddress(), BigInteger.valueOf(2_000_000))
    .from(account.baseAddress());
```

In a TxPlan, set `refund_amount` on the `stake_deregistration` intent.

```yaml
transaction:
  - tx:
      from: addr_test1_sender
      intents:
        - type: stake_deregistration
          stake_address: stake_test1_stake
          refund_amount: 2000000
```

QuickTx uses this amount for the refund output and for the Dijkstra `UnregCert`. If you omit it,
QuickTx assumes the current `keyDeposit` still matches the recorded deposit.

Within a transaction, registrations and deregistrations must alternate for each stake credential.
A base address and its reward address refer to the same credential. Changing the refund amount or
certificate form cannot make two consecutive deregistrations or registrations valid. QuickTx also
rejects identical stake registration or deregistration certificates anywhere in the transaction.

### Signer Registry & URI References

QuickTx resolves senders, fee payers, collateral payers, and extra witnesses from URI-style references using a pluggable `SignerRegistry`. This keeps YAML free from secrets while letting the runtime decide how to sign:

```java
SignerRegistry registry = new DefaultSignerRegistry()
    .addAccount("account://ops", opsAccount)
    .addPolicy("policy://nft", policy);

Tx tx = new Tx()
    .fromRef("account://ops")
    .payToAddress("addr_test1_receiver", Amount.ada(5));

TxResult result = builder
    .compose(tx)
    .withSignerRegistry(registry)
    .feePayerRef("account://ops")
    .withSignerRef("policy://nft", "policy")
    .completeAndWait();
```

- `fromRef` defers sender selection and automatically provides the payment signer.
- `feePayerRef` / `collateralPayerRef` resolve to a wallet or preferred address at compose time.
- `withSignerRef(ref, scope)` adds additional witnesses such as `stake`, `drep`, or `policy`.
- Mixing address-based APIs with references is allowed; conflicts raise a `TxBuildException`.

Native minting can use the same policy reference without embedding the policy script in YAML:

```java
Tx tx = new Tx()
    .fromRef("account://ops")
    .mintAssets(PolicyRef.ref("policy://nft"), new Asset("ExampleToken", BigInteger.ONE), "addr_test1_receiver");
```

```yaml
transaction:
  - tx:
      from_ref: account://ops
      intents:
        - type: minting
          policy_ref: policy://nft
          assets:
            - name: ExampleToken
              value: 1
          receiver: addr_test1_receiver
```

`policy_ref` is for native `Policy`-backed minting. Plutus minting continues to use validator attachment or reference-script workflows.

### Script Registry & Attachment References

Validator and native script witnesses can also be kept out of YAML and resolved at build time through a `ScriptRegistry`.

```java
ScriptRegistry scripts = new DefaultScriptRegistry()
    .addPlutusScript("validator://mint", mintValidator)
    .addNativeScript("native://policy", nativeScript);

Tx tx = new Tx()
    .fromRef("account://ops")
    .payToAddress("addr_test1_receiver", Amount.ada(5))
    .attachMintValidator(ScriptRef.ref("validator://mint"))
    .attachNativeScript(ScriptRef.hash(nativeScript.getPolicyId()));

Transaction transaction = builder
    .compose(tx)
    .withSignerRegistry(registry)
    .withScriptRegistry(scripts)
    .build();
```

The same references can be represented in TxPlan YAML:

```yaml
version: 1.0
transaction:
  - tx:
      from_ref: account://ops
      intents:
        - type: payment
          address: addr_test1_receiver
          amounts:
            - unit: lovelace
              quantity: 5000000
      scripts:
        - type: validator
          role: mint
          script_ref: validator://mint
        - type: native_script
          script_hash: f711cc44f1611e6784f13ca21a0863ed2923d065d4493ef24246ea46
```

`script_ref` is a runtime registry reference, not a Cardano on-chain reference script. On-chain reference scripts still use reference inputs, `script_ref_bytes`, and the existing reference-script resolver flow. `script_hash` can resolve Plutus scripts through a configured `ScriptSupplier`; logical `script_ref` values require a `ScriptRegistry`.

For TxPlan execution, configure registries on the composed context:

```java
TxPlan plan = TxPlan.from(yaml);

Transaction transaction = builder
    .compose(plan, registry, scripts)
    .build();
```

## TxPlan YAML Serialization

### Overview

TxPlan provides a powerful YAML-based approach for defining transactions with configuration management capabilities. Benefits include:

- **Configuration-driven**: Define transactions in YAML files
- **Variable resolution**: Use placeholders for dynamic values
- **Context properties**: Centralized fee payer, collateral, and validity settings
- **Multiple transactions**: Define complex multi-step operations
- **Version control friendly**: Human-readable transaction definitions

### Basic Usage

#### Creating a TxPlan

```java
// From a transaction
Tx tx = new Tx()
    .from("addr_test1_sender")
    .payToAddress("addr_test1_receiver", Amount.ada(5));

TxPlan plan = TxPlan.from(tx)
    .feePayer("addr_test1_fee_payer")
    .validTo(2000L);

String yaml = plan.toYaml();
```

#### Loading from YAML

```java
// Complete restoration with context
TxPlan plan = TxPlan.from(yaml);

// Just transactions (legacy compatibility)
List<AbstractTx<?>> transactions = plan.getTxs();
```

#### Integration with QuickTxBuilder

```java
// Direct integration
QuickTxBuilder.TxContext context = builder.compose(plan);
TxResult result = context
    .withSigner(SignerProviders.signerFrom(account))
    .completeAndWait();
```

### YAML Format

#### Basic Structure

```yaml
version: 1.0
variables:
  sender_ref: account://ops_sender
  receiver: addr_test1_receiver_address
  amount: 5000000
context:
  fee_payer_ref: account://ops
  collateral_payer_ref: account://ops
  signers:
    - ref: policy://nft
      scope: policy
  required_signers:
    - ab123def
    - cd456efa
  valid_from_slot: 1000
  valid_to_slot: 2000
transaction:
  - tx:
      from_ref: ${sender_ref}
      intents:
        - type: payment
          address: ${receiver}
          amounts:
            - unit: lovelace
              quantity: ${amount}
```

Address-based fields (`from`, `fee_payer`, `collateral_payer`) remain valid for backward compatibility; mix and match them with references as needed.

#### Context Properties

- **fee_payer**: Address that pays transaction fees
- **fee_payer_ref**: Registry reference that resolves to a wallet or address for paying fees
- **collateral_payer**: Address that provides collateral for script transactions
- **collateral_payer_ref**: Registry reference used when collateral should be derived at runtime
- **signers**: Array of `{ ref, scope }` entries resolved via the registry for extra witnesses
- **required_signers**: List of required signer credentials (hex-encoded)
- **valid_from_slot**: Transaction validity start slot (optional)
- **valid_to_slot**: Transaction validity end slot (optional)

Whenever any `*_ref` field or `signers` are present, make sure a compatible `SignerRegistry` is supplied at runtime. If the registry cannot resolve a reference, `QuickTxBuilder` fails fast with a `TxBuildException`.

#### Variable Resolution

Use `${variable_name}` syntax for dynamic values:

```yaml
variables:
  treasury: addr_test1_treasury
  alice: addr_test1_alice
  amount: 10000000

transaction:
  - tx:
      from: ${treasury}
      intents:
        - type: payment
          address: ${alice}
          amounts:
            - unit: lovelace
              quantity: ${amount}
```

### Multiple Transactions

Define complex multi-step operations:

```yaml
version: 1.0
variables:
  treasury: addr_test1_treasury
  pool_operator: addr_test1_pool_op
  
context:
  fee_payer: ${treasury}
  valid_to_slot: 5000

transaction:
  - tx:
      from: ${treasury}
      intents:
        - type: payment
          address: ${pool_operator}
          amounts:
            - unit: lovelace
              quantity: 500000000
            
  - tx:
      from: ${treasury}
      intents:
        - type: stake_pool_registration
          pool_id: pool1abc123
          # ... pool parameters
```

### Script Attachments in YAML

Use the unified `tx` format for script operations.

```yaml
version: 1.0
transaction:
  - tx:
      from: addr_test1_sender
      intents:
        - type: payment
          address: addr_test1_receiver
          amounts:
            - unit: lovelace
              quantity: 5000000
      scripts:
        - type: validator
          role: spend
          cbor_hex: "49480100002221200101"
          version: v2
        - type: native_script
          script_hex: "8200581c..."
```

The same attachments can be referenced through a runtime `ScriptRegistry`:

```yaml
version: 1.0
transaction:
  - tx:
      from_ref: account://ops
      scripts:
        - type: validator
          role: spend
          script_ref: validator://spend
        - type: native_script
          script_ref: native://policy
```

## Examples

### Complete Workflow Example

```java
// 1. Define transaction plan in YAML
String yamlPlan = """
    version: 1.0
    variables:
      sender: addr_test1_sender
      receiver: addr_test1_receiver
    context:
      fee_payer: addr_test1_fee_payer
      valid_to_slot: 5000
    transaction:
      - tx:
          from: ${sender}
          intents:
            - type: payment
              address: ${receiver}
              amounts:
                - unit: lovelace
                  quantity: 5000000
    """;

// 2. Load and execute
QuickTxBuilder builder = new QuickTxBuilder(backendService);
TxPlan plan = TxPlan.from(yamlPlan);

TxResult result = builder
    .compose(plan)
    .withSigner(SignerProviders.signerFrom(account))
    .completeAndWait();
```

### Dynamic Configuration

```java
// Load base plan
TxPlan basePlan = TxPlan.from(yamlContent);

// Customize for environment
TxPlan customPlan = basePlan
    .feePayer(environmentConfig.getFeePayer())
    .validTo(getCurrentSlot() + 3600)
    .addVariable("amount", environmentConfig.getAmount());

// Execute
TxResult txResult = builder.compose(customPlan)
    .withSigner(signerProvider)
    .completeAndWait();
```
