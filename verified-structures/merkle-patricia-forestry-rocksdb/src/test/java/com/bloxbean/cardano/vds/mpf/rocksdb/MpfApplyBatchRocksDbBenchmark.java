package com.bloxbean.cardano.vds.mpf.rocksdb;

import com.bloxbean.cardano.vds.core.api.NodeStore;
import com.bloxbean.cardano.vds.mpf.MpfTrie;
import com.bloxbean.cardano.vds.mpf.MpfTrie.Mutation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteOptions;

import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

/**
 * Micro-benchmark of {@link MpfTrie#applyBatch(List, Executor)} on RocksDB: per-key loop against the subtree batch
 * update on 4 and 8 threads, over a base trie of 100k keys. Each batch writes its nodes into an in-memory overlay
 * over the store (reads fall through to RocksDB), and the overlay is then written to the database in one
 * {@code WriteBatch}; the timing includes that write.
 *
 * <p>Run with {@code MPF_BATCH_BENCH=true ./gradlew :verified-structures:merkle-patricia-forestry-rocksdb:test
 * --tests '*MpfApplyBatchRocksDbBenchmark'}. Optional: {@code MPF_BATCH_BENCH_BASE} (base keys, default 100000),
 * {@code MPF_BATCH_BENCH_ITERATIONS} (measured runs per configuration, default 5).</p>
 */
@EnabledIfEnvironmentVariable(named = "MPF_BATCH_BENCH", matches = "true")
class MpfApplyBatchRocksDbBenchmark {

    private static final int[] BATCH_SIZES = {2_000, 5_000, 10_000, 20_000};
    private static final int WARMUP = 2;

    @Test
    void serialVersusPooled() throws Exception {
        int baseSize = intEnv("MPF_BATCH_BENCH_BASE", 100_000);
        int iterations = intEnv("MPF_BATCH_BENCH_ITERATIONS", 5);
        Path dir = Files.createTempDirectory("mpf-apply-batch-bench-");
        ExecutorService pool4 = Executors.newFixedThreadPool(4);
        ExecutorService pool8 = Executors.newFixedThreadPool(8);
        try (RocksDbNodeStore store = new RocksDbNodeStore(dir.toString())) {
            Random rnd = new Random(2026);
            List<byte[]> baseKeys = new ArrayList<>(baseSize);
            MpfTrie loader = new MpfTrie(store);
            for (int start = 0; start < baseSize; start += 10_000) {
                List<Mutation> chunk = new ArrayList<>();
                for (int i = start; i < Math.min(baseSize, start + 10_000); i++) {
                    byte[] k = key(rnd);
                    baseKeys.add(k);
                    chunk.add(Mutation.put(k, value(rnd)));
                }
                commit(store, loader, chunk, Runnable::run);
            }
            byte[] baseRoot = loader.getRootHash();
            System.out.printf("%nMPF applyBatch on RocksDB, base trie %,d keys, %d measured runs (median ms)%n",
                    baseSize, iterations);
            System.out.printf("%8s %10s %12s %10s %10s %10s %10s%n",
                    "batch", "serial", "same-thread", "4 threads", "8 threads", "x4", "x8");

            String[] modes = {"serial", "same", "pool4", "pool8"};
            for (int batchSize : BATCH_SIZES) {
                long[][] times = new long[modes.length][iterations];
                for (int iter = 0; iter < WARMUP + iterations; iter++) {
                    List<Mutation> batch = workload(new Random(batchSize * 31L + iter), baseKeys, batchSize);
                    byte[] expected = null;
                    for (int m = 0; m < modes.length; m++) {
                        OverlayStore overlay = new OverlayStore(store);
                        MpfTrie trie = new MpfTrie(overlay, baseRoot);
                        Executor executor = Runnable::run;
                        if (!modes[m].equals("serial")) trie.setParallelBatch(true);
                        if (modes[m].equals("pool4")) executor = pool4;
                        if (modes[m].equals("pool8")) executor = pool8;
                        long t0 = System.nanoTime();
                        trie.applyBatch(batch, executor);
                        overlay.commit();
                        long elapsed = System.nanoTime() - t0;
                        if (expected == null) expected = trie.getRootHash();
                        else assertArrayEquals(expected, trie.getRootHash(), modes[m]);
                        if (iter >= WARMUP) times[m][iter - WARMUP] = elapsed;
                    }
                }
                double serial = medianMs(times[0]);
                double p4 = medianMs(times[2]);
                double p8 = medianMs(times[3]);
                System.out.printf("%8d %10.1f %12.1f %10.1f %10.1f %9.2fx %9.2fx%n",
                        batchSize, serial, medianMs(times[1]), p4, p8, serial / p4, serial / p8);
            }
        } finally {
            pool4.shutdownNow();
            pool8.shutdownNow();
            try (Stream<Path> files = Files.walk(dir)) {
                files.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
            }
        }
    }

    /** Buffers writes in memory over the store; reads see the buffer, then RocksDB. */
    private static final class OverlayStore implements NodeStore {
        private final RocksDbNodeStore base;
        private final Map<ByteBuffer, byte[]> writes = new LinkedHashMap<>();

        OverlayStore(RocksDbNodeStore base) {
            this.base = base;
        }

        @Override
        public byte[] get(byte[] hash) {
            byte[] v = writes.get(ByteBuffer.wrap(hash));
            return v != null ? v : base.get(hash);
        }

        @Override
        public void put(byte[] hash, byte[] nodeBytes) {
            writes.put(ByteBuffer.wrap(hash.clone()), nodeBytes);
        }

        @Override
        public void delete(byte[] hash) {
            throw new UnsupportedOperationException();
        }

        // Concurrent gets on the map are safe even when it already holds writes: applyBatch writes to the store
        // only on the calling thread, after its tasks have finished.
        @Override
        public boolean supportsConcurrentReads() {
            return base.supportsConcurrentReads();
        }

        void commit() throws Exception {
            try (WriteBatch wb = new WriteBatch(); WriteOptions wo = new WriteOptions()) {
                for (Map.Entry<ByteBuffer, byte[]> e : writes.entrySet()) {
                    wb.put(base.nodesHandle(), base.keyPrefixer().prefix(e.getKey().array()), e.getValue());
                }
                base.db().write(wo, wb);
            }
        }
    }

    private static void commit(RocksDbNodeStore store, MpfTrie trie, List<Mutation> batch, Executor executor)
            throws Exception {
        try (WriteBatch wb = new WriteBatch(); WriteOptions wo = new WriteOptions()) {
            store.withBatch(wb, () -> {
                trie.applyBatch(batch, executor);
                return null;
            });
            store.db().write(wo, wb);
        }
    }

    /** About half updates of existing keys, 40% inserts, 10% deletes. */
    private static List<Mutation> workload(Random rnd, List<byte[]> baseKeys, int size) {
        List<Mutation> out = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            int op = rnd.nextInt(10);
            if (op < 5) out.add(Mutation.put(baseKeys.get(rnd.nextInt(baseKeys.size())), value(rnd)));
            else if (op < 9) out.add(Mutation.put(key(rnd), value(rnd)));
            else out.add(Mutation.delete(baseKeys.get(rnd.nextInt(baseKeys.size()))));
        }
        return out;
    }

    private static byte[] key(Random rnd) {
        byte[] k = new byte[32];
        rnd.nextBytes(k);
        return k;
    }

    private static byte[] value(Random rnd) {
        byte[] v = new byte[64];
        rnd.nextBytes(v);
        return v;
    }

    private static double medianMs(long[] nanos) {
        long[] sorted = nanos.clone();
        Arrays.sort(sorted);
        return sorted[sorted.length / 2] / 1e6;
    }

    private static int intEnv(String name, int fallback) {
        String v = System.getenv(name);
        return v == null || v.isBlank() ? fallback : Integer.parseInt(v.trim());
    }
}
