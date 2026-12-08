package com.bloxbean.cardano.vds.mpf;

import com.bloxbean.cardano.client.plutus.spec.ListPlutusData;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.vds.core.api.HashFunction;
import com.bloxbean.cardano.vds.core.api.NodeStore;
import com.bloxbean.cardano.vds.core.hash.Blake2b256;
import com.bloxbean.cardano.vds.core.NodeHash;
import com.bloxbean.cardano.vds.core.NibblePath;
import com.bloxbean.cardano.vds.core.nibbles.Nibbles;
import com.bloxbean.cardano.vds.mpf.commitment.CommitmentScheme;
import com.bloxbean.cardano.vds.mpf.commitment.MpfCommitmentScheme;
import com.bloxbean.cardano.vds.mpf.proof.ProofFormatter;
import com.bloxbean.cardano.vds.mpf.proof.ProofSerializer;
import com.bloxbean.cardano.vds.mpf.proof.TraversalProof;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.CompletionException;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.IntFunction;

/**
 * Merkle Patricia Forestry Trie - the primary API for Cardano developers.
 *
 * <p><b>This is THE recommended class for Cardano smart contract development.</b></p>
 *
 * <p>This implementation is fully compatible with Cardano's
 * <a href="https://github.com/aiken-lang/merkle-patricia-forestry">merkle-patricia-forestry</a>
 * library in Aiken. All keys are automatically hashed using Blake2b-256 before storage,
 * matching Aiken's behavior exactly.</p>
 *
 * <p><b>Quick Start:</b></p>
 * <pre>{@code
 * // Simplest usage: Blake2b-256 + MPF mode (default)
 * MpfTrie trie = new MpfTrie(store);
 *
 * // Store data
 * trie.put("account123".getBytes(), accountData);
 *
 * // Get root hash for on-chain verification
 * byte[] rootHash = trie.getRootHash();
 *
 * // Generate proof for Aiken validator
 * Optional<ListPlutusData> proof = trie.getProofPlutusData("account123".getBytes());
 * }</pre>
 *
 * <p><b>With existing root:</b></p>
 * <pre>{@code
 * MpfTrie trie = new MpfTrie(store, existingRoot);
 * }</pre>
 *
 * <p><b>Why MpfTrie Guarantees Aiken Compatibility:</b></p>
 * <ul>
 *   <li>All keys hashed to exactly 32 bytes (64 nibbles) using Blake2b-256</li>
 *   <li>All keys terminate at the same depth (64 levels)</li>
 *   <li>No key can be a prefix of another at termination</li>
 *   <li>All values stored at leaves only (no branch values)</li>
 *   <li>Uses MPF commitment scheme (identical to Aiken's)</li>
 * </ul>
 *
 * <p><b>When to Use MpfTrie:</b></p>
 * <ul>
 *   <li>Building Cardano smart contracts or dApps</li>
 *   <li>Need compatibility with Aiken merkle-patricia-forestry</li>
 *   <li>Generating proofs for on-chain verification</li>
 * </ul>
 *
 * <p><b>Thread Safety:</b> This class is NOT thread-safe. External synchronization
 * is required for concurrent access. The node store backends (RocksDB, RDBMS) do not coordinate
 * concurrent writers either, so use a single writer per trie (or namespace).</p>
 *
 * @see <a href="https://github.com/aiken-lang/merkle-patricia-forestry">Aiken Merkle Patricia Forestry</a>
 * @since 0.8.0
 */
public final class MpfTrie {
    /**
     * System property that sets the default of {@link #setParallelBatch(boolean)} for new tries: {@code true}
     * enables the subtree batch update in {@link #applyBatch(List, Executor)}. Default {@code false}.
     */
    public static final String PARALLEL_BATCH_PROPERTY = "com.bloxbean.cardano.vds.mpf.parallelBatch";

    /**
     * The underlying trie implementation.
     */
    private final Impl impl;

    /**
     * The hash function used to hash keys before storage.
     */
    private final HashFunction hashFn;

    /**
     * Whether {@link #applyBatch} updates the root's subtrees as separate tasks.
     */
    private boolean parallelBatch = Boolean.getBoolean(PARALLEL_BATCH_PROPERTY);


    /**
     * Creates a new MpfTrie optimized for Cardano with Blake2b-256 hashing and MPF mode.
     *
     * <p>This is the simplest and recommended constructor for Cardano developers.
     * Uses Blake2b-256 for key hashing (as required by Cardano/Aiken) and MPF
     * commitment scheme for on-chain compatibility.</p>
     *
     * <p>Original keys are always stored in leaf nodes for debugging and introspection
     * via {@link #getAllEntries()}. Keys are NOT used in commitment calculations,
     * maintaining full Aiken compatibility.</p>
     *
     * @param store the storage backend for persisting trie nodes
     * @throws NullPointerException if store is null
     */
    public MpfTrie(NodeStore store) {
        this(store, (byte[]) null);
    }

    /**
     * Creates an MpfTrie optimized for Cardano with existing root, using Blake2b-256 and MPF mode.
     *
     * <p>Use this constructor to load an existing trie from storage by providing
     * its root hash. This is the recommended constructor for resuming from a
     * previously committed state.</p>
     *
     * <p>Original keys are always stored in leaf nodes for debugging and introspection
     * via {@link #getAllEntries()}. Keys are NOT used in commitment calculations,
     * maintaining full Aiken compatibility.</p>
     *
     * @param store the storage backend for persisting trie nodes
     * @param root  the root hash of an existing trie, or null for empty trie
     * @throws NullPointerException if store is null
     */
    public MpfTrie(NodeStore store, byte[] root) {
        this.hashFn = Blake2b256::digest;
        this.impl = new Impl(store, hashFn, root, new MpfCommitmentScheme(hashFn));
    }

/**
     * Creates a new empty MpfTrie with a custom hash function.
     *
     * <p>This is a convenience constructor equivalent to
     * {@code new MpfTrie(store, hashFn, null)}.</p>
     *
     * <p><b>Note:</b> Tries created with non-Blake2b-256 hash functions will NOT be
     * compatible with Aiken's on-chain merkle-patricia-forestry library.</p>
     *
     * @param store  the storage backend for persisting trie nodes
     * @param hashFn the hash function for key hashing and commitments
     * @throws NullPointerException if store or hashFn is null
     * @since 0.8.0
     */
    public MpfTrie(NodeStore store, HashFunction hashFn) {
        this(store, hashFn, null);
    }

    /**
     * Creates an MpfTrie with a custom hash function.
     *
     * <p>This constructor allows using alternative hash functions (e.g., Poseidon for
     * ZK-friendly tries) while retaining the full MPF trie structure, proof generation,
     * and verification capabilities.</p>
     *
     * <p><b>Note:</b> Tries created with non-Blake2b-256 hash functions will NOT be
     * compatible with Aiken's on-chain merkle-patricia-forestry library. Use this
     * constructor only when you need a different hash function (e.g., for ZK proofs).</p>
     *
     * @param store  the storage backend for persisting trie nodes
     * @param hashFn the hash function for key hashing and commitments
     * @param root   the root hash of an existing trie, or null for empty trie
     * @throws NullPointerException if store or hashFn is null
     * @since 0.8.0
     */
    public MpfTrie(NodeStore store, HashFunction hashFn, byte[] root) {
        this.hashFn = Objects.requireNonNull(hashFn, "hashFn");
        this.impl = new Impl(store, hashFn, root, new MpfCommitmentScheme(hashFn));
    }

    /**
     * Creates an MpfTrie with a custom hash function and a custom commitment scheme.
     *
     * <p>This is the most flexible constructor: it lets callers override both the
     * hash function and the {@link CommitmentScheme} used to derive node commitments.
     * Use it when integrating with alternative cryptographic primitives (e.g., a
     * ZK-friendly hash paired with a matching commitment scheme) or when supplying
     * a pre-configured commitment scheme instance.</p>
     *
     * <p><b>Note:</b> Tries created with a non-Blake2b-256 hash function or a
     * non-default commitment scheme will NOT be compatible with Aiken's on-chain
     * merkle-patricia-forestry library.</p>
     *
     * @param store             the storage backend for persisting trie nodes
     * @param hashFn            the hash function for key hashing and commitments
     * @param root              the root hash of an existing trie, or null for empty trie
     * @param commitmentScheme  the commitment scheme used to derive node commitments
     * @throws NullPointerException if store, hashFn, or commitmentScheme is null
     * @since 0.8.0
     */
    public MpfTrie(NodeStore store, HashFunction hashFn, byte[] root, CommitmentScheme commitmentScheme) {
        this.hashFn = Objects.requireNonNull(hashFn, "hashFn");
        this.impl = new Impl(store, hashFn, root, commitmentScheme);
    }

    /**
     * Opens a trie at {@code root} and fails fast if that root is not in {@code store}.
     *
     * <p>The constructors are lenient: given a root that is not in the store, reads return {@code null} and the next
     * {@code put} silently starts a new trie. Use this factory when the root comes from elsewhere (for example an
     * on-chain datum) and must match the off-chain store.</p>
     *
     * @param store the node store
     * @param root  the root to open; {@code null} or the all-zero root ({@link #getRootHashOrEmpty()}) open an
     *              empty trie
     * @return the trie
     * @throws IllegalStateException if a non-empty root is not present in the store
     */
    public static MpfTrie open(NodeStore store, byte[] root) {
        return open(store, Blake2b256::digest, root);
    }

    /**
     * Opens a trie with a custom hash function and fails fast if {@code root} is not in {@code store}.
     *
     * @see #open(NodeStore, byte[])
     */
    public static MpfTrie open(NodeStore store, HashFunction hashFn, byte[] root) {
        return open(store, hashFn, root, new MpfCommitmentScheme(Objects.requireNonNull(hashFn, "hashFn")));
    }

    /**
     * Opens a trie with a custom hash function and commitment scheme and fails fast if {@code root} is not in
     * {@code store}.
     *
     * @see #open(NodeStore, byte[])
     */
    public static MpfTrie open(NodeStore store, HashFunction hashFn, byte[] root, CommitmentScheme commitmentScheme) {
        Objects.requireNonNull(store, "store");
        Objects.requireNonNull(commitmentScheme, "commitmentScheme");
        if (!Impl.isEmptyRoot(root, commitmentScheme.nullHash().length) && store.get(root) == null) {
            throw new IllegalStateException("MPF root " + HexUtil.encodeHexString(root) + " is not in the node store");
        }
        return new MpfTrie(store, hashFn, root, commitmentScheme);
    }

    /**
     * Sets the root hash of this trie.
     *
     * <p>This method allows switching to a different trie state by changing the root.
     * Useful for reverting to previous states or switching between different tries
     * that share the same storage backend. The array is copied.</p>
     *
     * @param root the new root hash, or {@code null} (or the all-zero root) to reset to the empty trie
     */
    public void setRootHash(byte[] root) {
        impl.setRootHash(root);
    }

    /**
     * Returns the current root hash of the trie.
     *
     * <p>The root hash uniquely identifies the entire state of the trie. This is
     * the value you would commit on-chain for verification against proofs.</p>
     *
     * <p>The result is a copy. For an empty trie this returns {@code null} (or the all-zero root, if that is what
     * the trie was opened with); use {@link #getRootHashOrEmpty()} when you need Aiken's empty root.</p>
     *
     * @return the root hash as a byte array, or null if the trie is empty
     */
    public byte[] getRootHash() {
        return impl.getRootHash();
    }

    /**
     * Returns the current root hash, or the all-zero hash for an empty trie.
     *
     * <p>This is the value to put in an on-chain datum: Aiken's {@code mpf.empty} root is 32 zero bytes (for
     * Blake2b-256), while {@link #getRootHash()} returns {@code null} for an empty trie.</p>
     *
     * @return a copy of the root hash, never {@code null}
     */
    public byte[] getRootHashOrEmpty() {
        byte[] root = impl.getRootHash();
        return root == null || impl.isEmpty(root) ? impl.emptyRoot() : root;
    }

    /**
     * Stores a key-value pair in the trie.
     *
     * <p>The key is automatically hashed using Blake2b-256 before storage,
     * ensuring uniform distribution and Aiken compatibility.</p>
     *
     * <p>The original key is stored in the leaf node for debugging and introspection
     * via {@link #getAllEntries()}. Keys are NOT used in commitment calculations.</p>
     *
     * @param key   the original key (will be hashed before storage)
     * @param value the value to store (must not be null)
     * @throws IllegalArgumentException if value is null
     * @throws NullPointerException     if key is null
     */
    public void put(byte[] key, byte[] value) {
        impl.put(hashFn.digest(key), value, key);
    }

    /**
     * Retrieves a value by its original key.
     *
     * <p>The key is hashed using the same hash function used during storage.</p>
     *
     * @param key the original key to look up
     * @return the value as a byte array, or null if the key doesn't exist
     * @throws NullPointerException if key is null
     */
    public byte[] get(byte[] key) {
        return impl.get(hashFn.digest(key));
    }

    /**
     * Removes a key-value pair from the trie.
     *
     * <p>The key is hashed before deletion. If the original key doesn't exist,
     * this operation has no effect.</p>
     *
     * @param key the original key to delete
     * @throws NullPointerException if key is null
     */
    public void delete(byte[] key) {
        impl.delete(hashFn.digest(key));
    }

    /**
     * Applies a batch of puts and deletes, in list order.
     *
     * <p>Equivalent to {@link #applyBatch(List, Executor)} with a same-thread executor.</p>
     *
     * @param mutations the puts and deletes to apply
     * @throws NullPointerException if {@code mutations} or one of its elements is null
     * @since 0.8.0
     */
    public void applyBatch(List<Mutation> mutations) {
        applyBatch(mutations, Runnable::run);
    }

    /**
     * Applies a batch of puts and deletes, in list order.
     *
     * <p>The resulting root is the root obtained by calling {@link #put(byte[], byte[])} and
     * {@link #delete(byte[])} for each mutation in order; it depends only on the final key/value set. When a key
     * appears several times, its last mutation wins.</p>
     *
     * <p>With {@link #setParallelBatch(boolean) parallel batch} off (the default), this runs exactly that per-key
     * loop on the calling thread and does not use {@code executor}.</p>
     *
     * <p>With it on, each key is hashed once and the mutations are grouped by the first nibble of the hashed key.
     * When the current root is a branch, the subtree under each touched child is updated serially by one task, and
     * the root branch is then rebuilt once on the calling thread. The calling thread runs tasks itself and submits
     * at most one fewer helper runnables to {@code executor}; helpers and the calling thread take tasks from a
     * shared queue. The batch therefore completes with any executor whose {@code execute} runs the runnable inline,
     * queues it, or rejects it, without waiting for a worker to become free: a busy pool, or one whose only thread
     * is the caller's, leaves every task to the calling thread. A rejected submission leaves its share of the work
     * to the calling thread. A queued helper holds the batch weakly and returns at once if it starts after the batch
     * has finished. A same-thread executor (for example {@code Runnable::run}) runs the same algorithm without
     * parallelism.</p>
     *
     * <p>Each task writes to its own buffer. After all tasks succeed, the buffered nodes reachable from the new
     * subtree roots are written to the node store on the calling thread, child by child in nibble order, followed by
     * the new root. These writes depend only on the trie and the batch, not on the executor or thread timing, and
     * leave out the intermediate nodes that the per-key loop also stores when a later mutation replaces them. The
     * per-key loop runs instead (and writes what it writes) when the root is not a branch (empty trie, single leaf
     * or extension), when the update leaves the root with fewer than two children, or when a task does not find a
     * node in the store. The root, the values and the proofs are the same either way, and so are the entries, with
     * one exception. A leaf's commitment covers its path suffix and value but not the original key, so leaves with
     * different original keys can share a hash: a leaf written without its key (by an earlier version) and the same
     * leaf written with it, or, with a custom hash function, two keys whose paths differ only in the first nibble
     * and that hold the same value. For such leaves {@link #getAllEntries()} reports the original key of the
     * encoding the store holds for that hash, which can differ between the two paths.</p>
     *
     * <p>Tasks read the store from helper threads only when {@link NodeStore#supportsConcurrentReads()} returns
     * {@code true} on the calling thread; otherwise every task runs on the calling thread, with the same writes. A
     * helper checks it again on its own thread before each task and leaves the remaining tasks to the calling
     * thread when it returns {@code false} or throws a {@link RuntimeException} there; any other throwable from
     * that check stops the batch and is thrown to the caller before anything is written. A store with a
     * thread-bound session open (for example {@code RocksDbNodeStore.withBatch}) reports {@code false}: inside a
     * session the batch runs on the calling thread only, so call this method outside the session to read in
     * parallel. Stores that do not override the method, including wrappers, run on the calling thread only. The
     * hash function and commitment scheme must be thread-safe.</p>
     *
     * <p>Failures: if a task fails, nothing is written to the node store, the root is unchanged and the failure is
     * thrown; the batch can be retried. If the store fails while the calling thread writes the buffered nodes, some
     * of them may already be stored, as with the per-key loop; the root changes only after every write succeeded.
     * When the per-key loop runs (flag off, or one of the cases above), each mutation updates the root as it is
     * applied, so a failure leaves the earlier mutations applied, as with separate {@code put}/{@code delete}
     * calls. If submitting to the executor throws anything but {@link RejectedExecutionException}, the tasks already
     * started finish before it is rethrown. No task reads the store, and no helper calls
     * {@link NodeStore#supportsConcurrentReads()}, after this method returns or throws.</p>
     *
     * @param mutations the puts and deletes to apply
     * @param executor  runs helper tasks in parallel mode
     * @throws NullPointerException if {@code mutations}, one of its elements, or {@code executor} is null
     * @since 0.8.0
     */
    public void applyBatch(List<Mutation> mutations, Executor executor) {
        Objects.requireNonNull(mutations, "mutations");
        Objects.requireNonNull(executor, "executor");
        for (Mutation m : mutations) {
            Objects.requireNonNull(m, "mutation");
        }
        if (!parallelBatch) {
            for (Mutation m : mutations) {
                if (m.isDelete()) {
                    delete(m.key);
                } else {
                    put(m.key, m.value);
                }
            }
            return;
        }
        impl.applyBatch(mutations, executor);
    }

    /**
     * Enables or disables the subtree batch update of {@link #applyBatch(List, Executor)}.
     *
     * <p>The default comes from the system property {@value #PARALLEL_BATCH_PROPERTY} and is {@code false} when it
     * is not set. Both settings produce the same root.</p>
     *
     * @param enabled {@code true} to update the root's subtrees as separate tasks
     * @since 0.8.0
     */
    public void setParallelBatch(boolean enabled) {
        this.parallelBatch = enabled;
    }

    /**
     * Returns whether {@link #applyBatch(List, Executor)} updates the root's subtrees as separate tasks.
     *
     * @return {@code true} when parallel batch is enabled
     * @since 0.8.0
     */
    public boolean isParallelBatch() {
        return parallelBatch;
    }

    /**
     * Builds a mode-bound wire proof for the given key.
     *
     * <p>The key is automatically hashed before proof generation.</p>
     *
     * <p>The proof is canonical (identical to the official off-chain library's): for a present key it proves
     * inclusion, for an absent key it proves exclusion and is also the proof Aiken's {@code insert} expects.</p>
     *
     * @param key the original key to generate proof for
     * @return the wire-format proof bytes
     * @throws IllegalStateException if the root or a node on the path is missing from the store
     */
    public Optional<byte[]> getProofWire(byte[] key) {
        return impl.getProofWire(hashFn.digest(key));
    }

    /**
     * Generate an MPF inclusion/exclusion proof in PlutusData format suitable for
     * passing directly to Aiken validators.
     *
     * <p>This is the primary method for generating proofs for on-chain verification.
     * It combines proof generation with PlutusData formatting in a single call.</p>
     *
     * <p><b>Example usage:</b></p>
     * <pre>{@code
     * MpfTrie trie = new MpfTrie(store);
     * trie.put("apple".getBytes(), "red".getBytes());
     *
     * // Get proof for on-chain validator
     * Optional<ListPlutusData> proof = trie.getProofPlutusData("apple".getBytes());
     * proof.ifPresent(p -> {
     *     DataItem di = p.serialize();
     *     byte[] proofCbor = CborSerializationUtil.serialize(di);
     *     // Submit proofCbor as redeemer/datum to your Aiken validator
     * });
     * }</pre>
     *
     * @param key the query key (will be hashed before proof generation)
     * @return PlutusData representation of the proof matching Aiken's ProofStep type,
     *         or empty if no proof can be generated
     * @see ProofFormatter#toPlutusData(byte[])
     */
    public Optional<ListPlutusData> getProofPlutusData(byte[] key) {
        return getProofWire(key)
                .map(ProofFormatter::toPlutusData);
    }

    /**
     * Verifies a wire-format proof against an expected root.
     *
     * <p>This method validates that the proof correctly demonstrates either the
     * inclusion or non-inclusion of a key-value pair in the trie.</p>
     *
     * @param expectedRoot the expected trie root hash to verify against
     * @param key          the original key (will be hashed for verification)
     * @param valueOrNull  the expected value, or null for non-inclusion proof
     * @param including    {@code true} for inclusion proof (verifies key exists with given value),
     *                     {@code false} for non-inclusion proof (verifies key does not exist)
     * @param wire         the wire-format proof bytes as produced by {@link #getProofWire(byte[])}
     * @return {@code true} if the proof is valid, {@code false} otherwise
     */
    public boolean verifyProofWire(byte[] expectedRoot, byte[] key, byte[] valueOrNull, boolean including, byte[] wire) {
        return impl.verifyProofWire(expectedRoot, key, valueOrNull, including, wire);
    }

    /**
     * Returns all key-value entries stored in the trie.
     *
     * <p>This method traverses the entire trie and returns all stored entries.
     * Each entry contains:
     * <ul>
     *   <li>{@link Entry#getPath()} - the Blake2b-256 hashed path</li>
     *   <li>{@link Entry#getKey()} - the original unhashed key</li>
     *   <li>{@link Entry#getValue()} - the stored value</li>
     * </ul>
     *
     * <p><b>Example usage:</b></p>
     * <pre>{@code
     * MpfTrie trie = new MpfTrie(store);
     * trie.put("key1".getBytes(), "value1".getBytes());
     * trie.put("key2".getBytes(), "value2".getBytes());
     *
     * List<MpfTrie.Entry> entries = trie.getAllEntries();
     * assertEquals(2, entries.size());
     * // Access original keys
     * for (Entry e : entries) {
     *     System.out.println(new String(e.getKey())); // "key1" or "key2"
     * }
     * }</pre>
     *
     * @return list of all entries in the trie, empty list if trie is empty
     * @since 0.8.0
     */
    public List<Entry> getAllEntries() {
        return impl.getAllEntries();
    }

    /**
     * Returns up to the specified number of entries from the trie.
     *
     * <p>This method is useful for large tries where loading all entries would be
     * memory-intensive. Entries are returned in depth-first traversal order.</p>
     *
     * <p>Each entry contains:
     * <ul>
     *   <li>{@link Entry#getPath()} - the Blake2b-256 hashed path</li>
     *   <li>{@link Entry#getKey()} - the original unhashed key</li>
     *   <li>{@link Entry#getValue()} - the stored value</li>
     * </ul>
     *
     * <p><b>Example usage:</b></p>
     * <pre>{@code
     * // Get first 100 entries for sampling
     * List<MpfTrie.Entry> sample = trie.getEntries(100);
     *
     * // Process entries in batches
     * int batchSize = 1000;
     * List<MpfTrie.Entry> batch = trie.getEntries(batchSize);
     * }</pre>
     *
     * @param limit maximum number of entries to return (must be positive)
     * @return list of up to limit entries, empty list if trie is empty
     * @throws IllegalArgumentException if limit is not positive
     * @since 0.8.0
     */
    public List<Entry> getEntries(int limit) {
        if (limit <= 0) {
            throw new IllegalArgumentException("limit must be positive: " + limit);
        }
        return impl.getEntries(limit);
    }

    /**
     * Returns statistics about the trie structure.
     *
     * <p>This method is more efficient than {@link #getAllEntries()} when only
     * counts are needed, as it does not allocate entry objects.</p>
     *
     * <p><b>Example usage:</b></p>
     * <pre>{@code
     * MpfTrie trie = new MpfTrie(store);
     * trie.put("key1".getBytes(), "value1".getBytes());
     * trie.put("key2".getBytes(), "value2".getBytes());
     * trie.put("key3".getBytes(), "value3".getBytes());
     *
     * TrieStatistics stats = trie.getStatistics();
     * assertEquals(3, stats.getEntryCount());
     * assertTrue(stats.getBranchCount() > 0);
     * System.out.println("Max depth: " + stats.getMaxDepth());
     * }</pre>
     *
     * @return statistics about the trie structure
     * @since 0.8.0
     */
    public TrieStatistics getStatistics() {
        return impl.getStatistics();
    }

    /**
     * Returns the number of entries (key-value pairs) in the trie.
     *
     * <p>This method traverses the trie to count entries. For large tries,
     * this operation may be slow (O(n)).</p>
     *
     * <p><b>Example usage:</b></p>
     * <pre>{@code
     * MpfTrie trie = new MpfTrie(store);
     * assertEquals(0, trie.computeSize());
     *
     * trie.put("key1".getBytes(), "value1".getBytes());
     * trie.put("key2".getBytes(), "value2".getBytes());
     * assertEquals(2, trie.computeSize());
     * }</pre>
     *
     * @return the number of entries in the trie
     * @since 0.8.0
     */
    public int computeSize() {
        return impl.getStatistics().getEntryCount();
    }

    /**
     * Returns an ASCII text representation of the tree structure.
     *
     * <p>Useful for debugging and visualization. Shows all nodes (Branch, Extension, Leaf),
     * their hashes (truncated), paths as nibble arrays, and values as hex strings.</p>
     *
     * <p><b>Example output:</b></p>
     * <pre>
     * Root: 0x1a2b3c4d...
     * [Branch] hash=0x5e6f7a8b... value=&lt;none&gt;
     *   [0] -&gt; (empty)
     *   [1] -&gt; [Extension] path=[8,6,5] hash=0x7a8b9c0d...
     *     [Leaf] path=[6,c,6,f] value=0x776f726c64
     *   ...
     * </pre>
     *
     * @return formatted tree string showing the complete structure
     * @since 0.8.0
     */
    public String printTree() {
        return impl.printTree();
    }

    /**
     * Returns a structured tree representation for custom rendering.
     *
     * <p>This method returns a {@link TreeNode} structure that can be used for:
     * <ul>
     *   <li>Custom rendering in web applications</li>
     *   <li>HTML tree visualizers</li>
     *   <li>Custom text formatters</li>
     *   <li>Data analysis tools</li>
     * </ul>
     *
     * <p>The structure can be serialized to JSON using {@link TreeNode#toJson(TreeNode)}
     * or the convenience method {@link #printTreeJson()}.</p>
     *
     * <p><b>Example usage:</b></p>
     * <pre>{@code
     * MpfTrie trie = new MpfTrie(store);
     * trie.put("hello".getBytes(), "world".getBytes());
     *
     * TreeNode structure = trie.getTreeStructure();
     * if (structure instanceof TreeNode.LeafTreeNode leaf) {
     *     System.out.println("Value: " + leaf.getValue());
     *     System.out.println("Key: " + leaf.getKey()); // original key
     * }
     * }</pre>
     *
     * @return the tree structure as a TreeNode, or null if trie is empty
     * @since 0.8.0
     */
    public TreeNode getTreeStructure() {
        return impl.getTreeStructure();
    }

    /**
     * Returns tree structure for a subtree at the given nibble prefix.
     *
     * <p>This method enables incremental exploration of large tries. Users can
     * navigate by providing nibble prefixes, loading subtrees on demand with
     * a limited number of nodes.</p>
     *
     * <p>In MpfTrie, keys are hashed to 32 bytes (64 nibbles) using Blake2b-256.
     * The first nibble of the hashed key divides entries into 16 buckets (0-f),
     * making prefix-based exploration natural for UIs.</p>
     *
     * <p>When the node limit is reached, unexpanded subtrees are represented as
     * {@link TreeNode.TruncatedTreeNode} instances, which contain the hash and
     * metadata needed to request expansion later.</p>
     *
     * <p><b>Example usage:</b></p>
     * <pre>{@code
     * // Get root structure (limited to 100 nodes)
     * TreeNode root = trie.getTreeStructure(new int[]{}, 100);
     *
     * // Explore subtree under nibble 5
     * TreeNode subtree = trie.getTreeStructure(new int[]{5}, 100);
     *
     * // Explore deeper: nibbles 5, a (10), 3
     * TreeNode deeper = trie.getTreeStructure(new int[]{5, 10, 3}, 100);
     *
     * // Handle truncated nodes for further expansion
     * if (node instanceof TreeNode.TruncatedTreeNode truncated) {
     *     // Request subtree at this path
     *     TreeNode expanded = trie.getTreeStructure(pathToNode, 100);
     * }
     * }</pre>
     *
     * @param nibblePrefix path of nibbles (0-15) to navigate, empty array for root
     * @param maxNodes     maximum nodes to include (must be positive)
     * @return tree structure starting at prefix, or null if prefix not found or trie is empty
     * @throws IllegalArgumentException if maxNodes is not positive or any nibble is out of range [0-15]
     * @since 0.8.0
     */
    public TreeNode getTreeStructure(int[] nibblePrefix, int maxNodes) {
        if (maxNodes <= 0) {
            throw new IllegalArgumentException("maxNodes must be positive: " + maxNodes);
        }
        for (int nibble : nibblePrefix) {
            if (nibble < 0 || nibble > 15) {
                throw new IllegalArgumentException("nibble out of range [0-15]: " + nibble);
            }
        }
        return impl.getTreeStructure(nibblePrefix, maxNodes);
    }

    /**
     * Returns a JSON representation of the tree structure.
     *
     * <p>This convenience method combines {@link #getTreeStructure()} with JSON
     * serialization for easy debugging and visualization.</p>
     *
     * <p><b>Example output:</b></p>
     * <pre>{@code
     * {
     *   "type" : "leaf",
     *   "path" : [6, 8, 6, 5, 6, 12, ...],
     *   "value" : "776f726c64",
     *   "key" : "68656c6c6f"
     * }
     * }</pre>
     *
     * <p><b>Example usage:</b></p>
     * <pre>{@code
     * MpfTrie trie = new MpfTrie(store);
     * trie.put("hello".getBytes(), "world".getBytes());
     *
     * String json = trie.printTreeJson();
     * System.out.println(json);
     * }</pre>
     *
     * @return JSON string representation of the tree, or "null" if trie is empty
     * @since 0.8.0
     */
    public String printTreeJson() {
        TreeNode structure = getTreeStructure();
        return TreeNode.toJson(structure);
    }

    /**
     * Represents a key-value pair returned by getAllEntries and getEntries operations.
     *
     * <p>This immutable class encapsulates the results of trie operations,
     * providing access to the path (hashed key), value, and the original key.</p>
     *
     * @since 0.8.0
     */
    public static final class Entry {
        private final byte[] path;
        private final byte[] value;
        private final byte[] key;

        /**
         * Creates a new Entry with the given path and value.
         *
         * @param path  the path bytes (this is the hashed key in MpfTrie)
         * @param value the value bytes
         */
        public Entry(byte[] path, byte[] value) {
            this(path, value, null);
        }

        /**
         * Creates a new Entry with the given path, value, and original key.
         *
         * @param path  the path bytes (this is the hashed key in MpfTrie)
         * @param value the value bytes
         * @param key   the original (unhashed) key, or null if not available
         */
        public Entry(byte[] path, byte[] value, byte[] key) {
            this.path = path;
            this.value = value;
            this.key = key;
        }

        /**
         * Returns the path of this entry.
         *
         * <p>In MpfTrie, this is the Blake2b-256 hashed key, not the original key.
         * Use {@link #getKey()} to get the unhashed original key.</p>
         *
         * @return the path (hashed key) as a byte array
         */
        public byte[] getPath() {
            return path;
        }

        /**
         * Returns the value of this entry.
         *
         * @return the value as a byte array
         */
        public byte[] getValue() {
            return value;
        }

        /**
         * Returns the original (unhashed) key.
         *
         * <p>This is the key that was originally passed to {@link #put(byte[], byte[])}.
         * </p>
         *
         * @return the original (unhashed) key, or null if not available
         */
        public byte[] getKey() {
            return key;
        }
    }

    /**
     * A put or a delete for {@link #applyBatch(List, Executor)}.
     *
     * <p>Holds the original (unhashed) key; the arrays are not copied, so do not modify them while
     * {@link #applyBatch(List, Executor)} runs (in parallel mode, helper threads read them).</p>
     *
     * @since 0.8.0
     */
    public static final class Mutation {
        private final byte[] key;
        private final byte[] value;

        private Mutation(byte[] key, byte[] value) {
            this.key = Objects.requireNonNull(key, "key");
            this.value = value;
        }

        /**
         * A put of {@code value} under {@code key}.
         *
         * @param key   the original key (hashed by the trie)
         * @param value the value, not null (use {@link #delete(byte[])} to remove a key)
         * @return the mutation
         * @throws NullPointerException     if key is null
         * @throws IllegalArgumentException if value is null
         */
        public static Mutation put(byte[] key, byte[] value) {
            if (value == null) throw new IllegalArgumentException("value cannot be null; use delete");
            return new Mutation(key, value);
        }

        /**
         * A delete of {@code key}; deleting an absent key has no effect.
         *
         * @param key the original key (hashed by the trie)
         * @return the mutation
         * @throws NullPointerException if key is null
         */
        public static Mutation delete(byte[] key) {
            return new Mutation(key, null);
        }

        /** @return the original key */
        public byte[] getKey() {
            return key;
        }

        /** @return the value of a put, or {@code null} for a delete */
        public byte[] getValue() {
            return value;
        }

        /** @return {@code true} for a delete */
        public boolean isDelete() {
            return value == null;
        }
    }

    /**
     * Private implementation of the Merkle Patricia Trie data structure.
     *
     * <p>This class implements a hexary (16-way) Merkle Patricia Trie following the Ethereum
     * specification with the following characteristics:</p>
     * <ul>
     *   <li>Three node types: Branch (16-way), Leaf, and Extension</li>
     *   <li>CBOR serialization for deterministic encoding</li>
     *   <li>Blake2b-256 hashing (configurable via HashFunction)</li>
     *   <li>Hex-Prefix (HP) encoding for path compression</li>
     *   <li>Automatic node compression and extension merging</li>
     * </ul>
     */
    private static final class Impl {
        private static final Logger log = LoggerFactory.getLogger(MpfTrie.class);

        private final HashFunction hashFn;
        private final NodePersistence persistence;
        private final CommitmentScheme commitments;

        private byte[] root; // nullable => empty trie
        private byte[] emptyRootAlias; // the all-zero root the trie was opened with, returned until the first change

        /**
         * Creates a new Merkle Patricia Trie implementation with custom commitment scheme.
         *
         * @param store       the node storage backend (must not be null)
         * @param hashFn      the hash function for node hashing (must not be null)
         * @param root        the initial root hash, or null for an empty trie
         * @param commitments the commitment scheme for node hashing (must not be null)
         * @throws NullPointerException if any parameter is null
         */
        Impl(NodeStore store, HashFunction hashFn, byte[] root, CommitmentScheme commitments) {
            Objects.requireNonNull(store, "NodeStore");
            this.hashFn = Objects.requireNonNull(hashFn, "HashFunction");
            this.commitments = Objects.requireNonNull(commitments, "CommitmentScheme");
            this.persistence = new NodePersistence(store, commitments, hashFn);
            setRootHash(root);
        }

        /**
         * Sets the root hash of the trie (copied). {@code null}, empty and all-zero roots denote the empty trie.
         */
        void setRootHash(byte[] root) {
            if (isEmpty(root)) {
                this.root = null;
                this.emptyRootAlias = root == null || root.length == 0 ? null : root.clone();
            } else {
                this.root = root.clone();
                this.emptyRootAlias = null;
            }
        }

        /**
         * Gets a copy of the current root hash: {@code null} for the empty trie, unless the trie was opened with the
         * all-zero root and has not changed since.
         */
        byte[] getRootHash() {
            if (root != null) return root.clone();
            return emptyRootAlias == null ? null : emptyRootAlias.clone();
        }

        boolean isEmpty(byte[] root) {
            return isEmptyRoot(root, commitments.nullHash().length);
        }

        /** The all-zero root of the empty trie (Aiken {@code mpf.empty}). */
        byte[] emptyRoot() {
            return commitments.nullHash();
        }

        /**
         * Inserts or updates a key-value pair in the trie, optionally storing the original key.
         *
         * @param path  the path to insert (this is the hashed key in MpfTrie usage)
         * @param value the value to associate with the key
         * @param key   the original (unhashed) key for storage, or null if not storing
         * @throws IllegalArgumentException if value is null
         */
        void put(byte[] path, byte[] value, byte[] key) {
            if (value == null) throw new IllegalArgumentException("value cannot be null; use delete");

            int[] nibblePath = Nibbles.toNibbles(path);
            NodeHash result = putAtNew(this.root, nibblePath, 0, value, key);
            this.root = result != null ? result.toBytes() : null;
            this.emptyRootAlias = null;
        }

        /**
         * Batch update with subtree tasks; see {@link MpfTrie#applyBatch(List, Executor)}. Each key is hashed once.
         */
        void applyBatch(List<Mutation> batch, Executor executor) {
            Mutation[] mutations = batch.toArray(new Mutation[0]);
            int n = mutations.length;
            if (n == 0) return;
            byte[][] paths = new byte[n][];
            for (int i = 0; i < n; i++) {
                paths[i] = hashFn.digest(mutations[i].key).clone();
            }
            if (!applyBySubtree(mutations, paths, executor)) {
                for (int i = 0; i < n; i++) {
                    Mutation m = mutations[i];
                    if (m.isDelete()) {
                        delete(paths[i]);
                    } else {
                        put(paths[i], m.value, m.key);
                    }
                }
            }
        }

        /**
         * Updates each touched child subtree of a root branch as one task, then rebuilds the root.
         *
         * @return {@code false} (with nothing written) when the per-key loop must run instead
         */
        private boolean applyBySubtree(Mutation[] mutations, byte[][] paths, Executor executor) {
            if (this.root == null) return false;
            Node rootNode = persistence.load(NodeHash.of(this.root));
            if (!(rootNode instanceof BranchNode)) return false;
            BranchNode rootBranch = (BranchNode) rootNode;
            if (rootBranch.getValue() != null) return false;

            int n = paths.length;
            int[][] nibbles = new int[n][];
            int[] counts = new int[16];
            for (int i = 0; i < n; i++) {
                nibbles[i] = Nibbles.toNibbles(paths[i]);
                if (nibbles[i].length == 0) return false;
                counts[nibbles[i][0]]++;
            }
            int[][] partitions = new int[16][];
            for (int c = 0; c < 16; c++) {
                partitions[c] = new int[counts[c]];
            }
            int[] fill = new int[16];
            for (int i = 0; i < n; i++) {
                int c = nibbles[i][0];
                partitions[c][fill[c]++] = i;
            }

            byte[][] children = rootBranch.getChildren();
            NodeStore store = persistence.getUnderlyingStore();
            int taskCount = 0;
            for (int c = 0; c < 16; c++) {
                if (partitions[c].length > 0) taskCount++;
            }
            int[] slots = new int[taskCount];
            for (int c = 0, t = 0; c < 16; c++) {
                if (partitions[c].length > 0) slots[t++] = c;
            }
            byte[][] baseChildren = children.clone();
            SubtreeTasks tasks = new SubtreeTasks(slots, store,
                    c -> updateSubtree(store, baseChildren[c], partitions[c], mutations, nibbles));

            // Helpers claim tasks from the executor; the calling thread claims tasks too, so the batch completes
            // even when the executor runs nothing (busy pool, or the caller holds its only thread). Stores that
            // do not declare concurrent reads are read from the calling thread only. A queued helper holds the
            // tasks weakly, so a finished batch is not kept alive by helpers that have not started.
            boolean useHelpers = taskCount > 1 && store.supportsConcurrentReads();
            Throwable submitFailure = null;
            try {
                if (useHelpers) {
                    WeakReference<SubtreeTasks> tasksRef = new WeakReference<>(tasks);
                    for (int h = 0; h < taskCount - 1 && !tasks.exhausted(); h++) {
                        executor.execute(new SubtreeHelper(tasksRef));
                    }
                }
            } catch (RejectedExecutionException e) {
                // Fewer helpers: the calling thread runs the remaining tasks.
            } catch (Throwable t) {
                submitFailure = t;
                tasks.close();
            }
            try {
                if (submitFailure == null) tasks.runClaimed();
            } finally {
                tasks.awaitClaimed();
            }
            if (submitFailure != null) throw rethrow(submitFailure);
            if (tasks.checkFailure() != null) throw rethrow(tasks.checkFailure());

            SubtreeResult[] results = tasks.results;
            Throwable failure = null;
            boolean missingNode = false;
            for (int c = 0; c < 16; c++) {
                Throwable error = tasks.errors[c];
                if (error == null) continue;
                if (isMissingNode(error)) {
                    missingNode = true;
                } else if (failure == null) {
                    failure = error;
                }
            }
            if (failure != null) throw rethrow(failure);
            if (missingNode) {
                log.debug("Batch update falls back to the per-key loop: a node was not found by a subtree task");
                return false;
            }

            int remaining = 0;
            for (int c = 0; c < 16; c++) {
                if (results[c] != null) children[c] = results[c].hash;
                if (children[c] != null) remaining++;
            }
            if (remaining < 2) return false;

            for (int c = 0; c < 16; c++) {
                if (results[c] == null) continue;
                for (byte[][] write : results[c].writes) {
                    store.put(write[0], write[1]);
                }
            }
            NodeHash newRoot = persistence.persist(BranchNode.builder().children(children).build());
            this.root = newRoot.toBytes();
            this.emptyRootAlias = null;
            return true;
        }

        /** Applies one partition's mutations, in order, to the subtree under a root child, starting at depth 1. */
        private SubtreeResult updateSubtree(NodeStore store, byte[] childHash, int[] indexes,
                                            Mutation[] mutations, int[][] nibbles) {
            BufferedNodeStore buffer = new BufferedNodeStore(store);
            NodePersistence taskPersistence = new NodePersistence(buffer, commitments, hashFn);
            byte[] hash = childHash;
            for (int i : indexes) {
                Mutation m = mutations[i];
                NodeHash result = m.isDelete()
                        ? deleteAt(taskPersistence, hash, nibbles[i], 1)
                        : putAt(taskPersistence, hash, nibbles[i], 1, m.value, m.key);
                hash = result != null ? result.toBytes() : null;
            }
            return new SubtreeResult(hash, buffer.reachableWrites(hash));
        }

        private static RuntimeException rethrow(Throwable t) {
            if (t instanceof RuntimeException) return (RuntimeException) t;
            if (t instanceof Error) throw (Error) t;
            return new CompletionException(t);
        }

        private static boolean isMissingNode(Throwable t) {
            for (Throwable c = t; c != null; c = c.getCause()) {
                if (c instanceof BufferedNodeStore.MissingNodeException) return true;
                if (c.getCause() == c) break;
            }
            return false;
        }

        /**
         * The subtree tasks of one batch, claimed in nibble order by the calling thread and by helper runnables.
         * Results and errors are published under the monitor that counts finished tasks.
         */
        private static final class SubtreeTasks {
            private final int[] slots;
            private final NodeStore store;
            private final IntFunction<SubtreeResult> work;
            final SubtreeResult[] results = new SubtreeResult[16];
            final Throwable[] errors = new Throwable[16];
            private int next;
            private int finished;
            private int checking;
            private Throwable checkFailure;
            private boolean closed;

            SubtreeTasks(int[] slots, NodeStore store, IntFunction<SubtreeResult> work) {
                this.slots = slots;
                this.store = store;
                this.work = work;
            }

            /** Runs tasks until none is left to claim; a failed task stops further claims. */
            void runClaimed() {
                runClaimed(false);
            }

            /**
             * Runs tasks on a helper thread: like {@link #runClaimed()}, but stops as soon as the store does not
             * allow concurrent reads on this thread (checked before each claim, see {@link #claimAsHelper()}),
             * leaving the rest to the caller.
             */
            void runClaimedAsHelper() {
                runClaimed(true);
            }

            private void runClaimed(boolean helper) {
                while (true) {
                    int slot = helper ? claimAsHelper() : claim();
                    if (slot < 0) return;
                    SubtreeResult result = null;
                    Throwable error = null;
                    try {
                        result = work.apply(slot);
                    } catch (Throwable t) {
                        error = t;
                    }
                    finish(slot, result, error);
                }
            }

            /**
             * Asks the store, on this helper thread, whether it may read it, and claims a task if so. A helper asks
             * only while tasks remain, so a late helper never touches the store, and the question counts as in
             * flight until it is answered, so {@link #awaitClaimed()} waits for it. A check that throws a
             * {@link RuntimeException} leaves the remaining tasks to the calling thread; any other throwable is
             * recorded for the calling thread to rethrow, and stops further claims.
             */
            private int claimAsHelper() {
                if (!enterCheck()) return -1;
                boolean allowed = false;
                Throwable failure = null;
                try {
                    allowed = store.supportsConcurrentReads();
                } catch (RuntimeException e) {
                    log.debug("Batch helper leaves its tasks to the calling thread: the store check failed", e);
                } catch (Throwable t) {
                    failure = t;
                }
                return leaveCheck(allowed, failure);
            }

            /** A throwable from a helper's store check, other than a {@link RuntimeException}, or {@code null}. */
            synchronized Throwable checkFailure() {
                return checkFailure;
            }

            /** No further claims; tasks already claimed still run to the end. */
            synchronized void close() {
                closed = true;
            }

            /**
             * Waits until every claimed task has finished and no helper is still asking the store. The interrupt
             * status is restored once the wait is over: restoring it inside the loop would make {@code wait()}
             * throw again at once.
             */
            @SuppressWarnings("java:S2142")
            synchronized void awaitClaimed() {
                boolean interrupted = false;
                while (finished < next || checking > 0) {
                    try {
                        wait();
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
                if (interrupted) Thread.currentThread().interrupt();
            }

            private synchronized boolean exhausted() {
                return closed || next == slots.length;
            }

            private synchronized int claim() {
                if (closed || next == slots.length) return -1;
                return slots[next++];
            }

            private synchronized boolean enterCheck() {
                if (exhausted()) return false;
                checking++;
                return true;
            }

            /**
             * Ends a helper's store check and, when it allowed reads, claims a task in the same step. A failed check
             * is recorded and closes the batch.
             */
            private synchronized int leaveCheck(boolean allowed, Throwable failure) {
                checking--;
                if (failure != null) {
                    if (checkFailure == null) checkFailure = failure;
                    closed = true;
                }
                int slot = allowed && failure == null ? claim() : -1;
                if (checking == 0) notifyAll();
                return slot;
            }

            private synchronized void finish(int slot, SubtreeResult result, Throwable error) {
                results[slot] = result;
                errors[slot] = error;
                if (error != null) closed = true;
                finished++;
                notifyAll();
            }
        }

        /** A helper runnable: claims tasks of a batch that is still referenced, from an executor thread. */
        private static final class SubtreeHelper implements Runnable {
            private final WeakReference<SubtreeTasks> tasks;

            SubtreeHelper(WeakReference<SubtreeTasks> tasks) {
                this.tasks = tasks;
            }

            @Override
            public void run() {
                SubtreeTasks current = tasks.get();
                if (current != null) current.runClaimedAsHelper();
            }
        }

        /** New subtree root (null when the subtree became empty) and the nodes to write for it. */
        private static final class SubtreeResult {
            final byte[] hash;
            final List<byte[][]> writes;

            SubtreeResult(byte[] hash, List<byte[][]> writes) {
                this.hash = hash;
                this.writes = writes;
            }
        }

        /**
         * Retrieves a value by its key.
         */
        byte[] get(byte[] key) {
            int[] nibblePath = Nibbles.toNibbles(key);
            return getAtNew(this.root, nibblePath, 0);
        }

        /**
         * Deletes a key-value pair from the trie.
         */
        void delete(byte[] key) {
            int[] nibblePath = Nibbles.toNibbles(key);
            NodeHash result = deleteAtNew(this.root, nibblePath, 0);
            if (result != null || this.root != null) {
                this.emptyRootAlias = null;
            }
            this.root = result != null ? result.toBytes() : null;
        }

        /**
         * Builds an MPF proof for the provided (already hashed) key.
         *
         * <p>The steps are canonical, i.e. identical to the official off-chain library
         * ({@code aiken-lang/merkle-patricia-forestry}): at every branch on the path, a branch whose only other child
         * is a leaf yields a {@code Leaf} step, one whose only other child is a branch yields a {@code Fork} step with
         * that branch's prefix and raw 16-way merkle root, and any other branch yields a {@code Branch} step. For a
         * missing key the proof equals the inclusion proof of that key in the trie where it was inserted, so the same
         * proof works for Aiken's {@code miss}, {@code insert} and {@code delete}.</p>
         */
        private TraversalProof getProof(byte[] key) {
            Objects.requireNonNull(key, "key");
            if (this.root == null) {
                return TraversalProof.nonInclusionMissingBranch(Collections.emptyList());
            }

            int[] keyNibbles = Nibbles.toNibbles(key);
            List<TraversalProof.Step> steps = new ArrayList<>();
            NibblePath pendingPrefix = NibblePath.EMPTY;
            List<Integer> traversedNibbles = new ArrayList<>();
            int depth = 0;

            // An unknown root (not in the store) fails like any other missing node.
            Node node = loadRequired(this.root);

            while (true) {
                if (node instanceof BranchNode) {
                    BranchNode branch = (BranchNode) node;
                    byte[][] childHashes = materializeChildHashes(branch);
                    if (depth >= keyNibbles.length) {
                        // Only reachable with unhashed, variable-length paths; MpfTrie always hashes keys.
                        byte[] branchValue = branch.getValue();
                        byte[] branchValueHash = branchValueHash(branch);
                        steps.add(new TraversalProof.BranchStep(pendingPrefix, childHashes, -1, branchValueHash));
                        if (branchValue != null) {
                            return TraversalProof.inclusion(steps, branchValue, branchValueHash, NibblePath.EMPTY);
                        }
                        return TraversalProof.nonInclusionMissingBranch(steps);
                    }

                    int childIndex = keyNibbles[depth];
                    steps.add(canonicalStep(branch, childHashes, childIndex, pendingPrefix, traversedNibbles));
                    pendingPrefix = NibblePath.EMPTY;

                    byte[] childCommit = childHashes[childIndex];
                    if (childCommit == null) {
                        return TraversalProof.nonInclusionMissingBranch(steps);
                    }
                    traversedNibbles.add(childIndex);
                    depth++;
                    node = loadRequired(childCommit);
                    continue;
                }

                if (node instanceof ExtensionNode) {
                    ExtensionNode extension = (ExtensionNode) node;
                    int[] extNibbles = Nibbles.unpackHP(extension.getHp()).nibbles;

                    int matched = 0;
                    while (matched < extNibbles.length && depth + matched < keyNibbles.length
                            && keyNibbles[depth + matched] == extNibbles[matched]) {
                        matched++;
                    }

                    if (matched < extNibbles.length) {
                        if (depth + matched >= keyNibbles.length) {
                            return TraversalProof.nonInclusionMissingBranch(steps);
                        }
                        // The path diverges inside the extension. The node at this position has the prefix
                        // pendingPrefix ++ (extension chain nibbles); the proof ends with a terminal Fork (or Leaf when
                        // the chain ends in a leaf, which older stores may contain).
                        Resolved target = resolve(extension);
                        int[] chain = target.prefix;
                        int skip = pendingPrefix.length() + matched;
                        if (target.leaf != null) {
                            int[] leafPath = concatAll(traversedNibbles, chain, leafNibbles(target.leaf));
                            return TraversalProof.nonInclusionDifferentLeaf(steps, Nibbles.fromNibbles(leafPath),
                                    hashFn.digest(target.leaf.getValue()), NibblePath.of(leafNibbles(target.leaf)));
                        }
                        NibblePath forkSkip = concat(pendingPrefix, Arrays.copyOf(chain, matched));
                        NibblePath forkSuffix = NibblePath.of(Arrays.copyOfRange(chain, matched + 1, chain.length));
                        steps.add(new TraversalProof.ForkStep(forkSkip, chain[matched], forkSuffix,
                                merkle16(target.branch)));
                        assert forkSkip.length() == skip;
                        return TraversalProof.nonInclusionMissingBranch(steps);
                    }

                    // Extension nibbles become the prefix (skip) of the next branch step.
                    pendingPrefix = concat(pendingPrefix, extNibbles);
                    for (int nibble : extNibbles) {
                        traversedNibbles.add(nibble);
                    }
                    depth += extNibbles.length;
                    byte[] childCommit = extension.getChild();
                    if (childCommit == null || childCommit.length == 0) {
                        throw new IllegalStateException("Extension node without child");
                    }
                    node = loadRequired(childCommit);
                    continue;
                }

                if (node instanceof LeafNode) {
                    LeafNode leaf = (LeafNode) node;
                    int[] leafNibbles = leafNibbles(leaf);
                    if (depth + leafNibbles.length == keyNibbles.length) {
                        boolean matches = true;
                        for (int i = 0; i < leafNibbles.length; i++) {
                            if (keyNibbles[depth + i] != leafNibbles[i]) {
                                matches = false;
                                break;
                            }
                        }
                        if (matches) {
                            byte[] value = leaf.getValue();
                            return TraversalProof.inclusion(steps, value, hashFn.digest(value), NibblePath.of(leafNibbles));
                        }
                    }

                    int[] conflictingPath = concatAll(traversedNibbles, leafNibbles);
                    return TraversalProof.nonInclusionDifferentLeaf(steps, Nibbles.fromNibbles(conflictingPath),
                            hashFn.digest(leaf.getValue()), NibblePath.of(leafNibbles));
                }

                throw new IllegalStateException("Unsupported node type " + node.getClass().getSimpleName());
            }
        }

        /**
         * The step for a branch on the path: {@code Leaf}/{@code Fork} when the branch has exactly one child besides
         * the one on the path, {@code Branch} otherwise (same rule as the off-chain library's {@code Proof.rewind}).
         */
        private TraversalProof.Step canonicalStep(BranchNode branch, byte[][] childHashes, int childIndex,
                                                  NibblePath skipPath, List<Integer> traversedNibbles) {
            int sibling = -1;
            int siblings = 0;
            for (int i = 0; i < 16; i++) {
                if (i != childIndex && childHashes[i] != null) {
                    siblings++;
                    sibling = i;
                }
            }
            if (siblings != 1 || branch.getValue() != null) {
                return new TraversalProof.BranchStep(skipPath, childHashes, childIndex, branchValueHash(branch));
            }

            Resolved neighbour = resolve(loadRequired(childHashes[sibling]));
            if (neighbour.leaf != null) {
                int[] neighbourPath = concatAll(traversedNibbles, new int[]{sibling}, neighbour.prefix,
                        leafNibbles(neighbour.leaf));
                return new TraversalProof.LeafStep(skipPath, Nibbles.fromNibbles(neighbourPath),
                        hashFn.digest(neighbour.leaf.getValue()));
            }
            return new TraversalProof.ForkStep(skipPath, sibling, NibblePath.of(neighbour.prefix),
                    merkle16(neighbour.branch));
        }

        /** A logical MPF node: the prefix nibbles of an extension chain plus the branch or leaf it ends in. */
        private static final class Resolved {
            final int[] prefix;
            final BranchNode branch;
            final LeafNode leaf;

            Resolved(int[] prefix, BranchNode branch, LeafNode leaf) {
                this.prefix = prefix;
                this.branch = branch;
                this.leaf = leaf;
            }
        }

        private Resolved resolve(Node node) {
            int[] prefix = new int[0];
            Node current = node;
            while (current instanceof ExtensionNode) {
                ExtensionNode ext = (ExtensionNode) current;
                int[] nibbles = Nibbles.unpackHP(ext.getHp()).nibbles;
                int[] next = Arrays.copyOf(prefix, prefix.length + nibbles.length);
                System.arraycopy(nibbles, 0, next, prefix.length, nibbles.length);
                prefix = next;
                byte[] child = ext.getChild();
                if (child == null || child.length == 0) {
                    throw new IllegalStateException("Extension node without child");
                }
                current = loadRequired(child);
            }
            if (current instanceof BranchNode) return new Resolved(prefix, (BranchNode) current, null);
            if (current instanceof LeafNode) return new Resolved(prefix, null, (LeafNode) current);
            throw new IllegalStateException("Unsupported node type " + current.getClass().getSimpleName());
        }

        private Node loadRequired(byte[] hash) {
            Node node = persistence.load(NodeHash.of(hash));
            if (node == null) {
                throw new IllegalStateException("Node " + HexUtil.encodeHexString(hash)
                        + " is referenced by the trie but missing from the store");
            }
            return node;
        }

        /** Raw 16-way merkle root of a branch's children (no prefix), as used by {@code Fork} steps. */
        private byte[] merkle16(BranchNode branch) {
            byte[] nullHash = commitments.nullHash();
            byte[][] layer = new byte[16][];
            for (int i = 0; i < 16; i++) {
                byte[] child = branch.getChild(i);
                layer[i] = child == null || child.length == 0 ? nullHash : child;
            }
            for (int size = 16; size > 1; size /= 2) {
                byte[][] next = new byte[size / 2][];
                for (int i = 0; i < next.length; i++) {
                    byte[] pair = Arrays.copyOf(layer[2 * i], layer[2 * i].length + layer[2 * i + 1].length);
                    System.arraycopy(layer[2 * i + 1], 0, pair, layer[2 * i].length, layer[2 * i + 1].length);
                    next[i] = hashFn.digest(pair);
                }
                layer = next;
            }
            return layer[0];
        }

        private byte[] branchValueHash(BranchNode branch) {
            if (!commitments.encodesBranchValueInBranchCommitment() || branch.getValue() == null) {
                return null;
            }
            return hashFn.digest(branch.getValue());
        }

        /**
         * {@code true} for the empty trie: no root, or the all-zero root of the digest length (Aiken's
         * {@code mpf.empty}).
         */
        static boolean isEmptyRoot(byte[] root, int digestLength) {
            if (root == null || root.length == 0) return true;
            if (root.length != digestLength) return false;
            for (byte b : root) {
                if (b != 0) return false;
            }
            return true;
        }

        private static int[] leafNibbles(LeafNode leaf) {
            return Nibbles.unpackHP(leaf.getHp()).nibbles;
        }

        private static int[] concatAll(List<Integer> head, int[]... tails) {
            int length = head.size();
            for (int[] t : tails) length += t.length;
            int[] out = new int[length];
            int offset = 0;
            for (Integer n : head) out[offset++] = n;
            for (int[] t : tails) {
                System.arraycopy(t, 0, out, offset, t.length);
                offset += t.length;
            }
            return out;
        }

        /**
         * Returns an MPF wire proof for the given key.
         */
        Optional<byte[]> getProofWire(byte[] key) {
            Objects.requireNonNull(key, "key");
            TraversalProof proof = getProof(key);
            byte[] wire = ProofSerializer.toCbor(proof, key, hashFn, commitments);
            return Optional.of(wire);
        }

        /**
         * Verifies an MPF wire proof against the supplied root/key/value.
         */
        boolean verifyProofWire(byte[] expectedRoot, byte[] key, byte[] valueOrNull, boolean including, byte[] wire) {
            Objects.requireNonNull(key, "key");
            Objects.requireNonNull(wire, "wire");
            return com.bloxbean.cardano.vds.mpf.proof.ProofVerifier
                    .verify(expectedRoot, key, valueOrNull, including, wire, hashFn, commitments);
        }

        // ======================================
        // Visitor-Based Implementation Methods
        // ======================================

        /**
         * Visitor-based implementation for inserting values using immutable nodes.
         */
        private NodeHash putAtNew(byte[] nodeHash, int[] keyNibbles, int position, byte[] value, byte[] key) {
            return putAt(persistence, nodeHash, keyNibbles, position, value, key);
        }

        private static NodeHash putAt(NodePersistence persistence, byte[] nodeHash, int[] keyNibbles, int position,
                                      byte[] value, byte[] key) {
            if (nodeHash == null) {
                int[] remainingNibbles = NibbleArrays.slice(keyNibbles, position, keyNibbles.length);
                byte[] hp = Nibbles.packHP(true, remainingNibbles);
                LeafNode leaf = LeafNode.of(hp, value, key);
                return persistence.persist(leaf);
            }

            Node node = persistence.load(NodeHash.of(nodeHash));
            if (node == null) {
                int[] remainingNibbles = NibbleArrays.slice(keyNibbles, position, keyNibbles.length);
                byte[] hp = Nibbles.packHP(true, remainingNibbles);
                LeafNode leaf = LeafNode.of(hp, value, key);
                return persistence.persist(leaf);
            }

            PutOperationVisitor putVisitor = new PutOperationVisitor(persistence, keyNibbles, position, value, key);
            return node.accept(putVisitor);
        }

        /**
         * Visitor-based implementation for retrieving values using immutable nodes.
         */
        private byte[] getAtNew(byte[] nodeHash, int[] keyNibbles, int position) {
            if (nodeHash == null) {
                return null;
            }

            Node node = persistence.load(NodeHash.of(nodeHash));
            if (node == null) {
                return null;
            }

            GetOperationVisitor getVisitor = new GetOperationVisitor(persistence, keyNibbles, position);
            return node.accept(getVisitor);
        }

        /**
         * Visitor-based implementation for deleting values using immutable nodes.
         */
        private NodeHash deleteAtNew(byte[] nodeHash, int[] keyNibbles, int position) {
            return deleteAt(persistence, nodeHash, keyNibbles, position);
        }

        private static NodeHash deleteAt(NodePersistence persistence, byte[] nodeHash, int[] keyNibbles,
                                         int position) {
            if (nodeHash == null) {
                return null;
            }

            Node node = persistence.load(NodeHash.of(nodeHash));
            if (node == null) {
                return null;
            }

            DeleteOperationVisitor deleteVisitor = new DeleteOperationVisitor(persistence, keyNibbles, position);
            return node.accept(deleteVisitor);
        }

        private byte[][] materializeChildHashes(BranchNode branch) {
            byte[][] childHashes = new byte[16][];
            for (int i = 0; i < 16; i++) {
                byte[] child = branch.getChild(i);
                childHashes[i] = (child == null || child.length == 0) ? null : child;
            }
            return childHashes;
        }

        private static NibblePath concat(NibblePath base, int[] extras) {
            if (extras == null || extras.length == 0) {
                return base;
            }
            int[] baseNibbles = base.getNibbles();
            int[] combined = Arrays.copyOf(baseNibbles, baseNibbles.length + extras.length);
            System.arraycopy(extras, 0, combined, baseNibbles.length, extras.length);
            return NibblePath.of(combined);
        }

        // ======================================
        // Traversal / Debug Methods
        // ======================================

        /**
         * Collects all key-value entries stored in the trie using the EntriesCollectorVisitor.
         */
        List<Entry> getAllEntries() {
            if (root == null) {
                return Collections.emptyList();
            }

            Node rootNode = persistence.load(NodeHash.of(root));
            if (rootNode == null) {
                return Collections.emptyList();
            }

            EntriesCollectorVisitor visitor = new EntriesCollectorVisitor(persistence);
            rootNode.accept(visitor);
            return visitor.getEntries();
        }

        /**
         * Collects up to the specified number of key-value entries from the trie.
         */
        List<Entry> getEntries(int limit) {
            if (root == null) {
                return Collections.emptyList();
            }

            Node rootNode = persistence.load(NodeHash.of(root));
            if (rootNode == null) {
                return Collections.emptyList();
            }

            EntriesCollectorVisitor visitor = new EntriesCollectorVisitor(persistence, limit);
            rootNode.accept(visitor);
            return visitor.getEntries();
        }

        /**
         * Returns statistics about the trie structure using the StatisticsVisitor.
         */
        TrieStatistics getStatistics() {
            if (root == null) {
                return TrieStatistics.empty();
            }

            Node rootNode = persistence.load(NodeHash.of(root));
            if (rootNode == null) {
                return TrieStatistics.empty();
            }

            StatisticsVisitor visitor = new StatisticsVisitor(persistence);
            rootNode.accept(visitor);
            return visitor.getStatistics();
        }

        /**
         * Returns an ASCII text representation of the tree structure using the TreePrinterVisitor.
         */
        String printTree() {
            if (root == null) {
                return "(empty trie)";
            }

            StringBuilder sb = new StringBuilder();
            sb.append("Root: 0x").append(HexUtil.encodeHexString(root)).append("\n");

            Node rootNode = persistence.load(NodeHash.of(root));
            if (rootNode == null) {
                return sb.append("(root node not found)").toString();
            }

            TreePrinterVisitor visitor = new TreePrinterVisitor(persistence, sb, 0, "", root);
            rootNode.accept(visitor);
            return sb.toString();
        }

        /**
         * Returns a structured tree representation using the TreeStructureVisitor.
         */
        TreeNode getTreeStructure() {
            if (root == null) {
                return null;
            }

            Node rootNode = persistence.load(NodeHash.of(root));
            if (rootNode == null) {
                return null;
            }

            TreeStructureVisitor visitor = new TreeStructureVisitor(persistence, root);
            return rootNode.accept(visitor);
        }

        /**
         * Returns tree structure for a subtree at the given nibble prefix.
         */
        TreeNode getTreeStructure(int[] nibblePrefix, int maxNodes) {
            if (root == null) {
                return null;
            }

            byte[] currentHash = root;
            int prefixPos = 0;

            while (prefixPos < nibblePrefix.length && currentHash != null) {
                Node node = persistence.load(NodeHash.of(currentHash));
                if (node == null) {
                    return null;
                }

                if (node instanceof BranchNode) {
                    BranchNode branch = (BranchNode) node;
                    int nibble = nibblePrefix[prefixPos];
                    byte[] childHash = branch.getChild(nibble);
                    if (childHash == null || childHash.length == 0) {
                        return null;
                    }
                    currentHash = childHash;
                    prefixPos++;
                } else if (node instanceof ExtensionNode) {
                    ExtensionNode ext = (ExtensionNode) node;
                    Nibbles.HP hp = Nibbles.unpackHP(ext.getHp());
                    int[] extNibbles = hp.nibbles;

                    for (int i = 0; i < extNibbles.length && prefixPos < nibblePrefix.length; i++) {
                        if (extNibbles[i] != nibblePrefix[prefixPos]) {
                            return null;
                        }
                        prefixPos++;
                    }
                    currentHash = ext.getChild();
                } else {
                    break;
                }
            }

            Node targetNode = persistence.load(NodeHash.of(currentHash));
            if (targetNode == null) {
                return null;
            }

            TreeStructureVisitor visitor = maxNodes > 0
                    ? new TreeStructureVisitor(persistence, currentHash, maxNodes)
                    : new TreeStructureVisitor(persistence, currentHash);
            return targetNode.accept(visitor);
        }
    }
}
