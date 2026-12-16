package com.bloxbean.cardano.client.quicktx.intent;

import com.bloxbean.cardano.client.exception.CborSerializationException;
import com.bloxbean.cardano.client.function.exception.TxBuildException;
import com.bloxbean.cardano.client.plutus.spec.PlutusV4Script;
import com.bloxbean.cardano.client.quicktx.Tx;
import com.bloxbean.cardano.client.quicktx.serialization.TxPlan;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.spec.Asset;
import com.bloxbean.cardano.client.transaction.spec.MultiAsset;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MintingIntentTest {
    private final List<Asset> assets = List.of(new Asset("token", BigInteger.ONE));

    @Test
    void v4PolicyRoundTripsThroughTxPlanAndRetainsItsPolicyId() throws Exception {
        PlutusV4Script script = policy();
        Tx tx = new Tx();
        tx.addIntention(MintingIntent.from(script, assets, null));
        String yaml = TxPlan.from(tx).toYaml();
        MintingIntent restored = (MintingIntent) TxPlan.getTxs(yaml).get(0).getIntentions().get(0);
        assertThat(restored.getScriptType()).isEqualTo(4);
        assertThat(restored.getScriptHex()).isEqualTo("450102002499");

        Transaction transaction = new Transaction();
        restored.apply(null).apply(null, transaction);

        assertThat(transaction.getBody().getMint()).extracting(MultiAsset::getPolicyId)
                .containsExactly(script.getPolicyId());
        assertThat(transaction.getWitnessSet().getPlutusV4Scripts()).hasSize(1);
        assertThat(transaction.getWitnessSet().getPlutusV4Scripts().get(0).serializeScriptBody())
                .isEqualTo(script.serializeScriptBody());
        assertThat(restored.getScriptHex()).isEqualTo("450102002499");
    }

    @Test
    void runtimeAndRestoredV4PolicyShareOneWitnessAndRequireDijkstra() throws Exception {
        PlutusV4Script script = policy();
        Transaction transaction = new Transaction();
        MintingIntent.from(script, assets, null).apply(null).apply(null, transaction);
        assertThat(transaction.getWitnessSet().getPlutusV4Scripts()).containsExactly(script);
        assertThat(transaction.getAuxiliaryData()).isNull();

        MintingIntent.fromHex("450102002499", 4, assets, null).apply(null).apply(null, transaction);

        assertThat(transaction.getWitnessSet().getPlutusV4Scripts()).containsExactly(script);
        assertThat(transaction.getWitnessSet().getPlutusV3Scripts()).isEmpty();
        assertThat(transaction.getWitnessSet().serialize(Era.Dijkstra)).isNotNull();
        assertThatThrownBy(() -> transaction.getWitnessSet().serialize(Era.Conway))
                .isInstanceOf(CborSerializationException.class).hasMessageContaining("Dijkstra");
    }

    @Test
    void unknownScriptTypeIsRejected() {
        MintingIntent unsupported = MintingIntent.fromHex("450102002499", 5, assets, null);
        assertThatThrownBy(() -> unsupported.apply(null))
                .isInstanceOf(TxBuildException.class).hasMessageContaining("Invalid script type for minting: 5");
    }

    private static PlutusV4Script policy() {
        return PlutusV4Script.builder().type("PlutusScriptV4").description("Runtime policy")
                .cborHex("46450102002499").build();
    }
}
