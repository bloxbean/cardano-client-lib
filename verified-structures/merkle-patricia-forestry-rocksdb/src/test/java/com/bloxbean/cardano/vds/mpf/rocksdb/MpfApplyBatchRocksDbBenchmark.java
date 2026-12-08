package com.bloxbean.cardano.vds.mpf.rocksdb;

import com.bloxbean.cardano.vds.mpf.MpfTrie;
import com.bloxbean.cardano.vds.mpf.MpfTrie.Mutation;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.rocksdb.WriteBatch;
import org.rocksdb.WriteOptions;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Random;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

/**
 * Micro-benchmark of {@link MpfTrie#applyBatch(List, Executor)} on RocksDB: per-key loop against the subtree batch
 * update on 4 and 8 threads, over a base trie of 100k keys. Each batch runs inside a {@code withBatch} session and
 * is written to the database; the timing includes the write.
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
                        MpfTrie trie = new MpfTrie(store, baseRoot);
                        Executor executor = Runnable::run;
                        if (!modes[m].equals("serial")) trie.setParallelBatch(true);
                        if (modes[m].equals("pool4")) executor = pool4;
                        if (modes[m].equals("pool8")) executor = pool8;
                        long t0 = System.nanoTime();
                        commit(store, trie, batch, executor);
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
