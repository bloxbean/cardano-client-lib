package com.bloxbean.cardano.vds.mpf.rocksdb;

import com.bloxbean.cardano.vds.mpf.MpfTrie;
import com.bloxbean.cardano.vds.mpf.MpfTrie.Mutation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteOptions;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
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
        session(() -> trie.applyBatch(batch, pool));
        assertArrayEquals(reference.getRootHash(), trie.getRootHash());

        // Everything the new root needs is committed.
        MpfTrie reopened = MpfTrie.open(store, trie.getRootHash());
        for (Mutation m : batch) assertArrayEquals(reference.get(m.getKey()), reopened.get(m.getKey()));
        assertEquals(reference.getAllEntries().size(), reopened.getAllEntries().size());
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

    private void session(Runnable work) throws Exception {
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
