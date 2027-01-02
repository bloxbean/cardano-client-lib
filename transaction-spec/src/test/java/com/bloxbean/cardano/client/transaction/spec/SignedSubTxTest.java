package com.bloxbean.cardano.client.transaction.spec;

import com.bloxbean.cardano.client.common.cbor.CborSerializationUtil;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.crypto.bip32.HdKeyGenerator;
import com.bloxbean.cardano.client.crypto.bip32.HdKeyPair;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.TransactionSigner;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.util.TransactionBytes;
import com.bloxbean.cardano.client.util.HexUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SignedSubTxTest {
    private static final HdKeyPair ALICE = new HdKeyGenerator().getRootKeyPairFromEntropy(new byte[16]);
    private static final HdKeyPair BOB = new HdKeyGenerator().getRootKeyPairFromEntropy(new byte[32]);
    private static final String INPUT = "0081825820" + "11".repeat(32) + "00";
    private static final String OUTPUT = "018182581d60" + "22".repeat(28) + "1a00989680";
    // Reversed key order and an untagged input set. Rebuilding this body changes its ID.
    private static final String BODY = "a2" + OUTPUT + INPUT;

    private static byte[] signed(String body, HdKeyPair key) {
        return TransactionSigner.INSTANCE.sign(HexUtil.decodeHexString("83" + body + "a0f6"), key);
    }

    @Test
    void keepsOriginalBodyAndAllWitnessBytesThroughParentSigning() throws Exception {
        byte[] bytes = signed(BODY, ALICE);
        var first = SignedSubTx.fromCbor(bytes);
        var second = SignedSubTx.fromCbor(signed("a3" + INPUT + OUTPUT + "031864", BOB));
        bytes[1] = 0;
        first.toCbor()[1] = 0;
        assertThat(first.toCbor()).isEqualTo(signed(BODY, ALICE));
        assertThat(first.getTxId()).isEqualTo(HexUtil.encodeHexString(
                Blake2bUtil.blake2bHash256(HexUtil.decodeHexString(BODY))));

        var parent = new TransactionBytes(new Transaction().serialize(Era.Dijkstra));
        byte[] assembled = parent.withSignedSubTransactions(Era.Dijkstra, List.of(first, second)).getTxBytes();
        var raw = RawTx.of(TransactionSigner.INSTANCE.sign(assembled, BOB));
        var children = raw.body(Era.Dijkstra).subTransactions();
        assertThat(children).hasSize(2);
        assertThat(children.get(0).span().bytes()).isEqualTo(first.toCbor());
        assertThat(children.get(1).span().bytes()).isEqualTo(second.toCbor());
        assertThat(raw.txId()).isEqualTo(RawTx.of(assembled).txId());
        var rebuilt = SubTransaction.from(children.get(0), Era.Dijkstra);
        assertThat(CborSerializationUtil.serialize(rebuilt.serialize(Era.Dijkstra))).isNotEqualTo(first.toCbor());
        assertThatThrownBy(() -> parent.withSignedSubTransactions(Era.Conway, List.of(first)))
                .hasMessageContaining("Dijkstra");
        assertThatThrownBy(() -> parent.withSignedSubTransactions(Era.Dijkstra, List.of(first, first)))
                .hasMessageContaining("Duplicate");
        assertThatThrownBy(() -> new TransactionBytes(raw.span().bytes())
                .withSignedSubTransactions(Era.Dijkstra, List.of(first))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void detectsSubstitutionEvenWithAValidSignatureAndTheSameBodyId() {
        var alice = SignedSubTx.fromCbor(signed(BODY, ALICE));
        var bob = SignedSubTx.fromCbor(signed(BODY, BOB));
        assertThat(bob.getTxId()).isEqualTo(alice.getTxId());
        assertThat(bob.getCborHash()).isNotEqualTo(alice.getCborHash());
        assertThatThrownBy(() -> SignedSubTx.fromCbor(bob.toCbor(), alice.getTxId(), alice.getCborHash()))
                .hasMessageContaining("CBOR hash");
        assertThatThrownBy(() -> SignedSubTx.fromCbor(bob.toCbor(), "00".repeat(32), bob.getCborHash()))
                .hasMessageContaining("ID mismatch");
    }

    @Test
    void rejectsCorruptionMissingWitnessTrailingBytesAndWrongEnvelope() {
        byte[] bytes = signed(BODY, ALICE);
        bytes[bytes.length - 2] ^= 1;
        assertThatThrownBy(() -> SignedSubTx.fromCbor(bytes)).hasMessageContaining("signature");
        for (String malformed : List.of("83" + BODY + "a0f6", "84" + BODY + "a0f5f6",
                "83" + BODY + "a0a0", HexUtil.encodeHexString(signed(BODY, ALICE)) + "00")) {
            assertThatThrownBy(() -> SignedSubTx.fromCbor(HexUtil.decodeHexString(malformed)))
                    .isInstanceOf(RuntimeException.class);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"0200", "0d80", "1700", "1601", "0700", "181c00", "0080", "03f6"})
    void rejectsForbiddenDuplicateAndMalformedFieldsEvenWithValidSignature(String field) {
        byte[] bad = signed("a3" + INPUT + OUTPUT + field, ALICE);
        assertThatThrownBy(() -> SignedSubTx.fromCbor(bad)).isInstanceOf(RuntimeException.class);
    }
}
