package com.bloxbean.cardano.client.quicktx;

import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.api.MinAdaCalculator;
import com.bloxbean.cardano.client.api.ScriptSupplier;
import com.bloxbean.cardano.client.api.UtxoSupplier;
import com.bloxbean.cardano.client.api.common.OrderEnum;
import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.exception.CborSerializationException;
import com.bloxbean.cardano.client.function.TxBuilderContext;
import com.bloxbean.cardano.client.function.exception.TxBuildException;
import com.bloxbean.cardano.client.function.helper.ScriptDataHashCalculator;
import com.bloxbean.cardano.client.plutus.spec.ExUnits;
import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import com.bloxbean.cardano.client.plutus.spec.PlutusV4Script;
import com.bloxbean.cardano.client.plutus.spec.Redeemer;
import com.bloxbean.cardano.client.plutus.spec.RedeemerTag;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.spec.SignedSubTx;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.spec.Value;
import com.bloxbean.cardano.client.transaction.util.TransactionBytes;
import com.bloxbean.cardano.client.util.HexUtil;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Set;

/** A single fee payer, one key witness, and at most one generated change output. */
final class SponsorBalance {
    private static final int MAX_PASSES = 16;
    private final BatchUtxos available;
    private final ProtocolParams params;
    private final ScriptSupplier scripts;
    private final String payer;
    private final BigInteger limit;
    private final List<SignedSubTx> children;
    private final TxBuilderContext context;
    private final Transaction parent = new Transaction();
    private Value funds = Value.fromCoin(BigInteger.ZERO);
    private long scriptBytes;
    private BigInteger executionFee = BigInteger.ZERO;
    private BigInteger collateral;
    private List<TransactionOutput> payments;
    private final List<Redeemer> fixedRedeemers = new ArrayList<>();
    private List<ParentTerms.Spend> spends;

    SponsorBalance(BatchUtxos available, ProtocolParams params, ScriptSupplier scripts, String payer,
                   BigInteger limit, List<SignedSubTx> children) {
        this.available = available;
        this.params = params;
        this.scripts = scripts;
        this.payer = payer;
        this.limit = limit;
        this.children = children;
        context = TxBuilderContext.init(available, params).mergeOutputs(false).withSerializationEra(Era.Dijkstra);
    }

    private void attachScripts(BatchBalance report, BatchScripts.Guard guard, ParentTerms terms) {
        var credentials = new ArrayList<Credential>();
        var validators = new LinkedHashMap<String, PlutusV4Script>();
        if (report.requiredTopLevelKey() != null)
            credentials.add(Credential.fromKey(report.requiredTopLevelKey()));
        if (guard != null) {
            var units = new ExUnits(BigInteger.valueOf(guard.memory()), BigInteger.valueOf(guard.steps()));
            fixedRedeemers.add(new Redeemer(RedeemerTag.Guarding, BigInteger.valueOf(credentials.size()), guard.redeemer(), units));
            credentials.add(Credential.fromScript(report.requiredTopLevelScript()));
            validators.put(report.requiredTopLevelScript(), guard.script());
        }
        if (!credentials.isEmpty())
            parent.getBody().setGuards(credentials);

        var mint = terms.mint();
        if (mint != null) {
            parent.getBody().setMint(mint.value().getMultiAssets());
            var units = new ExUnits(BigInteger.valueOf(mint.memory()), BigInteger.valueOf(mint.steps()));
            fixedRedeemers.add(new Redeemer(RedeemerTag.Mint, BigInteger.ZERO, ParentTerms.redeemer(mint.redeemerHex()), units));
            var script = mint.script();
            if (script instanceof PlutusV3Script v3)
                parent.getWitnessSet().setPlutusV3Scripts(List.of(v3));
            else
                validators.put(mint.policy(), (PlutusV4Script) script);
        }
        spends = terms.spends();
        for (var spend : spends)
            validators.put(spend.hash(), spend.script());
        if (!validators.isEmpty())
            parent.getWitnessSet().setPlutusV4Scripts(List.copyOf(validators.values()));
        if (!fixedRedeemers.isEmpty() || !spends.isEmpty())
            context.withCostMdls(BatchScripts.models(params, mint));
    }

    private void updateRedeemers() {
        if (fixedRedeemers.isEmpty() && spends.isEmpty())
            return;
        var redeemers = new ArrayList<>(fixedRedeemers);
        var inputs = parent.getBody().getInputs().stream().sorted(BatchScripts.INPUT_ORDER).toList();
        for (var spend : spends) {
            redeemers.add(new Redeemer(RedeemerTag.Spend, BigInteger.valueOf(inputs.indexOf(spend.input())),
                    ParentTerms.redeemer(spend.redeemerHex()), spend.units()));
        }
        parent.getWitnessSet().setRedeemers(redeemers);
        ScriptDataHashCalculator.calculateScriptDataHash(context, parent);
    }

    // Reserve a separate plain ADA input. The entire input is at risk and must fit the local cap.
    void prepareScripts(BigInteger fee, BigInteger limit, Set<Utxo> reserved, List<TransactionInput> fixed) {
        if (params.getMaxCollateralInputs() == null || params.getMaxCollateralInputs() < 1
                || params.getCollateralPercent() == null || params.getCollateralPercent().signum() <= 0)
            throw new TxBuildException("Invalid collateral parameters");
        executionFee = fee;
        // Prefer the smallest input covering even the approved fee ceiling. If none
        // does, try the largest allowed input and check against the actual fee below.
        var target = new BigDecimal(this.limit).multiply(params.getCollateralPercent()).movePointLeft(2);
        Utxo candidate = null;
        for (int page = 0; ; page++) {
            var entries = available.getPage(payer, UtxoSupplier.DEFAULT_NR_OF_ITEMS_TO_FETCH, page, OrderEnum.asc);
            if (entries.isEmpty())
                break;
            for (var utxo : entries) {
                if (reserved.contains(utxo) || children.stream().anyMatch(c -> c.getTxId().equals(utxo.getTxHash()))
                        || fixed.contains(BatchUtxos.input(utxo))
                        || utxo.getAmount().size() != 1 || utxo.getReferenceScriptHash() != null
                        || utxo.getDataHash() != null || utxo.getInlineDatum() != null)
                    continue;
                BatchUtxos.amounts(utxo);
                var value = utxo.toValue().getCoin();
                if (value.compareTo(limit) > 0)
                    continue;
                if (collateral == null || (new BigDecimal(collateral).compareTo(target) < 0
                        ? value.compareTo(collateral) > 0
                        : new BigDecimal(value).compareTo(target) >= 0 && value.compareTo(collateral) < 0)) {
                    candidate = utxo;
                    collateral = value;
                }
            }
        }
        if (candidate == null)
            throw new TxBuildException("No separate ADA input within maxCollateral");
        reserved.add(candidate);
        parent.getBody().setCollateral(List.of(BatchUtxos.input(candidate)));
    }

    TransactionBytes balance(BatchBalance report, ParentTerms terms, Set<Utxo> reserved,
                             long childScripts, Long scriptLimit, BatchScripts.Guard guard) {
        attachScripts(report, guard, terms);
        parent.getBody().setValidityStartInterval(report.validFrom());
        if (report.validTo() != null)
            parent.getBody().setTtl(report.validTo());
        scriptBytes = childScripts;
        var fixed = terms.inputs();
        payments = terms.outputs();
        funds = report.aggregate().toValue();
        if (terms.mint() != null)
            funds = funds.add(terms.mint().value());
        for (var output : payments)
            funds = funds.subtract(output.getValue());
        for (var spend : spends) {
            var utxo = available.resolve(spend.input());
            var address = new Address(utxo.getAddress());
            if (utxo.getInlineDatum() == null || !address.isScriptHashInPaymentPart()
                    || address.getNetwork().getNetworkId() != new Address(payer).getNetwork().getNetworkId()
                    || !spend.hash().equals(HexUtil.encodeHexString(address.getPaymentCredentialHash().orElseThrow())))
                throw new TxBuildException("Expected parent validator and inline datum for " + spend.input());
            addInput(utxo, reserved, false);
        }
        for (var input : fixed)
            addInput(available.resolve(input), reserved, true);

        var minAda = new MinAdaCalculator(params);
        BigInteger fee = BigInteger.valueOf(params.getMinFeeB());
        for (int pass = 0; pass < MAX_PASSES; pass++) {
            if (scriptBytes > 0 && (scriptLimit == null || scriptBytes > scriptLimit))
                throw new TxBuildException("Missing or exceeded maxRefScriptSizePerTx");
            if (fee.compareTo(limit) > 0)
                throw new TxBuildException("Batch fee exceeds maxFee");
            BigInteger coin = funds.getCoin();
            boolean needsInput = parent.getBody().getInputs().size() == spends.size();
            if (!needsInput && coin.signum() > 0 && SubTxDelta.fromValue(funds).quantities().size() == 1 && coin.compareTo(limit) <= 0) {
                var exact = encode(coin, null);
                if (coin.equals(minimumFee(exact)))
                    return exact;
            }

            var change = funds.subtract(Value.fromCoin(fee));
            var missing = new ArrayList<Amount>();
            SubTxDelta.fromValue(change).quantities().forEach((unit, quantity) -> {
                if (quantity.signum() < 0)
                    missing.add(new Amount(unit, quantity.negate()));
            });
            var output = new TransactionOutput(terms.destination(payer), change);
            if (missing.isEmpty()) {
                var shortfall = minAda.calculateMinAda(output).subtract(change.getCoin());
                if (needsInput || shortfall.signum() > 0)
                    missing.add(Amount.lovelace(shortfall.max(BigInteger.ONE)));
            }
            if (!missing.isEmpty()) {
                if (!fixed.isEmpty())
                    throw new TxBuildException("Fixed sponsor inputs cannot fund settlement, fee and minimum change");
                var selected = context.getUtxoSelectionStrategy().select(payer, missing, reserved);
                if (selected.isEmpty())
                    throw new TxBuildException("No sponsor input available");
                for (var utxo : selected)
                    addInput(utxo, reserved, true);
                continue;
            }
            var candidate = encode(fee, output);
            var minimum = minimumFee(candidate);
            if (minimum.compareTo(fee) <= 0)
                return candidate;
            fee = minimum;
        }
        throw new TxBuildException("Sponsor fee and change did not converge");
    }

    private void addInput(Utxo utxo, Set<Utxo> reserved, boolean payerInput) {
        if ((payerInput && !payer.equals(utxo.getAddress())) || children.stream().anyMatch(c -> c.getTxId().equals(utxo.getTxHash())))
            throw new TxBuildException("Invalid sponsor input " + BatchUtxos.input(utxo));
        if (!reserved.add(utxo))
            throw new TxBuildException("Conflicting sponsor input " + BatchUtxos.input(utxo));
        BatchUtxos.amounts(utxo);
        parent.getBody().getInputs().add(BatchUtxos.input(utxo));
        funds = funds.add(utxo.toValue());
        scriptBytes += BatchUtxos.scriptSize(utxo, scripts);
    }

    private TransactionBytes encode(BigInteger fee, TransactionOutput change) {
        if (collateral != null && new BigDecimal(collateral).movePointRight(2)
                .compareTo(params.getCollateralPercent().multiply(new BigDecimal(fee))) < 0)
            throw new TxBuildException("Insufficient collateral for final fee");
        updateRedeemers();
        parent.getBody().setFee(fee);
        var outputs = new ArrayList<>(payments);
        if (change != null)
            outputs.add(change);
        parent.getBody().setOutputs(outputs);
        try {
            return new TransactionBytes(parent.serialize(Era.Dijkstra)).withSignedSubTransactions(Era.Dijkstra, children);
        } catch (CborSerializationException e) {
            throw new TxBuildException("Cannot encode sponsored batch", e);
        }
    }

    private BigInteger minimumFee(TransactionBytes unsigned) {
        byte[] estimate = unsigned.withVkeyWitness(new byte[32], new byte[64]).getTxBytes();
        if (estimate.length > params.getMaxTxSize())
            throw new TxBuildException("Batch exceeds maximum transaction size");
        var fees = context.getFeeCalculationService();
        BigInteger fee = fees.calculateFee(estimate, params).add(executionFee);
        if (scriptBytes == 0)
            return fee;
        if (params.getMinFeeRefScriptCostPerByte() == null || params.getMinFeeRefScriptCostPerByte().signum() < 0
                || params.getRefScriptCostStride() == null || params.getRefScriptCostMultiplier() == null)
            throw new TxBuildException("Incomplete Dijkstra reference script fee parameters");
        return fee.add(fees.tierRefScriptFee(params.getRefScriptCostMultiplier(), params.getRefScriptCostStride(),
                params.getMinFeeRefScriptCostPerByte(), scriptBytes));
    }
}
