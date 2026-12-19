package com.bloxbean.cardano.client.transaction.raw;

import com.bloxbean.cardano.client.exception.CborRuntimeException;

/**
 * A block's envelope names an era this reader has no row for: Byron, Dijkstra or an era it does not know
 * ({@link EraSpec}). The bytes may be fine: {@link RawBlock#readAs} reads a block with a named era's layouts, if that
 * is what the caller wants. {@link HaskellPolicy#header(com.bloxbean.cardano.client.common.cbor.CborSpan,
 * com.bloxbean.cardano.client.spec.Era)} also throws it for a Dijkstra header in the Leios layout, which has no strict
 * rules yet.
 */
public final class UnsupportedEraException extends CborRuntimeException {
    private final long eraIndex;

    UnsupportedEraException(long eraIndex, String message) {
        super(message);
        this.eraIndex = eraIndex;
    }

    /**
     * @return the era index, as {@link BlockEnvelope#eraIndex()} returns it
     */
    public long eraIndex() {
        return eraIndex;
    }
}
