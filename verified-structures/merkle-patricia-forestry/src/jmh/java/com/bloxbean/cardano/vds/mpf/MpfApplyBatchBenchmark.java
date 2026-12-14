package com.bloxbean.cardano.vds.mpf;

import com.bloxbean.cardano.vds.core.api.NodeStore;
import com.bloxbean.cardano.vds.mpf.MpfTrie.Mutation;
import org.openjdk.jmh.annotations.*;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * {@link MpfTrie#applyBatch(List, Executor)} on an in-memory store: per-key loop ({@code threads = -1}), subtree
 * batch update on the calling thread ({@code threads = 0}) and on 4 or 8 threads, over a base trie of 100k keys.
 *
 * <p>Each invocation applies one batch (about half updates, 40% inserts, 10% deletes) to the base root.</p>
 *
 * <pre>{@code
 * ./gradlew :verified-structures:merkle-patricia-forestry:jmhJar
 * java -jar verified-structures/merkle-patricia-forestry/build/libs/*-jmh.jar MpfApplyBatchBenchmark
 * }</pre>
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@State(Scope.Benchmark)
@Warmup(iterations = 3, time = 2, timeUnit = TimeUnit.SECONDS)
@Measurement(iterations = 5, time = 2, timeUnit = TimeUnit.SECONDS)
@Fork(value = 1, jvmArgsAppend = {"-Xms4g", "-Xmx4g"})
public class MpfApplyBatchBenchmark {

    @Param({"100000"})
    private int baseSize;

    @Param({"2000", "20000"})
    private int batchSize;

    @Param({"-1", "0", "4", "8"})
    private int threads;

    private MemoryStore store;
    private byte[] baseRoot;
    private List<Mutation> batch;
    private ExecutorService pool;
    private Executor executor;

    @Setup(Level.Trial)
    public void setup() {
        Random rnd = new Random(42);
        store = new MemoryStore();
        MpfTrie loader = new MpfTrie(store);
        loader.setParallelBatch(true);
        List<byte[]> baseKeys = new ArrayList<>(baseSize);
        List<Mutation> chunk = new ArrayList<>();
        for (int i = 0; i < baseSize; i++) {
            byte[] k = bytes(rnd, 32);
            baseKeys.add(k);
            chunk.add(Mutation.put(k, bytes(rnd, 64)));
            if (chunk.size() == 10_000) {
                loader.applyBatch(chunk);
                chunk.clear();
            }
        }
        loader.applyBatch(chunk);
        baseRoot = loader.getRootHash();

        batch = new ArrayList<>(batchSize);
        for (int i = 0; i < batchSize; i++) {
            int op = rnd.nextInt(10);
            if (op < 5) batch.add(Mutation.put(baseKeys.get(rnd.nextInt(baseSize)), bytes(rnd, 64)));
            else if (op < 9) batch.add(Mutation.put(bytes(rnd, 32), bytes(rnd, 64)));
            else batch.add(Mutation.delete(baseKeys.get(rnd.nextInt(baseSize))));
        }

        if (threads > 0) {
            pool = Executors.newFixedThreadPool(threads);
            executor = pool;
        } else {
            executor = Runnable::run;
        }
    }

    @TearDown(Level.Trial)
    public void tearDown() {
        if (pool != null) pool.shutdownNow();
    }

    @Benchmark
    public byte[] applyBatch() {
        MpfTrie trie = new MpfTrie(store, baseRoot);
        trie.setParallelBatch(threads >= 0);
        trie.applyBatch(batch, executor);
        return trie.getRootHash();
    }

    /** Byte-keyed in-memory store. */
    private static final class MemoryStore implements NodeStore {
        private final Map<ByteBuffer, byte[]> nodes = new ConcurrentHashMap<>();

        @Override
        public byte[] get(byte[] hash) {
            return nodes.get(ByteBuffer.wrap(hash));
        }

        @Override
        public void put(byte[] hash, byte[] nodeBytes) {
            nodes.put(ByteBuffer.wrap(hash.clone()), nodeBytes);
        }

        @Override
        public void delete(byte[] hash) {
            nodes.remove(ByteBuffer.wrap(hash));
        }

        @Override
        public boolean supportsConcurrentReads() {
            return true;
        }
    }

    private static byte[] bytes(Random rnd, int length) {
        byte[] b = new byte[length];
        rnd.nextBytes(b);
        return b;
    }
}
