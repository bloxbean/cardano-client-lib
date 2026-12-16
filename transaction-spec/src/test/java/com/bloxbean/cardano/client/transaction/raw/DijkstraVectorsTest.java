package com.bloxbean.cardano.client.transaction.raw;

import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.exception.CborRuntimeException;
import com.bloxbean.cardano.client.plutus.spec.PlutusV4Script;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionBody;
import com.bloxbean.cardano.client.transaction.spec.TransactionWitnessSet;
import com.bloxbean.cardano.client.transaction.util.TransactionUtil;
import com.bloxbean.cardano.client.transaction.util.RawModels;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.bloxbean.cardano.client.util.HexUtil.decodeHexString;
import static com.bloxbean.cardano.client.util.HexUtil.encodeHexString;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * ADR 0003 I15: every Dijkstra test vector reads and walks with no rejection, and every hash and id matches the
 * vector's, compared on the reader's original bytes. The vectors are {@code cbor/dijkstra-vectors.json}: from Haskell
 * code or from networks of Haskell nodes, each with its source and the values recorded there.
 */
class DijkstraVectorsTest {

    /** Unknown, out-of-era, extra, repeated and missing items, and values of the wrong shape (D6). */
    static final FormatPolicy STRUCTURE = StrictLedgerPolicy.INSTANCE;

    private record Vector(String name, String kind, JsonNode expected, byte[] cbor) {
    }

    private static List<Vector> vectors() throws IOException {
        try (InputStream in = DijkstraVectorsTest.class.getResourceAsStream("/cbor/dijkstra-vectors.json")) {
            List<Vector> vectors = new ArrayList<>();
            for (JsonNode item : new ObjectMapper().readTree(in).get("items")) {
                vectors.add(new Vector(item.get("name").asText(), item.get("kind").asText(), item.get("expected"),
                        decodeHexString(item.get("cbor").asText())));
            }
            return vectors;
        }
    }

    private static List<Vector> vectors(String... kinds) throws IOException {
        List<String> wanted = List.of(kinds);
        return vectors().stream().filter(vector -> wanted.contains(vector.kind())).toList();
    }

    @Test
    void everyKindHasItsVectors() throws IOException {
        Map<String, Integer> kinds = new HashMap<>();
        for (Vector vector : vectors())
            kinds.merge(vector.kind(), 1, Integer::sum);
        assertThat(kinds).containsEntry("block", 20).containsEntry("header", 2).containsEntry("mempool_tx", 13)
                .containsEntry("block_tx", 4).containsEntry("leios_certificate", 3).containsEntry("eb_references", 3);
    }

    // ---- blocks and headers ----

    @Test
    void rebuildingEveryDijkstraBlockReproducesItsBytesAndHeaderCommitments() throws IOException {
        for (Vector vector : vectors("block")) {
            RawBlock original = block(vector.cbor());
            List<byte[]> transactions = new ArrayList<>();
            for (int i = 0; i < original.txCount(); i++)
                transactions.add(original.transaction(i).bytes());
            RawBlockBody body = RawBlockBody.dijkstra(transactions, original.leiosCertificate().orElse(null),
                    original.perasCertificate().map(RawItems::bytes).orElse(null));

            assertThat(body.size()).as(vector.name()).isEqualTo(original.rawHeader().bodySize());
            assertThat(body.hash()).as(vector.name()).isEqualTo(original.rawHeader().bodyHash());
            assertThat(body.invalidTxIndexes()).as(vector.name()).isEqualTo(original.invalidTxIndexes());
            byte[] rebuilt = body.block(original.header().bytes());
            // Some vectors are bare blocks. The writer always supplies the hard-fork envelope.
            CborSpan top = CborSpan.of(vector.cbor());
            byte[] actual = top.get(0).majorType() == 0 ? rebuilt : CborSpan.of(rebuilt).get(1).bytes();
            assertThat(actual).as(vector.name()).isEqualTo(vector.cbor());
        }
    }

    @Test
    void everyBlockReadsAndWalksWithItsRecordedValues() throws IOException {
        Map<String, String> hashes = new HashMap<>();
        int withCertificate = 0;
        for (Vector vector : vectors("block")) {
            RawBlock block = block(vector.cbor());
            RawHeader header = block.rawHeader();
            JsonNode expected = vector.expected();
            String name = vector.name();
            // A 10-item header hashes whole. The 12-item ones hash whole on the Leios prototypes before
            // cardano-ledger 40ab7c1582, and their body and raw signature from it on (leiosHeaderHash: the
            // rc-2026w49 vectors, and theRc2026w49BlocksHashTheBodyAndRawSignature).
            byte[] wholeHeaderHash = Blake2bUtil.blake2bHash256(block.header().bytes());
            byte[] networkHash = expected.path("leiosHeaderHash").asBoolean(false) ? header.hash() : wholeHeaderHash;
            hashes.put(name, encodeHexString(networkHash));

            assertThat(block.era()).as(name).isEqualTo(Era.Dijkstra);
            assertThat(header.bodyHash()).as(name).isEqualTo(block.bodyHash());
            assertThat(header.bodySize()).as(name).isEqualTo(blockBody(vector.cbor()).length());
            if (expected.get("headerItems").asInt() == 10)
                assertThat(header.hash()).as(name).isEqualTo(wholeHeaderHash);
            else
                assertThat(header.hash()).as(name).isEqualTo(leiosHeaderHash(block.header()));
            if (expected.has("blockHash"))
                assertThat(encodeHexString(networkHash)).as(name).isEqualTo(expected.get("blockHash").asText());
            if (expected.has("blockNumber"))
                assertThat(header.blockNumber()).as(name).isEqualTo(expected.get("blockNumber").asLong());
            if (expected.has("slot"))
                assertThat(header.slot()).as(name).isEqualTo(expected.get("slot").asLong());
            if (expected.has("prevHash")) {
                assertThat(header.prevHash().map(hash -> encodeHexString(hash))).as(name)
                        .contains(expected.get("prevHash").asText());
            }
            if (expected.has("txCount"))
                assertThat(block.txCount()).as(name).isEqualTo(expected.get("txCount").asInt());
            assertHeaderLayout(header, expected.get("headerItems").asInt(), name);

            boolean certified = expected.path("leiosCertificate").asBoolean(false);
            assertThat(block.leiosCertificate().isPresent()).as(name).isEqualTo(certified);
            if (header.leiosCertInBody().isPresent())
                assertThat(header.leiosCertInBody()).as(name).contains(certified);
            if (certified) {
                withCertificate++;
                assertThat(block.leiosCertificate().orElseThrow().signature()).as(name).hasSize(48);
            }
            if (expected.has("leiosSigners")) {
                assertThat(encodeHexString(block.leiosCertificate().orElseThrow().signers())).as(name)
                        .isEqualTo(expected.get("leiosSigners").asText());
            }
            // a valid block at the pin has no Peras certificate (BlockBody/Internal.hs)
            assertThat(block.perasCertificate()).as(name).isEmpty();
            assertThat(block.invalidTransactions()).as(name).isEmpty();
            assertThatThrownBy(block::transactionBodies).isInstanceOf(UnsupportedOperationException.class);

            assertTransactions(block, vector.cbor(), name);
            RawHeader.walk(block.header(), Era.Dijkstra, STRUCTURE);
        }
        assertThat(withCertificate).isEqualTo(6);
        // a certifying block's previous block is the announcing one (rc-2026w41, rc-2026w49)
        int linked = 0;
        for (Vector certifying : vectors("block")) {
            if (!certifying.expected().has("prevIs"))
                continue;
            assertThat(block(certifying.cbor()).rawHeader().prevHash().map(hash -> encodeHexString(hash)))
                    .as(certifying.name()).contains(hashes.get(certifying.expected().get("prevIs").asText()));
            linked++;
        }
        assertThat(linked).isEqualTo(2);
    }

    /**
     * Two consecutive rc-2026w49 Musashi blocks, as served: the hash of 31395's header by cardano-ledger 40ab7c1582's
     * rule (body, then raw KES signature) is the chain's hash of that block and 31396's prev_hash; the whole-header
     * hash is neither.
     */
    @Test
    void theRc2026w49BlocksHashTheBodyAndRawSignature() throws IOException {
        Vector first = vector("rc-2026w49-block-31395");
        Vector second = vector("rc-2026w49-block-31396");
        RawBlock block = block(first.cbor());
        byte[] hash = block.rawHeader().hash();

        assertThat(block.rawHeader().bodySpan().size()).isEqualTo(12);
        assertThat(encodeHexString(hash))
                .isEqualTo("1f246918d375e967f7a6645e8c7d9905080dfbdb8706803fb26ad1b274c32afb");
        assertThat(block(second.cbor()).rawHeader().prevHash().map(prev -> encodeHexString(prev)))
                .contains(encodeHexString(hash));
        assertThat(hash).isEqualTo(leiosHeaderHash(block.header()))
                .isNotEqualTo(Blake2bUtil.blake2bHash256(block.header().bytes()));
        assertThat(RawHeader.of(block.header()).hash()).isEqualTo(hash);
    }

    private static Vector vector(String name) throws IOException {
        return vectors().stream().filter(v -> v.name().equals(name)).findFirst().orElseThrow();
    }

    // The Leios header hash: the header body's original bytes, then the raw KES signature.
    private static byte[] leiosHeaderHash(CborSpan header) {
        byte[] body = header.get(0).bytes();
        byte[] signature = RawItems.bytes(header.get(1));
        byte[] hashed = Arrays.copyOf(body, body.length + signature.length);
        System.arraycopy(signature, 0, hashed, body.length, signature.length);
        return Blake2bUtil.blake2bHash256(hashed);
    }

    // Each transaction as the block gives it, and as it was submitted.
    private static void assertTransactions(RawBlock block, byte[] cbor, String name) {
        List<CborSpan> transactions = blockBody(cbor).get(0).items();
        assertThat(block.txCount()).as(name).isEqualTo(transactions.size());
        List<Integer> invalid = new ArrayList<>();
        for (int i = 0; i < block.txCount(); i++) {
            CborSpan original = transactions.get(i);
            RawTx tx = block.tx(i);
            // the block transaction as encoded, whose parts are tx(i)'s spans
            CborSpan transaction = block.transaction(i);
            assertThat(transaction.bytes()).isEqualTo(original.bytes());
            assertThat(transaction.get(0).bytes()).isEqualTo(tx.body().bytes());
            assertThat(transaction.get(1).bytes()).isEqualTo(tx.witnessSet().bytes());
            assertThat(transaction.get(2).isNull() ? null : transaction.get(2).bytes())
                    .isEqualTo(tx.auxData().map(CborSpan::bytes).orElse(null));
            assertThat(tx.txId()).isEqualTo(Blake2bUtil.blake2bHash256(original.get(0).bytes()));
            assertThat(tx.isValid()).isEqualTo(original.get(3).asBoolean());
            if (!tx.isValid())
                invalid.add(i);
            byte[] submitted = block.txBytes(i);
            assertThat(submitted[0]).as(name).isEqualTo((byte) 0x83);
            RawTx resubmitted = RawTx.of(submitted);
            assertThat(resubmitted.txId()).isEqualTo(tx.txId());
            assertThat(resubmitted.auxData().map(CborSpan::bytes).orElse(null))
                    .isEqualTo(original.get(2).isNull() ? null : original.get(2).bytes());
            // the block form read on its own: the flag is last
            RawTx alone = RawTx.of(original.bytes());
            assertThat(alone.txId()).isEqualTo(tx.txId());
            assertThat(alone.isValid()).isEqualTo(tx.isValid());

            RawTx.walk(original, Era.Dijkstra, STRUCTURE);
            RawTx.walk(submitted, Era.Dijkstra, STRUCTURE);
            readEverything(tx);
        }
        assertThat(block.invalidTxIndexes()).as(name).containsExactly(invalid.stream().mapToInt(i -> i).toArray());
    }

    @Test
    void everyHeaderReadsAndWalksWithItsRecordedValues() throws IOException {
        for (Vector vector : vectors("header")) {
            CborSpan span = CborSpan.of(vector.cbor());
            RawHeader header = RawHeader.of(span, Era.Dijkstra);
            JsonNode expected = vector.expected();
            String name = vector.name();
            assertHeaderLayout(header, expected.get("headerItems").asInt(), name);
            if (expected.has("blockHash"))
                assertThat(encodeHexString(header.hash())).as(name).isEqualTo(expected.get("blockHash").asText());
            if (expected.has("blockNumber"))
                assertThat(header.blockNumber()).as(name).isEqualTo(expected.get("blockNumber").asLong());
            if (expected.has("slot"))
                assertThat(header.slot()).as(name).isEqualTo(expected.get("slot").asLong());
            if (expected.has("prevHash")) {
                assertThat(header.prevHash().map(hash -> encodeHexString(hash))).as(name)
                        .contains(expected.get("prevHash").asText());
            }
            if (expected.has("protocolMajor"))
                assertThat(header.protocolMajor()).as(name).isEqualTo(expected.get("protocolMajor").asLong());
            assertThat(RawHeader.of(span).hash()).isEqualTo(header.hash());
            RawHeader.walk(span, Era.Dijkstra, STRUCTURE);
        }
    }

    /** DijkstraNet's first header from chain-sync is the header of its first block from block-fetch. */
    @Test
    void theDijkstraNetHeaderIsItsBlocksHeader() throws IOException {
        Vector header = vectors("header").stream().filter(v -> v.name().equals("dijkstranet-first-header"))
                .findFirst().orElseThrow();
        Vector block = vectors("block").stream().filter(v -> v.name().equals("dijkstranet-first-block"))
                .findFirst().orElseThrow();
        assertThat(block(block.cbor()).header().bytes()).isEqualTo(header.cbor());
    }

    /** ADR 0003 I14: a 12-item header is refused where Conway is meant, as before D4a. */
    @Test
    void aTwelveItemHeaderIsStillRefusedAsConway() throws IOException {
        int refused = 0;
        for (Vector vector : vectors("header", "block")) {
            CborSpan header = vector.kind().equals("header") ? CborSpan.of(vector.cbor())
                    : block(vector.cbor()).header();
            if (vector.expected().get("headerItems").asInt() != 12)
                continue;
            assertThatThrownBy(() -> RawHeader.walk(header, FormatPolicy.ACCEPT_ALL))
                    .isInstanceOf(CborRuntimeException.class).hasMessageContaining("15 or 10 items, found 12");
            assertThatThrownBy(() -> RawHeader.of(header, Era.Conway)).isInstanceOf(CborRuntimeException.class);
            refused++;
        }
        assertThat(refused).isEqualTo(20);
    }

    private static void assertHeaderLayout(RawHeader header, int items, String name) {
        assertThat(header.bodySpan().size()).as(name).isEqualTo(items);
        assertThat(header.vrfResult()).as(name).isPresent();
        assertThat(header.leiosCertInBody().isPresent()).as(name).isEqualTo(items == 12);
        if (items == 10)
            assertThat(header.ebReferencesAnnouncement()).as(name).isEmpty();
        header.ebReferencesAnnouncement().ifPresent(announcement -> {
            assertThat(announcement.hash()).as(name).hasSize(32);
            assertThat(announcement.size()).as(name).isPositive();
        });
        header.protocolMinor();
        header.hotVkey();
        header.kesPeriod();
    }

    // ---- transactions ----

    /** KleioScan serves these two sub-transactions on their own (the vectors' README, section 6): they have no fee. */
    private static final List<String> STANDALONE_SUB_TRANSACTIONS = List.of("kleioscan-musashi-5d76e2e9",
            "kleioscan-musashi-deb6542d");

    @Test
    void everyTransactionReadsAndWalksWithItsRecordedId() throws IOException {
        for (Vector vector : vectors("mempool_tx", "block_tx")) {
            RawTx tx = RawTx.of(vector.cbor());
            JsonNode expected = vector.expected();
            String name = vector.name();
            assertThat(tx.txId()).as(name).isEqualTo(Blake2bUtil.blake2bHash256(tx.body().bytes()));
            if (expected.has("txId"))
                assertThat(encodeHexString(tx.txId())).as(name).isEqualTo(expected.get("txId").asText());
            RawTxBody body = tx.body(Era.Dijkstra);
            if (expected.has("subTxCount"))
                assertThat(body.subTransactions()).as(name).hasSize(expected.get("subTxCount").asInt());
            if (expected.has("plutusV4Scripts")) {
                assertThat(tx.witnessSet(Era.Dijkstra).plutusV4Scripts().orElse(List.of())).as(name)
                        .hasSize(expected.get("plutusV4Scripts").asInt());
            }
            // the block form has its flag last, the other forms none or third
            assertThat(vector.cbor()[0]).as(name).isEqualTo(vector.kind().equals("block_tx") ? (byte) 0x84
                    : (byte) 0x83);
            if (STANDALONE_SUB_TRANSACTIONS.contains(name)) {
                assertThat(body.fee()).as(name).isEmpty();
                TxBodyField.SUB_RECORD.walk(tx.body(), Era.Dijkstra, STRUCTURE);
                WitnessSetField.RECORD.walk(tx.witnessSet(), Era.Dijkstra, STRUCTURE);
            } else {
                RawTx.walk(vector.cbor(), Era.Dijkstra, STRUCTURE);
            }
            readEverything(tx);
            RawTx lenient = RawTx.lenient(vector.cbor());
            assertThat(lenient.txId()).isEqualTo(tx.txId());
            assertThat(lenient.isValid()).isEqualTo(tx.isValid());
        }
    }

    /**
     * cardano-ledger's golden Dijkstra transaction: a sub-transaction, Plutus V4 witnesses, a script credential guard,
     * reward-account keyed intervals, and pool registrations with and without a BLS key.
     */
    @Test
    void theLedgersGoldenTransactionHasEveryNewField() throws Exception {
        Vector golden = vectors("mempool_tx").stream().filter(v -> v.name().equals("ledger-golden-tx")).findFirst()
                .orElseThrow();
        RawTx tx = RawTx.of(golden.cbor());
        RawTxBody body = tx.body(Era.Dijkstra);
        assertThat(body.subTransactions()).hasSize(1);
        assertThat(body.requiredSigners()).isEmpty();
        assertThat(body.guards().orElseThrow()).anyMatch(RawCredential::isScript);
        assertThat(body.directDeposits()).isNotEmpty();
        assertThat(body.accountBalanceIntervals()).isNotEmpty();
        assertThat(tx.witnessSet(Era.Dijkstra).plutusV4Scripts().orElseThrow()).isNotEmpty();
        assertThat(tx.witnessSet(Era.Dijkstra).scripts()).hasSizeGreaterThan(tx.scripts().size());
        List<RawCertificate> pools = body.certificates().stream()
                .filter(cert -> cert.kind() == CertKind.POOL_REGISTRATION).toList();
        assertThat(pools).anyMatch(cert -> cert.blsKey().isPresent());
        assertThat(pools).anyMatch(cert -> cert.blsKey().isEmpty());
        for (RawCertificate pool : pools) {
            pool.blsKey().ifPresent(key -> {
                assertThat(key.publicKey()).hasSize(96);
                assertThat(key.proofOfPossession()).hasSize(48);
            });
            assertThat(pool.pledge()).isNotNull();
            assertThat(pool.margin()).isNotNull();
        }
        RawTx sub = body.subTransactions().get(0);
        assertThat(sub.isValid()).isTrue();
        assertThat(sub.txId()).isEqualTo(Blake2bUtil.blake2bHash256(sub.body().bytes()));
        assertThat(sub.body(Era.Dijkstra).fee()).isEmpty();
        assertThat(sub.witnessSet(Era.Dijkstra).plutusV4Scripts().orElseThrow()).isNotEmpty();
        // a Plutus V4 script maps to its model (ADR 0004), with the hash of the original bytes
        RawScript v4 = tx.witnessSet(Era.Dijkstra).plutusV4Scripts().orElseThrow().get(0);
        assertThat(RawModels.toScript(v4)).isInstanceOf(PlutusV4Script.class)
                .satisfies(script -> assertThat(script.getScriptHash()).isEqualTo(v4.hash()));

        // the ledger's encoder wrote keys 14 (tag 258, list order), 25 and 26 (Haskell's order): CCL writes them the
        // same, item by item. No vector has key 24
        assertWrittenAsReceived(golden, 14, 25, 26);
    }

    /** A real transaction with key 27, whose single entry has a chunked account: written item by item the same. */
    @Test
    void startingIntervalsAreWrittenAsReceived() throws Exception {
        assertWrittenAsReceived(vectors("mempool_tx").stream().filter(v -> v.name().equals("musashi-indef-bytes1"))
                .findFirst().orElseThrow(), 14, 26, 27);
    }

    // Each body key, read into the model and written in Dijkstra, holds the same items in the same order as received.
    private static void assertWrittenAsReceived(Vector vector, int... keys) throws Exception {
        Map<Long, CborSpan> received = new HashMap<>();
        for (Map.Entry<CborSpan, CborSpan> entry : RawTx.of(vector.cbor()).body().entries())
            received.put(entry.getKey().asLong(), entry.getValue());
        byte[] body = CborSpan.of(Transaction.deserialize(vector.cbor(), Era.Dijkstra).serialize()).get(0).bytes();
        Map<Long, CborSpan> written = new HashMap<>();
        for (Map.Entry<CborSpan, CborSpan> entry : CborSpan.of(body).entries())
            written.put(entry.getKey().asLong(), entry.getValue());
        for (int key : keys)
            assertSameItems(written.get((long) key), received.get((long) key), vector.name() + " key " + key);
    }

    // The same items in the same order, with the same tags; a byte string by its content, as chunks are the sender's.
    private static void assertSameItems(CborSpan written, CborSpan received, String where) {
        assertThat(written.tag()).as(where).isEqualTo(received.tag());
        CborSpan left = written.isTagged() ? written.untag() : written;
        CborSpan right = received.isTagged() ? received.untag() : received;
        assertThat(left.majorType()).as(where).isEqualTo(right.majorType());
        switch (left.majorType()) {
            case 2 -> assertThat(left.byteString()).as(where).isEqualTo(right.byteString());
            case 4 -> {
                assertThat(left.items()).as(where).hasSameSizeAs(right.items());
                for (int i = 0; i < left.items().size(); i++)
                    assertSameItems(left.items().get(i), right.items().get(i), where + "[" + i + "]");
            }
            case 5 -> {
                assertThat(left.entries()).as(where).hasSameSizeAs(right.entries());
                for (int i = 0; i < left.entries().size(); i++) {
                    assertSameItems(left.entries().get(i).getKey(), right.entries().get(i).getKey(),
                            where + " key " + i);
                    assertSameItems(left.entries().get(i).getValue(), right.entries().get(i).getValue(),
                            where + " value " + i);
                }
            }
            default -> assertThat(left.bytes()).as(where).isEqualTo(right.bytes());
        }
    }

    /**
     * ADR 0004 W3, W5: each transaction read into the model in Dijkstra writes back in Dijkstra to bytes that read, in
     * Dijkstra, to the same model and write the same bytes again; the reader's id of them is the model's
     * {@code getTxHash}. A transaction marked invalid is not written in Dijkstra.
     */
    @Test
    void everyTransactionWritesBackInDijkstraWithTheSameValues() throws Exception {
        int written = 0;
        for (Vector vector : vectors("mempool_tx", "block_tx")) {
            String name = vector.name();
            Transaction model = Transaction.deserialize(vector.cbor(), Era.Dijkstra);
            assertThat(model.getEra()).as(name).isEqualTo(Era.Dijkstra);
            if (!model.isValid()) {
                assertThatThrownBy(model::serialize).as(name).hasStackTraceContaining("marked invalid");
                continue;
            }
            byte[] bytes = model.serialize();
            Transaction read = Transaction.deserialize(bytes, Era.Dijkstra);
            // the models have no equals throughout (certificates, cost models, metadata): compare what they write,
            // and the Dijkstra fields, which have
            assertThat(read.serialize()).as(name).isEqualTo(bytes);
            TransactionBody body = read.getBody();
            assertThat(body.getGuards()).as(name).isEqualTo(model.getBody().getGuards());
            assertThat(body.getRequiredTopLevelGuards()).as(name)
                    .isEqualTo(model.getBody().getRequiredTopLevelGuards());
            assertThat(body.getDirectDeposits()).as(name).isEqualTo(model.getBody().getDirectDeposits());
            assertThat(body.getAccountBalanceIntervals()).as(name)
                    .isEqualTo(model.getBody().getAccountBalanceIntervals());
            assertThat(body.getStartingAccountBalanceIntervals()).as(name)
                    .isEqualTo(model.getBody().getStartingAccountBalanceIntervals());
            assertThat(plutusV4Scripts(read)).as(name).isEqualTo(plutusV4Scripts(model));
            RawTx raw = RawTx.of(bytes);
            assertThat(bytes[0]).as(name).isEqualTo((byte) 0x83);
            assertThat(encodeHexString(raw.txId())).as(name).isEqualTo(TransactionUtil.getTxHash(model));
            assertThat(raw.body(Era.Dijkstra).subTransactions()).as(name)
                    .hasSameSizeAs(RawTx.of(vector.cbor()).body(Era.Dijkstra).subTransactions());
            written++;
        }
        assertThat(written).isEqualTo(17);
    }

    private static Optional<List<PlutusV4Script>> plutusV4Scripts(Transaction transaction) {
        return Optional.ofNullable(transaction.getWitnessSet()).map(TransactionWitnessSet::getPlutusV4Scripts);
    }

    // Reads every field of the body, the witness set and the aux data in Dijkstra, sub-transactions included.
    private static void readEverything(RawTx tx) {
        RawTxBody body = tx.body(Era.Dijkstra);
        body.inputs();
        body.outputs();
        body.fee();
        body.ttl();
        body.certificates().forEach(DijkstraVectorsTest::readCertificate);
        body.withdrawals();
        body.auxDataHash();
        body.validityStart();
        body.mint();
        body.scriptDataHash();
        body.collateral();
        assertThat(body.requiredSigners()).isEmpty();
        body.guards().ifPresent(guards -> guards.forEach(RawCredential::hash));
        body.networkId();
        body.collateralReturn();
        body.totalCollateral();
        body.referenceInputs();
        body.votingProcedures().ifPresent(RawVotingProcedures::voters);
        body.proposalProcedures();
        body.currentTreasury();
        body.donation();
        body.requiredTopLevelGuards().forEach(guard -> guard.credential().hash());
        body.directDeposits();
        body.accountBalanceIntervals();
        body.startingAccountBalanceIntervals();
        RawWitnessSet witnesses = tx.witnessSet(Era.Dijkstra);
        witnesses.vkeyWitnesses();
        witnesses.bootstrapWitnesses();
        witnesses.datums();
        witnesses.redeemers().ifPresent(redeemers -> redeemers.forEach(RawRedeemer::units));
        witnesses.scripts().forEach(RawScript::hash);
        tx.auxData(Era.Dijkstra).ifPresent(aux -> aux.scripts().forEach(RawScript::hash));
        tx.outputs().forEach(output -> output.scriptRef().ifPresent(RawScript::hash));
        for (RawTx sub : body.subTransactions()) {
            assertThat(sub.isValid()).isTrue();
            readEverything(sub);
        }
    }

    private static void readCertificate(RawCertificate cert) {
        if (cert.kind() == CertKind.POOL_REGISTRATION) {
            cert.blsKey();
            cert.relays().forEach(RawRelay::kind);
            cert.poolMetadata();
            cert.poolOwners();
        }
    }

    // ---- Leios ----

    @Test
    void everyLeiosCertificateReads() throws IOException {
        Map<String, Integer> signers = Map.of("ledger-leios-cert-pv12", 1, "ledger-leios-cert-pv13", 1,
                "ledger-leios-cert-1000", 125);
        for (Vector vector : vectors("leios_certificate")) {
            RawLeiosCertificate certificate = RawLeiosCertificate.of(CborSpan.of(vector.cbor()));
            assertThat(certificate.signers()).as(vector.name()).hasSize(signers.get(vector.name()));
            assertThat(certificate.signature()).as(vector.name()).hasSize(48);
        }
    }

    @Test
    void everyEndorserBlockReferenceHasItsAnnouncedHashAndSize() throws IOException {
        for (Vector vector : vectors("eb_references")) {
            RawEbReferences references = RawEbReferences.of(vector.cbor());
            JsonNode expected = vector.expected();
            String name = vector.name();
            assertThat(encodeHexString(references.hash())).as(name).isEqualTo(expected.get("hash").asText());
            assertThat(references.span().length()).as(name).isEqualTo(expected.get("size").asInt());
            List<RawEbReferences.Entry> entries = references.entries();
            assertThat(entries).as(name).hasSize(expected.get("count").asInt());
            assertThat(encodeHexString(entries.get(0).txHash())).as(name)
                    .isEqualTo(expected.get("firstKey").asText());
            assertThat(entries.get(0).size()).as(name).isEqualTo(expected.get("firstSize").asLong());
        }
    }

    // ---- helpers ----

    // A Dijkstra block, enveloped [8, block] or bare.
    private static RawBlock block(byte[] cbor) {
        CborSpan top = CborSpan.of(cbor);
        boolean enveloped = top.size() == 2 && top.get(0).majorType() == 0;
        if (enveloped) {
            assertThat(BlockEnvelope.of(cbor).eraIndex()).isEqualTo(Era.Dijkstra.value);
            return RawBlock.of(cbor);
        }
        return RawBlock.of(cbor, Era.Dijkstra);
    }

    private static CborSpan blockBody(byte[] cbor) {
        CborSpan top = CborSpan.of(cbor);
        CborSpan block = top.size() == 2 && top.get(0).majorType() == 0 ? top.get(1) : top;
        return block.get(1);
    }
}
