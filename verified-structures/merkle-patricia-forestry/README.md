# Merkle Patricia Forestry

Cardano-compatible Merkle Patricia Forestry (MPF): the off-chain counterpart of the Aiken library
[`aiken-lang/merkle-patricia-forestry`](https://github.com/aiken-lang/merkle-patricia-forestry). Roots and proofs are
identical to the ones produced by its official off-chain JS library, and are checked against the on-chain code in CI
(see [onchain/](onchain/README.md)).

## Not Ethereum Compatible

This library uses **Blake2b-256** and **CBOR encoding**, not Ethereum's Keccak-256 and RLP. While the radix tree
structure is similar, proofs are **not interoperable** with Ethereum.

## Gradle Dependency

```gradle
dependencies {
    // Core library (in-memory or custom NodeStore)
    implementation 'com.bloxbean.cardano:cardano-client-merkle-patricia-forestry:<version>'

    // Storage backend: RocksDB is recommended; RDBMS (PostgreSQL/H2/SQLite) is an alternative
    implementation 'com.bloxbean.cardano:cardano-client-merkle-patricia-forestry-rocksdb:<version>'
    // or
    implementation 'com.bloxbean.cardano:cardano-client-merkle-patricia-forestry-rdbms:<version>'
}
```

## Quick Start

```java
import com.bloxbean.cardano.vds.mpf.MpfTrie;
import com.bloxbean.cardano.vds.mpf.rocksdb.RocksDbStateTrees;

try (RocksDbStateTrees stateTrees = new RocksDbStateTrees("data/mpf")) {
    MpfTrie trie = new MpfTrie(stateTrees.nodeStore());

    // Keys are hashed with Blake2b-256 before they are stored
    trie.put("account123".getBytes(), accountData);
    trie.put("account456".getBytes(), accountData2);

    byte[] value = trie.get("account123".getBytes());
    byte[] rootForDatum = trie.getRootHashOrEmpty();   // 32 bytes; all zeros when the trie is empty
}
```

See [merkle-patricia-forestry-rocksdb](../merkle-patricia-forestry-rocksdb/README.md) for versions, sessions and
garbage collection.

## Using proofs with Aiken

```java
// Proof as PlutusData, ready for a redeemer (Aiken's `Proof` type)
ListPlutusData proof = trie.getProofPlutusData(key).orElseThrow();

// Same proof as wire CBOR, and off-chain verification (same semantics as Aiken has/miss)
byte[] wire = trie.getProofWire(key).orElseThrow();
boolean present = trie.verifyProofWire(root, key, value, true, wire);   // Aiken mpf.has
boolean absent  = trie.verifyProofWire(root, key, null, false, wire);   // Aiken mpf.miss
```

`getProofWire` / `getProofPlutusData` return the canonical proof for a key: for a present key its inclusion proof,
for an absent key the proof of that key in the trie where it would be inserted. One proof therefore serves several
Aiken operations:

| Aiken call | Proof to pass | Taken from |
|---|---|---|
| `mpf.has(trie, key, value, proof)` | proof of `key` | the trie that contains `key` |
| `mpf.update(trie, key, proof, old, new)` | proof of `key` | the trie before the update |
| `mpf.delete(trie, key, value, proof)` | proof of `key` | the trie before the delete (or after it; it is the same proof) |
| `mpf.insert(trie, key, value, proof)` | proof of `key` | the trie before the insert (or after it; it is the same proof) |
| `mpf.miss(trie, key, proof)` | proof of `key` | the trie that does not contain `key` |

The empty trie: `getRootHash()` returns `null` for an empty trie, while Aiken's `mpf.empty` root is 32 zero bytes.
Use `getRootHashOrEmpty()` for datums; `new MpfTrie(store, <32 zero bytes>)` and `MpfTrie.open(store, <32 zero bytes>)`
open an empty trie, and verification treats a `null` root and the all-zero root alike.

When the root comes from an on-chain datum, open the trie with `MpfTrie.open(store, root)`: it fails fast if the root
is not in the store. The constructors are lenient: with an unknown root, reads return `null` and the next `put`
starts a new trie (`getProofWire` throws `IllegalStateException` for a root or node missing from the store).

> **Verifying untrusted proofs.** Always validate untrusted proofs at the point of verification. On-chain validators
> must independently enforce proof validity, including structural checks and application-specific invariants.
> Off-chain proof validation does not replace on-chain validation.

> Proof bytes are not a canonical encoding: the same proof can be encoded several ways (for example non-minimal
> integers or indefinite-length arrays), and `verifyProofWire` accepts all of them. Do not use proof bytes, or their
> hash, as an identifier or nullifier; use the key and the root.

> Proofs produced by CCL 0.8.0-pre6 and earlier differ: exclusion proofs ending in a `Fork` step were rejected
> by Aiken, and inclusion proofs only used `Branch` steps, which Aiken accepts for `has`/`update` but not for
> `delete`. Regenerate proofs with the current version. Old inclusion proofs still verify with `verifyProofWire`;
> old exclusion proofs ending in a `Fork` step (the ones Aiken rejected) now fail it, and older CCL versions reject the
> new Fork-ending exclusion proofs.

## API Reference

```java
// Constructors (lenient) and strict factories
MpfTrie(NodeStore store)                                  // Blake2b-256, MPF commitments
MpfTrie(NodeStore store, byte[] rootHash)                 // existing trie
MpfTrie(NodeStore store, HashFunction hashFn)             // custom hash (not Aiken-compatible)
static MpfTrie open(NodeStore store, byte[] rootHash)     // fails if rootHash is not in the store

// Core operations
void put(byte[] key, byte[] value)
byte[] get(byte[] key)
void delete(byte[] key)
void applyBatch(List<Mutation> mutations)                 // Mutation.put(key, value) / Mutation.delete(key)
void applyBatch(List<Mutation> mutations, Executor executor)
void setParallelBatch(boolean enabled)                    // default false (see Batch updates)
byte[] getRootHash()                                      // copy; null for an empty trie
byte[] getRootHashOrEmpty()                               // copy; all zeros for an empty trie
void setRootHash(byte[] root)                             // switch trie state (copied)

// Proofs (instance methods: they use the trie's hash function)
Optional<byte[]> getProofWire(byte[] key)
Optional<ListPlutusData> getProofPlutusData(byte[] key)
boolean verifyProofWire(byte[] root, byte[] key, byte[] value, boolean including, byte[] wire)
// Without a trie instance: ProofVerifier.verify(root, key, value, including, wire)

// Introspection
List<Entry> getAllEntries()
List<Entry> getEntries(int limit)
TrieStatistics getStatistics()
int computeSize()
String printTree()
String printTreeJson()
TreeNode getTreeStructure()
TreeNode getTreeStructure(int[] prefix, int maxNodes)
```

`verifyProofWire` and `ProofVerifier.verify` never throw for a malformed proof; they return `false`.

Keys are hashed, so the trie supports point lookups and full iteration, but no prefix or range queries over the
original keys.

## Batch updates

`applyBatch` applies a list of puts and deletes in order. The root equals the root of calling `put`/`delete` for each
mutation in turn; for a repeated key the last mutation wins.

```java
List<MpfTrie.Mutation> batch = List.of(
        MpfTrie.Mutation.put("alice".getBytes(), aliceValue),
        MpfTrie.Mutation.delete("bob".getBytes()));

trie.setParallelBatch(true);       // opt in; default false
trie.applyBatch(batch, executor);  // e.g. a fixed thread pool, or Runnable::run for the calling thread
```

With parallel batch off (the default), `applyBatch` runs that per-key loop on the calling thread and ignores the
executor. With it on:

- each key is hashed once, and the mutations are grouped by the first nibble of the hashed key;
- when the root is a branch, the subtree under each touched child is updated by one task, starting at depth 1, and
  the root branch is rebuilt once on the calling thread;
- the calling thread runs tasks itself and submits at most one fewer helpers to the executor; all of them take tasks
  from a shared queue. The batch completes with any executor whose `execute` runs the runnable inline, queues it, or
  rejects it, without waiting for a worker to become free: a busy pool, or a single-thread executor the caller runs
  on, leaves every task to the calling thread. A rejected submission leaves its share to the calling thread, and a
  queued helper that starts after the batch has finished returns at once;
- each task writes to its own buffer. After all tasks succeed, the new nodes reachable from the updated subtrees are
  written to the store on the calling thread in nibble order, then the new root. These writes depend only on the trie
  and the batch, not on the executor or thread timing, and leave out the intermediate nodes that the per-key loop
  also stores when a later mutation replaces them;
- the per-key loop runs instead, and writes what it writes, when the root is empty, a leaf or an extension, when
  fewer than two root children remain after the update (untouched children included), or when a task does not find
  a node in the store. The root, the values and the proofs are the same either way, and so are the entries, with one
  exception. A leaf's commitment covers its path suffix and value but not the original key, so leaves with different
  original keys can share a hash: a leaf written without its key (by an earlier version) and the same leaf written
  with it, or, with a custom hash function, two keys whose paths differ only in the first nibble and that hold the
  same value. For such leaves `getAllEntries()` reports the original key of the encoding the store holds for that
  hash, which can differ between the two paths.

The default for new tries can also be set with the system property
`-Dcom.bloxbean.cardano.vds.mpf.parallelBatch=true`.

**Stores.** Helper threads read the store only when `NodeStore.supportsConcurrentReads()` returns `true` on the
calling thread (the default is `false`); otherwise every task runs on the calling thread, with the same writes. A
helper also checks it on its own thread before each task, and leaves the rest to the calling thread when it is
`false` there (for example when that thread has its own session open) or when the check throws a `RuntimeException`;
any other throwable from that check stops the batch and is thrown to the caller before anything is written. Such a
store must allow concurrent `get` calls while it receives no writes, and return the same result on every thread.

- `RocksDbNodeStore` reports `true` unless a `withBatch` session is open on the calling thread, because nodes staged
  in a session are visible to that thread only. To read in parallel, call `applyBatch` outside `withBatch` (for
  example with a write overlay over the store, committed afterwards). Inside any session the batch runs on the calling
  thread only, and its writes go into the session as usual. A subclass reports `false` until it overrides the method;
  it can combine its own conditions with `!isBatchSessionOpen()`.
- `RdbmsNodeStore` reports `false` unless it is created with concurrent reads enabled
  (`new RdbmsNodeStore(config, keyPrefix, true)`), and then only while no transaction is open on the calling thread.
  Each concurrent read borrows its own connection, so size the connection pool for the executor's threads; a pool of
  one connection is not suitable. Data sources that route by thread-local context, or that join a transaction managed
  outside the store, must stay caller-only (leave the option off).
- A custom store, or a wrapper such as a write overlay, declares the capability itself.

> **Note for existing `NodeStore` implementations:** custom stores and wrappers run `applyBatch` on the calling thread
> only until they override `supportsConcurrentReads()`. A wrapper typically returns its underlying store's answer.

The hash function and commitment scheme must be thread-safe (the built-in ones are).

**Failures.** If a task fails, nothing is written, the root is unchanged and the exception is thrown, so the batch can
be retried. If the store fails while the calling thread writes the buffered nodes, some of them may already be
stored, as with the per-key loop; the root changes only after every write succeeded. When the per-key loop runs
(flag off, or one of the cases above), each mutation updates the root as it is applied, so a failure leaves the
earlier mutations applied, as with separate `put`/`delete` calls. No task reads the store, and no helper calls
`supportsConcurrentReads()`, after `applyBatch` returns or throws.

Benchmarks: `MpfApplyBatchBenchmark` (JMH, in-memory) and `MpfApplyBatchRocksDbBenchmark` in
`merkle-patricia-forestry-rocksdb` (`MPF_BATCH_BENCH=true`).

## Compatibility testing

- `MpfJsGoldenVectorsTest`: roots and proofs equal the official JS library's for 13 tries (`src/test/js` regenerates
  the vectors with the pinned library), and the 30 fruit proofs in Aiken's own test suite.
- `onchain/lib/ccl_vectors.ak`: CCL proofs run through `has`/`miss`/`insert`/`delete`/`update` by `aiken check`.
- `MpfAikenPropertyTest` (jqwik) and `MpfFuzzTest` (Jazzer): random histories against an independent reference
  model, and untrusted or mutated proof bytes. These use CCL's off-chain verifier, not the on-chain code; the
  on-chain code is exercised by `aiken check`.
- `LegacyStoreCompatibilityTest`: tries written by 0.8.0-pre6 still open with identical roots and values.

## Thread Safety

`MpfTrie` is NOT thread-safe, and the storage backends do not coordinate concurrent writers. Use one writer per trie
(or namespace) and external synchronization for shared access.
`applyBatch` with parallel batch on reads the store from executor threads; see [Batch updates](#batch-updates).

## Design Documentation

- [MPF Design](docs/design.md) - Architecture and Aiken integration
- [Algorithm Details](docs/design-mpt.md) - Internal implementation (advanced)

## References

- [Aiken Merkle Patricia Forestry](https://github.com/aiken-lang/merkle-patricia-forestry)
