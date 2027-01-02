package com.bloxbean.cardano.client.txflow.exec;

import com.bloxbean.cardano.client.api.UtxoSupplier;
import com.bloxbean.cardano.client.api.common.OrderEnum;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.backend.api.BackendService;
import com.bloxbean.cardano.client.quicktx.intent.CollectFromIntent;
import com.bloxbean.cardano.client.quicktx.intent.ScriptCollectFromIntent;
import com.bloxbean.cardano.client.quicktx.serialization.TxPlan;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.txflow.FlowStep;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * One step's view of earlier signed effects. Freeze the prefix before recording this step:
 * BATCH rechecks it after all later steps have already been built. Only explicit funding
 * and fixed inputs may introduce pending outputs into address-based selection.
 */
final class PendingBatchInputs implements UtxoSupplier {
    private final UtxoSupplier base;
    private final FlowExecutionContext context;
    private final Set<TransactionInput> reserved;
    private final Map<TransactionInput, Utxo> earlier = new LinkedHashMap<>();
    private final Map<String, String> producers = new HashMap<>();
    private final Set<TransactionInput> eligible = new HashSet<>();
    private final Set<String> included = new HashSet<>();
    private final Map<String, Integer> skippedPages = new HashMap<>();

    PendingBatchInputs(UtxoSupplier base, FlowExecutionContext context, FlowStep step) {
        this.base = base;
        this.context = context;
        reserved = Set.copyOf(context.unavailableInputs());
        // Stable order matters when the signed candidate is rechecked before submission.
        var results = context.getAllStepResults().entrySet().stream().sorted(Map.Entry.comparingByKey()).toList();
        for (var entry : results) {
            var result = entry.getValue();
            if (!result.isSuccessful()) continue;
            for (var output : result.getOutputUtxos()) {
                var input = ref(output);
                if (reserved.contains(input)) continue;
                if (earlier.put(input, output) != null)
                    throw new FlowExecutionException("Ambiguous pending output " + input);
                producers.put(output.getTxHash(), result.getTransactionHash());
            }
        }
        for (var dependency : step.getDependencies())
            dependency.resolveUtxos(context).forEach(output -> eligible.add(ref(output)));
        for (String id : step.getFundingFrom())
            context.getStepOutputs(id).forEach(output -> eligible.add(ref(output)));
    }

    void includeFixedInputs(TxPlan resolved) {
        for (var tx : resolved.getTxs()) {
            for (var intent : tx.getIntentions()) {
                var refs = intent instanceof CollectFromIntent collect ? collect.getUtxoRefs()
                        : intent instanceof ScriptCollectFromIntent script ? script.getUtxoRefs() : null;
                if (refs != null)
                    for (var ref : refs)
                        eligible.add(new TransactionInput(ref.getTxHash(), ref.asIntOutputIndex()));
            }
        }
    }

    // A child ID belongs to its parent's inclusion. Once included, only current chain UTxOs count.
    void refresh(BackendService backend) {
        var checked = new HashSet<String>();
        for (var input : eligible) {
            if (!earlier.containsKey(input)) continue;
            String parent = producers.get(input.getTransactionId());
            if (checked.add(parent) && context.producerIncluded(backend, parent)) included.add(parent);
        }
    }

    private static TransactionInput ref(Utxo output) {
        return new TransactionInput(output.getTxHash(), output.getOutputIndex());
    }

    private boolean pending(TransactionInput input) {
        return eligible.contains(input) && earlier.containsKey(input)
                && !included.contains(producers.get(input.getTransactionId()));
    }

    @Override
    public Optional<Utxo> getTxOutput(String hash, int index) {
        var input = new TransactionInput(hash, index);
        if (reserved.contains(input)) return Optional.empty();
        if (pending(input)) return Optional.of(earlier.get(input));
        return base.getTxOutput(hash, index);
    }

    @Override
    public List<Utxo> getPage(String address, Integer count, Integer page, OrderEnum order) {
        // QuickTx verifies a reference by paging its exact address. Keep pending pages separate
        // so even a full backend page cannot truncate or repeat a predicted output.
        var pending = earlier.entrySet().stream().filter(e -> address.equals(e.getValue().getAddress())
                && pending(e.getKey())).map(Map.Entry::getValue).toList();
        if (page == 0) skippedPages.remove(address);
        int start = page * count;
        if (start < pending.size())
            return pending.subList(start, Math.min(start + count, pending.size()));
        int offset = page - (pending.size() + count - 1) / count;
        for (int skipped = skippedPages.getOrDefault(address, 0); offset + skipped < 100; skipped++) {
            var live = base.getPage(address, count, offset + skipped, order);
            if (live == null || live.size() > count)
                throw new FlowExecutionException("Invalid predecessor address page");
            if (live.isEmpty()) return List.of();
            var available = new ArrayList<Utxo>();
            for (var output : live) {
                var input = ref(output);
                if (!reserved.contains(input) && !pending(input))
                    available.add(output);
            }
            if (!available.isEmpty()) {
                skippedPages.put(address, skipped);
                return available;
            }
        }
        throw new FlowExecutionException("Cannot establish pending input availability within the page limit");
    }
}
