package com.bloxbean.cardano.client.tools.readerdiff;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;

final class Fixtures {
    /** Yaci's core/src/test/resources/block/preprod292683.txt: a real Babbage block with three transactions. */
    static byte[] block() throws IOException {
        return HexFormat.of().parseHex(blockHex());
    }

    static String blockHex() throws IOException {
        try (InputStream in = Fixtures.class.getResourceAsStream("/block/preprod292683.txt")) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).strip();
        }
    }

    /**
     * Blocks 31395 and 31396 of Musashi (ouroboros-leios rc-2026w49), {@code [8, [header, block_body]]} with 12-item
     * Leios headers, as transaction-spec's dijkstra-vectors.json records them.
     */
    static byte[] musashiW49(int blockNo) throws IOException {
        try (InputStream in = Fixtures.class.getResourceAsStream("/block/musashi-w49-" + blockNo + ".txt")) {
            return HexFormat.of().parseHex(new String(in.readAllBytes(), StandardCharsets.UTF_8).strip());
        }
    }

    private Fixtures() {
    }
}
