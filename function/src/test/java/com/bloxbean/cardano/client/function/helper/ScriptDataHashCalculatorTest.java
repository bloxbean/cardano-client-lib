package com.bloxbean.cardano.client.function.helper;

import com.bloxbean.cardano.client.api.UtxoSupplier;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.function.BaseTest;
import com.bloxbean.cardano.client.function.TxBuilderContext;
import com.bloxbean.cardano.client.plutus.spec.*;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.spec.*;
import com.bloxbean.cardano.client.util.HexUtil;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;
import org.mockito.junit.jupiter.MockitoExtension;

import java.io.IOException;
import java.math.BigInteger;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

@ExtendWith(MockitoExtension.class)
class ScriptDataHashCalculatorTest extends BaseTest {

    @Mock
    UtxoSupplier utxoSupplier;

    ProtocolParams protocolParams;

    @BeforeEach
    public void setup() throws IOException {
        MockitoAnnotations.openMocks(this);

        protocolParamJsonFile = "protocol-params.json";
        protocolParams = (ProtocolParams) loadObjectFromJson("protocol-parameters", ProtocolParams.class);
    }

    @Test
    void calculateScriptDataHash() {
        Transaction transaction = createTx();
        TxBuilderContext context = new TxBuilderContext(utxoSupplier, protocolParams);
        ScriptDataHashCalculator.calculateScriptDataHash()
                .apply(context, transaction);

        assertThat(transaction.getBody().getScriptDataHash()).isNotNull();
        assertThat(transaction.getBody().getScriptDataHash()).hasSizeGreaterThan(0);
    }

    @Test
    void testCalculateScriptDataHash() {
        Transaction transaction = createTx();
        TxBuilderContext context = new TxBuilderContext(utxoSupplier, protocolParams);
        ScriptDataHashCalculator.calculateScriptDataHash(context, transaction);

        assertThat(transaction.getBody().getScriptDataHash()).isNotNull();
        assertThat(transaction.getBody().getScriptDataHash()).hasSizeGreaterThan(0);
    }

    @Test
    void calculateScriptDataHash_onlyDatum() throws Exception {
        //Datum and hash from https://github.com/bloxbean/cardano-client-lib/issues/286
        PlutusData datum = PlutusData.deserialize(HexUtil.decodeHexString("d8799fd8799fd8799fd8799f581c24517b26c3373eaeef8bb003d7fdae97a2ae7a6124f1a2f073f78ef4ffd8799fd8799fd8799f581c53c1fdc3fd349800ddca096ce3431f31109d12fe6f72b31c4027238cffffffff581c24517b26c3373eaeef8bb003d7fdae97a2ae7a6124f1a2f073f78ef41b000001899244bae0d8799fd8799f4040ffd8799f581cf66d78b4a3cb3d37afa0ec36461e51ecbde00f26c8f0a68f94b698804469555344ffffffd8799fd879801a01cacaeaffff"));
        Transaction transaction = createTxWithDatums(List.of(datum));
        TxBuilderContext context = new TxBuilderContext(utxoSupplier, protocolParams)
                .withSerializationEra(Era.Babbage);
        ScriptDataHashCalculator.calculateScriptDataHash(context, transaction);

        assertThat(transaction.getBody().getScriptDataHash())
                .isEqualTo(HexUtil.decodeHexString("f57b09d892bc52cbaead361e2e6b5701b6a751757bde9b9387ecfe902ef16678"));
    }

    @Test
    void calculateScriptDataHash_noDatum() {
        Transaction emptyDatums = createTxWithDatums(List.of());
        Transaction nullDatums = createTxWithDatums(null);
        TxBuilderContext context = new TxBuilderContext(utxoSupplier, protocolParams);
        ScriptDataHashCalculator.calculateScriptDataHash(context, emptyDatums);
        ScriptDataHashCalculator.calculateScriptDataHash(context, nullDatums);

        assertThat(emptyDatums.getBody().getScriptDataHash()).isNull();
        assertThat(nullDatums.getBody().getScriptDataHash()).isNull();
    }

    private Transaction createTxWithDatums(List<PlutusData> datums) {
        return Transaction.builder()
                .body(new TransactionBody())
                .witnessSet(TransactionWitnessSet.builder()
                        .plutusDataList(datums)
                        .build()
                ).build();
    }

    private Transaction createTx() {
        PlutusV2Script plutusScript = PlutusV2Script.builder()
                .type("PlutusScriptV2")
                .cborHex("49480100002221200101")
                .build();
        Redeemer redeemer = Redeemer.builder()
                .tag(RedeemerTag.Spend)
                .data(BigIntPlutusData.of(300))
                .index(BigInteger.valueOf(0))
                .exUnits(ExUnits.builder()
                        .mem(BigInteger.valueOf(1700))
                        .steps(BigInteger.valueOf(476468)).build()
                ).build();
        PlutusData datum = BytesPlutusData.of("hello");

        Transaction transaction = Transaction.builder()
                .body(new TransactionBody())
                .witnessSet(TransactionWitnessSet.builder()
                        .plutusV2Scripts(List.of(plutusScript))
                        .redeemers(List.of(redeemer))
                        .plutusDataList(List.of(datum))
                        .build()
                ).build();

        return transaction;
    }
}
