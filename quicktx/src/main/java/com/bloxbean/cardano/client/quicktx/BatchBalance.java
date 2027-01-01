package com.bloxbean.cardano.client.quicktx;

import java.math.BigInteger;
import java.util.List;

/** Verified child deltas in submission order. Excludes parent funding, fees and collateral. */
public record BatchBalance(List<SubTxDelta> children, SubTxDelta aggregate, long validFrom,
                           Long validTo, BigInteger maxFee, String requiredTopLevelKey, String requiredTopLevelScript) {
    public BatchBalance {
        children = List.copyOf(children);
    }
}
