package com.bloxbean.cardano.vds.mpf.rocksdb;

import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.vds.core.hash.Blake2b256;
import com.bloxbean.cardano.vds.mpf.MpfTrie;
import com.bloxbean.cardano.vds.mpf.MpfTrie.Mutation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.rocksdb.RocksIterator;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteOptions;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * {@link MpfTrie#applyBatch(List, Executor)} with parallel batch on, over {@link RocksDbNodeStore} inside
 * {@code withBatch} sessions.
 */
class MpfApplyBatchRocksDbTest {

    private Path dir;
    private RocksDbNodeStore store;
    private ExecutorService pool;

    @BeforeEach
    void setUp() throws Exception {
        dir = Files.createTempDirectory("mpf-apply-batch-");
        store = new RocksDbNodeStore(dir.toString());
        pool = Executors.newFixedThreadPool(4);
    }

    @AfterEach
    void tearDown() throws Exception {
        pool.shutdownNow();
        store.close();
        try (Stream<Path> files = Files.walk(dir)) {
            files.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        }
    }

    @Test
    void committedBaseInsideASessionMatchesPerKeyLoop() throws Exception {
        Random rnd = new Random(1);
        List<byte[]> baseKeys = new ArrayList<>();
        List<Mutation> base = puts(rnd, 3000, baseKeys);
        List<Mutation> batch = mixed(rnd, baseKeys, 4000);

        MpfTrie reference = new MpfTrie(new TestNodeStore());
        apply(reference, base);
        apply(reference, batch);

        MpfTrie trie = new MpfTrie(store);
        session(() -> apply(trie, base));
        trie.setParallelBatch(true);
        assertTrue(store.supportsConcurrentReads());
        session(() -> {
            assertFalse(store.supportsConcurrentReads(), "thread-bound session open");
            trie.applyBatch(batch, pool);
        });
        assertTrue(store.supportsConcurrentReads());
        assertArrayEquals(reference.getRootHash(), trie.getRootHash());

        // Everything the new root needs is committed.
        MpfTrie reopened = MpfTrie.open(store, trie.getRootHash());
        for (Mutation m : batch) assertArrayEquals(reference.get(m.getKey()), reopened.get(m.getKey()));
        assertEquals(reference.getAllEntries().size(), reopened.getAllEntries().size());
    }

    @Test
    void subclassesReadFromTheCallingThreadUntilTheyOptIn() throws Exception {
        RocksDbNodeStore inherited = new RocksDbNodeStore(store.db(), store.nodesHandle()) {
        };
        assertFalse(inherited.supportsConcurrentReads());

        RocksDbNodeStore optedIn = new RocksDbNodeStore(store.db(), store.nodesHandle()) {
            @Override
            public boolean supportsConcurrentReads() {
                return !isBatchSessionOpen();
            }
        };
        assertTrue(optedIn.supportsConcurrentReads());
        session(optedIn, () -> assertFalse(optedIn.supportsConcurrentReads(), "thread-bound session open"));
        assertTrue(optedIn.supportsConcurrentReads());
    }

    @Test
    void baseStagedInTheSameSessionMatchesPerKeyLoop() throws Exception {
        Random rnd = new Random(2);
        List<byte[]> baseKeys = new ArrayList<>();
        List<Mutation> base = puts(rnd, 2000, baseKeys);
        List<Mutation> batch = mixed(rnd, baseKeys, 3000);

        MpfTrie reference = new MpfTrie(new TestNodeStore());
        apply(reference, base);
        apply(reference, batch);

        // Base nodes are only staged (not yet written) when the batch runs: the executor threads cannot read them.
        MpfTrie trie = new MpfTrie(store);
        trie.setParallelBatch(true);
        session(() -> {
            apply(trie, base);
            trie.applyBatch(batch, pool);
        });
        assertArrayEquals(reference.getRootHash(), trie.getRootHash());
        MpfTrie reopened = MpfTrie.open(store, trie.getRootHash());
        for (Mutation m : batch) assertArrayEquals(reference.get(m.getKey()), reopened.get(m.getKey()));
    }

    @Test
    void outsideASessionTasksReadFromExecutorThreads() {
        Random rnd = new Random(3);
        List<byte[]> baseKeys = new ArrayList<>();
        List<Mutation> base = puts(rnd, 3000, baseKeys);
        List<Mutation> batch = mixed(rnd, baseKeys, 4000);

        MpfTrie reference = new MpfTrie(new TestNodeStore());
        apply(reference, base);
        apply(reference, batch);

        MpfTrie trie = new MpfTrie(store);
        apply(trie, base);
        trie.setParallelBatch(true);
        trie.applyBatch(batch, pool);
        assertArrayEquals(reference.getRootHash(), trie.getRootHash());
        MpfTrie reopened = MpfTrie.open(store, trie.getRootHash());
        for (Mutation m : batch) assertArrayEquals(reference.get(m.getKey()), reopened.get(m.getKey()));
    }

    /**
     * A committed leaf stored without its original key, whose keyed form is staged in the open session: the
     * pooled and calling-thread runs stage the same writes and enumerate the same keys.
     */
    @Test
    void sessionWithStagedLeafGivesTheSameWritesPooledAndCallerOnly() throws Exception {
        LegacyLeafRun pooled = legacyLeafRun(pool);
        LegacyLeafRun callerOnly = legacyLeafRun(Runnable::run);
        assertArrayEquals(callerOnly.root, pooled.root);
        assertArrayEquals(callerOnly.batchData, pooled.batchData, "staged writes");
        assertEquals(callerOnly.entries, pooled.entries, "entries");
        assertTrue(pooled.entries.contains(HexUtil.encodeHexString(pooled.keyA) + "="
                + HexUtil.encodeHexString(pooled.valueA)), "merged leaf keeps the staged key");
    }

    private static final class LegacyLeafRun {
        byte[] root;
        byte[] batchData;
        List<String> entries;
        byte[] keyA;
        byte[] valueA;
    }

    private LegacyLeafRun legacyLeafRun(Executor executor) throws Exception {
        Path runDir = Files.createTempDirectory("mpf-apply-batch-legacy-");
        try (RocksDbNodeStore runStore = new RocksDbNodeStore(runDir.toString())) {
            Random rnd = new Random(4);
            // Root child 5 holds exactly two keys, A and B, which differ in the second nibble.
            List<Mutation> base = new ArrayList<>();
            for (int nibble = 0; nibble < 16; nibble++) {
                if (nibble == 5) continue;
                for (byte[] k : keysWithPrefix(rnd, nibble, -1, 3)) base.add(Mutation.put(k, bytes(rnd, 24)));
            }
            byte[] keyA = keysWithPrefix(rnd, 5, 1, 1).get(0);
            byte[] keyB = keysWithPrefix(rnd, 5, 2, 1).get(0);
            byte[] valueA = bytes(rnd, 24);
            base.add(Mutation.put(keyA, valueA));
            base.add(Mutation.put(keyB, bytes(rnd, 24)));

            MpfTrie trie = new MpfTrie(runStore);
            session(runStore, () -> apply(trie, base));

            // Rewrite A's committed leaf without its key: [hp, value, key] -> [hp, value].
            byte[] keySuffix = new byte[keyA.length + 1];
            keySuffix[0] = (byte) (0x40 + keyA.length);
            System.arraycopy(keyA, 0, keySuffix, 1, keyA.length);
            boolean rewritten = false;
            try (RocksIterator it = runStore.db().newIterator(runStore.nodesHandle())) {
                for (it.seekToFirst(); it.isValid(); it.next()) {
                    byte[] v = it.value();
                    if (v[0] == (byte) 0x83 && endsWith(v, keySuffix)) {
                        byte[] keyless = new byte[v.length - keySuffix.length];
                        keyless[0] = (byte) 0x82;
                        System.arraycopy(v, 1, keyless, 1, keyless.length - 1);
                        runStore.db().put(runStore.nodesHandle(), it.key(), keyless);
                        rewritten = true;
                    }
                }
            }
            assertTrue(rewritten);
            assertTrue(new MpfTrie(runStore, trie.getRootHash()).getAllEntries().stream()
                    .anyMatch(e -> e.getKey() == null), "committed leaf is keyless");

            List<Mutation> batch = new ArrayList<>();
            batch.add(Mutation.delete(keyB));
            for (int nibble = 0; nibble < 16; nibble++) {
                if (nibble == 5) continue;
                for (byte[] k : keysWithPrefix(rnd, nibble, -1, 2)) batch.add(Mutation.put(k, bytes(rnd, 24)));
            }

            LegacyLeafRun out = new LegacyLeafRun();
            trie.setParallelBatch(true);
            try (WriteBatch wb = new WriteBatch(); WriteOptions wo = new WriteOptions()) {
                runStore.withBatch(wb, () -> {
                    trie.put(keyA, valueA); // stages the keyed leaf under the same hash
                    trie.applyBatch(batch, executor);
                    return null;
                });
                out.batchData = wb.data();
                runStore.db().write(wo, wb);
            }
            out.root = trie.getRootHash();
            out.entries = new ArrayList<>();
            for (MpfTrie.Entry e : trie.getAllEntries()) {
                out.entries.add((e.getKey() == null ? "null" : HexUtil.encodeHexString(e.getKey())) + "="
                        + HexUtil.encodeHexString(e.getValue()));
            }
            out.keyA = keyA;
            out.valueA = valueA;
            return out;
        } finally {
            try (Stream<Path> files = Files.walk(runDir)) {
                files.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    /**
     * A helper thread with its own {@code withBatch} session (here staging A's leaf without its key under the same
     * hash) does not take tasks: the batch gives the same nodes and entries as a calling-thread run.
     */
    @Test
    void helperWithItsOwnSessionLeavesTheTasksToTheCaller() throws Exception {
        ReversedRun withSessionHelper = reversedLegacyLeafRun(true);
        ReversedRun callerOnly = reversedLegacyLeafRun(false);
        assertArrayEquals(callerOnly.root, withSessionHelper.root);
        assertEquals(callerOnly.nodes, withSessionHelper.nodes, "stored nodes");
        assertEquals(callerOnly.entries, withSessionHelper.entries, "entries");
        assertTrue(withSessionHelper.helperCalls > 0, "helpers were submitted");
        assertFalse(withSessionHelper.entries.stream().anyMatch(e -> e.startsWith("null=")), "keys kept");
    }

    private static final class ReversedRun {
        byte[] root;
        List<String> nodes;
        List<String> entries;
        int helperCalls;
    }

    private ReversedRun reversedLegacyLeafRun(boolean helperSession) throws Exception {
        Path runDir = Files.createTempDirectory("mpf-apply-batch-helper-session-");
        try (RocksDbNodeStore runStore = new RocksDbNodeStore(runDir.toString())) {
            Random rnd = new Random(6);
            List<Mutation> base = new ArrayList<>();
            for (int nibble = 0; nibble < 16; nibble++) {
                if (nibble == 5) continue;
                for (byte[] k : keysWithPrefix(rnd, nibble, -1, 3)) base.add(Mutation.put(k, bytes(rnd, 24)));
            }
            byte[] keyA = keysWithPrefix(rnd, 5, 1, 1).get(0);
            byte[] keyB = keysWithPrefix(rnd, 5, 2, 1).get(0);
            base.add(Mutation.put(keyA, bytes(rnd, 24)));
            base.add(Mutation.put(keyB, bytes(rnd, 24)));
            MpfTrie trie = new MpfTrie(runStore);
            session(runStore, () -> apply(trie, base));

            // A's committed leaf keeps its key; the keyless form is what a helper's own session would stage.
            byte[] keySuffix = new byte[keyA.length + 1];
            keySuffix[0] = (byte) (0x40 + keyA.length);
            System.arraycopy(keyA, 0, keySuffix, 1, keyA.length);
            Map<byte[], byte[]> keylessLeaves = new LinkedHashMap<>();
            try (RocksIterator it = runStore.db().newIterator(runStore.nodesHandle())) {
                for (it.seekToFirst(); it.isValid(); it.next()) {
                    byte[] v = it.value();
                    if (v[0] == (byte) 0x83 && endsWith(v, keySuffix)) {
                        byte[] keyless = new byte[v.length - keySuffix.length];
                        keyless[0] = (byte) 0x82;
                        System.arraycopy(v, 1, keyless, 1, keyless.length - 1);
                        keylessLeaves.put(runStore.keyPrefixer().unprefix(it.key()), keyless);
                    }
                }
            }
            assertFalse(keylessLeaves.isEmpty());

            List<Mutation> batch = new ArrayList<>();
            batch.add(Mutation.delete(keyB));
            for (int nibble = 0; nibble < 16; nibble++) {
                if (nibble == 5) continue;
                for (byte[] k : keysWithPrefix(rnd, nibble, -1, 2)) batch.add(Mutation.put(k, bytes(rnd, 24)));
            }

            ReversedRun out = new ReversedRun();
            trie.setParallelBatch(true);
            if (helperSession) {
                try (SessionWorker worker = new SessionWorker(runStore, keylessLeaves)) {
                    trie.applyBatch(batch, worker);
                    out.helperCalls = worker.calls;
                }
            } else {
                trie.applyBatch(batch, Runnable::run);
            }
            out.root = trie.getRootHash();
            out.nodes = new ArrayList<>();
            try (RocksIterator it = runStore.db().newIterator(runStore.nodesHandle())) {
                for (it.seekToFirst(); it.isValid(); it.next()) {
                    out.nodes.add(HexUtil.encodeHexString(it.key()) + "=" + HexUtil.encodeHexString(it.value()));
                }
            }
            out.entries = new ArrayList<>();
            for (MpfTrie.Entry e : trie.getAllEntries()) {
                out.entries.add((e.getKey() == null ? "null" : HexUtil.encodeHexString(e.getKey())) + "="
                        + HexUtil.encodeHexString(e.getValue()));
            }
            return out;
        } finally {
            try (Stream<Path> files = Files.walk(runDir)) {
                files.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    /**
     * Executor with one worker thread that runs every task inside its own {@code withBatch} session, in which a
     * few nodes are staged; {@code execute} waits until the worker has run the task. The session is never written.
     */
    private static final class SessionWorker implements Executor, AutoCloseable {
        private final BlockingQueue<FutureTask<Void>> queue = new LinkedBlockingQueue<>();
        private final FutureTask<Void> stop = new FutureTask<>(() -> null);
        private final Thread thread;
        private final WriteBatch workerBatch = new WriteBatch();
        int calls;

        SessionWorker(RocksDbNodeStore store, Map<byte[], byte[]> staged) {
            thread = new Thread(() -> store.withBatch(workerBatch, () -> {
                staged.forEach(store::put);
                for (FutureTask<Void> task = queue.take(); task != stop; task = queue.take()) {
                    task.run();
                }
                return null;
            }), "session-worker");
            thread.start();
        }

        @Override
        public void execute(Runnable command) {
            calls++;
            FutureTask<Void> task = new FutureTask<>(command, null);
            queue.add(task);
            try {
                task.get();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }

        @Override
        public void close() throws Exception {
            queue.add(stop);
            thread.join();
            workerBatch.close();
        }
    }

    /** Keys whose hashed path starts with {@code first} and, unless negative, {@code second}. */
    private static List<byte[]> keysWithPrefix(Random rnd, int first, int second, int count) {
        List<byte[]> out = new ArrayList<>();
        while (out.size() < count) {
            byte[] k = bytes(rnd, 16);
            byte b = Blake2b256.digest(k)[0];
            if (((b >>> 4) & 0x0F) == first && (second < 0 || (b & 0x0F) == second)) out.add(k);
        }
        return out;
    }

    private static boolean endsWith(byte[] value, byte[] suffix) {
        if (value.length < suffix.length) return false;
        int offset = value.length - suffix.length;
        for (int i = 0; i < suffix.length; i++) {
            if (value[offset + i] != suffix[i]) return false;
        }
        return true;
    }

    private void session(Runnable work) throws Exception {
        session(store, work);
    }

    private static void session(RocksDbNodeStore store, Runnable work) throws Exception {
        try (WriteBatch wb = new WriteBatch(); WriteOptions wo = new WriteOptions()) {
            store.withBatch(wb, () -> {
                work.run();
                return null;
            });
            store.db().write(wo, wb);
        }
    }

    private static void apply(MpfTrie trie, List<Mutation> mutations) {
        for (Mutation m : mutations) {
            if (m.isDelete()) trie.delete(m.getKey());
            else trie.put(m.getKey(), m.getValue());
        }
    }

    private static List<Mutation> puts(Random rnd, int count, List<byte[]> keys) {
        List<Mutation> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            byte[] k = bytes(rnd, 16);
            keys.add(k);
            out.add(Mutation.put(k, bytes(rnd, 24)));
        }
        return out;
    }

    private static List<Mutation> mixed(Random rnd, List<byte[]> existing, int count) {
        List<Mutation> out = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            int op = rnd.nextInt(10);
            if (op < 4) out.add(Mutation.put(existing.get(rnd.nextInt(existing.size())), bytes(rnd, 24)));
            else if (op < 8) out.add(Mutation.put(bytes(rnd, 16), bytes(rnd, 24)));
            else out.add(Mutation.delete(existing.get(rnd.nextInt(existing.size()))));
        }
        return out;
    }

    private static byte[] bytes(Random rnd, int length) {
        byte[] b = new byte[length];
        rnd.nextBytes(b);
        return b;
    }
}
