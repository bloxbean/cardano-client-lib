package com.bloxbean.cardano.client.quicktx;

import co.nstant.in.cbor.CborException;
import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.address.Credential;
import com.bloxbean.cardano.client.api.ProtocolParamsSupplier;
import com.bloxbean.cardano.client.api.ScriptSupplier;
import com.bloxbean.cardano.client.api.UtxoSupplier;
import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.api.util.AssetUtil;
import com.bloxbean.cardano.client.common.cbor.CborSerializationUtil;
import com.bloxbean.cardano.client.exception.CborDeserializationException;
import com.bloxbean.cardano.client.exception.CborSerializationException;
import com.bloxbean.cardano.client.function.TxBuilderContext;
import com.bloxbean.cardano.client.function.exception.TxBuildException;
import com.bloxbean.cardano.client.function.helper.MinAdaCheckers;
import com.bloxbean.cardano.client.function.helper.ScriptDataHashCalculator;
import com.bloxbean.cardano.client.plutus.blueprint.model.PlutusVersion;
import com.bloxbean.cardano.client.plutus.spec.ExUnits;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.client.quicktx.intent.CollectFromIntent;
import com.bloxbean.cardano.client.quicktx.intent.PaymentIntent;
import com.bloxbean.cardano.client.quicktx.intent.ReferenceInputIntent;
import com.bloxbean.cardano.client.quicktx.intent.ScriptCollectFromIntent;
import com.bloxbean.cardano.client.quicktx.intent.ScriptMintingIntent;
import com.bloxbean.cardano.client.quicktx.intent.ScriptValidatorAttachmentIntent;
import com.bloxbean.cardano.client.quicktx.intent.TxIntent;
import com.bloxbean.cardano.client.quicktx.serialization.TxPlan;
import com.bloxbean.cardano.client.quicktx.signing.SignerRegistry;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.spec.RequiredGuard;
import com.bloxbean.cardano.client.transaction.spec.SignedSubTx;
import com.bloxbean.cardano.client.transaction.spec.SubTransaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionBody;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.spec.Value;
import com.bloxbean.cardano.client.util.HexUtil;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * Offline authoring of a fee-free Dijkstra child. Experimental.
 * Uses the supplied UTxO view. A sponsor must independently verify the inputs before admission.
 */
public final class SubTxContext {
    private final UtxoSupplier utxos;
    private final ScriptSupplier scriptSupplier;
    private final ProtocolParamsSupplier params;
    private final Tx source;
    private SignerRegistry registry;
    private final List<UnaryOperator<byte[]>> signers = new ArrayList<>();
    private long validFrom;
    private Long validTo;
    private SubTxDelta target;
    private final boolean exact;
    private String guard;
    private RequiredGuard scriptGuard;
    private ExUnits budget;

    public SubTxContext scriptBudget(long memory, long steps) {
        if (exact || memory <= 0 || steps <= 0 || budget != null)
            throw new IllegalArgumentException("Expected a positive per-redeemer V4 execution budget");
        budget = new ExUnits(BigInteger.valueOf(memory), BigInteger.valueOf(steps));
        return this;
    }

    public SubTxContext requireTopLevelKey(String hash) {
        if (scriptGuard != null || hash == null || !hash.matches("[0-9a-f]{56}") || (guard != null && !guard.equals(hash)))
            throw new IllegalArgumentException("Expected a single matching payment key guard");
        guard = hash;
        return this;
    }

    public SubTxContext requireTopLevelScript(String hash, PlutusData argument) {
        if (guard != null || scriptGuard != null || hash == null || !hash.matches("[0-9a-f]{56}") || argument == null)
            throw new IllegalArgumentException("Expected one top-level script hash and argument");
        scriptGuard = new RequiredGuard(Credential.fromScript(hash), argument);
        return this;
    }

    SubTxContext(UtxoSupplier utxos, ProtocolParamsSupplier params, ScriptSupplier scriptSupplier, TxPlan plan) {
        this.scriptSupplier = scriptSupplier;
        this.utxos = utxos;
        this.params = params;
        this.source = plan.getSubTransaction();
        this.target = plan.getBalance();
        this.exact = plan.isExact();
        this.guard = plan.getRequiredTopLevelKey();
        if (plan.getRequiredTopLevelScript() != null)
            requireTopLevelScript(plan.getRequiredTopLevelScript(), plan.getGuardArgument());
        if (plan.getBudgetMemory() != null)
            scriptBudget(plan.getBudgetMemory(), plan.getBudgetSteps());
        this.validFrom = plan.getValidFromSlot() == null ? 0 : plan.getValidFromSlot();
        this.validTo = plan.getValidToSlot();
    }

    public SubTxContext offer(Amount amount) {
        target = target.offer(amount);
        return this;
    }

    public SubTxContext request(Amount amount) {
        target = target.request(amount);
        return this;
    }

    public SubTxContext validFrom(long slot) {
        validFrom = slot;
        return this;
    }

    public SubTxContext validTo(long slot) {
        validTo = slot;
        return this;
    }

    /** Resolve from_ref locally. Signing always requires explicit byte signers. */
    public SubTxContext withSignerRegistry(SignerRegistry registry) {
        this.registry = registry;
        return this;
    }

    /** Add a signer of the encoded child, in invocation order. */
    public SubTxContext withSigner(UnaryOperator<byte[]> next) {
        signers.add(Objects.requireNonNull(next, "signer"));
        return this;
    }

    public SignedSubTx buildAndSign() {
        if (exact)
            throw new TxBuildException("Use prepareExact for an exact order");
        requireExpiry(target);
        if (signers.isEmpty())
            throw new TxBuildException("A payment sub-transaction requires a signer");
        if (validFrom < 0 || (validTo != null && validTo <= validFrom))
            throw new TxBuildException("Invalid sub-transaction validity interval");

        List<TransactionInput> fixed = new ArrayList<>();
        Tx payment = preparePayment(fixed, false);
        // TransactionBody uses a UniqueList. Reject duplicates before the builder can collapse them.
        if (new HashSet<>(fixed).size() != fixed.size())
            throw new TxBuildException("A fixed sub-transaction input is repeated");
        int network = new Address(payment.getFromAddress()).getNetwork().getNetworkId();
        var context = TxBuilderContext.init(utxos, params).mergeOutputs(false).withSerializationEra(Era.Dijkstra);
        context.setSubTransactionDelta(target.toValue());
        Set<String> required = new HashSet<>();
        Set<Utxo> resolved = new HashSet<>();
        var transaction = context.build(payment.complete(true).andThen((ctx, tx) -> {
            if (!fixed.isEmpty() && !fixed.equals(tx.getBody().getInputs()))
                throw new TxBuildException("Resolved inputs differ from the requested sub-transaction inputs");
            if (budget != null) {
                var redeemers = tx.getWitnessSet().getRedeemers();
                if (redeemers == null || redeemers.isEmpty())
                    throw new TxBuildException("Expected V4 redeemers");
                redeemers.forEach(redeemer -> redeemer.setExUnits(budget));
                ctx.withCostMdls(BatchScripts.models(ctx.getProtocolParams()));
                ScriptDataHashCalculator.calculateScriptDataHash(ctx, tx);
            }
            resolved.addAll(ctx.getUtxos());
            var actual = validatePayment(ctx, tx.getBody(), required, network);
            if (!target.equals(actual))
                throw new TxBuildException("Payment sub-transaction does not match its target delta");
        }));
        TransactionBody body = transaction.getBody();
        body.setValidityStartInterval(validFrom);
        if (validTo != null)
            body.setTtl(validTo);

        var child = new SubTransaction(body, transaction.getWitnessSet(), transaction.getAuxiliaryData());
        byte[] bytes = encode(child, context);
        var scripts = new BatchScripts(context.getProtocolParams());
        var references = new HashSet<String>();
        if (body.getReferenceInputs() != null) {
            for (var input : body.getReferenceInputs()) {
                if (body.getInputs().contains(input))
                    throw new TxBuildException("A child cannot reference its own spending input");
                var ref = utxos.getTxOutput(input.getTransactionId(), input.getIndex())
                        .orElseThrow(() -> new TxBuildException("Missing reference input"));
                if (!input.equals(BatchUtxos.input(ref)) || new Address(ref.getAddress()).getNetwork().getNetworkId() != network)
                    throw new TxBuildException("Reference input mismatch");
                BatchUtxos.scriptSize(ref, scriptSupplier, references);
            }
        }
        scripts.check(0, RawTx.of(bytes), resolved, references);
        scripts.requireScripts();
        SignedSubTx signed = SignedSubTx.signEncoded(bytes, signers);
        if (!signed.getSignerHashes().containsAll(required))
            throw new TxBuildException("Missing payment key witness for a sub-transaction input");
        return signed;
    }

    private void requireExpiry(SubTxDelta delta) {
        if (!delta.equals(SubTxDelta.ZERO) && validTo == null)
            throw new TxBuildException("Nonzero orders require validTo");
    }

    /** Freeze exact inputs and payments without merging, topping up or creating change. */
    public PreparedSubTx prepareExact() {
        if (!target.equals(SubTxDelta.ZERO) || !signers.isEmpty() || budget != null)
            throw new TxBuildException("Exact mode takes the expected delta and signer after preparation");
        if (validFrom < 0 || (validTo != null && validTo <= validFrom))
            throw new TxBuildException("Invalid sub-transaction validity interval");
        List<TransactionInput> fixed = new ArrayList<>();
        Tx payment = preparePayment(fixed, true);
        if (fixed.isEmpty() || new HashSet<>(fixed).size() != fixed.size())
            throw new TxBuildException("Exact mode requires distinct fixed inputs");
        var context = TxBuilderContext.init(utxos, params).withSerializationEra(Era.Dijkstra);
        var child = new SubTransaction();
        var body = child.getBody();
        body.setValidityStartInterval(validFrom);
        if (validTo != null)
            body.setTtl(validTo);
        body.getInputs().addAll(fixed);
        for (var intent : payment.getIntentions()) {
            if (intent instanceof CollectFromIntent collect)
                collect.utxoStrategy().resolve(utxos).forEach(context::addUtxo);
            else if (intent instanceof PaymentIntent output)
                body.getOutputs().add(output.toTransactionOutput());
        }
        var required = new HashSet<String>();
        int network = new Address(body.getOutputs().get(0).getAddress()).getNetwork().getNetworkId();
        var delta = validatePayment(context, body, required, network);
        requireExpiry(delta);
        return new PreparedSubTx(encode(child, context), delta, required);
    }

    private byte[] encode(SubTransaction child, TxBuilderContext context) {
        try {
            if (scriptGuard != null)
                child.getBody().setRequiredTopLevelGuards(List.of(scriptGuard));
            if (guard != null)
                child.getBody().setRequiredTopLevelGuards(List.of(new RequiredGuard(Credential.fromKey(guard), null)));
            byte[] bytes = CborSerializationUtil.serialize(child.serialize(Era.Dijkstra));
            var limit = context.getProtocolParams().getMaxValSize();
            if (limit != null && RawTx.of(bytes).outputs().stream().anyMatch(o -> o.value().length() > Integer.parseInt(limit)))
                throw new TxBuildException("Payment exceeds maximum value size");
            return bytes;
        } catch (CborException | CborSerializationException e) {
            throw new TxBuildException("Cannot encode payment child", e);
        }
    }

    // Resolve into a fresh Tx so a retry cannot retain a sender or lazy input resolver from a prior build.
    private Tx preparePayment(List<TransactionInput> fixed, boolean fixedOnly) {
        if (source.getClass() != Tx.class || source.changeData != null || source.changeDatahash != null)
            throw new TxBuildException("Expected a plain payment Tx");
        Tx payment = new Tx();
        if (source.getFromRef() != null && source.getSender() != null)
            throw new TxBuildException("Specify only one of from and fromRef in a sub-transaction");
        if (fixedOnly && (source.changeAddress != null || source.getFromRef() != null || source.getSender() != null))
            throw new TxBuildException("Exact mode takes only fixed inputs and outputs");
        if (source.getFromRef() != null)
            QuickTxBuilder.resolveSender(payment, source.getFromRef(), registry);
        else if (source.getFromWallet() != null)
            payment.from(source.getFromWallet());
        else if (!fixedOnly)
            payment.from(source.getFromAddress());
        if (source.changeAddress != null)
            payment.withChangeAddress(source.changeAddress);

        boolean hasPayment = false;
        int purposes = 0;
        var references = new HashSet<TransactionInput>();
        for (TxIntent intent : source.effectiveIntentions()) {
            if (intent.getClass() == PaymentIntent.class) {
                var output = (PaymentIntent) intent;
                validateOutput(output);
                payment.addIntention(output);
                hasPayment = true;
            } else if (intent.getClass() == CollectFromIntent.class) {
                // Java and YAML both resolve the referenced outputs from the same local supplier.
                var inputs = CollectFromIntent.builder().utxoRefs(((CollectFromIntent) intent).getUtxoRefs()).build();
                inputs.validate();
                for (var ref : inputs.getUtxoRefs())
                    fixed.add(new TransactionInput(ref.getTxHash(), ref.asIntOutputIndex()));
                payment.addIntention(inputs);
            } else if (!fixedOnly && intent.getClass() == ReferenceInputIntent.class) {
                var read = (ReferenceInputIntent) intent;
                read.validate();
                for (var ref : read.getRefs())
                    if (!references.add(new TransactionInput(ref.getTxHash(), ref.asIntOutputIndex())))
                        throw new TxBuildException("Repeated reference input");
                payment.addIntention(read);
            } else if (budget != null && intent.getClass() == ScriptMintingIntent.class) {
                var mint = (ScriptMintingIntent) intent;
                if (mint.getOutputDatum() != null || mint.getOutputDatumHex() != null || mint.getOutputDatumStructured() != null)
                    throw new TxBuildException("V4 mint outputs must be plain");
                payment.addIntention(mint);
                purposes++;
            } else if (budget != null && intent.getClass() == ScriptCollectFromIntent.class) {
                var spend = (ScriptCollectFromIntent) intent;
                fixed.add(fixedSpend(spend));
                payment.addIntention(ScriptCollectFromIntent.builder().utxoRefs(spend.getUtxoRefs())
                        .redeemerData(spendRedeemer(spend)).build());
                purposes++;
            } else if (budget != null && intent.getClass() == ScriptValidatorAttachmentIntent.class) {
                var attachment = (ScriptValidatorAttachmentIntent) intent;
                if (attachment.getScriptVersion() != PlutusVersion.v4 || attachment.hasScriptReference())
                    throw new TxBuildException("Only inline V4 witnesses are supported");
                payment.addIntention(attachment);
            } else {
                throw new TxBuildException("Unsupported payment sub-transaction intent " + intent.getType());
            }
        }
        if (budget != null && purposes == 0)
            throw new TxBuildException("Expected at least one V4 purpose");
        if (!hasPayment && target.equals(SubTxDelta.ZERO) && budget == null)
            throw new TxBuildException("A payment sub-transaction requires at least one payment");
        return payment;
    }

    static PlutusData spendRedeemer(ScriptCollectFromIntent spend) {
        if (spend.getRedeemerData() != null)
            return spend.getRedeemerData();
        if (spend.getRedeemerHex() == null)
            throw new TxBuildException("Expected a resolved spending redeemer");
        try {
            return PlutusData.deserialize(HexUtil.decodeHexString(spend.getRedeemerHex()));
        } catch (CborDeserializationException e) {
            throw new TxBuildException("Invalid spending redeemer", e);
        }
    }

    static TransactionInput fixedSpend(ScriptCollectFromIntent spend) {
        var refs = spend.getUtxoRefs();
        if (refs == null || refs.size() != 1 || spend.getUtxoFilter() != null || spend.getLazyUtxoStrategy() != null
                || spend.getDatum() != null || spend.getDatumHex() != null || spend.getDatumStructured() != null
                || !spend.hasRedeemer())
            throw new TxBuildException("V4 spends require a fixed input, inline datum and redeemer");
        var ref = refs.get(0);
        return new TransactionInput(ref.getTxHash(), ref.asIntOutputIndex());
    }

    static void validateOutput(PaymentIntent output) {
        output.validate();
        if (output.getDatum() != null || output.getDatumHex() != null || output.getDatumHash() != null
                || output.getDatumStructured() != null)
            throw new TxBuildException("Only plain payment outputs are supported");
        var units = new HashSet<String>();
        for (var amount : output.getAmounts()) {
            if (amount.getQuantity().signum() <= 0 || amount.getQuantity().bitLength() > 64
                    || !units.add(AssetUtil.normalizeUnit(amount.getUnit())))
                throw new TxBuildException("Payment quantities must be positive with one amount per unit");
        }
    }

    private SubTxDelta validatePayment(TxBuilderContext context, TransactionBody body, Set<String> required,
                                        int network) {
        var inputs = new HashSet<>(body.getInputs());
        if (inputs.isEmpty() || inputs.size() != body.getInputs().size())
            throw new TxBuildException("Missing or repeated sub-transaction input");
        Value balance = body.getMint() == null ? Value.fromCoin(BigInteger.ZERO) : new Value(BigInteger.ZERO, body.getMint());
        for (Utxo utxo : context.getUtxos()) {
            if (!inputs.remove(new TransactionInput(utxo.getTxHash(), utxo.getOutputIndex())))
                throw new TxBuildException("Unexpected sub-transaction input");
            Address address = new Address(utxo.getAddress());
            if (address.getNetwork().getNetworkId() != network)
                throw new TxBuildException("Input network differs from the sender network");
            if (address.getPaymentCredentialHash().isEmpty() || (address.isScriptHashInPaymentPart() && budget == null))
                throw new TxBuildException("Only payment key inputs or authorized V4 spends are supported");
            if (!address.isScriptHashInPaymentPart())
                required.add(HexUtil.encodeHexString(address.getPaymentCredentialHash().get()));
            BatchUtxos.amounts(utxo);
            balance = balance.add(utxo.toValue());
        }
        if (!inputs.isEmpty())
            throw new TxBuildException("Unresolved sub-transaction input");
        for (var output : body.getOutputs()) {
            if (new Address(output.getAddress()).getNetwork().getNetworkId() != network)
                throw new TxBuildException("Output network differs from the sender network");
            var value = output.getValue();
            if (value.getCoin().signum() <= 0 || value.getCoin().bitLength() > 64
                    || value.getMultiAssets().stream().flatMap(policy -> policy.getAssets().stream())
                    .anyMatch(asset -> asset.getValue().signum() <= 0 || asset.getValue().bitLength() > 64)
                    || MinAdaCheckers.minAdaChecker().apply(context, output).signum() > 0)
                throw new TxBuildException("Invalid payment value or insufficient minimum ADA for change");
            balance = balance.subtract(output.getValue());
        }
        if (body.getOutputs().isEmpty())
            throw new TxBuildException("A payment child needs an output");
        return SubTxDelta.fromValue(balance);
    }
}
