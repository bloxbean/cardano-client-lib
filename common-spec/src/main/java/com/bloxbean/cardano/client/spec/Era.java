package com.bloxbean.cardano.client.spec;

/**
 * Shelley-family eras, with {@code value} equal to the era index of the hard-fork combinator (the first element of a
 * block's {@code [era, block]} envelope).
 * <p>
 * Transaction serialization distinguishes Conway from the eras before it, so Shelley to Alonzo serialize as Babbage
 * does. CCL's builders do not produce pre-Alonzo shapes; Shelley, Allegra, Mary and Alonzo are for decoding and
 * verifying, for example with {@code RawBlock} and {@code RawTx.scriptDataHash}. Byron (era 0 and 1) has no constant.
 * <p>
 * Dijkstra is experimental: Dijkstra is not final; this may change in any release. The models write it only when it is
 * named: a transaction's era, or the era given to a {@code serialize(Era)} method (ADR 0004 D1).
 */
public enum Era {
    Shelley(2),
    Allegra(3),
    Mary(4),
    Alonzo(5),
    Babbage(6),
    Conway(7),
    /** Experimental: Dijkstra is not final; this may change in any release. */
    Dijkstra(8);

    public final int value;
    Era(int value) {
        this.value = value;
    }

    public int getValue() {
        return value;
    }

    /**
     * @param hfcEraIndex the era index of the hard-fork combinator
     * @return the era
     * @throws IllegalArgumentException for Byron (0, 1) and any index without a constant
     */
    public static Era fromValue(int hfcEraIndex) {
        for (Era era : values()) {
            if (era.value == hfcEraIndex)
                return era;
        }
        if (hfcEraIndex == 0 || hfcEraIndex == 1)
            throw new IllegalArgumentException("Byron (era " + hfcEraIndex + ") is not supported");
        throw new IllegalArgumentException("Unknown era " + hfcEraIndex);
    }

    /**
     * The era a protocol version belongs to, for choosing the era to build or serialize a transaction in from the
     * protocol parameters' major version: 2 Shelley, 3 Allegra, 4 Mary, 5-6 Alonzo, 7-8 Babbage, 9-11 Conway and 12 or
     * later Dijkstra. A major version past Dijkstra's is reported as Dijkstra, the latest era CCL can write.
     *
     * @param protocolMajorVersion the major protocol version, e.g. {@code ProtocolParams.protocolMajorVer}
     * @return the era
     * @throws IllegalArgumentException for Byron (0, 1) and negative versions
     */
    public static Era fromProtocolVersion(int protocolMajorVersion) {
        if (protocolMajorVersion < 0)
            throw new IllegalArgumentException("Invalid protocol major version " + protocolMajorVersion);
        if (protocolMajorVersion <= 1)
            throw new IllegalArgumentException("Byron (protocol version " + protocolMajorVersion + ") is not supported");
        switch (protocolMajorVersion) {
            case 2: return Shelley;
            case 3: return Allegra;
            case 4: return Mary;
            case 5:
            case 6: return Alonzo;
            case 7:
            case 8: return Babbage;
            case 9:
            case 10:
            case 11: return Conway;
            default: return Dijkstra;
        }
    }
}
