package com.bloxbean.cardano.client.quicktx;

import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.api.util.AssetUtil;
import com.bloxbean.cardano.client.transaction.spec.Value;

import java.math.BigInteger;
import java.util.HashMap;
import java.util.Map;

import static com.bloxbean.cardano.client.common.CardanoConstants.LOVELACE;

/** Inputs minus outputs, by canonical unit. Positive quantities are offered to the batch. */
public record SubTxDelta(Map<String, BigInteger> quantities) {
    public static final SubTxDelta ZERO = new SubTxDelta(Map.of());

    public SubTxDelta {
        var normalized = new HashMap<String, BigInteger>();
        quantities.forEach((unit, quantity) -> {
            if (quantity.signum() != 0 && normalized.put(AssetUtil.normalizeUnit(unit), quantity) != null)
                throw new IllegalArgumentException("Duplicate balance unit " + unit);
        });
        quantities = Map.copyOf(normalized);
    }

    public SubTxDelta offer(Amount amount) {
        return with(amount, 1);
    }

    public SubTxDelta request(Amount amount) {
        return with(amount, -1);
    }

    private SubTxDelta with(Amount amount, int sign) {
        String unit = AssetUtil.normalizeUnit(amount.getUnit());
        BigInteger quantity = amount.getQuantity();
        if (quantity.signum() <= 0 || quantity.bitLength() > 64 || quantities.containsKey(unit))
            throw new IllegalArgumentException("Expected one positive unsigned 64-bit quantity per unit");
        var result = new HashMap<>(quantities);
        result.put(unit, sign > 0 ? quantity : quantity.negate());
        return new SubTxDelta(result);
    }

    public SubTxDelta plus(SubTxDelta other) {
        var result = new HashMap<>(quantities);
        other.quantities.forEach((unit, quantity) -> result.merge(unit, quantity, BigInteger::add));
        return new SubTxDelta(result);
    }

    static SubTxDelta fromValue(Value value) {
        var result = new HashMap<String, BigInteger>();
        result.put(LOVELACE, value.getCoin());
        for (var policy : value.getMultiAssets())
            for (var asset : policy.getAssets())
                result.merge(AssetUtil.getUnit(policy.getPolicyId(), asset), asset.getValue(), BigInteger::add);
        return new SubTxDelta(result);
    }

    Value toValue() {
        var value = Value.fromCoin(quantities.getOrDefault(LOVELACE, BigInteger.ZERO));
        for (var entry : quantities.entrySet()) {
            if (!LOVELACE.equals(entry.getKey())) {
                var parts = AssetUtil.getPolicyIdAndAssetName(entry.getKey());
                value = value.add(parts._1, parts._2, entry.getValue());
            }
        }
        return value;
    }
}
