package com.bloxbean.cardano.client.quicktx;

import com.bloxbean.cardano.client.exception.CborDeserializationException;
import com.bloxbean.cardano.client.exception.CborSerializationException;
import com.bloxbean.cardano.client.function.exception.TxBuildException;
import com.bloxbean.cardano.client.plutus.blueprint.model.PlutusVersion;
import com.bloxbean.cardano.client.plutus.spec.ExUnits;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusScript;
import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import com.bloxbean.cardano.client.plutus.spec.PlutusV4Script;
import com.bloxbean.cardano.client.plutus.spec.RedeemerTag;
import com.bloxbean.cardano.client.quicktx.intent.CollectFromIntent;
import com.bloxbean.cardano.client.quicktx.intent.PaymentIntent;
import com.bloxbean.cardano.client.quicktx.intent.ScriptCollectFromIntent;
import com.bloxbean.cardano.client.quicktx.intent.ScriptMintingIntent;
import com.bloxbean.cardano.client.quicktx.intent.ScriptValidatorAttachmentIntent;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.spec.Value;
import com.bloxbean.cardano.client.util.HexUtil;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Snapshot local authorization separately from the net exchange. */
record ParentTerms(String sender, String change, List<TransactionInput> inputs, List<TransactionOutput> outputs,
                   Mint mint, List<Spend> spends) {
    record Spend(TransactionInput input, String scriptHex, String redeemerHex, long memory, long steps) {
        ExUnits units() {
            return new ExUnits(BigInteger.valueOf(memory), BigInteger.valueOf(steps));
        }

        PlutusV4Script script() {
            return PlutusV4Script.builder().cborHex(scriptHex).build();
        }

        String hash() {
            try {
                return script().getPolicyId();
            } catch (CborSerializationException e) {
                throw new TxBuildException("Invalid parent spending validator", e);
            }
        }
    }

    static PlutusData redeemer(String hex) {
        try {
            return PlutusData.deserialize(HexUtil.decodeHexString(hex));
        } catch (CborDeserializationException e) {
            throw new TxBuildException("Invalid parent redeemer", e);
        }
    }

    record Mint(String policy, PlutusVersion version, String scriptHex, String redeemerHex,
                Map<String, BigInteger> assets, long memory, long steps) {
        static Mint from(ScriptMintingIntent intent, ScriptValidatorAttachmentIntent validator, Long memory, Long steps) {
            if (intent == null && validator == null)
                return null;
            if (intent == null || validator == null || memory == null || steps == null || memory <= 0 || steps <= 0
                    || validator.getRole() != RedeemerTag.Mint || validator.hasScriptReference()
                    || (validator.getScriptVersion() != PlutusVersion.v3 && validator.getScriptVersion() != PlutusVersion.v4))
                throw new TxBuildException("Expected one inline V3 or V4 parent policy and an explicit budget");
            intent.validate();
            validator.validate();
            if (intent.getReceiver() != null || intent.getOutputDatum() != null || intent.getOutputDatumHex() != null
                    || intent.getOutputDatumStructured() != null)
                throw new TxBuildException("Use explicit parent payments for minted assets");
            var quantities = new TreeMap<String, BigInteger>();
            for (var asset : intent.getAssets()) {
                if (asset.getNameAsBytes().length > 32 || asset.getValue().signum() == 0
                        || asset.getValue().bitLength() > 63 || quantities.put(asset.getNameAsHex(), asset.getValue()) != null)
                    throw new TxBuildException("Invalid or duplicate parent mint quantity");
            }
            var resolved = (ScriptMintingIntent) intent.resolveVariables(Map.of());
            var data = resolved.getRedeemer();
            if ((data == null) == (resolved.getRedeemerHex() == null))
                throw new TxBuildException("Expected one parent mint redeemer");
            var mint = new Mint(intent.getPolicyId(), validator.getScriptVersion(), validator.getScriptHex(),
                    data == null ? resolved.getRedeemerHex() : data.serializeToHex(), Map.copyOf(quantities), memory, steps);
            try {
                if (!mint.script().getPolicyId().equals(mint.policy()))
                    throw new TxBuildException("Parent mint policy mismatch");
            } catch (CborSerializationException e) {
                throw new TxBuildException("Invalid parent policy", e);
            }
            return mint;
        }

        PlutusScript script() {
            return version == PlutusVersion.v3 ? PlutusV3Script.builder().cborHex(scriptHex).build()
                    : PlutusV4Script.builder().cborHex(scriptHex).build();
        }

        Value value() {
            var value = Value.fromCoin(BigInteger.ZERO);
            for (var asset : new TreeMap<>(assets).entrySet())
                value = value.add(policy, asset.getKey(), asset.getValue());
            return value;
        }
    }

    static ParentTerms from(Tx tx, Long memory, Long steps) {
        if (tx.getClass() != Tx.class || tx.getFromRef() != null || tx.getFromWallet() != null
                || tx.changeData != null || tx.changeDatahash != null)
            throw new TxBuildException("Expected a plain parent funded by the fee payer");
        var inputs = new ArrayList<TransactionInput>();
        var outputs = new ArrayList<TransactionOutput>();
        var collects = new ArrayList<ScriptCollectFromIntent>();
        ScriptValidatorAttachmentIntent spending = null;
        ScriptMintingIntent mint = null;
        ScriptValidatorAttachmentIntent validator = null;
        for (var intent : tx.effectiveIntentions()) {
            if (intent.getClass() == CollectFromIntent.class) {
                var collect = (CollectFromIntent) intent;
                collect.validate();
                for (var ref : collect.getUtxoRefs())
                    inputs.add(new TransactionInput(ref.getTxHash(), ref.asIntOutputIndex()));
            } else if (intent.getClass() == PaymentIntent.class) {
                var payment = (PaymentIntent) intent;
                SubTxContext.validateOutput(payment);
                var output = payment.toTransactionOutput();
                if (output.getScriptRef() != null)
                    throw new TxBuildException("Unexpected parent reference script");
                outputs.add(output);
            } else if (mint == null && intent.getClass() == ScriptMintingIntent.class) {
                mint = (ScriptMintingIntent) intent;
            } else if (intent.getClass() == ScriptCollectFromIntent.class) {
                collects.add((ScriptCollectFromIntent) intent.resolveVariables(Map.of()));
            } else if (intent.getClass() == ScriptValidatorAttachmentIntent.class && spending == null
                    && ((ScriptValidatorAttachmentIntent) intent).getRole() == RedeemerTag.Spend) {
                spending = (ScriptValidatorAttachmentIntent) intent;
            } else if (validator == null && intent.getClass() == ScriptValidatorAttachmentIntent.class) {
                validator = (ScriptValidatorAttachmentIntent) intent;
            } else {
                throw new TxBuildException("Unsupported parent intent " + intent.getType());
            }
        }
        var policy = Mint.from(mint, validator, memory, steps);
        var spends = new ArrayList<Spend>();
        if (!collects.isEmpty() || spending != null) {
            if (spending == null || collects.isEmpty() || spending.hasScriptReference()
                    || spending.getScriptVersion() != PlutusVersion.v4
                    || memory == null || steps == null || memory <= 0 || steps <= 0)
                throw new TxBuildException("Expected fixed parent spends, one inline V4 validator and a positive budget");
            spending.validate();
            for (var collect : collects)
                spends.add(new Spend(SubTxContext.fixedSpend(collect), spending.getScriptHex(),
                        SubTxContext.spendRedeemer(collect).serializeToHex(), memory, steps));
        } else if (policy == null && (memory != null || steps != null)) {
            throw new TxBuildException("Parent budget requires a script purpose");
        }
        return new ParentTerms(tx.getSender(), tx.changeAddress, List.copyOf(inputs), List.copyOf(outputs),
                policy, List.copyOf(spends));
    }

    String destination(String payer) {
        return change == null ? payer : change;
    }
}
