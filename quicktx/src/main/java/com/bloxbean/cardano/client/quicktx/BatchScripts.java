package com.bloxbean.cardano.client.quicktx;

import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.api.util.CostModelUtil;
import com.bloxbean.cardano.client.exception.CborDeserializationException;
import com.bloxbean.cardano.client.exception.CborSerializationException;
import com.bloxbean.cardano.client.function.exception.TxBuildException;
import com.bloxbean.cardano.client.plutus.blueprint.model.PlutusVersion;
import com.bloxbean.cardano.client.plutus.spec.CostMdls;
import com.bloxbean.cardano.client.plutus.spec.ExUnits;
import com.bloxbean.cardano.client.plutus.spec.Language;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusV4Script;
import com.bloxbean.cardano.client.plutus.spec.RedeemerTag;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.util.HexUtil;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.RoundingMode;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** Plutus execution budgets scoped to the signed body and ledger pointer. Never replace a participant's signed budget. */
final class BatchScripts {
    record Guard(PlutusV4Script script, PlutusData redeemer, long memory, long steps) {
        Guard {
            if (script == null || redeemer == null || memory <= 0 || steps <= 0)
                throw new IllegalArgumentException("Expected a V4 guard, redeemer and positive budget");
            script = PlutusV4Script.builder().cborHex(script.getCborHex()).build();
            try {
                redeemer = PlutusData.deserialize(redeemer.serializeToBytes());
            } catch (CborDeserializationException e) {
                throw new TxBuildException("Invalid guard redeemer", e);
            }
        }
    }

    private record Pointer(Integer child, RedeemerTag tag, long index) {}

    private final Map<Pointer, ExUnits> budgets = new HashMap<>();
    private BigInteger memory = BigInteger.ZERO;
    private BigInteger steps = BigInteger.ZERO;
    private final ProtocolParams params;

    BatchScripts(ProtocolParams params) {
        this.params = params;
    }

    static CostMdls models(ProtocolParams params) {
        return models(params, null);
    }

    static CostMdls models(ProtocolParams params, ParentTerms.Mint mint) {
        var models = new CostMdls();
        var language = mint != null && mint.version() == PlutusVersion.v3 ? Language.PLUTUS_V3 : Language.PLUTUS_V4;
        models.add(CostModelUtil.getCostModelFromProtocolParams(params, language)
                .orElseThrow(() -> new TxBuildException("Missing cost model for " + language)));
        return models;
    }

    private final Set<String> availableScripts = new HashSet<>();
    private final Set<String> requiredScripts = new HashSet<>();

    static final Comparator<TransactionInput> INPUT_ORDER = Comparator.comparing(TransactionInput::getTransactionId)
            .thenComparingInt(TransactionInput::getIndex);

    void check(int child, RawTx raw, Set<Utxo> inputs, Set<String> referenceScripts) {
        var body = raw.body(Era.Dijkstra);
        var purposes = new HashMap<Pointer, String>();
        var policies = body.mint().stream().map(policy -> HexUtil.encodeHexString(policy.policyId())).sorted().toList();
        for (int i = 0; i < policies.size(); i++)
            purposes.put(new Pointer(child, RedeemerTag.Mint, i), policies.get(i));
        var sorted = sortedInputs(raw);
        for (var utxo : inputs) {
            var address = new Address(utxo.getAddress());
            if (!address.isScriptHashInPaymentPart())
                continue;
            int index = sorted.indexOf(BatchUtxos.input(utxo));
            if (index < 0 || utxo.getInlineDatum() == null)
                throw new TxBuildException("Expected a V4 spend with inline datum");
            purposes.put(new Pointer(child, RedeemerTag.Spend, index),
                    HexUtil.encodeHexString(address.getPaymentCredentialHash().orElseThrow()));
        }
        availableScripts.addAll(referenceScripts);
        for (var output : raw.outputs())
            output.scriptRef().filter(script -> script.type() == 4)
                    .ifPresent(script -> availableScripts.add(HexUtil.encodeHexString(script.hash())));
        for (var script : raw.witnessSet(Era.Dijkstra).plutusV4Scripts().orElse(List.of())) {
            String hash = HexUtil.encodeHexString(script.hash());
            if (!purposes.containsValue(hash))
                throw new TxBuildException("Script witness does not match child purpose");
            availableScripts.add(hash);
        }
        requiredScripts.addAll(purposes.values());
        for (var redeemer : raw.redeemers()) {
            var pointer = new Pointer(child, RedeemerTag.fromValue(redeemer.tag()), redeemer.index());
            if (purposes.remove(pointer) == null)
                throw new TxBuildException("Unexpected or duplicate V4 redeemer pointer");
            charge(pointer, new ExUnits(redeemer.units().mem(), redeemer.units().steps()));
        }
        if (!purposes.isEmpty())
            throw new TxBuildException("Missing V4 redeemer");
        if (!raw.redeemers().isEmpty())
            verifyIntegrity(raw, null);
    }

    void approveGuard(BatchBalance report, Guard guard) {
        try {
            String hash = guard == null ? null : guard.script().getPolicyId();
            if (!Objects.equals(hash, report.requiredTopLevelScript()))
                throw new TxBuildException("Expected exact local script guard approval");
        } catch (CborSerializationException e) {
            throw new TxBuildException("Cannot hash script guard", e);
        }
        if (guard != null)
            charge(new Pointer(null, RedeemerTag.Guarding, report.requiredTopLevelKey() == null ? 0 : 1),
                    new ExUnits(BigInteger.valueOf(guard.memory()), BigInteger.valueOf(guard.steps())));
    }

    void approveParent(BatchBalance report, ParentTerms terms) {
        for (var spend : terms.spends())
            reserve(spend.units());
        var mint = terms.mint();
        if (mint == null)
            return;
        if (mint.version() == PlutusVersion.v3 && (report.requiredTopLevelScript() != null || !terms.spends().isEmpty()))
            throw new TxBuildException("Cannot mix V3 and V4 in a parent");
        if (mint.version() == PlutusVersion.v3 && !report.aggregate().equals(SubTxDelta.ZERO))
            throw new TxBuildException("A V3 parent must balance independently");
        charge(new Pointer(null, RedeemerTag.Mint, 0),
                new ExUnits(BigInteger.valueOf(mint.memory()), BigInteger.valueOf(mint.steps())));
    }

    void requireScripts() {
        if (!availableScripts.containsAll(requiredScripts))
            throw new TxBuildException("Missing V4 witness or verified reference script");
    }

    void verifyIntegrity(RawTx raw, ParentTerms.Mint mint) {
        var hash = raw.scriptDataHash(Era.Dijkstra, models(params, mint).getLanguageViewEncoding()).orElseThrow();
        if (!Arrays.equals(hash, raw.body(Era.Dijkstra).scriptDataHash().orElseThrow()))
            throw new TxBuildException("Invalid script integrity hash");
    }

    private static List<TransactionInput> sortedInputs(RawTx raw) {
        return raw.body(Era.Dijkstra).inputs().stream()
                .map(input -> new TransactionInput(HexUtil.encodeHexString(input.transactionId()), input.index()))
                .sorted(INPUT_ORDER).toList();
    }

    // Parent spending indices become final only after sponsor input selection.
    void bindSpends(RawTx raw, ParentTerms terms) {
        var inputs = sortedInputs(raw);
        for (var spend : terms.spends()) {
            int index = inputs.indexOf(spend.input());
            if (index < 0 || budgets.put(new Pointer(null, RedeemerTag.Spend, index), spend.units()) != null)
                throw new TxBuildException("Missing or duplicate parent spend");
        }
    }

    private void charge(Pointer pointer, ExUnits units) {
        reserve(units);
        if (budgets.put(pointer, units) != null)
            throw new TxBuildException("Duplicate execution budget");
    }

    private void reserve(ExUnits units) {
        memory = memory.add(units.getMem());
        steps = steps.add(units.getSteps());
        if (params.getMaxTxExMem() == null || params.getMaxTxExSteps() == null)
            throw new TxBuildException("Missing aggregate execution limits");
        if (units.getMem().signum() <= 0 || units.getSteps().signum() <= 0
                || memory.compareTo(new BigInteger(params.getMaxTxExMem())) > 0
                || steps.compareTo(new BigInteger(params.getMaxTxExSteps())) > 0)
            throw new TxBuildException("Invalid or excessive aggregate execution budget");
    }

    boolean required() {
        return memory.signum() > 0;
    }

    BigInteger fee() {
        if (!required())
            return BigInteger.ZERO;
        if (params.getPriceMem() == null || params.getPriceStep() == null
                || params.getPriceMem().signum() < 0 || params.getPriceStep().signum() < 0)
            throw new TxBuildException("Missing or invalid execution prices");
        return params.getPriceMem().multiply(new BigDecimal(memory))
                .add(params.getPriceStep().multiply(new BigDecimal(steps))).setScale(0, RoundingMode.CEILING).toBigIntegerExact();
    }

    void evaluate(BatchEvaluator evaluator, byte[] bytes) {
        if (!required())
            return;
        if (evaluator == null)
            throw new TxBuildException("A batch evaluator is required");
        var remaining = new HashMap<>(budgets);
        var results = evaluator.evaluate(bytes.clone());
        if (results == null)
            throw new TxBuildException("Missing batch evaluation");
        for (var result : results) {
            if (result == null)
                throw new TxBuildException("Missing batch evaluation result");
            var budget = remaining.remove(new Pointer(result.childIndex(), result.tag(), result.index()));
            if (budget == null || result.memory() < 0 || result.steps() < 0
                    || budget.getMem().compareTo(BigInteger.valueOf(result.memory())) < 0
                    || budget.getSteps().compareTo(BigInteger.valueOf(result.steps())) < 0)
                throw new TxBuildException("Unexpected, duplicate or over-budget evaluation result");
        }
        if (!remaining.isEmpty())
            throw new TxBuildException("Missing batch evaluation result");
    }
}
