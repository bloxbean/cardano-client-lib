package com.bloxbean.cardano.client.quicktx;

import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.api.ScriptSupplier;
import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.crypto.config.CryptoConfiguration;
import com.bloxbean.cardano.client.function.exception.TxBuildException;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusV4Script;
import com.bloxbean.cardano.client.quicktx.serialization.TxPlan;
import com.bloxbean.cardano.client.quicktx.signing.SignerRegistry;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.raw.RawVkeyWitness;
import com.bloxbean.cardano.client.transaction.spec.SignedSubTx;
import com.bloxbean.cardano.client.transaction.raw.RawOutput;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.util.TransactionBytes;
import com.bloxbean.cardano.client.util.HexUtil;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

import static com.bloxbean.cardano.client.common.CardanoConstants.LOVELACE;

/**
 * Offline Dijkstra sponsorship and settlement of independently signed children.
 * Spending authority, payment routes and exposure limits come from the caller.
 */
public final class BatchContext {
    private final QuickTxBuilder builder;
    private final ScriptSupplier scripts;
    private final List<SignedSubTx> children;
    private final Set<String> childIds = new HashSet<>();
    private ParentTerms plannedParent;
    private ParentTerms parent;
    private SubTxDelta plannedSettlement;
    private SubTxDelta settlement = SubTxDelta.ZERO;
    private String payer;
    private String plannedGuard;
    private String approvedGuard;
    private BatchScripts.Guard scriptGuard;
    private String planPayer;
    private String planPayerRef;
    private SignerRegistry registry;
    private BigInteger localLimit;
    private BigInteger collateralLimit;
    private BigInteger plannedCollateralLimit;
    private BatchEvaluator evaluator;
    private BigInteger planLimit;
    private Long validFrom;
    private Long validTo;
    private long slot = -1;
    private Long maxRefScriptSizePerTx;
    private UnaryOperator<byte[]> signer;

    BatchContext(QuickTxBuilder builder, ScriptSupplier scripts, List<SignedSubTx> children) {
        if (children.isEmpty())
            throw new TxBuildException("At least one signed child is required");
        this.builder = builder;
        this.scripts = scripts;
        this.children = children;
        for (var child : children) {
            if (!childIds.add(child.getTxId()))
                throw new TxBuildException("Duplicate child " + child.getTxId());
        }
    }

    BatchContext applyPlan(TxPlan plan) {
        planPayer = plan.getFeePayer();
        planPayerRef = plan.getFeePayerRef();
        planLimit = plan.getMaxFee();
        plannedCollateralLimit = plan.getMaxCollateral();
        validFrom = plan.getValidFromSlot();
        validTo = plan.getValidToSlot();
        plannedSettlement = plan.getSettlement();
        plannedGuard = plan.getRequiredTopLevelKey();
        if (!plan.getTxs().isEmpty()) {
            plannedParent = ParentTerms.from((Tx) plan.getTxs().get(0), plan.getBudgetMemory(), plan.getBudgetSteps());
            if (plannedSettlement == null && plan.getBudgetMemory() == null && plannedParent.change() != null)
                throw new TxBuildException("Sponsor change must return to the fee payer");
        }
        return this;
    }

    /** Authorize the parent's exact net contribution independently of its fee. */
    public BatchContext settle(SubTxDelta expected) {
        settlement = Objects.requireNonNull(expected);
        return this;
    }

    /** Authorize the sponsor witness to act as the named top-level guard, in addition to signing payment inputs. */
    public BatchContext approveKeyGuard(String keyHash) {
        approvedGuard = Objects.requireNonNull(keyHash);
        return this;
    }

    /** Locally authorize the top-level validator, redeemer and execution budget. */
    public BatchContext approveScriptGuard(PlutusV4Script script, PlutusData redeemer, long memory, long steps) {
        scriptGuard = new BatchScripts.Guard(script, redeemer, memory, steps);
        return this;
    }

    public BatchContext maxCollateral(Amount max) {
        if (max == null || !LOVELACE.equals(max.getUnit()) || max.getQuantity().signum() <= 0)
            throw new IllegalArgumentException("Expected a positive collateral cap in lovelace");
        collateralLimit = max.getQuantity();
        return this;
    }

    public BatchContext withEvaluator(BatchEvaluator evaluator) {
        this.evaluator = Objects.requireNonNull(evaluator);
        return this;
    }

    /** Locally approve the parent inputs, explicit payments and change destination. */
    public BatchContext parent(Tx tx) {
        parent = ParentTerms.from(tx, null, null);
        return this;
    }

    /** Approve the exact parent spends, mint, payments, change and per-purpose execution budget. */
    public BatchContext parent(Tx tx, long memory, long steps) {
        parent = ParentTerms.from(tx, memory, steps);
        return this;
    }

    public BatchContext feePayer(String address) {
        payer = address;
        return this;
    }

    public BatchContext withSignerRegistry(SignerRegistry registry) {
        this.registry = registry;
        return this;
    }

    public BatchContext maxFee(Amount limit) {
        if (limit == null || !LOVELACE.equals(limit.getUnit()) || limit.getQuantity().signum() <= 0)
            throw new TxBuildException("maxFee must be positive lovelace");
        localLimit = limit.getQuantity();
        return this;
    }

    /**
     * Dijkstra protocol parameter 35, in bytes. Required only for inputs carrying scripts
     * until ProtocolParams exposes this value. Never inferred from the fee schedule.
     */
    public BatchContext maxRefScriptSizePerTx(long bytes) {
        if (bytes < 0 || bytes > 0xffff_ffffL)
            throw new TxBuildException("Invalid maximum reference script size");
        this.maxRefScriptSizePerTx = bytes;
        return this;
    }

    /** Supply the slot from the same local chain view as the UTxO supplier. */
    public BatchContext currentSlot(long slot) {
        this.slot = slot;
        return this;
    }

    /** A single payment key signs the frozen parent bytes. */
    public BatchContext withSigner(UnaryOperator<byte[]> signer) {
        this.signer = signer;
        return this;
    }

    /** Re-resolve the ordered children. Invalid, spent and conflicting references fail closed. */
    public BatchBalance analyzeBalance() {
        return inspect().report();
    }

    private record Inspection(BatchBalance report, ProtocolParams params, BatchUtxos available,
                              Set<Utxo> reserved, long scriptBytes, BatchScripts execution) {}

    private Inspection inspect() {
        if (payer == null || slot < 0)
            throw new TxBuildException("A local feePayer and currentSlot are required");
        if (planPayerRef != null) {
            Tx sender = new Tx();
            QuickTxBuilder.resolveSender(sender, planPayerRef, registry);
            checkPayer(sender.getFromAddress());
        }
        if (planPayer != null)
            checkPayer(planPayer);
        Address address = new Address(payer);
        paymentKey(address);
        List<SubTxDelta> deltas = new ArrayList<>();
        int network = address.getNetwork().getNetworkId();
        ProtocolParams params = builder.getProtocolParamsSupplier().getProtocolParams();
        checkParams(params);
        var available = new BatchUtxos(builder.getUtxoSupplier());
        var execution = new BatchScripts(params);
        Set<Utxo> reserved = new HashSet<>();
        long start = validFrom == null ? 0 : validFrom;
        Long end = validTo;
        long scriptBytes = 0;
        String guard = null;
        String requiredScript = null;
        long childBytes = 0;
        for (var child : children) {
            var bytes = child.toCbor();
            childBytes += bytes.length;
            if (childBytes > params.getMaxTxSize())
                throw new TxBuildException("Children exceed maximum transaction size");
            var raw = RawTx.of(bytes);
            var body = raw.body(Era.Dijkstra);
            for (var required : body.requiredTopLevelGuards()) {
                String hash = HexUtil.encodeHexString(required.credential().hash());
                if (required.credential().isScript()) {
                    if (requiredScript != null && !requiredScript.equals(hash))
                        throw new TxBuildException("Conflicting script guards");
                    requiredScript = hash;
                } else {
                    if (guard != null && !guard.equals(hash))
                        throw new TxBuildException("Conflicting key guards");
                    guard = hash;
                }
            }
            if (body.networkId().orElse(network) != network)
                throw new TxBuildException("Child network mismatch " + child.getTxId());
            if (body.validityStart().isPresent()) {
                long lower = body.validityStart().getAsLong();
                if (lower < 0)
                    throw new TxBuildException("Unsupported child start slot");
                start = Math.max(start, lower);
            }
            if (body.ttl().isPresent()) {
                long upper = body.ttl().getAsLong();
                end = end == null ? upper : Math.min(end, upper);
            }
            scriptBytes += verifyChild(child, raw, params, available, reserved, network, deltas, execution);
        }
        execution.requireScripts();
        if ((validFrom != null && validFrom < 0) || slot < start || (end != null && slot >= end))
            throw new TxBuildException("Current slot is outside the batch validity interval");

        var limit = planLimit == null ? localLimit : localLimit == null ? planLimit : localLimit.min(planLimit);
        var total = deltas.stream().reduce(SubTxDelta.ZERO, SubTxDelta::plus);
        return new Inspection(new BatchBalance(deltas, total, start, end, limit, guard, requiredScript), params, available, reserved, scriptBytes, execution);
    }

    /** Returns signed submission-format bytes for offline inspection. */
    public byte[] buildAndSign() {
        return build(signer);
    }

    /**
     * Recheck a previously signed batch against current local terms and live inputs without signing.
     * The caller must first reconcile the previous attempt and supply a fresh current slot.
     * Any change, including different input selection, requires a new parent signature.
     */
    public void verifyForResubmission(byte[] signed) {
        var original = signed.clone();
        build(ignored -> original);
    }

    private byte[] build(UnaryOperator<byte[]> sign) {
        if (payer == null || localLimit == null || sign == null || slot < 0)
            throw new TxBuildException("A local feePayer, maxFee, signer and currentSlot are required");
        var inspection = inspect();
        var report = inspection.report();
        if (!report.aggregate().plus(settlement).equals(SubTxDelta.ZERO)
                || (plannedSettlement != null && !plannedSettlement.equals(settlement)))
            throw new TxBuildException("Unbalanced batch: expected exact local settlement approval");
        var address = new Address(payer);
        var key = paymentKey(address);
        if ((plannedGuard != null && !plannedGuard.equals(report.requiredTopLevelKey()))
                || !Objects.equals(report.requiredTopLevelKey(), approvedGuard)
                || (approvedGuard != null && !approvedGuard.equals(key)))
            throw new TxBuildException("Expected exact local approval of the fee payer key guard");
        var terms = approvedParent();
        var reserved = inspection.reserved();
        var execution = inspection.execution();
        execution.approveGuard(report, scriptGuard);
        execution.approveParent(report, terms);
        if (execution.required() && (collateralLimit == null || evaluator == null))
            throw new TxBuildException("Plutus requires a local maxCollateral and batch evaluator");
        var sponsor = new SponsorBalance(inspection.available(), inspection.params(), scripts, payer, report.maxFee(), children);
        if (execution.required())
            sponsor.prepareScripts(execution.fee(), plannedCollateralLimit == null ? collateralLimit
                    : collateralLimit.min(plannedCollateralLimit), reserved, terms.inputs());
        var childSpends = Set.copyOf(reserved);
        var unsigned = sponsor.balance(report, terms, reserved, inspection.scriptBytes(),
                maxRefScriptSizePerTx, scriptGuard);
        verifySponsor(unsigned, reserved, childSpends, address, report, inspection.params(), terms);
        if (scriptGuard != null || terms.mint() != null || !terms.spends().isEmpty()) {
            var raw = RawTx.of(unsigned.getTxBytes());
            execution.bindSpends(raw, terms);
            execution.verifyIntegrity(raw, terms.mint());
        }
        execution.evaluate(evaluator, unsigned.getTxBytes());
        // Re-read the live address pages after selection, immediately before releasing the body to a signer.
        var latest = new BatchUtxos(builder.getUtxoSupplier());
        for (Utxo input : reserved)
            latest.verify(input);
        for (Utxo ref : inspection.available().references())
            latest.verify(ref);
        byte[] signed = sign.apply(unsigned.getTxBytes()).clone();
        verifyParent(unsigned, signed, key);
        return signed;
    }

    private ParentTerms approvedParent() {
        if (plannedParent != null && plannedParent.sender() != null)
            checkPayer(plannedParent.sender());
        if (parent != null && parent.sender() != null)
            checkPayer(parent.sender());
        if (plannedParent != null) {
            if (parent == null) {
                if (plannedParent.mint() != null || !plannedParent.spends().isEmpty())
                    throw new TxBuildException("Parent scripts require local approval");
                if (!plannedParent.outputs().isEmpty() || !plannedParent.destination(payer).equals(payer))
                    throw new TxBuildException("Parent payments and change require local approval");
                return plannedParent;
            }
            if (!Objects.equals(plannedParent.mint(), parent.mint())
                    || !plannedParent.spends().equals(parent.spends())
                    || !plannedParent.outputs().equals(parent.outputs())
                    || !plannedParent.destination(payer).equals(parent.destination(payer))
                    || !plannedParent.inputs().equals(parent.inputs()))
                throw new TxBuildException("Parent differs from locally approved inputs, payments or change");
        }
        return parent == null ? new ParentTerms(payer, payer, List.of(), List.of(), null, List.of()) : parent;
    }

    private void checkPayer(String expected) {
        if (!payer.equals(expected))
            throw new TxBuildException("Plan fee payer differs from local authorization");
    }

    private static void checkParams(ProtocolParams params) {
        if (params == null || params.getProtocolMajorVer() == null || params.getProtocolMajorVer() < 12)
            throw new TxBuildException("Dijkstra protocol parameters are required");
        if (params.getMinFeeA() == null || params.getMinFeeA() < 0
                || params.getMinFeeB() == null || params.getMinFeeB() < 0
                || params.getMaxTxSize() == null || params.getMaxTxSize() <= 0
                || (long) params.getMaxTxSize() * params.getMinFeeA() + params.getMinFeeB() > Integer.MAX_VALUE
                || params.getMaxValSize() == null || Integer.parseInt(params.getMaxValSize()) <= 0
                || params.getCoinsPerUtxoSize() == null || new BigInteger(params.getCoinsPerUtxoSize()).signum() <= 0)
            throw new TxBuildException("Incomplete Dijkstra fee or size parameters");
    }

    private long verifyChild(SignedSubTx child, RawTx raw, ProtocolParams params, BatchUtxos available,
                             Set<Utxo> reserved, int network, List<SubTxDelta> deltas, BatchScripts execution) {
        long scriptBytes = 0;
        var balance = new HashMap<String, BigInteger>();
        Set<Utxo> inputs = new HashSet<>();
        var references = new HashSet<String>();
        for (var input : raw.body(Era.Dijkstra).inputs()) {
            String hash = HexUtil.encodeHexString(input.transactionId());
            if (childIds.contains(hash))
                throw new TxBuildException("Cannot spend an output created in the same batch");
            Utxo utxo = available.resolve(new TransactionInput(hash, input.index()));
            if (!reserved.add(utxo))
                throw new TxBuildException("Conflicting spend in child " + child.getTxId());
            var address = new Address(utxo.getAddress());
            inputs.add(utxo);
            if (address.getNetwork().getNetworkId() != network
                    || (!address.isScriptHashInPaymentPart() && !child.getSignerHashes().contains(paymentKey(address))))
                throw new TxBuildException("Wrong network or missing payment witness in child " + child.getTxId());
            BatchUtxos.amounts(utxo).forEach((unit, amount) -> balance.merge(unit, amount, BigInteger::add));
            scriptBytes += BatchUtxos.scriptSize(utxo, scripts, references);
        }
        for (var input : raw.body(Era.Dijkstra).referenceInputs().orElse(List.of())) {
            String hash = HexUtil.encodeHexString(input.transactionId());
            if (childIds.contains(hash))
                throw new TxBuildException("Cannot reference an output created in the same batch");
            var ref = available.reference(new TransactionInput(hash, input.index()));
            if (inputs.contains(ref) || new Address(ref.getAddress()).getNetwork().getNetworkId() != network)
                throw new TxBuildException("Invalid child reference input");
            scriptBytes += BatchUtxos.scriptSize(ref, scripts, references);
        }
        execution.check(deltas.size(), raw, inputs, references);
        for (var policy : raw.body(Era.Dijkstra).mint()) {
            String id = HexUtil.encodeHexString(policy.policyId());
            for (var asset : policy.assets())
                balance.merge(id + HexUtil.encodeHexString(asset.name()), asset.quantity(), BigInteger::add);
        }
        var delta = verifyOutputs(raw, balance, params, network);
        if (!delta.equals(SubTxDelta.ZERO) && child.getValidTo().isEmpty())
            throw new TxBuildException("Nonzero orders require validTo in the signed child");
        deltas.add(delta);
        return scriptBytes;
    }

    // Check the actual encoded change independently of the builder's Value arithmetic.
    private static void verifySponsor(TransactionBytes unsigned, Set<Utxo> reserved, Set<Utxo> childSpends,
                                      Address payer, BatchBalance report, ProtocolParams params, ParentTerms terms) {
        var raw = RawTx.of(unsigned.getTxBytes());
        var body = raw.body(Era.Dijkstra);
        var fee = body.fee().orElseThrow();
        if (fee.compareTo(report.maxFee()) > 0 || body.inputs().isEmpty())
            throw new TxBuildException("Invalid sponsor funding or fee");
        var balance = new HashMap<>(report.aggregate().quantities());
        if (terms.mint() != null)
            SubTxDelta.fromValue(terms.mint().value()).quantities()
                    .forEach((unit, quantity) -> balance.merge(unit, quantity, BigInteger::add));
        balance.merge(LOVELACE, fee.negate(), BigInteger::add);
        Set<TransactionInput> inputs = new HashSet<>();
        for (var utxo : reserved) {
            if (!childSpends.contains(utxo)) {
                inputs.add(BatchUtxos.input(utxo));
                BatchUtxos.amounts(utxo).forEach((unit, amount) -> balance.merge(unit, amount, BigInteger::add));
            }
        }
        for (var input : body.inputs()) {
            if (!inputs.remove(new TransactionInput(HexUtil.encodeHexString(input.transactionId()), input.index())))
                throw new TxBuildException("Unexpected sponsor input");
        }
        var outputs = raw.outputs();
        int count = terms.outputs().size();
        if (!inputs.isEmpty() || outputs.size() < count || outputs.size() > count + 1)
            throw new TxBuildException("Unexpected sponsor inputs or outputs");
        for (int i = 0; i < outputs.size(); i++) {
            var actual = outputs.get(i);
            var expected = i < count ? terms.outputs().get(i) : null;
            var destination = expected == null ? terms.destination(payer.toBech32()) : expected.getAddress();
            if (!Arrays.equals(actual.addressBytes().orElseThrow(), new Address(destination).getBytes())
                    || (expected != null && !SubTxDelta.fromValue(expected.getValue()).equals(outputValue(actual))))
                throw new TxBuildException("Unexpected parent payment or change");
        }
        if (!verifyOutputs(raw, balance, params, payer.getNetwork().getNetworkId()).equals(SubTxDelta.ZERO))
            throw new TxBuildException("Unbalanced parent settlement");
    }

    private static SubTxDelta verifyOutputs(RawTx raw, Map<String, BigInteger> balance, ProtocolParams params, int network) {
        for (var output : raw.outputs()) {
            var address = new Address(output.addressBytes().orElseThrow());
            if (address.getNetwork().getNetworkId() != network)
                throw new TxBuildException("Wrong output network in " + HexUtil.encodeHexString(raw.txId()));
            var value = output.amount().orElseThrow();
            // Imported outputs can have a different size from the model encoding.
            var minimum = new BigInteger(params.getCoinsPerUtxoSize()).multiply(BigInteger.valueOf(160L + output.span().length()));
            if (value.coin().bitLength() > 64 || value.coin().compareTo(minimum) < 0
                    || output.value().length() > Integer.parseInt(params.getMaxValSize()))
                throw new TxBuildException("Output violates minimum ADA or maximum value size");
            outputValue(output).quantities().forEach((unit, quantity) -> balance.merge(unit, quantity.negate(), BigInteger::add));
        }
        return new SubTxDelta(balance);
    }

    private static SubTxDelta outputValue(RawOutput output) {
        var value = output.amount().orElseThrow();
        var amounts = new HashMap<String, BigInteger>();
        amounts.put(LOVELACE, value.coin());
        for (var policy : value.multiAssets()) {
            String id = HexUtil.encodeHexString(policy.policyId());
            for (var asset : policy.assets()) {
                if (asset.quantity().signum() <= 0 || asset.quantity().bitLength() > 64
                        || amounts.put(id + HexUtil.encodeHexString(asset.name()), asset.quantity()) != null)
                    throw new TxBuildException("Invalid or duplicate asset in batch output");
            }
        }
        return new SubTxDelta(amounts);
    }

    private static String paymentKey(Address address) {
        if (address.isScriptHashInPaymentPart() || address.getPaymentCredentialHash().isEmpty())
            throw new TxBuildException("A payment key address is required");
        return HexUtil.encodeHexString(address.getPaymentCredentialHash().get());
    }

    private static void verifyParent(TransactionBytes unsigned, byte[] signed, String expectedKey) {
        RawTx raw = RawTx.of(signed);
        if (raw.vkeyWitnesses().size() != 1)
            throw new TxBuildException("Expected one sponsor witness");
        var witness = RawVkeyWitness.of(raw.vkeyWitnesses().get(0));
        // Equality also pins the envelope, children, fee and exact size used for the estimate.
        if (witness.vkey().length != 32 || witness.signature().length != 64
                || !Arrays.equals(signed, unsigned.withVkeyWitness(witness.vkey(), witness.signature()).getTxBytes())
                || !expectedKey.equals(HexUtil.encodeHexString(Blake2bUtil.blake2bHash224(witness.vkey())))
                || !CryptoConfiguration.INSTANCE.getEd25519Verifier().verify(witness.signature(), raw.txId(), witness.vkey()))
            throw new TxBuildException("Invalid sponsor signature or changed frozen batch");
    }
}
