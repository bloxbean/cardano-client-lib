---
title: "What's new in 0.8.0"
description: "New features in the Cardano Client Lib 0.8.0 preview releases."
---

> **Preview features**: available in the [latest preview](/start-here/installation/#versions). APIs may change before the stable release.

The 0.8.0 previews add several major features for building Cardano applications in Java. For the complete list of changes, see the [release notes](https://github.com/bloxbean/cardano-client-lib/releases).

## New features

### [Unified Tx API](/quicktx/unified-tx/)

`ScriptTx` is deprecated in the 0.8.0 previews (not in stable 0.7.x). All script operations, such as `collectFrom` with redeemers, Plutus minting, validator attachment, and script-protected staking and governance, are available directly on the `Tx` class. You no longer choose between `Tx` and `ScriptTx`, and you can mix script and non-script operations in one transaction.

### [TxFlow: multi-step transactions](/txflow/overview/)

TxFlow orchestrates multi-step Cardano transactions with automatic UTXO chaining, confirmation tracking, rollback detection and retries.

### [TxStream: many transactions, reliably](/txstream/getting-started/)

TxStream submits a continuous stream of transactions, each landing once, and durable stores carry that across restarts. It runs on the TxFlow engine, and it's experimental: see [known issues](/project/known-issues/).

### [TxPlan: YAML transactions](/txplan/overview/)

TxPlan defines Cardano transactions in YAML, with variables and context properties, and runs them through `QuickTxBuilder`. It's part of the `quicktx` module, so it needs no additional dependency.

### [Verified data structures](/verified-structures/overview/)

Merkle Patricia Forestry (MPF) and Jellyfish Merkle Tree (JMT), with RocksDB and SQL storage. MPF proofs can be verified on chain by Aiken's library.

## New in 0.8.0-pre8

- **CBOR that matches the ledger:** decoding and re-encoding now follow cardano-ledger. Indefinite-length arrays and unknown cost models decode, maps keyed by ledger types (such as treasury withdrawals, committee members and voting procedures) are written in Haskell's order, decoded inline datums keep their original bytes, script references are written as Haskell writes them, rationals with bignum parts are read, and decoders no longer silently wrap numbers that don't fit a field.
- **Ledger CBOR reader:** the new `cardano-client-ledger-cbor` module holds one era-aware reader for blocks, headers and transactions. `RawTx` and `RawBlock` move into it, in the same package.
- **Conway parameter updates:** `ProtocolParamUpdate` now carries keys 25 to 33, such as voting thresholds, governance deposits and DRep activity. `maxBlockSize`, `maxTxSize` and `maxEpoch` are now `Long`.
- **Voting redeemers:** QuickTx computes a script voter's redeemer index in the ledger's voter order, so script voters that aren't first in that order now get the right index.
- **Auxiliary data:** Plutus V3 scripts are no longer dropped when metadata is present.
- **Ed25519 verification:** a BouncyCastle-based verifier with the same outcomes as cardano-node (libsodium) is now the default. The i2p verifier is still available through `CryptoConfiguration.INSTANCE.setEd25519Verifier(...)`.

## New in 0.8.0-pre7

- **[CIP-113 programmable tokens](/learn/cip113-programmable-tokens/):** tokens with on-chain transfer rules, through the new `cardano-client-programmable-token` module.
- **QuickTx extensions in TxFlow:** TxFlow and TxStream can run steps that use extension intents, such as programmable tokens.
- **MPF proofs:** proofs are now canonical and match the official JavaScript library. RocksDB garbage collection also received data-loss fixes. See [MpfTrie](/verified-structures/mpf/).
- **JMT:** absence proof fixes, bounded historical reads and a schema installer. See [Jellyfish Merkle Tree](/verified-structures/jmt/).
- **Nexus backend:** the new `cardano-client-backend-nexus` module.
- **TxPlan:** the `additional_signers_count` context property.
- **Lower-level parsing:** stack-safe CBOR and Plutus data codecs, plus `RawTx` and `RawBlock` views that keep a transaction's original bytes.
- **GraalVM:** reachability metadata now ships in the module jars.

## Upgrading from 0.8.0-pre8 — Portable Schemas (`v1`)

Portable TxFlow and TxPlan contracts have been promoted from `v1alpha1` to `v1`:

- **TxFlow `api_version`:** update portable flow documents from `txflow.cardano-client.dev/v1alpha1` to `txflow.cardano-client.dev/v1` (`FlowSchemaVersion.V1`). Parsing a `v1alpha1` document fails with `TXFLOW_UNSUPPORTED_API_VERSION` and a hint to update to `v1`.
- **Published JSON Schemas:** `txplan-v1.schema.json` (`$id`: `https://cardano-client.dev/schemas/txplan/v1`) and `txflow-v1.schema.json` (`$id`: `https://cardano-client.dev/schemas/txflow/v1`) replace the `v1alpha1` schema files and identifiers.
- **TxPlan `tx.from_wallet` removed:** the field was never used to select a wallet. Strict and lenient TxPlan readers now reject it, and `TransactionDocument.TxContent.getFromWallet()` / `setFromWallet(String)` are removed. Use `from` for an address, or `from_ref` for a wallet registered in the `SignerRegistry`. Java code can still call `Tx.from(Wallet)`.
- **Inline Plutus minting policies** — Earlier TxPlan writers omitted the outer CBOR byte string from `script_hex` in `minting` intents, which could change the policy ID on reload. Regenerate affected plans from the original scripts or copy the full `cborHex` into `script_hex`. Verify the policy ID before signing. [See the encoding example](/txplan/overview/#inline-plutus-minting-policies).
- **Durable TxFlow / TxStream stores:** canonical execution fingerprints include `api_version`, so fingerprints computed under `v1alpha1` will not match `v1`. Drain and complete (or reset) pre-release durable TxFlow and TxStream stores before upgrading to stable 0.8.0.

## Upgrading from 0.8.0-pre8 — TxFlow Legacy API Removals

The legacy pre-release TxFlow execution facade and deprecated config forwarding classes have been removed in favor of `FlowEngine` (and managed `FlowRuntime`):

| Removed legacy API | Replacement |
|---|---|
| `FlowExecutor.execute(...)` / `executeSync(...)` | `FlowEngine.start(FlowExecutionRequest)` / `executeSync(FlowExecutionRequest)` (or `FlowRuntime`) |
| `FlowHandle` | `FlowExecutionHandle` |
| `FlowExecutor.resume(...)` / `resumeSync(...)` | `FlowEngine.recover(FlowRecoveryRequest)` |
| `txflow.exec.store.*` (`FlowStateStore`, `InMemoryFlowStateStore`, snapshots) | `txflow.store.FlowExecutionStore` (`InMemoryFlowExecutionStore`, `RdbmsFlowExecutionStore`) |
| `txflow.exec.registry.*` (`FlowRegistry`, `InMemoryFlowRegistry`, `FlowLifecycleListener`) | Track executions by `executionId`, `FlowExecutionHandle` events, and `FlowExecutionStore` |
| `FlowExecutor.withExecutor(...)` | `FlowEngine.Builder.executor(...)` (plus `maintenanceExecutor(...)` in durable mode) |
| `txflow.FlowExecutionSettings` / `txflow.exec.ConfirmationConfig` | `txflow.config.FlowExecutionSettings` / `txflow.config.ConfirmationConfig` |

## Upgrading from 0.8.0-pre8 — ValidityPolicy & SecureBindingResolver

Two unwired pre-release TxFlow APIs were removed before 0.8.0 stable:

- **`ValidityPolicy` and `spec.execution.validity`:** `ValidityPolicy`, `FlowExecutionSettings.Builder#validityPolicy(...)`, `FlowExecutionPolicy.Builder#maxRequestedValidityWindow(...)`, `TXFLOW_POLICY_VALIDITY_PREFERENCE_CAPPED`, and the portable `spec.execution.validity` block were removed because they were never applied at runtime. Delete `spec.execution.validity` from portable definitions and use explicit slot bounds (`transaction.context.valid_from_slot` / `valid_to_slot`), `FlowExecutionPolicy` (`requireValidityInterval`, `maxValidityWindowSlots`), and `FlowRecoveryRequest#resubmitSafetyMargin(...)`.
- **`SecureBindingResolver`:** Removed because it had no callers in the runtime (`FlowEngine` recovers attempts from persisted signed payloads via `SignedPayloadResolver`). Durable sensitive-binding redaction via `PersistedBinding#secureValueRef()` and `FlowExecutionRequest.Builder#secureBindingReference(...)` is unchanged.

## Upgrading from 0.8.0-pre8 — TxStream API Cleanup

- **Store SPI package:** `TxStreamStateStore`, `TxStreamStoreCodec`, `TxStreamItemRecord`, `TxStreamBinding`, `BindingOutcome`, `TxStreamPlannedRecord`, `TxStreamStoredProjection`, and `StreamOwnershipLease` moved from `com.bloxbean.cardano.client.txflow.stream` to `com.bloxbean.cardano.client.txflow.stream.store`. The test-fixture conformance kit `TxStreamStateStoreContract` moved to `com.bloxbean.cardano.client.txflow.stream.store.contract`.
- **Record-style accessors (`getX()` → `x()`):** `TxWorkItem`, `TxStreamItemResult`, `EmitResult`, `WindowPolicy`, `TxStreamException` (`code()`), `TxStreamDuplicateItemException` (`itemId()`), and `TxFlowStream` (`itemStatus(String)`, `batchStatus(String)`, `stats()`) now use Java 17 record-style accessors consistently across the package.
- **Factory rename:** `EmitResult.conflict(TxStreamDuplicateItemException)` is now `EmitResult.conflicted(...)`, matching `rejected(...)`.
- **Removed deprecated alias:** `LanePolicy.byFundingAddress()` was removed; use `LanePolicy.byFundingSource()`.
- **Encapsulated in-memory durable store:** `InMemoryDurableTxStreamStore` is now package-private; construct it via `TxStreamStateStore.inMemoryDurable()`.

## Gradle dependencies

```gradle
def cclVersion = '<version>' // the latest preview

dependencies {
    // Core library, including QuickTx with the Unified Tx API and TxPlan
    implementation "com.bloxbean.cardano:cardano-client-lib:$cclVersion"

    // TxFlow and TxStream
    implementation "com.bloxbean.cardano:cardano-client-txflow:$cclVersion"

    // Verified data structures on RocksDB
    implementation "com.bloxbean.cardano:cardano-client-merkle-patricia-forestry-rocksdb:$cclVersion"
    implementation "com.bloxbean.cardano:cardano-client-jellyfish-merkle-rocksdb:$cclVersion"

    // Backend provider (choose one)
    implementation "com.bloxbean.cardano:cardano-client-backend-blockfrost:$cclVersion"
}
```

## API stability

See [known issues](/project/known-issues/) for current gaps. These APIs are a preview for early adopters. Core concepts are stable, but method signatures, configuration options and defaults may change before the stable release.

If you find a problem or have a suggestion, please open an issue on [GitHub](https://github.com/bloxbean/cardano-client-lib/issues).
