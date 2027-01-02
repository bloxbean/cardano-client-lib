package com.bloxbean.cardano.client.quicktx;

import com.bloxbean.cardano.client.function.exception.TxBuildException;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.spec.SignedSubTx;
import com.bloxbean.cardano.client.util.HexUtil;

import java.util.List;
import java.util.Set;
import java.util.function.UnaryOperator;

/** A frozen exact order. Approve its recipients as well as the independently expected exchange. */
public final class PreparedSubTx {
    private final byte[] bytes;
    private final SubTxDelta delta;
    private final Set<String> required;

    PreparedSubTx(byte[] bytes, SubTxDelta delta, Set<String> required) {
        this.bytes = bytes.clone();
        this.delta = delta;
        this.required = Set.copyOf(required);
    }

    public byte[] toCbor() {
        return bytes.clone();
    }

    public String getTxId() {
        return HexUtil.encodeHexString(RawTx.of(bytes).txId());
    }

    public SubTxDelta analyzeBalance() {
        return delta;
    }

    public SignedSubTx sign(UnaryOperator<byte[]> signer) {
        return sign(signer, SubTxDelta.ZERO);
    }

    public SignedSubTx sign(UnaryOperator<byte[]> signer, SubTxDelta expected) {
        if (!delta.equals(expected))
            throw new TxBuildException("Exact order differs from the approved delta");
        var signed = SignedSubTx.signEncoded(bytes, List.of(signer));
        if (!signed.getSignerHashes().containsAll(required))
            throw new TxBuildException("Missing payment key witness for an exact order");
        return signed;
    }
}
