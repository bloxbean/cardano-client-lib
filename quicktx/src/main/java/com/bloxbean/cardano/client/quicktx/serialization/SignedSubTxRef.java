package com.bloxbean.cardano.client.quicktx.serialization;

import com.bloxbean.cardano.client.transaction.spec.SignedSubTx;
import com.fasterxml.jackson.annotation.JsonProperty;

/** A portable reference to a complete signed child. Its body ID alone does not pin its witnesses. */
public record SignedSubTxRef(@JsonProperty("signed_ref") String signedRef,
                             @JsonProperty("expected_tx_id") String expectedTxId,
                             @JsonProperty("expected_cbor_hash") String expectedCborHash) {
    public SignedSubTxRef {
        if (signedRef == null || signedRef.isBlank() || signedRef.contains("${"))
            throw new IllegalArgumentException("A signed_ref is required");
        if (expectedTxId == null || !expectedTxId.matches("[0-9a-fA-F]{64}")
                || expectedCborHash == null || !expectedCborHash.matches("[0-9a-fA-F]{64}"))
            throw new IllegalArgumentException("Expected a 32-byte hex child ID and CBOR hash");
    }

    public static SignedSubTxRef of(String ref, SignedSubTx child) {
        return new SignedSubTxRef(ref, child.getTxId(), child.getCborHash());
    }
}
