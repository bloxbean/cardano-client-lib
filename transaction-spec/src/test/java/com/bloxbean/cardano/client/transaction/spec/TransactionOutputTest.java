package com.bloxbean.cardano.client.transaction.spec;

import co.nstant.in.cbor.CborDecoder;
import co.nstant.in.cbor.CborException;
import co.nstant.in.cbor.model.DataItem;
import com.bloxbean.cardano.client.common.cbor.CborSerializationUtil;
import com.bloxbean.cardano.client.crypto.Base58;
import com.bloxbean.cardano.client.exception.AddressExcepion;
import com.bloxbean.cardano.client.exception.CborDeserializationException;
import com.bloxbean.cardano.client.exception.CborSerializationException;
import com.bloxbean.cardano.client.plutus.spec.BigIntPlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusV1Script;
import com.bloxbean.cardano.client.util.HexUtil;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.zip.CRC32;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class TransactionOutputTest {
    private static final String BYRON_ADDRESS = "82d818582183581c" + "11".repeat(28) + "a0001a4e47c474";
    private static final String BYRON_OUTPUT = "82" + "582b" + BYRON_ADDRESS + "1a000f4240";
    private static final String BYRON_BASE58 = Base58.encode(HexUtil.decodeHexString(BYRON_ADDRESS));

    @Test
    void serDeSerWithInlineDatum() throws AddressExcepion, CborSerializationException, CborException, CborDeserializationException {
        List<MultiAsset> testMultiAssets = Arrays.asList(MultiAsset.builder().policyId("0df4e527fb4ed572c6aca78a0e641701c70715261810fa6ee98db9ef")
                .assets(Arrays.asList(Asset.builder().name("asset_name").value(BigInteger.valueOf(123456L)).build())).build());
        Value value = Value.builder().coin(BigInteger.valueOf(1200000000L)).multiAssets(testMultiAssets).build();

        TransactionOutput txOutput = TransactionOutput.builder()
                .address("addr_test1vrw6vsvwwe9vwupyfkkeweh23ztd6n0vfydwk823esdz6pc4xqcd5")
                .value(value)
                .inlineDatum(BigIntPlutusData.of(4000))
                .build();

        String serHex = HexUtil.encodeHexString(CborSerializationUtil.serialize(txOutput.serialize()));

        TransactionOutput deTxOut = TransactionOutput.deserialize(CborDecoder.decode(HexUtil.decodeHexString(serHex)).get(0));
        String doubleSerHex = HexUtil.encodeHexString(CborSerializationUtil.serialize(deTxOut.serialize()));

        assertThat(doubleSerHex).isEqualTo(serHex);
    }

    @Test
    void deSerWithInlineDatum() throws CborDeserializationException {
        String serHex = "a300581d60dda6418e764ac770244dad9766ea8896dd4dec491aeb1d51cc1a2d0701821a47868c00a1581c0df4e527fb4ed572c6aca78a0e641701c70715261810fa6ee98db9efa14a61737365745f6e616d651a0001e240028201d81843190fa0";

        TransactionOutput txOutput =
                TransactionOutput.deserialize(CborSerializationUtil.deserialize(HexUtil.decodeHexString(serHex)));

        assertThat(txOutput.getAddress()).isEqualTo("addr_test1vrw6vsvwwe9vwupyfkkeweh23ztd6n0vfydwk823esdz6pc4xqcd5");
        assertThat(txOutput.getValue().getCoin()).isEqualTo(1200000000L);
        assertThat(txOutput.getValue().getMultiAssets()).hasSize(1);
        assertThat(txOutput.getInlineDatum()).isEqualTo(BigIntPlutusData.of(4000));
    }

    @Test
    void serDeSerWithScriptRef() throws AddressExcepion, CborSerializationException, CborException, CborDeserializationException {
        List<MultiAsset> testMultiAssets = Arrays.asList(MultiAsset.builder().policyId("0df4e527fb4ed572c6aca78a0e641701c70715261810fa6ee98db9ef")
                .assets(Arrays.asList(Asset.builder().name("asset_name").value(BigInteger.valueOf(123456L)).build())).build());
        Value value = Value.builder().coin(BigInteger.valueOf(1200000000L)).multiAssets(testMultiAssets).build();
        PlutusV1Script plutusScript = PlutusV1Script.builder()
                .type("PlutusScriptV1")
                .cborHex("4e4d01000033222220051200120011")
                .build();

        TransactionOutput txOutput = TransactionOutput.builder()
                .address("addr_test1vrw6vsvwwe9vwupyfkkeweh23ztd6n0vfydwk823esdz6pc4xqcd5")
                .value(value)
                .scriptRef(plutusScript.serialize())
                .build();

        String serHex = HexUtil.encodeHexString(CborSerializationUtil.serialize(txOutput.serialize()));

        TransactionOutput deTxOut = TransactionOutput.deserialize(CborDecoder.decode(HexUtil.decodeHexString(serHex)).get(0));
        String doubleSerHex = HexUtil.encodeHexString(CborSerializationUtil.serialize(deTxOut.serialize()));

        assertThat(doubleSerHex).isEqualTo(serHex);
        System.out.println(serHex);
    }

    @Test
    void serDeSerWithScript() throws AddressExcepion, CborSerializationException, CborException, CborDeserializationException {
        List<MultiAsset> testMultiAssets = Arrays.asList(MultiAsset.builder().policyId("0df4e527fb4ed572c6aca78a0e641701c70715261810fa6ee98db9ef")
                .assets(Arrays.asList(Asset.builder().name("asset_name").value(BigInteger.valueOf(123456L)).build())).build());
        Value value = Value.builder().coin(BigInteger.valueOf(1200000000L)).multiAssets(testMultiAssets).build();
        PlutusV1Script plutusScript = PlutusV1Script.builder()
                .type("PlutusScriptV1")
                .cborHex("4e4d01000033222220051200120011")
                .build();

        TransactionOutput txOutput = TransactionOutput.builder()
                .address("addr_test1vrw6vsvwwe9vwupyfkkeweh23ztd6n0vfydwk823esdz6pc4xqcd5")
                .value(value)
                .scriptRef(plutusScript)
                .build();

        String serHex = HexUtil.encodeHexString(CborSerializationUtil.serialize(txOutput.serialize()));

        TransactionOutput deTxOut = TransactionOutput.deserialize(CborDecoder.decode(HexUtil.decodeHexString(serHex)).get(0));
        String doubleSerHex = HexUtil.encodeHexString(CborSerializationUtil.serialize(deTxOut.serialize()));

        assertThat(doubleSerHex).isEqualTo(serHex);
        assertThat(serHex).isEqualTo("a300581d60dda6418e764ac770244dad9766ea8896dd4dec491aeb1d51cc1a2d0701821a47868c00a1581c0df4e527fb4ed572c6aca78a0e641701c70715261810fa6ee98db9efa14a61737365745f6e616d651a0001e24003d8185182014e4d01000033222220051200120011");
    }


    /**
     * A Byron address with a wider head than needed (cardano-cbor-dataset's
     * {@code byron-payload-array-with-a-wide-head}) stays as read in an output and in a transaction: their bytes are
     * hashed, and the ledger keeps an output's address as read. Only {@code ByronAddress.getCanonicalBytes} writes it
     * short.
     */
    @Test
    void aByronAddressWithAWideHeadKeepsItsBytes() throws Exception {
        String address = "582c82d81858229803581c" + "11".repeat(28) + "a0001a21b3cd0d";
        String output = "82" + address + "1a000f4240";
        String body = "a3" + "00d9010281825820" + "22".repeat(32) + "00" + "0181" + output + "021a0002a8b1";
        String tx = "84" + body + "a0" + "f5" + "f6";

        TransactionOutput txOutput = TransactionOutput.deserialize(CborDecoder.decode(HexUtil.decodeHexString(output)).get(0));
        assertThat(HexUtil.encodeHexString(CborSerializationUtil.serialize(txOutput.serialize()))).isEqualTo(output);

        Transaction transaction = Transaction.deserialize(HexUtil.decodeHexString(tx));
        assertThat(HexUtil.encodeHexString(transaction.serialize())).isEqualTo(tx);
    }

    /**
     * Base58 is quadratic in the address's length, and a Byron address's attributes may be large: an output and a
     * collateral return keep the address they were decoded with, and its text is encoded when it is read.
     */
    @Test
    void aLargeByronAddressIsDecodedInLinearTime() {
        String address = byronAddressWithAttribute(65_536);
        String arrayOutput = "82" + address + "1a000f4240";
        String mapOutput = "a2" + "00" + address + "01" + "1a000f4240";
        String body = "a4" + "00d9010281825820" + "22".repeat(32) + "00" + "0182" + arrayOutput + mapOutput
                + "021a0002a8b1" + "10" + arrayOutput;
        byte[] tx = HexUtil.decodeHexString("84" + body + "a0" + "f5" + "f6");

        assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
            TransactionBody decoded = Transaction.deserialize(tx).getBody();

            assertThat(decoded.getOutputs()).hasSize(2);
            assertThat(decoded.getCollateralReturn()).isNotNull();
        });
    }

    /** A Byron address whose attribute 3 has {@code size} bytes, as an output holds it: a byte string. */
    private static String byronAddressWithAttribute(int size) {
        String payload = "83" + "581c" + "11".repeat(28) + "a103" + "5a" + String.format("%08x", size)
                + "00".repeat(size) + "00";
        CRC32 crc = new CRC32();
        crc.update(HexUtil.decodeHexString(payload));
        String address = "82d818" + "5a" + String.format("%08x", payload.length() / 2) + payload
                + "1a" + String.format("%08x", crc.getValue());
        return "5a" + String.format("%08x", address.length() / 2) + address;
    }

    @Test
    void anOutputDecodedWithAByronAddressEqualsOneBuiltWithItsText() throws Exception {
        TransactionOutput decoded = TransactionOutput.deserialize(CborDecoder.decode(HexUtil.decodeHexString(BYRON_OUTPUT)).get(0));
        TransactionOutput built = new TransactionOutput(BYRON_BASE58, Value.builder().coin(BigInteger.valueOf(1000000)).build());

        assertThat(decoded).isEqualTo(built).hasSameHashCodeAs(built);
        assertThat(decoded.toBuilder().build()).isEqualTo(built);
        assertThat(decoded.toString()).isEqualTo(built.toString());
    }

    @Test
    void theTextOfADecodedByronAddressIsEncodedAtMostOnce() throws Exception {
        TransactionOutput decoded = TransactionOutput.deserialize(CborDecoder.decode(HexUtil.decodeHexString(BYRON_OUTPUT)).get(0));

        String address = decoded.getAddress();

        assertThat(address).isEqualTo(BYRON_BASE58);
        assertThat(decoded.getAddress()).isSameAs(address);
    }

    @Test
    void anInvalidByronAddressIsRefusedWhenItsOutputIsDecoded() throws Exception {
        String wrongChecksum = BYRON_OUTPUT.replace("1a4e47c474", "1a4e47c475");
        DataItem output = CborDecoder.decode(HexUtil.decodeHexString(wrongChecksum)).get(0);

        assertThatThrownBy(() -> TransactionOutput.deserialize(output))
                .isInstanceOf(CborDeserializationException.class)
                .hasMessage("Bytes cannot be converted to bech32 address");
    }

    @Test
    void aDecodedByronAddressIsWrittenBackInAMapOutput() throws Exception {
        String output = "a3" + "00" + "582b" + BYRON_ADDRESS + "01" + "1a000f4240" + "02" + "8201d81842182a";

        TransactionOutput decoded = TransactionOutput.deserialize(CborDecoder.decode(HexUtil.decodeHexString(output)).get(0));

        assertThat(HexUtil.encodeHexString(CborSerializationUtil.serialize(decoded.serialize()))).isEqualTo(output);
    }

    @Test
    void aNewAddressReplacesADecodedByronAddress() throws Exception {
        TransactionOutput decoded = TransactionOutput.deserialize(CborDecoder.decode(HexUtil.decodeHexString(BYRON_OUTPUT)).get(0));

        decoded.setAddress("addr_test1vrw6vsvwwe9vwupyfkkeweh23ztd6n0vfydwk823esdz6pc4xqcd5");

        assertThat(decoded.getAddress()).isEqualTo("addr_test1vrw6vsvwwe9vwupyfkkeweh23ztd6n0vfydwk823esdz6pc4xqcd5");
    }
}
