package com.bloxbean.cardano.client.txflow.exec;

import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.api.UtxoSupplier;
import com.bloxbean.cardano.client.api.common.OrderEnum;
import com.bloxbean.cardano.client.api.exception.ApiException;
import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.backend.api.BackendService;
import com.bloxbean.cardano.client.backend.api.DefaultUtxoSupplier;
import com.bloxbean.cardano.client.quicktx.BatchContext;
import com.bloxbean.cardano.client.quicktx.serialization.TxPlan;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawInput;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.spec.SignedSubTx;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.util.TransactionUtil;
import com.bloxbean.cardano.client.txflow.store.SignedPayload;
import com.bloxbean.cardano.client.txflow.store.SignedPayloadResolver;
import com.bloxbean.cardano.client.txflow.store.SignedPayloadVerifier;
import com.bloxbean.cardano.client.util.HexUtil;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;

/**
 * Recover an application-submitted batch by its exact signed identity. Confirmation is
 * checked afresh for each dependent plan. Absence does not authorize a resubmission.
 */
public final class BatchSnapshot {
    private static final int MAX_OUTPUT_PAGES = 100;

    public enum Outcome { UNOBSERVED, CONFIRMED, PHASE_TWO_FAILED }

    private final SignedPayload.InlineCbor payload;
    private final RawTx parent;
    private final List<SignedSubTx> children;

    private BatchSnapshot(byte[] bytes) {
        parent = RawTx.of(bytes);
        if (parent.span().length() != bytes.length || parent.vkeyWitnesses().isEmpty())
            throw new IllegalArgumentException("Expected one signed batch");
        payload = new SignedPayload.InlineCbor(bytes, SignedPayloadVerifier.sha256(bytes), TransactionUtil.getTxHash(bytes));
        children = parent.body(Era.Dijkstra).subTransactions().stream()
                .map(tx -> SignedSubTx.fromCbor(tx.span().bytes())).toList();
        if (children.isEmpty() || children.stream().map(SignedSubTx::getTxId).distinct().count() != children.size())
            throw new IllegalArgumentException("Expected distinct signed children");
    }

    /** Capture bytes returned by BatchContext before submitting them. */
    public static BatchSnapshot capture(byte[] signed) {
        return new BatchSnapshot(signed.clone());
    }

    public static BatchSnapshot recover(SignedPayload payload, SignedPayloadResolver resolver) {
        return new BatchSnapshot(SignedPayloadVerifier.resolveAndVerify(payload, resolver));
    }

    public SignedPayload.InlineCbor payload() {
        return payload;
    }

    public List<SignedSubTx> children() {
        return children;
    }

    public OptionalLong validFrom() {
        return parent.body(Era.Dijkstra).validityStart();
    }

    public OptionalLong validTo() {
        return parent.body(Era.Dijkstra).ttl();
    }

    /** References to reserve together while the submission outcome is uncertain. */
    public List<TransactionInput> reservations() {
        var result = new ArrayList<>(spends());
        result.addAll(collateral());
        return List.copyOf(result);
    }

    List<TransactionInput> spends() {
        var result = new ArrayList<TransactionInput>();
        for (var child : children)
            result.addAll(child.getInputs());
        parent.body(Era.Dijkstra).inputs().forEach(input -> result.add(reference(input)));
        return List.copyOf(result);
    }

    List<TransactionInput> collateral() {
        return parent.body(Era.Dijkstra).collateral().orElse(List.of()).stream().map(BatchSnapshot::reference).toList();
    }

    private static TransactionInput reference(RawInput input) {
        return new TransactionInput(HexUtil.encodeHexString(input.transactionId()), input.index());
    }

    // The parent and each child have separate output index spaces. Read directly
    // from the signed bytes so an alternate encoding cannot change a child ID.
    List<Utxo> outputs() {
        List<Utxo> result = new ArrayList<>();
        appendOutputs(result, parent, payload.transactionHash());
        children.forEach(child -> appendOutputs(result, RawTx.of(child.toCbor()), child.getTxId()));
        return List.copyOf(result);
    }

    private static void appendOutputs(List<Utxo> result, RawTx body, String hash) {
        int index = 0;
        for (var output : body.outputs()) {
            var amount = output.amount().orElseThrow();
            var amounts = new ArrayList<Amount>();
            amounts.add(Amount.lovelace(amount.coin()));
            for (var policy : amount.multiAssets()) {
                var id = HexUtil.encodeHexString(policy.policyId());
                for (var asset : policy.assets())
                    amounts.add(new Amount(id + HexUtil.encodeHexString(asset.name()), asset.quantity()));
            }
            result.add(Utxo.builder().txHash(hash).outputIndex(index++)
                    .address(new Address(output.addressBytes().orElseThrow()).toBech32())
                    .amount(amounts).referenceScriptHash(output.scriptRef()
                            .map(script -> HexUtil.encodeHexString(script.hash())).orElse(null)).build());
        }
    }

    public Outcome observe(BackendService backend) throws ApiException {
        return observe(backend, payload.transactionHash());
    }

    static Outcome observe(BackendService backend, String hash) throws ApiException {
        var result = backend.getTransactionService().getTransaction(hash);
        if (result.code() == 404)
            return Outcome.UNOBSERVED;
        var tx = result.getValue();
        if (!result.isSuccessful() || tx == null || !hash.equals(tx.getHash())
                || tx.getBlock() == null || tx.getBlock().isBlank() || tx.getValidContract() == null)
            throw new FlowExecutionException("Cannot establish the outcome of " + hash);
        return tx.getValidContract() ? Outcome.CONFIRMED : Outcome.PHASE_TWO_FAILED;
    }

    /**
     * Explicit application approval after reconciling an uncertain or rolled-back submission.
     * Returns only the original bytes. Neither signs nor submits. A 404 alone is insufficient.
     */
    public byte[] reauthorize(BackendService backend, BatchContext approval) throws ApiException {
        if (observe(backend) != Outcome.UNOBSERVED)
            throw new FlowExecutionException("Cannot replay an included batch");
        var bytes = payload.cbor();
        approval.currentSlot(currentSlot(backend)).verifyForResubmission(bytes);
        return bytes;
    }

    static long currentSlot(BackendService backend) throws ApiException {
        var tip = backend.getBlockService().getLatestBlock();
        if (!tip.isSuccessful() || tip.getValue() == null || tip.getValue().getSlot() < 0)
            throw new FlowExecutionException("Cannot establish current slot");
        return tip.getValue().getSlot();
    }

    /** Reconcile the consumed inputs for a confirmed success or phase-two failure. */
    public List<TransactionInput> consumedInputs(BackendService backend) throws ApiException {
        return switch (observe(backend)) {
            case CONFIRMED -> spends();
            case PHASE_TWO_FAILED -> collateral();
            case UNOBSERVED -> throw new FlowExecutionException("Batch has no confirmed outcome");
        };
    }

    /**
     * Bind named outputs from a confirmed batch into a fresh plan. The transaction ID in
     * each binding selects the parent or an exact child, and the index is local to that body.
     */
    public TxPlan materialize(String stepId, Map<String, TransactionInput> bindings, TxPlan next,
                              BackendService backend) throws ApiException {
        if (observe(backend) != Outcome.CONFIRMED)
            throw new FlowExecutionException("Normal batch outputs are unavailable");
        var bodies = new HashMap<String, RawTx>();
        bodies.put(payload.transactionHash(), parent);
        children.forEach(child -> bodies.put(child.getTxId(), RawTx.of(child.toCbor())));
        var supplier = new DefaultUtxoSupplier(backend.getUtxoService());
        var outputs = new HashMap<String, Utxo>();
        for (var entry : bindings.entrySet()) {
            var ref = entry.getValue();
            var body = bodies.get(ref.getTransactionId());
            int index = ref.getIndex();
            if (body == null || index < 0 || index >= body.outputs().size())
                throw new FlowExecutionException("Output is not part of the signed batch");
            var output = body.outputs().get(index);
            String address = new Address(output.addressBytes().orElseThrow()).toBech32();
            outputs.put(entry.getKey(), findLive(supplier, address, ref));
        }
        return FlowExecutionContext.materializeConfirmed(stepId, outputs, next);
    }

    static Utxo findLive(UtxoSupplier supplier, String address, TransactionInput ref) {
        var seen = new HashSet<TransactionInput>();
        for (int page = 0; page < MAX_OUTPUT_PAGES; page++) {
            var items = supplier.getPage(address, UtxoSupplier.DEFAULT_NR_OF_ITEMS_TO_FETCH, page, OrderEnum.asc);
            if (items == null || items.isEmpty())
                throw new FlowExecutionException("Batch output is missing or spent");
            if (items.size() > UtxoSupplier.DEFAULT_NR_OF_ITEMS_TO_FETCH)
                throw new FlowExecutionException("Oversized address page");
            for (var item : items) {
                var input = new TransactionInput(item.getTxHash(), item.getOutputIndex());
                if (!address.equals(item.getAddress()) || !seen.add(input))
                    throw new FlowExecutionException("Inconsistent address page");
                if (ref.equals(input))
                    return item;
            }
        }
        throw new FlowExecutionException("Cannot verify batch output within the page limit");
    }
}
