package com.bloxbean.cardano.client.tools.chainparse;

import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.transaction.raw.RawBlock;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.yaci.core.protocol.chainsync.messages.Point;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ChainParseCheckTest {
    @TempDir
    Path dir;

    @Test
    void resumesOnlyWithTheSameIdentity() throws Exception {
        Map<String, String> identity = Map.of("network", "preprod", "cclVersion", "a", "cclJarsSha256", "01");
        State state = new State();
        state.identity = identity;
        state.processedBlocks = 1000;
        Path file = dir.resolve("state.json");
        state.save(file);

        assertEquals(1000, State.resume(file, identity).processedBlocks);
        assertThrows(IllegalStateException.class, () -> State.resume(file, Map.of("network", "preprod",
                "cclVersion", "a", "cclJarsSha256", "02")));

        state.identity = null; // a state saved before identities
        state.save(file);
        assertThrows(IllegalStateException.class, () -> State.resume(file, identity));
    }

    @Test
    void cclJarsHashCoversTheirContents() throws Exception {
        Path ccl = Files.write(dir.resolve("cardano-client-plutus-1.jar"), new byte[]{1});
        Path other = Files.write(dir.resolve("yaci-core-1.jar"), new byte[]{1});
        String classPath = ccl + File.pathSeparator + other;
        String before = ChainParseCheck.cclJarsSha256(classPath);

        Files.write(other, new byte[]{2});
        assertEquals(before, ChainParseCheck.cclJarsSha256(classPath));
        Files.write(ccl, new byte[]{2}); // a republished SNAPSHOT
        assertNotEquals(before, ChainParseCheck.cclJarsSha256(classPath));
    }

    @Test
    void maxBlocksLimitsTheBatches() throws Exception {
        assertEquals(1, dispatch(300, 1));
        assertEquals(257, dispatch(300, 257)); // one full batch of 256, then 1
    }

    // Runs the dispatcher over `queued` empty Conway blocks (slots 1, 2, ...) with a later tip; the processed block count.
    private long dispatch(int queued, long maxBlocks) throws Exception {
        Path run = Files.createTempDirectory(dir, "run");
        State state = new State();
        state.identity = Map.of();
        Issues issues = new Issues(state, run.resolve("issues.jsonl"), run.resolve("failed-blocks"));
        ThreadLocal<Checker> checkers = ThreadLocal.withInitial(() -> new Checker(state, issues, null, slot -> 0));
        BlockingQueue<byte[]> queue = new ArrayBlockingQueue<>(512);
        String bodyHash = HexUtil.encodeHexString(RawBlock.of(block(1, "00".repeat(32))).bodyHash());
        for (int i = 1; i <= queued; i++)
            queue.add(block(i, bodyHash));
        ExecutorService pool = Executors.newFixedThreadPool(1);
        try {
            String outcome = ChainParseCheck.dispatch(state, queue, new Point(9999, "00"), Long.MAX_VALUE, maxBlocks,
                    checkers, pool, new AtomicLong(), run);
            assertEquals("stopped at --max-blocks", outcome);
        } finally {
            pool.shutdownNow();
        }
        assertEquals(Map.of(), state.issueCounts);
        assertEquals(state.processedBlocks, state.lastBlockNo);
        assertEquals(state.processedBlocks, State.resume(run.resolve("state.json"), Map.of()).processedBlocks);
        return state.processedBlocks;
    }

    @Test
    void checksADijkstraBlockInTheUnifiedLayout() throws Exception {
        // Musashi rc-2026w49 blocks: [8, [header, block_body]] with 12-item Leios headers (transaction-spec's
        // dijkstra-vectors.json)
        State state = new State();
        Issues issues = new Issues(state, dir.resolve("issues.jsonl"), dir.resolve("failed-blocks"));
        Checker checker = new Checker(state, issues, null, slot -> 0);
        // The chain's block hashes: 31396's prev_hash is 31395's hash
        Map<Integer, String> chainHashes = Map.of(
                31395, "1f246918d375e967f7a6645e8c7d9905080dfbdb8706803fb26ad1b274c32afb",
                31396, "81556ebf6fa867f3aded3544db21b2fe19e41854f31fdf587b8831b6bf4d2266");
        for (int blockNo : new int[]{31395, 31396}) {
            checker.block(HexUtil.decodeHexString(resource("/block/musashi-w49-" + blockNo + ".txt")));
            assertEquals(blockNo, checker.blockNo);
            assertEquals(chainHashes.get(blockNo), checker.blockHash);
        }
        assertEquals(Map.of(), state.issueCounts);
        assertEquals(2, state.processedBlocks);
    }

    @Test
    void checksTheTransactionsOfAUnifiedBlock() throws Exception {
        // The header of Musashi block 31395 over a synthetic body: [[tx with aux data, invalid tx], null, null], each
        // transaction [body, witnesses, aux / null, isValid] (ledger-cbor's DijkstraReaderTest). The header declares
        // another body's hash, so body_hash is the one issue expected.
        String inputs = "00" + "81" + "82" + "5820" + "22".repeat(32) + "05" + "01" + "80" + "02" + "1864";
        String aux = "a100a0";
        String auxHash = HexUtil.encodeHexString(Blake2bUtil.blake2bHash256(HexUtil.decodeHexString(aux)));
        String vkeyWitness = "a1" + "00" + "81" + "82" + "5820" + "33".repeat(32) + "5840" + "44".repeat(64);
        String withAux = "84" + "a4" + inputs + "07" + "5820" + auxHash + vkeyWitness + aux + "f5";
        String invalid = "84" + "a3" + inputs + vkeyWitness + "f6" + "f4";
        byte[] musashi = HexUtil.decodeHexString(resource("/block/musashi-w49-31395.txt"));
        String header = HexUtil.encodeHexString(CborSpan.of(musashi).get(1).get(0).bytes());
        byte[] block = HexUtil.decodeHexString("8208" + "82" + header + "83" + "82" + withAux + invalid + "f6" + "f6");

        State state = new State();
        Issues issues = new Issues(state, dir.resolve("issues.jsonl"), dir.resolve("failed-blocks"));
        new Checker(state, issues, null, slot -> 0).block(block);

        assertEquals(Map.of("body_hash", 1L), state.issueCounts);
        assertEquals(2L, state.eras.get("Dijkstra").get("txs"));
        assertEquals(1L, state.eras.get("Dijkstra").get("invalid_txs"));
    }

    private static String resource(String name) throws Exception {
        try (InputStream in = ChainParseCheckTest.class.getResourceAsStream(name)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
        }
    }

    // A Conway block (era 7) numbered n at slot n: a Praos header body of 10 items, empty body and signature.
    private static byte[] block(int n, String bodyHash) {
        return HexUtil.decodeHexString("820785828a" + String.format("19%04x19%04x", n, n) + "f6" + "40" + "40"
                + "824040" + "00" + "5820" + bodyHash + "8440000040" + "820000" + "408080a080");
    }
}
