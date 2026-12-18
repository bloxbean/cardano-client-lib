package com.bloxbean.cardano.vds.mpf;

import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.vds.core.api.NodeStore;
import com.bloxbean.cardano.vds.core.hash.Blake2b256;
import com.bloxbean.cardano.vds.mpf.MpfTrie.Mutation;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

import java.lang.management.ManagementFactory;
import java.lang.ref.WeakReference;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link MpfTrie#applyBatch(List, Executor)}: parity with the per-key loop, deterministic writes, flag off, failures.
 */
class MpfApplyBatchTest {

    private static final Executor SAME_THREAD = Runnable::run;
    private static ExecutorService pool4;

    @BeforeAll
    static void startPool() {
        pool4 = Executors.newFixedThreadPool(4);
    }

    @AfterAll
    static void stopPool() {
        pool4.shutdownNow();
    }

    // ------------------------------------------------------------------ parity fuzz

    @Test
    void randomBatchesMatchPerKeyLoop() {
        int[] baseSizes = {0, 1, 2, 17, 300, 3000};
        int[] batchSizes = {1, 2, 10, 200, 1500, 5000};
        long seed = 1;
        for (int baseSize : baseSizes) {
            for (int batchSize : batchSizes) {
                Scenario s = Scenario.random(seed++, baseSize, batchSize);
                assertParity(s, "base=" + baseSize + " batch=" + batchSize);
            }
        }
    }

    @Test
    void manySmallRandomBatchesMatchPerKeyLoop() {
        Random rnd = new Random(77);
        for (int i = 0; i < 150; i++) {
            Scenario s = Scenario.random(1000 + i, rnd.nextInt(60), 1 + rnd.nextInt(80));
            assertParity(s, "case " + i);
        }
    }

    @Test
    void consecutiveBatchesMatchPerKeyLoop() {
        Scenario s = Scenario.random(5, 2000, 0);
        MemStore serialStore = s.base.copy();
        MemStore batchStore = s.base.copy();
        MpfTrie serial = new MpfTrie(serialStore, s.baseRoot);
        MpfTrie batch = new MpfTrie(batchStore, s.baseRoot);
        batch.setParallelBatch(true);
        Random rnd = new Random(6);
        List<byte[]> live = new ArrayList<>(s.baseKeys);
        for (int round = 0; round < 8; round++) {
            List<Mutation> mutations = randomMutations(rnd, live, 500 + rnd.nextInt(1500));
            applyPerKey(serial, mutations);
            batch.applyBatch(mutations, pool4);
            assertArrayEquals(serial.getRootHash(), batch.getRootHash(), "round " + round);
        }
        assertEquals(reachable(serialStore, serial.getRootHash()), reachable(batchStore, batch.getRootHash()));
    }

    // ------------------------------------------------------------------ root shapes and collapse

    @Test
    void deletingEverythingEmptiesTheTrie() {
        Scenario s = Scenario.random(11, 200, 0);
        s.batch = new ArrayList<>();
        for (byte[] k : s.baseKeys) s.batch.add(Mutation.delete(k));
        Outcome serial = assertParity(s, "delete all");
        assertNull(serial.root);
        assertFallback(s);
    }

    @Test
    void deletingAllButOneLeavesALeafRoot() {
        Scenario s = Scenario.random(12, 200, 0);
        s.batch = new ArrayList<>();
        for (byte[] k : s.baseKeys.subList(1, s.baseKeys.size())) s.batch.add(Mutation.delete(k));
        assertParity(s, "delete all but one");
        assertFallback(s);
    }

    @Test
    void collapsingToOneRootChildFallsBack() {
        Scenario s = Scenario.random(13, 400, 0);
        s.batch = new ArrayList<>();
        for (byte[] k : s.baseKeys) {
            if (firstNibble(k) != 7) s.batch.add(Mutation.delete(k));
        }
        Outcome serial = assertParity(s, "one child left");
        assertFalse(TrieEncoding.decode(serial.store.get(serial.root)) instanceof BranchNode);
        assertFallback(s);
    }

    @Test
    void untouchedChildCountsTowardsSurvivors() {
        // Child 4 has no mutations; every other child is emptied: one survivor, so the per-key loop runs.
        Scenario s = Scenario.random(14, 400, 0);
        s.batch = new ArrayList<>();
        for (byte[] k : s.baseKeys) {
            if (firstNibble(k) != 4) s.batch.add(Mutation.delete(k));
        }
        assertParity(s, "untouched survivor only");
        assertFallback(s);

        // Same, but keep one key under child 5: two survivors (one untouched), so the subtree update applies.
        Scenario t = Scenario.random(14, 400, 0);
        t.batch = new ArrayList<>();
        boolean keptOne = false;
        for (byte[] k : t.baseKeys) {
            int nibble = firstNibble(k);
            if (nibble == 4) continue;
            if (nibble == 5 && !keptOne) {
                keptOne = true;
                continue;
            }
            t.batch.add(Mutation.delete(k));
        }
        assertTrue(keptOne);
        assertParity(t, "untouched survivor plus one");
        assertSubtreeUpdate(t);
    }

    @Test
    void emptyLeafAndExtensionRootsUseThePerKeyLoop() {
        // Empty trie.
        Scenario empty = Scenario.random(21, 0, 300);
        assertParity(empty, "empty root");
        assertFallback(empty);

        // Single leaf at the root.
        Scenario leaf = Scenario.random(22, 1, 300);
        assertParity(leaf, "leaf root");
        assertFallback(leaf);

        // Two keys with the same first nibble: the root is an extension.
        Scenario ext = new Scenario();
        ext.base = new MemStore();
        MpfTrie trie = new MpfTrie(ext.base);
        List<byte[]> sameNibble = keysWithFirstNibble(new Random(23), 9, 2);
        for (byte[] k : sameNibble) trie.put(k, "v".getBytes());
        ext.baseRoot = trie.getRootHash();
        ext.baseKeys = sameNibble;
        assertTrue(TrieEncoding.decode(ext.base.get(ext.baseRoot)) instanceof ExtensionNode);
        ext.batch = randomMutations(new Random(24), sameNibble, 300);
        assertParity(ext, "extension root");
        assertFallback(ext);
    }

    @Test
    void replacingAllKeysKeepsABranchRoot() {
        Scenario s = Scenario.random(31, 500, 0);
        s.batch = new ArrayList<>();
        for (byte[] k : s.baseKeys) s.batch.add(Mutation.delete(k));
        Random rnd = new Random(32);
        for (int i = 0; i < 500; i++) s.batch.add(Mutation.put(randomKey(rnd), randomValue(rnd)));
        assertParity(s, "replace all");
        assertSubtreeUpdate(s);
    }

    @Test
    void noOpBatchKeepsRootAndStateParity() {
        Scenario s = Scenario.random(41, 300, 0);
        Random rnd = new Random(42);
        s.batch = new ArrayList<>();
        for (int i = 0; i < 100; i++) s.batch.add(Mutation.delete(randomKey(rnd)));
        Outcome serial = assertParity(s, "absent deletes");
        assertArrayEquals(s.baseRoot, serial.root);
    }

    @Test
    void lastMutationOfAKeyWins() {
        Scenario s = Scenario.random(51, 300, 0);
        byte[] key = "same-key".getBytes();
        s.batch = new ArrayList<>(List.of(
                Mutation.put(key, "a".getBytes()),
                Mutation.delete(key),
                Mutation.put(key, "b".getBytes()),
                Mutation.put(key, new byte[0]),
                Mutation.put(key, "c".getBytes())));
        for (byte[] k : s.baseKeys.subList(0, 50)) s.batch.add(Mutation.put(k, "u".getBytes()));
        Outcome batch = run(s, pool4);
        assertArrayEquals("c".getBytes(), batch.trie.get(key));
        assertParity(s, "duplicates");
    }

    @Test
    void emptyBatchKeepsTheRoot() {
        Scenario s = Scenario.random(55, 300, 0);
        s.batch = new ArrayList<>();
        Outcome batch = run(s, pool4);
        assertArrayEquals(s.baseRoot, batch.root);
        assertTrue(batch.store.writes.isEmpty());

        byte[] zeroRoot = new byte[32];
        MpfTrie empty = new MpfTrie(new MemStore(), zeroRoot);
        empty.setParallelBatch(true);
        empty.applyBatch(List.of(), pool4);
        assertArrayEquals(zeroRoot, empty.getRootHash(), "the all-zero root it was opened with");
    }

    @Test
    void batchUnderOneRootChildRunsOnTheCallingThread() {
        Scenario s = Scenario.random(56, 1000, 0);
        s.batch = new ArrayList<>();
        Random rnd = new Random(57);
        for (byte[] k : keysWithFirstNibble(rnd, 9, 60)) s.batch.add(Mutation.put(k, randomValue(rnd)));
        for (byte[] k : s.baseKeys) {
            if (firstNibble(k) == 9) s.batch.add(Mutation.delete(k));
        }
        assertParity(s, "one partition");
        assertSubtreeUpdate(s);

        MemStore store = s.base.copy();
        MpfTrie trie = new MpfTrie(store, s.baseRoot);
        trie.setParallelBatch(true);
        Executor failing = r -> {
            throw new AssertionError("one task needs no helper");
        };
        trie.applyBatch(s.batch, failing);
        assertArrayEquals(runPerKey(s).root, trie.getRootHash());
    }

    @Test
    void nullArgumentsAreRejected() {
        MpfTrie trie = new MpfTrie(new MemStore());
        trie.setParallelBatch(true);
        List<Mutation> withNull = new ArrayList<>();
        withNull.add(Mutation.put("k".getBytes(), "v".getBytes()));
        withNull.add(null);
        assertThrows(NullPointerException.class, () -> trie.applyBatch(null, pool4));
        assertThrows(NullPointerException.class, () -> trie.applyBatch(List.of(), null));
        assertThrows(NullPointerException.class, () -> trie.applyBatch(withNull, pool4));
        assertNull(trie.getRootHash(), "nothing applied");
        assertThrows(NullPointerException.class, () -> Mutation.put(null, "v".getBytes()));
        assertThrows(IllegalArgumentException.class, () -> Mutation.put("k".getBytes(), null));
        assertThrows(NullPointerException.class, () -> Mutation.delete(null));
    }

    // ------------------------------------------------------------------ determinism

    @Test
    void writtenNodesDoNotDependOnPoolSize() {
        Scenario s = Scenario.random(61, 3000, 4000);
        Outcome reference = run(s, SAME_THREAD);
        for (int threads : new int[]{1, 2, 3, 4, 8, 16}) {
            ExecutorService pool = Executors.newFixedThreadPool(threads);
            try {
                for (int repeat = 0; repeat < 3; repeat++) {
                    Outcome pooled = run(s, pool);
                    assertArrayEquals(reference.root, pooled.root, threads + " threads");
                    assertWritesEqual(reference.store.writes, pooled.store.writes, threads + " threads");
                }
            } finally {
                pool.shutdownNow();
            }
        }
        Outcome common = run(s, ForkJoinPool.commonPool());
        assertWritesEqual(reference.store.writes, common.store.writes, "common pool");
    }

    // ------------------------------------------------------------------ flag

    @Test
    void flagIsOffByDefault() {
        assertFalse(new MpfTrie(new MemStore()).isParallelBatch());
        String previous = System.getProperty(MpfTrie.PARALLEL_BATCH_PROPERTY);
        try {
            System.setProperty(MpfTrie.PARALLEL_BATCH_PROPERTY, "true");
            assertTrue(new MpfTrie(new MemStore()).isParallelBatch());
        } finally {
            if (previous == null) System.clearProperty(MpfTrie.PARALLEL_BATCH_PROPERTY);
            else System.setProperty(MpfTrie.PARALLEL_BATCH_PROPERTY, previous);
        }
    }

    @Test
    void flagOffRunsThePerKeyLoopAndIgnoresTheExecutor() {
        Scenario s = Scenario.random(71, 2000, 3000);
        Outcome serial = runPerKey(s);

        MemStore store = s.base.copy();
        MpfTrie trie = new MpfTrie(store, s.baseRoot);
        Executor failing = r -> {
            throw new AssertionError("executor must not be used with the flag off");
        };
        trie.applyBatch(s.batch, failing);
        assertArrayEquals(serial.root, trie.getRootHash());
        assertWritesEqual(serial.store.writes, store.writes, "flag off");

        MemStore store2 = s.base.copy();
        MpfTrie trie2 = new MpfTrie(store2, s.baseRoot);
        trie2.applyBatch(s.batch);
        assertWritesEqual(serial.store.writes, store2.writes, "flag off, no executor");
    }

    // ------------------------------------------------------------------ failures

    @Test
    void failingSubtreeWritesNothingAndCanBeRetried() {
        for (Executor executor : List.of(SAME_THREAD, (Executor) pool4)) {
            Scenario s = Scenario.random(81, 1000, 1500);
            MemStore inner = s.base.copy();
            BranchNode rootBranch = (BranchNode) TrieEncoding.decode(inner.get(s.baseRoot));
            byte[] poisoned = rootBranch.getChild(6);
            assertNotNull(poisoned);
            FaultyStore store = new FaultyStore(inner, h -> Arrays.equals(h, poisoned));
            MpfTrie trie = new MpfTrie(store, s.baseRoot);
            trie.setParallelBatch(true);

            RuntimeException e = assertThrows(RuntimeException.class, () -> trie.applyBatch(s.batch, executor));
            assertTrue(hasCause(e, "injected read failure"), "cause surfaces: " + e);
            assertTrue(inner.writes.isEmpty(), "nothing persisted");
            assertArrayEquals(s.baseRoot, trie.getRootHash(), "root unchanged");

            store.armed = false;
            trie.applyBatch(s.batch, executor);
            assertArrayEquals(runPerKey(s).root, trie.getRootHash(), "retry succeeds");
        }
    }

    @Test
    void failingStoreWriteKeepsTheRootAndCanBeRetried() {
        Scenario s = Scenario.random(82, 1000, 1500);
        Outcome reference = run(s, SAME_THREAD);
        MemStore inner = s.base.copy();
        AtomicInteger puts = new AtomicInteger();
        NodeStore store = new NodeStore() {
            volatile boolean armed = true;

            @Override
            public byte[] get(byte[] hash) {
                return inner.get(hash);
            }

            @Override
            public void put(byte[] hash, byte[] nodeBytes) {
                if (puts.incrementAndGet() == 10 && armed) {
                    armed = false;
                    throw new IllegalStateException("injected write failure");
                }
                inner.put(hash, nodeBytes);
            }

            @Override
            public void delete(byte[] hash) {
                inner.delete(hash);
            }

            @Override
            public boolean supportsConcurrentReads() {
                return true;
            }
        };
        MpfTrie trie = new MpfTrie(store, s.baseRoot);
        trie.setParallelBatch(true);

        RuntimeException e = assertThrows(RuntimeException.class, () -> trie.applyBatch(s.batch, pool4));
        assertTrue(hasCause(e, "injected write failure"), "cause surfaces: " + e);
        assertEquals(9, inner.writes.size(), "writes before the failure stay stored");
        assertArrayEquals(s.baseRoot, trie.getRootHash(), "root unchanged");

        trie.applyBatch(s.batch, pool4);
        assertArrayEquals(reference.root, trie.getRootHash(), "retry succeeds");
    }

    @Test
    void rejectedSubmissionsLeaveTheTasksToTheCallingThread() {
        Scenario s = Scenario.random(91, 1000, 1500);
        Outcome reference = run(s, SAME_THREAD);
        MemStore store = s.base.copy();
        MpfTrie trie = new MpfTrie(store, s.baseRoot);
        trie.setParallelBatch(true);
        AtomicInteger submitted = new AtomicInteger();
        Executor rejectsThird = r -> {
            if (submitted.incrementAndGet() >= 3) throw new RejectedExecutionException("full");
            pool4.execute(r);
        };
        trie.applyBatch(s.batch, rejectsThird);
        assertArrayEquals(reference.root, trie.getRootHash());
        assertWritesEqual(reference.store.writes, store.writes, "rejected helpers");
    }

    @Test
    void failingSubmissionDrainsAcceptedTasksBeforeRethrowing() throws Exception {
        Scenario s = Scenario.random(92, 2000, 3000);
        CountingStore store = new CountingStore(s.base.copy());
        MpfTrie trie = new MpfTrie(store, s.baseRoot);
        trie.setParallelBatch(true);
        AtomicInteger submitted = new AtomicInteger();
        Executor failsSecond = r -> {
            if (submitted.incrementAndGet() == 2) throw new AssertionError("submission failure");
            pool4.execute(r);
        };
        AssertionError e = assertThrows(AssertionError.class, () -> trie.applyBatch(s.batch, failsSecond));
        assertEquals("submission failure", e.getMessage());
        long reads = store.reads.get();
        Thread.sleep(200);
        assertEquals(reads, store.reads.get(), "no task reads the store after applyBatch throws");
        assertTrue(store.inner.writes.isEmpty());
        assertArrayEquals(s.baseRoot, trie.getRootHash());
    }

    @Test
    void callingFromTheExecutorsOnlyThreadCompletes() throws Exception {
        Scenario s = Scenario.random(93, 2000, 3000);
        Outcome reference = run(s, SAME_THREAD);
        ExecutorService single = Executors.newSingleThreadExecutor();
        try {
            MemStore store = s.base.copy();
            MpfTrie trie = new MpfTrie(store, s.baseRoot);
            trie.setParallelBatch(true);
            single.submit(() -> trie.applyBatch(s.batch, single)).get(60, TimeUnit.SECONDS);
            assertArrayEquals(reference.root, trie.getRootHash());
            assertWritesEqual(reference.store.writes, store.writes, "single-thread executor");
        } finally {
            single.shutdownNow();
        }
    }

    @Test
    void executorThatNeverRunsCompletesOnTheCallingThread() {
        Scenario s = Scenario.random(94, 2000, 3000);
        Outcome reference = run(s, SAME_THREAD);
        CountingStore store = new CountingStore(s.base.copy());
        MpfTrie trie = new MpfTrie(store, s.baseRoot);
        trie.setParallelBatch(true);
        List<Runnable> queued = new ArrayList<>();
        trie.applyBatch(s.batch, queued::add);
        assertFalse(queued.isEmpty());
        assertArrayEquals(reference.root, trie.getRootHash());
        assertWritesEqual(reference.store.writes, store.inner.writes, "never-running executor");

        long reads = store.reads.get();
        queued.forEach(Runnable::run);
        assertEquals(reads, store.reads.get(), "late helpers find no task");
    }

    @Test
    void queuedHelpersDoNotKeepAFinishedBatchAlive() throws Exception {
        List<Runnable> queued = new ArrayList<>();
        WeakReference<NodeStore> storeRef = applyWithQueuedHelpers(queued);
        assertFalse(queued.isEmpty());
        for (int i = 0; i < 100 && storeRef.get() != null; i++) {
            System.gc();
            Thread.sleep(10);
        }
        Assumptions.assumeFalse(storeRef.get() != null && ManagementFactory.getRuntimeMXBean()
                .getInputArguments().contains("-XX:+DisableExplicitGC"), "explicit GC is disabled");
        assertNull(storeRef.get(), "the batch's store is collectable while helpers are still queued");
        queued.forEach(Runnable::run);
    }

    private static WeakReference<NodeStore> applyWithQueuedHelpers(List<Runnable> queued) {
        Scenario s = Scenario.random(96, 500, 800);
        CountingStore store = new CountingStore(s.base.copy());
        MpfTrie trie = new MpfTrie(store, s.baseRoot);
        trie.setParallelBatch(true);
        trie.applyBatch(s.batch, queued::add);
        return new WeakReference<>(store);
    }

    @Test
    void storesWithoutConcurrentReadsRunOnTheCallingThread() {
        Scenario s = Scenario.random(95, 2000, 3000);
        Outcome reference = run(s, SAME_THREAD);
        CountingStore store = new CountingStore(s.base.copy());
        store.concurrentReads = false;
        MpfTrie trie = new MpfTrie(store, s.baseRoot);
        trie.setParallelBatch(true);
        Executor failing = r -> {
            throw new AssertionError("executor must not be used");
        };
        trie.applyBatch(s.batch, failing);
        assertArrayEquals(reference.root, trie.getRootHash());
        assertWritesEqual(reference.store.writes, store.inner.writes, "caller-only");
    }

    @Test
    void helperStillCheckingTheStoreIsAwaited() throws Exception {
        Scenario s = Scenario.random(97, 2000, 3000);
        Outcome reference = run(s, SAME_THREAD);
        CountDownLatch helperChecking = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            GatedCheckStore store = new GatedCheckStore(s.base.copy(), helperChecking, release);
            MpfTrie trie = new MpfTrie(store, s.baseRoot);
            trie.setParallelBatch(true);
            Future<?> done = caller.submit(() -> {
                store.caller = Thread.currentThread();
                trie.applyBatch(s.batch, pool4);
            });
            assertTrue(helperChecking.await(30, TimeUnit.SECONDS), "a helper is asking the store");
            Thread.sleep(300);
            assertFalse(done.isDone(), "applyBatch waits for the helper's check");
            release.countDown();
            done.get(60, TimeUnit.SECONDS);
            assertEquals(0, store.checking.get(), "no helper is inside the check after applyBatch returned");
            assertArrayEquals(reference.root, trie.getRootHash());
            assertWritesEqual(reference.store.writes, store.inner.writes, "awaited helper");
        } finally {
            release.countDown();
            caller.shutdownNow();
        }
    }

    @Test
    void helperCheckThatThrowsLeavesTheTasksToTheCallingThread() {
        Scenario s = Scenario.random(98, 2000, 3000);
        Outcome reference = run(s, SAME_THREAD);
        MemStore inner = s.base.copy();
        Thread callerThread = Thread.currentThread();
        NodeStore store = new NodeStore() {
            @Override
            public byte[] get(byte[] hash) {
                return inner.get(hash);
            }

            @Override
            public void put(byte[] hash, byte[] nodeBytes) {
                inner.put(hash, nodeBytes);
            }

            @Override
            public void delete(byte[] hash) {
                inner.delete(hash);
            }

            @Override
            public boolean supportsConcurrentReads() {
                if (Thread.currentThread() != callerThread) throw new IllegalStateException("check failed");
                return true;
            }
        };
        MpfTrie trie = new MpfTrie(store, s.baseRoot);
        trie.setParallelBatch(true);
        trie.applyBatch(s.batch, pool4);
        assertArrayEquals(reference.root, trie.getRootHash());
        assertWritesEqual(reference.store.writes, inner.writes, "failed helper check");
    }

    @Test
    void helperCheckErrorIsThrownToTheCallerBeforeAnythingIsWritten() {
        Scenario s = Scenario.random(99, 2000, 3000);
        CountDownLatch helperAsked = new CountDownLatch(1);
        FailingCheckStore store = new FailingCheckStore(s.base.copy(), Thread.currentThread(), helperAsked);
        MpfTrie trie = new MpfTrie(store, s.baseRoot);
        trie.setParallelBatch(true);

        AssertionError e = assertThrows(AssertionError.class, () -> trie.applyBatch(s.batch, pool4));
        assertEquals("helper check failed", e.getMessage());
        assertEquals(0, helperAsked.getCount(), "a helper asked the store");
        assertArrayEquals(s.baseRoot, trie.getRootHash(), "root unchanged");
        assertTrue(store.inner.writes.isEmpty(), "nothing written");

        store.failHelpers = false;
        trie.applyBatch(s.batch, pool4);
        assertArrayEquals(runPerKey(s).root, trie.getRootHash(), "retry succeeds");
    }

    @Test
    void bufferedWritesKeepTheirOwnKeyCopy() {
        BufferedNodeStore buffer = new BufferedNodeStore(new MemStore());
        byte[] hash = new byte[32];
        Arrays.fill(hash, (byte) 1);
        byte[] original = hash.clone();
        buffer.put(hash, new byte[]{9});
        Arrays.fill(hash, (byte) 2);
        assertArrayEquals(new byte[]{9}, buffer.get(original));
    }

    @Test
    void nodesVisibleOnlyToTheCallingThreadFallBackToThePerKeyLoop() {
        Scenario s = Scenario.random(101, 1000, 2000);

        // Base trie committed; a further update staged in nodes only the calling thread can read.
        ThreadBoundStore store = new ThreadBoundStore(s.base.copy(), Thread.currentThread());
        MpfTrie trie = new MpfTrie(store, s.baseRoot);
        store.staging = true;
        List<Mutation> staged = randomMutations(new Random(102), s.baseKeys, 300);
        applyPerKey(trie, staged);
        MpfTrie reference = new MpfTrie(s.base.copy(), s.baseRoot);
        applyPerKey(reference, staged);

        trie.setParallelBatch(true);
        trie.applyBatch(s.batch, pool4);
        applyPerKey(reference, s.batch);
        assertArrayEquals(reference.getRootHash(), trie.getRootHash());
    }

    // ------------------------------------------------------------------ assertions

    /** Serial loop, same-thread batch and pooled batch agree on root, reachable nodes, proofs and entries. */
    private static Outcome assertParity(Scenario s, String label) {
        Outcome serial = runPerKey(s);
        Outcome same = run(s, SAME_THREAD);
        Outcome pooled = run(s, pool4);

        assertArrayEquals(serial.root, same.root, label + ": same-thread root");
        assertArrayEquals(serial.root, pooled.root, label + ": pooled root");

        Map<String, String> serialNodes = reachable(serial.store, serial.root);
        assertEquals(serialNodes, reachable(same.store, same.root), label + ": same-thread reachable nodes");
        assertEquals(serialNodes, reachable(pooled.store, pooled.root), label + ": pooled reachable nodes");

        assertWritesEqual(same.store.writes, pooled.store.writes, label + ": written nodes");
        assertWritesComplete(s, same, serialNodes, label);

        Random rnd = new Random(label.hashCode());
        List<byte[]> probes = new ArrayList<>();
        for (int i = 0; i < 20 && !s.batch.isEmpty(); i++) probes.add(s.batch.get(rnd.nextInt(s.batch.size())).getKey());
        for (int i = 0; i < 10 && !s.baseKeys.isEmpty(); i++) probes.add(s.baseKeys.get(rnd.nextInt(s.baseKeys.size())));
        for (int i = 0; i < 5; i++) probes.add(randomKey(rnd));
        for (byte[] key : probes) {
            byte[] value = serial.trie.get(key);
            assertArrayEquals(value, pooled.trie.get(key), label + ": value");
            byte[] wire = serial.trie.getProofWire(key).orElseThrow();
            assertArrayEquals(wire, same.trie.getProofWire(key).orElseThrow(), label + ": same-thread proof");
            assertArrayEquals(wire, pooled.trie.getProofWire(key).orElseThrow(), label + ": pooled proof");
            assertTrue(pooled.trie.verifyProofWire(pooled.trie.getRootHashOrEmpty(), key, value, value != null, wire),
                    label + ": proof verifies");
        }

        assertEntriesEqual(serial.trie.getAllEntries(), same.trie.getAllEntries(), label + ": same-thread entries");
        assertEntriesEqual(serial.trie.getAllEntries(), pooled.trie.getAllEntries(), label + ": pooled entries");
        return serial;
    }

    /** Batch writes are exactly the reachable nodes the base did not hold (plus rewrites of reachable ones). */
    private static void assertWritesComplete(Scenario s, Outcome batch, Map<String, String> reachableNodes,
                                             String label) {
        if (!isSubtreeUpdate(s, batch)) return;
        Set<String> written = new HashSet<>();
        for (String[] w : batch.store.writes) {
            written.add(w[0]);
            assertTrue(reachableNodes.containsKey(w[0]), label + ": written node is reachable");
        }
        for (String hash : reachableNodes.keySet()) {
            if (s.base.get(HexUtil.decodeHexString(hash)) == null) {
                assertTrue(written.contains(hash), label + ": new reachable node is written");
            }
        }
    }

    private static void assertFallback(Scenario s) {
        assertFalse(isSubtreeUpdate(s, run(s, pool4)), "per-key loop expected");
    }

    private static void assertSubtreeUpdate(Scenario s) {
        assertTrue(isSubtreeUpdate(s, run(s, pool4)), "subtree update expected");
    }

    /** The per-key loop writes the exact sequence the serial run writes; the subtree update does not. */
    private static boolean isSubtreeUpdate(Scenario s, Outcome batch) {
        List<String[]> serialWrites = runPerKey(s).store.writes;
        if (serialWrites.size() != batch.store.writes.size()) return true;
        for (int i = 0; i < serialWrites.size(); i++) {
            if (!Arrays.equals(serialWrites.get(i), batch.store.writes.get(i))) return true;
        }
        return false;
    }

    private static void assertWritesEqual(List<String[]> expected, List<String[]> actual, String label) {
        assertEquals(expected.size(), actual.size(), label + ": write count");
        for (int i = 0; i < expected.size(); i++) {
            assertArrayEquals(expected.get(i), actual.get(i), label + ": write " + i);
        }
    }

    private static void assertEntriesEqual(List<MpfTrie.Entry> expected, List<MpfTrie.Entry> actual, String label) {
        assertEquals(expected.size(), actual.size(), label);
        for (int i = 0; i < expected.size(); i++) {
            assertArrayEquals(expected.get(i).getPath(), actual.get(i).getPath(), label);
            assertArrayEquals(expected.get(i).getValue(), actual.get(i).getValue(), label);
            assertArrayEquals(expected.get(i).getKey(), actual.get(i).getKey(), label);
        }
    }

    private static boolean hasCause(Throwable t, String message) {
        for (Throwable c = t; c != null; c = c.getCause()) {
            if (message.equals(c.getMessage())) return true;
        }
        return false;
    }

    // ------------------------------------------------------------------ runs

    private static Outcome runPerKey(Scenario s) {
        MemStore store = s.base.copy();
        MpfTrie trie = new MpfTrie(store, s.baseRoot);
        applyPerKey(trie, s.batch);
        return new Outcome(store, trie);
    }

    private static Outcome run(Scenario s, Executor executor) {
        MemStore store = s.base.copy();
        MpfTrie trie = new MpfTrie(store, s.baseRoot);
        trie.setParallelBatch(true);
        trie.applyBatch(s.batch, executor);
        return new Outcome(store, trie);
    }

    private static void applyPerKey(MpfTrie trie, List<Mutation> mutations) {
        for (Mutation m : mutations) {
            if (m.isDelete()) trie.delete(m.getKey());
            else trie.put(m.getKey(), m.getValue());
        }
    }

    /** hash -> encoded node, for every node reachable from {@code root}. */
    static Map<String, String> reachable(NodeStore store, byte[] root) {
        Map<String, String> out = new HashMap<>();
        if (root == null) return out;
        Deque<byte[]> pending = new ArrayDeque<>();
        pending.push(root);
        while (!pending.isEmpty()) {
            byte[] hash = pending.pop();
            String hex = HexUtil.encodeHexString(hash);
            if (out.containsKey(hex)) continue;
            byte[] encoded = store.get(hash);
            assertNotNull(encoded, "reachable node " + hex + " present");
            out.put(hex, HexUtil.encodeHexString(encoded));
            Node node = TrieEncoding.decode(encoded);
            if (node instanceof BranchNode) {
                for (int i = 0; i < 16; i++) {
                    byte[] child = ((BranchNode) node).getChild(i);
                    if (child != null) pending.push(child);
                }
            } else if (node instanceof ExtensionNode) {
                pending.push(((ExtensionNode) node).getChild());
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ data

    private static final class Outcome {
        final MemStore store;
        final MpfTrie trie;
        final byte[] root;

        Outcome(MemStore store, MpfTrie trie) {
            this.store = store;
            this.trie = trie;
            this.root = trie.getRootHash();
        }
    }

    private static final class Scenario {
        MemStore base;
        byte[] baseRoot;
        List<byte[]> baseKeys;
        List<Mutation> batch;

        static Scenario random(long seed, int baseSize, int batchSize) {
            Random rnd = new Random(seed);
            Scenario s = new Scenario();
            s.base = new MemStore();
            MpfTrie trie = new MpfTrie(s.base);
            s.baseKeys = new ArrayList<>();
            for (int i = 0; i < baseSize; i++) {
                byte[] k = randomKey(rnd);
                s.baseKeys.add(k);
                trie.put(k, randomValue(rnd));
            }
            s.baseRoot = trie.getRootHash();
            s.base.writes.clear();
            s.batch = randomMutations(rnd, s.baseKeys, batchSize);
            return s;
        }
    }

    /** Puts, updates, deletes (present and absent), re-puts, empty values and repeated keys. */
    static List<Mutation> randomMutations(Random rnd, List<byte[]> existing, int size) {
        List<Mutation> out = new ArrayList<>(size);
        List<byte[]> touched = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            int op = rnd.nextInt(100);
            byte[] key;
            if (op < 35 || (existing.isEmpty() && touched.isEmpty())) {
                key = randomKey(rnd);
                out.add(Mutation.put(key, randomValue(rnd)));
            } else if (op < 55 && !existing.isEmpty()) {
                key = existing.get(rnd.nextInt(existing.size()));
                out.add(Mutation.put(key, randomValue(rnd)));
            } else if (op < 70 && !existing.isEmpty()) {
                key = existing.get(rnd.nextInt(existing.size()));
                out.add(Mutation.delete(key));
            } else if (op < 80) {
                key = randomKey(rnd);
                out.add(Mutation.delete(key));
            } else if (op < 90 && !touched.isEmpty()) {
                key = touched.get(rnd.nextInt(touched.size()));
                out.add(Mutation.put(key, randomValue(rnd)));
            } else if (op < 95) {
                key = randomKey(rnd);
                out.add(Mutation.put(key, new byte[0]));
            } else if (!touched.isEmpty()) {
                key = touched.get(rnd.nextInt(touched.size()));
                out.add(Mutation.delete(key));
            } else {
                key = randomKey(rnd);
                out.add(Mutation.put(key, randomValue(rnd)));
            }
            touched.add(key);
        }
        return out;
    }

    static byte[] randomKey(Random rnd) {
        byte[] k = new byte[4 + rnd.nextInt(13)];
        rnd.nextBytes(k);
        return k;
    }

    static byte[] randomValue(Random rnd) {
        byte[] v = new byte[1 + rnd.nextInt(40)];
        rnd.nextBytes(v);
        return v;
    }

    static int firstNibble(byte[] key) {
        return (Blake2b256.digest(key)[0] >>> 4) & 0x0F;
    }

    private static List<byte[]> keysWithFirstNibble(Random rnd, int nibble, int count) {
        List<byte[]> out = new ArrayList<>();
        while (out.size() < count) {
            byte[] k = randomKey(rnd);
            if (firstNibble(k) == nibble) out.add(k);
        }
        return out;
    }

    // ------------------------------------------------------------------ stores

    /** In-memory store that records every write in order. */
    static final class MemStore implements NodeStore {
        final Map<String, byte[]> nodes = new ConcurrentHashMap<>();
        final List<String[]> writes = Collections.synchronizedList(new ArrayList<>());

        @Override
        public byte[] get(byte[] hash) {
            return nodes.get(HexUtil.encodeHexString(hash));
        }

        @Override
        public void put(byte[] hash, byte[] nodeBytes) {
            String hex = HexUtil.encodeHexString(hash);
            nodes.put(hex, nodeBytes);
            writes.add(new String[]{hex, HexUtil.encodeHexString(nodeBytes)});
        }

        @Override
        public void delete(byte[] hash) {
            nodes.remove(HexUtil.encodeHexString(hash));
        }

        @Override
        public boolean supportsConcurrentReads() {
            return true;
        }

        MemStore copy() {
            MemStore copy = new MemStore();
            copy.nodes.putAll(nodes);
            return copy;
        }
    }

    /** Counts reads; concurrent reads can be switched off. */
    private static final class CountingStore implements NodeStore {
        final MemStore inner;
        final AtomicLong reads = new AtomicLong();
        volatile boolean concurrentReads = true;

        CountingStore(MemStore inner) {
            this.inner = inner;
        }

        @Override
        public byte[] get(byte[] hash) {
            reads.incrementAndGet();
            return inner.get(hash);
        }

        @Override
        public void put(byte[] hash, byte[] nodeBytes) {
            inner.put(hash, nodeBytes);
        }

        @Override
        public void delete(byte[] hash) {
            inner.delete(hash);
        }

        @Override
        public boolean supportsConcurrentReads() {
            return concurrentReads;
        }
    }

    /**
     * Allows concurrent reads. Once the calling thread has asked, its reads wait until a helper is inside the check,
     * and helpers stay inside the check until released.
     */
    private static final class GatedCheckStore implements NodeStore {
        final MemStore inner;
        final AtomicInteger checking = new AtomicInteger();
        private final CountDownLatch helperChecking;
        private final CountDownLatch release;
        volatile Thread caller;
        private volatile boolean callerAsked;

        GatedCheckStore(MemStore inner, CountDownLatch helperChecking, CountDownLatch release) {
            this.inner = inner;
            this.helperChecking = helperChecking;
            this.release = release;
        }

        @Override
        public byte[] get(byte[] hash) {
            if (callerAsked && Thread.currentThread() == caller) await(helperChecking);
            return inner.get(hash);
        }

        @Override
        public void put(byte[] hash, byte[] nodeBytes) {
            inner.put(hash, nodeBytes);
        }

        @Override
        public void delete(byte[] hash) {
            inner.delete(hash);
        }

        @Override
        public boolean supportsConcurrentReads() {
            if (Thread.currentThread() == caller) {
                callerAsked = true;
                return true;
            }
            checking.incrementAndGet();
            try {
                helperChecking.countDown();
                await(release);
                return true;
            } finally {
                checking.decrementAndGet();
            }
        }

        private static void await(CountDownLatch latch) {
            try {
                if (!latch.await(30, TimeUnit.SECONDS)) throw new AssertionError("latch timed out");
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        }
    }

    /**
     * Allows concurrent reads on the calling thread; a helper's check throws {@link AssertionError} while
     * {@code failHelpers} is set. Once the calling thread has asked, its reads wait until a helper has asked.
     */
    private static final class FailingCheckStore implements NodeStore {
        final MemStore inner;
        private final Thread caller;
        private final CountDownLatch helperAsked;
        private volatile boolean callerAsked;
        volatile boolean failHelpers = true;

        FailingCheckStore(MemStore inner, Thread caller, CountDownLatch helperAsked) {
            this.inner = inner;
            this.caller = caller;
            this.helperAsked = helperAsked;
        }

        @Override
        public byte[] get(byte[] hash) {
            if (failHelpers && callerAsked && Thread.currentThread() == caller) {
                GatedCheckStore.await(helperAsked);
            }
            return inner.get(hash);
        }

        @Override
        public void put(byte[] hash, byte[] nodeBytes) {
            inner.put(hash, nodeBytes);
        }

        @Override
        public void delete(byte[] hash) {
            inner.delete(hash);
        }

        @Override
        public boolean supportsConcurrentReads() {
            if (Thread.currentThread() == caller) {
                callerAsked = true;
                return true;
            }
            if (!failHelpers) return true;
            helperAsked.countDown();
            throw new AssertionError("helper check failed");
        }
    }

    /** Throws on reads of selected nodes while armed. */
    private static final class FaultyStore implements NodeStore {
        private final MemStore inner;
        private final Predicate<byte[]> poisoned;
        volatile boolean armed = true;

        FaultyStore(MemStore inner, Predicate<byte[]> poisoned) {
            this.inner = inner;
            this.poisoned = poisoned;
        }

        @Override
        public byte[] get(byte[] hash) {
            if (armed && poisoned.test(hash)) throw new IllegalStateException("injected read failure");
            return inner.get(hash);
        }

        @Override
        public boolean supportsConcurrentReads() {
            return true;
        }

        @Override
        public void put(byte[] hash, byte[] nodeBytes) {
            inner.put(hash, nodeBytes);
        }

        @Override
        public void delete(byte[] hash) {
            inner.delete(hash);
        }
    }

    /** While staging, writes are visible only to the owner thread (like a thread-bound write batch). */
    private static final class ThreadBoundStore implements NodeStore {
        private final MemStore committed;
        private final Thread owner;
        private final Map<String, byte[]> staged = new LinkedHashMap<>();
        boolean staging;

        ThreadBoundStore(MemStore committed, Thread owner) {
            this.committed = committed;
            this.owner = owner;
        }

        @Override
        public byte[] get(byte[] hash) {
            if (Thread.currentThread() == owner) {
                byte[] v = staged.get(HexUtil.encodeHexString(hash));
                if (v != null) return v;
            }
            return committed.get(hash);
        }

        @Override
        public boolean supportsConcurrentReads() {
            return true; // claims it, although staged nodes are visible to the owner thread only
        }

        @Override
        public void put(byte[] hash, byte[] nodeBytes) {
            if (Thread.currentThread() != owner) throw new AssertionError("writes only on the calling thread");
            if (staging) staged.put(HexUtil.encodeHexString(hash), nodeBytes);
            else committed.put(hash, nodeBytes);
        }

        @Override
        public void delete(byte[] hash) {
            throw new UnsupportedOperationException();
        }
    }
}
