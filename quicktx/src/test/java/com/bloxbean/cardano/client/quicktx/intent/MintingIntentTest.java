package com.bloxbean.cardano.client.quicktx.intent;

import com.bloxbean.cardano.client.exception.CborSerializationException;
import com.bloxbean.cardano.client.function.exception.TxBuildException;
import com.bloxbean.cardano.client.plutus.spec.PlutusScript;
import com.bloxbean.cardano.client.plutus.spec.PlutusV1Script;
import com.bloxbean.cardano.client.plutus.spec.PlutusV2Script;
import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import com.bloxbean.cardano.client.plutus.spec.PlutusV4Script;
import com.bloxbean.cardano.client.quicktx.Tx;
import com.bloxbean.cardano.client.quicktx.serialization.TxPlan;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.spec.Asset;
import com.bloxbean.cardano.client.transaction.spec.MultiAsset;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.script.ScriptPubkey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.math.BigInteger;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class MintingIntentTest {
    // The outer byte string (46) wraps a script body which itself starts with a byte string (45).
    private static final String CBOR_HEX = "46450102002499";
    private final List<Asset> assets = List.of(new Asset("token", BigInteger.ONE));

    private static Stream<PlutusScript> plutusPolicies() {
        return Stream.of(new PlutusV1Script(), new PlutusV2Script(), new PlutusV3Script(), new PlutusV4Script());
    }

    @ParameterizedTest
    @MethodSource("plutusPolicies")
    void plutusPolicyRoundTripsThroughTxPlanAndRetainsItsPolicyId(PlutusScript script) throws Exception {
        script.setCborHex(CBOR_HEX);
        Tx tx = new Tx();
        tx.addIntention(MintingIntent.from(script, assets, null));
        String yaml = TxPlan.from(tx).toYaml();
        MintingIntent restored = (MintingIntent) TxPlan.getTxs(yaml).get(0).getIntentions().get(0);
        assertThat(restored.getScriptType()).isEqualTo(script.getScriptType());
        assertThat(restored.getScriptHex()).isEqualTo(CBOR_HEX);

        Transaction transaction = new Transaction();
        restored.apply(null).apply(null, transaction);

        assertThat(transaction.getBody().getMint()).extracting(MultiAsset::getPolicyId)
                .containsExactly(script.getPolicyId());
        var witnesses = transaction.getWitnessSet();
        List<? extends PlutusScript> policies = switch (script.getScriptType()) {
            case 1 -> witnesses.getPlutusV1Scripts();
            case 2 -> witnesses.getPlutusV2Scripts();
            case 3 -> witnesses.getPlutusV3Scripts();
            case 4 -> witnesses.getPlutusV4Scripts();
            default -> throw new AssertionError("Unexpected Plutus version");
        };
        assertThat(policies).hasSize(1);
        assertThat(policies.get(0).serializeScriptBody()).isEqualTo(script.serializeScriptBody());
    }

    @ParameterizedTest
    @MethodSource("plutusPolicies")
    void explicitCborHexIsStableBeforeAndAfterResolution(PlutusScript script) throws Exception {
        script.setCborHex(CBOR_HEX);
        MintingIntent mint = MintingIntent.fromHex(CBOR_HEX, script.getScriptType(), assets, null);
        assertThat(mint.getScriptHex()).isEqualTo(CBOR_HEX);
        mint.apply(null);
        assertThat(mint.getScript().getPolicyId()).isEqualTo(script.getPolicyId());
        assertThat(mint.getScriptHex()).isEqualTo(CBOR_HEX);
    }

    @Test
    void nativePolicyStillUsesItsCborArray() throws Exception {
        String keyHash = "ab".repeat(28);
        ScriptPubkey script = new ScriptPubkey(keyHash);
        String hex = MintingIntent.from(script, assets, null).getScriptHex();
        assertThat(hex).isEqualTo("8200581c" + keyHash);
        MintingIntent restored = MintingIntent.fromHex(hex, 0, assets, null);
        restored.apply(null);
        assertThat(restored.getScript().getPolicyId()).isEqualTo(script.getPolicyId());
    }

    @Test
    void v4RejectsCborOfTheWrongShape() {
        MintingIntent malformed = MintingIntent.fromHex("80", 4, assets, null);
        assertThatThrownBy(() -> malformed.apply(null))
                .isInstanceOf(TxBuildException.class).hasMessageContaining("script_hex must be CBOR ByteString");
    }

    @Test
    void runtimeAndRestoredV4PolicyShareOneWitnessAndRequireDijkstra() throws Exception {
        PlutusV4Script script = policy();
        Transaction transaction = new Transaction();
        MintingIntent.from(script, assets, null).apply(null).apply(null, transaction);
        assertThat(transaction.getWitnessSet().getPlutusV4Scripts()).containsExactly(script);
        assertThat(transaction.getAuxiliaryData()).isNull();

        MintingIntent.fromHex(CBOR_HEX, 4, assets, null).apply(null).apply(null, transaction);

        assertThat(transaction.getWitnessSet().getPlutusV4Scripts()).containsExactly(script);
        assertThat(transaction.getWitnessSet().getPlutusV3Scripts()).isEmpty();
        assertThat(transaction.getWitnessSet().serialize(Era.Dijkstra)).isNotNull();
        assertThatThrownBy(() -> transaction.getWitnessSet().serialize(Era.Conway))
                .isInstanceOf(CborSerializationException.class).hasMessageContaining("Dijkstra");
    }

    @Test
    void unknownScriptTypeIsRejected() {
        MintingIntent unsupported = MintingIntent.fromHex(CBOR_HEX, 5, assets, null);
        assertThatThrownBy(() -> unsupported.apply(null))
                .isInstanceOf(TxBuildException.class).hasMessageContaining("Invalid script type for minting: 5");
    }

    private static PlutusV4Script policy() {
        return PlutusV4Script.builder().type("PlutusScriptV4").description("Runtime policy")
                .cborHex(CBOR_HEX).build();
    }
}
