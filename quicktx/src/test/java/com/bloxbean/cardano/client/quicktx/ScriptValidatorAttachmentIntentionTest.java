package com.bloxbean.cardano.client.quicktx;
import com.bloxbean.cardano.client.quicktx.serialization.TxPlan;

import com.bloxbean.cardano.client.plutus.spec.Language;
import com.bloxbean.cardano.client.plutus.spec.PlutusScript;
import com.bloxbean.cardano.client.plutus.spec.PlutusV2Script;
import com.bloxbean.cardano.client.plutus.spec.PlutusV4Script;
import com.bloxbean.cardano.client.plutus.spec.RedeemerTag;
import com.bloxbean.cardano.client.quicktx.intent.ScriptValidatorAttachmentIntent;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ScriptValidatorAttachmentIntentionTest {

    @Test
    void attach_spending_validator_serializes_to_yaml() {
        PlutusV2Script script = PlutusV2Script.builder()
                .type("PlutusScriptV2")
                .cborHex("49480100002221200101")
                .build();

        Tx tx = new Tx()
                .attachSpendingValidator(script);

        String yaml = TxPlan.from(tx).toYaml();
        assertThat(yaml).contains("scripts:");
        assertThat(yaml).contains("type: validator");
        assertThat(yaml).contains("version: v2");
        assertThat(yaml).contains("cbor_hex:");
        assertThat(yaml).contains("role: spend");
    }

    @Test
    void attach_plutusV4_validator_addsToV4Scripts() {
        PlutusV4Script script = new PlutusV4Script();
        script.setCborHex("49480100002221200101");
        ScriptValidatorAttachmentIntent intent = ScriptValidatorAttachmentIntent.of(RedeemerTag.Spend, script);
        Transaction txn = new Transaction();

        intent.apply(null).apply(null, txn);
        intent.apply(null).apply(null, txn); // attached once

        assertThat(txn.getWitnessSet().getPlutusV4Scripts()).containsExactly(script);
        assertThat(txn.getWitnessSet().getPlutusV3Scripts()).isEmpty();
    }

    @Test
    void attach_unsupportedScriptType_throws() {
        PlutusScript script = new PlutusScript() {
            @Override
            public Language getLanguage() {
                return Language.PLUTUS_V4;
            }

            @Override
            public byte[] getScriptTypeBytes() {
                return new byte[]{9};
            }

            @Override
            public int getScriptType() {
                return 9;
            }
        };
        script.setCborHex("49480100002221200101");
        ScriptValidatorAttachmentIntent intent = ScriptValidatorAttachmentIntent.of(RedeemerTag.Spend, script);

        assertThatThrownBy(() -> intent.apply(null).apply(null, new Transaction()))
                .rootCause()
                .hasMessageContaining("Unsupported Plutus script type");
    }
}
