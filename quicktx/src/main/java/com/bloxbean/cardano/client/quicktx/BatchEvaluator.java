package com.bloxbean.cardano.client.quicktx;

import com.bloxbean.cardano.client.plutus.spec.RedeemerTag;

import java.util.List;

/** Evaluates the entire frozen batch in order. A null child index denotes the parent. */
@FunctionalInterface
public interface BatchEvaluator {
    List<Usage> evaluate(byte[] batch);

    record Usage(Integer childIndex, RedeemerTag tag, long index, long memory, long steps) {}
}
