package com.bloxbean.cardano.client.quicktx;

import com.bloxbean.cardano.client.api.ScriptSupplier;
import com.bloxbean.cardano.client.api.UtxoSupplier;
import com.bloxbean.cardano.client.api.common.OrderEnum;
import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.api.util.AssetUtil;
import com.bloxbean.cardano.client.exception.CborSerializationException;
import com.bloxbean.cardano.client.function.exception.TxBuildException;
import com.bloxbean.cardano.client.plutus.spec.PlutusV4Script;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;

import static com.bloxbean.cardano.client.common.CardanoConstants.LOVELACE;

/**
 * One build's address pages, shared between child verification and sponsor selection.
 * A historical output lookup alone is never evidence that a reference is unspent.
 */
final class BatchUtxos implements UtxoSupplier {
    // Bound backend work even if every response contains fresh, unrelated UTxOs.
    private static final int MAX_PAGES = 100;
    private int remainingPages = MAX_PAGES;
    private final UtxoSupplier source;
    private final Map<String, List<List<Utxo>>> pages = new HashMap<>();
    private final Set<Utxo> references = new HashSet<>();
    private final Set<TransactionInput> seen = new HashSet<>();

    BatchUtxos(UtxoSupplier source) {
        this.source = source;
    }

    @Override
    public Optional<Utxo> getTxOutput(String hash, int index) {
        return source.getTxOutput(hash, index);
    }

    @Override
    public List<Utxo> getPage(String address, Integer count, Integer page, OrderEnum order) {
        if (count != DEFAULT_NR_OF_ITEMS_TO_FETCH || order != OrderEnum.asc)
            throw new TxBuildException("Unexpected batch pagination");
        var cached = pages.computeIfAbsent(address, ignored -> new ArrayList<>());
        if (page < cached.size())
            return cached.get(page);
        if (page != cached.size())
            throw new TxBuildException("Unknown input availability: skipped address page");
        if (remainingPages == 0)
            throw new TxBuildException("Unknown input availability: batch page limit exceeded");
        remainingPages--;
        List<Utxo> result;
        try {
            result = source.getPage(address, count, page, order);
        } catch (RuntimeException e) {
            throw new TxBuildException("Unknown input availability at " + address, e);
        }
        if (result == null || result.size() > count)
            throw new TxBuildException("Unknown input availability at " + address);
        // Keep detached values: some suppliers reuse mutable objects between calls.
        var snapshot = new ArrayList<Utxo>();
        for (var utxo : result) {
            if (!address.equals(utxo.getAddress()) || !seen.add(input(utxo)))
                throw new TxBuildException("Unknown input availability: inconsistent or repeated address page");
            snapshot.add(Utxo.builder().address(address).txHash(utxo.getTxHash()).outputIndex(utxo.getOutputIndex())
                    .amount(utxo.getAmount().stream().map(a -> new Amount(a.getUnit(), a.getQuantity())).toList())
                    .referenceScriptHash(utxo.getReferenceScriptHash()).dataHash(utxo.getDataHash())
                    .inlineDatum(utxo.getInlineDatum()).build());
        }
        cached.add(List.copyOf(snapshot));
        return cached.get(page);
    }

    Utxo reference(TransactionInput input) {
        var ref = resolve(input);
        references.add(ref);
        return ref;
    }

    Set<Utxo> references() {
        return Set.copyOf(references);
    }

    Utxo resolve(TransactionInput input) {
        Utxo historical;
        try {
            historical = getTxOutput(input.getTransactionId(), input.getIndex()).orElse(null);
        } catch (RuntimeException e) {
            throw new TxBuildException("Unknown input availability for " + input, e);
        }
        if (historical == null)
            throw new TxBuildException("Missing input " + input);
        if (!input.equals(input(historical)) || historical.getAddress() == null)
            throw new TxBuildException("Inconsistent input lookup for " + input);
        return verify(historical);
    }

    Utxo verify(Utxo expected) {
        for (int page = 0; ; page++) {
            var items = getPage(expected.getAddress(), DEFAULT_NR_OF_ITEMS_TO_FETCH, page, OrderEnum.asc);
            if (items.isEmpty())
                throw new TxBuildException("Spent or missing input " + input(expected));
            for (var actual : items) {
                if (!actual.equals(expected))
                    continue;
                // Providers may omit the derived hash for an inline datum on one endpoint.
                if (!amounts(actual).equals(amounts(expected))
                        || (actual.getInlineDatum() == null && !Objects.equals(actual.getDataHash(), expected.getDataHash()))
                        || !Objects.equals(actual.getInlineDatum(), expected.getInlineDatum())
                        || !Objects.equals(actual.getReferenceScriptHash(), expected.getReferenceScriptHash()))
                    throw new TxBuildException("Inconsistent value or reference script or datum for " + input(expected));
                return actual;
            }
        }
    }

    static TransactionInput input(Utxo utxo) {
        if (utxo.getTxHash() == null || !utxo.getTxHash().matches("[0-9a-f]{64}")
                || utxo.getOutputIndex() < 0 || utxo.getOutputIndex() > 65535)
            throw new TxBuildException("Invalid batch input reference");
        return new TransactionInput(utxo.getTxHash(), utxo.getOutputIndex());
    }

    static Map<String, BigInteger> amounts(Utxo utxo) {
        var result = new HashMap<String, BigInteger>();
        for (var amount : utxo.getAmount()) {
            var unit = AssetUtil.normalizeUnit(amount.getUnit());
            if (amount.getQuantity().signum() <= 0 || amount.getQuantity().bitLength() > 64
                    || result.put(unit, amount.getQuantity()) != null)
                throw new TxBuildException("Invalid or repeated input amount for " + input(utxo));
        }
        if (!result.containsKey(LOVELACE))
            throw new TxBuildException("Missing input lovelace for " + input(utxo));
        return result;
    }

    // The ledger charges the script body, without the language tag or the script_ref CBOR wrapper.
    static int scriptSize(Utxo utxo, ScriptSupplier scripts) {
        return scriptSize(utxo, scripts, null);
    }

    static int scriptSize(Utxo utxo, ScriptSupplier scripts, Set<String> availableV4) {
        String hash = utxo.getReferenceScriptHash();
        if (hash == null)
            return 0;
        if (scripts == null)
            throw new TxBuildException("Missing script supplier for " + hash);
        var script = scripts.getScript(hash).orElseThrow(() -> new TxBuildException("Missing reference script " + hash));
        try {
            if (!hash.equalsIgnoreCase(script.getPolicyId()))
                throw new TxBuildException("Reference script hash mismatch for " + hash);
            int size = script.serializeScriptBody().length;
            if (size == 0)
                throw new TxBuildException("Empty reference script " + hash);
            if (availableV4 != null && script instanceof PlutusV4Script)
                availableV4.add(script.getPolicyId());
            return size;
        } catch (CborSerializationException e) {
            throw new TxBuildException("Cannot size reference script " + hash, e);
        }
    }
}
