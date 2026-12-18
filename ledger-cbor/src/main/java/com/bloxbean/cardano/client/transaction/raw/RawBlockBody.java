package com.bloxbean.cardano.client.transaction.raw;

import com.bloxbean.cardano.client.common.cbor.CborHead;
import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.exception.CborRuntimeException;
import com.bloxbean.cardano.client.spec.Era;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * A Shelley-family block body built from transactions as submitted, for a block producer: the inverse of
 * {@link RawBlock}. Each transaction's body, witness set and aux data go into the block as their original bytes, never
 * re-serialised, so the block carries every transaction exactly as it was signed: its id, its aux data hash and its
 * witnesses all still match. A re-serialisation can change valid encodings the ledger accepts, such as a chunked
 * metadata string (each chunk at most 64 bytes, the whole longer), an integer not in its shortest form or an
 * indefinite-length array, and the block then fails to decode or validate.
 * <p>
 * Through Conway the body is {@code [transaction_bodies, transaction_witness_sets, auxiliary_data_set
 * (, invalid_transactions)]} with aux data keyed by transaction index in ascending order and, from Alonzo, the
 * indexes of the transactions whose {@code isValid} flag is false. Dijkstra has one body,
 * {@code [transactions, leios / null, peras / null]}, with
 * each validity flag last in its transaction. Variable-length collections are encoded as in the ledger, definite-length
 * up to 23 entries and indefinite-length above ({@code variableListLenEncoding}, {@code variableMapLenEncoding},
 * cardano-ledger-binary {@code Encoder.hs}), so the body is the one cardano-node builds from the same transactions.
 */
public final class RawBlockBody {
    private final Era era;
    private final List<byte[]> parts;
    private final int[] invalidIndexes;

    private RawBlockBody(Era era, List<byte[]> parts, int[] invalidIndexes) {
        this.era = era;
        this.parts = parts;
        this.invalidIndexes = invalidIndexes;
    }

    /**
     * Builds a body without certificates. For a Dijkstra body with certificates use
     * {@link #dijkstra(List, RawLeiosCertificate, byte[])}.
     *
     * @param era          the block's era
     * @param transactions in block order, in any form accepted by {@link RawTx#of(byte[])}. A transaction without
     *                     a validity flag is taken as valid.
     * @return the block body
     * @throws CborRuntimeException     if a transaction is not well-formed or not a Shelley-family transaction
     * @throws IllegalArgumentException if the era has no raw view rules, or a transaction is invalid ({@code isValid}
     *                                  false) in an era before Alonzo, whose blocks cannot mark it
     * @throws NullPointerException     if the era or the transactions are null
     */
    public static RawBlockBody of(Era era, List<byte[]> transactions) {
        EraSpec rules = EraSpec.of(Objects.requireNonNull(era, "era is null"));
        if (rules.blockLayout == BlockLayout.UNIFIED)
            return dijkstra(transactions, null, null);
        Objects.requireNonNull(transactions, "transactions is null");
        int count = transactions.size();
        List<RawTx> txs = new ArrayList<>(count);
        int auxCount = 0;
        for (byte[] transaction : transactions) {
            RawTx tx = RawTx.of(transaction);
            txs.add(tx);
            if (tx.auxData().isPresent())
                auxCount++;
        }

        ByteArrayOutputStream bodies = new ByteArrayOutputStream();
        ByteArrayOutputStream witnessSets = new ByteArrayOutputStream();
        ByteArrayOutputStream auxData = new ByteArrayOutputStream();
        List<Integer> invalid = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            RawTx tx = txs.get(i);
            bodies.writeBytes(tx.body().bytes());
            witnessSets.writeBytes(tx.witnessSet().bytes());
            int index = i;
            tx.auxData().ifPresent(aux -> {
                CborHead.write(auxData, 0, index);
                auxData.writeBytes(aux.bytes());
            });
            if (!tx.isValid())
                invalid.add(i);
        }

        List<byte[]> parts = new ArrayList<>(List.of(container(4, count, bodies), container(4, count, witnessSets),
                container(5, auxCount, auxData)));
        if (rules.blockLayout.invalidTransactions()) {
            ByteArrayOutputStream invalidTransactions = new ByteArrayOutputStream();
            invalid.forEach(index -> CborHead.write(invalidTransactions, 0, index));
            parts.add(container(4, invalid.size(), invalidTransactions));
        } else if (!invalid.isEmpty()) {
            throw new IllegalArgumentException("Transaction " + invalid.get(0) + " is invalid (isValid false); a " + era
                    + " block has no invalid_transactions");
        }
        return new RawBlockBody(era, List.copyOf(parts), invalid.stream().mapToInt(Integer::intValue).toArray());
    }

    /**
     * Builds a unified Dijkstra body. The caller supplies the validity decisions and certificates. As with
     * {@link RawBlock}, this does not check ledger rules or verify signatures.
     * <p>
     * To rebuild a Dijkstra block, retain each transaction's validity flag and extract the Peras payload
     * with {@link RawItems#bytes(CborSpan)}. The span returned by {@link RawBlock#perasCertificate()}
     * includes the CBOR byte string header, which this method writes for you.
     * <pre>{@code
     * List<byte[]> transactions = new ArrayList<>();
     * for (int i = 0; i < block.txCount(); i++)
     *     transactions.add(block.transaction(i).bytes());
     * RawBlockBody body = RawBlockBody.dijkstra(transactions, block.leiosCertificate().orElse(null),
     *         block.perasCertificate().map(RawItems::bytes).orElse(null));
     * }</pre>
     * <p>
     * Experimental: Dijkstra is not final; this may change in any release.
     *
     * @param transactions as for {@link #of(Era, List)}. To keep the flags of an existing Dijkstra block, use
     *                     {@link RawBlock#transaction(int)} bytes. {@link RawBlock#txBytes(int)} omits the flag.
     * @param leios        the Leios certificate, or null
     * @param peras        the Peras certificate payload (without its CBOR byte string header), or null
     * @return the block body
     * @throws CborRuntimeException if a transaction is malformed
     */
    public static RawBlockBody dijkstra(List<byte[]> transactions, RawLeiosCertificate leios, byte[] peras) {
        Objects.requireNonNull(transactions, "transactions is null");
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0x83);
        boolean indefinite = startContainer(body, 4, transactions.size());
        List<Integer> invalid = new ArrayList<>();
        int index = 0;
        for (byte[] transaction : transactions) {
            RawTx tx = RawTx.of(transaction);
            tx.writeForBlock(body);
            if (!tx.isValid())
                invalid.add(index);
            index++;
        }
        if (indefinite)
            body.write(0xff);
        if (leios == null) {
            body.write(0xf6);
        } else {
            body.write(0x82);
            writeBytes(body, leios.signers());
            writeBytes(body, leios.signature());
        }
        if (peras == null)
            body.write(0xf6);
        else
            writeBytes(body, peras);
        return new RawBlockBody(Era.Dijkstra, List.of(body.toByteArray()),
                invalid.stream().mapToInt(Integer::intValue).toArray());
    }

    private static void writeBytes(ByteArrayOutputStream out, byte[] bytes) {
        CborHead.write(out, 2, bytes.length);
        out.writeBytes(bytes);
    }

    public Era era() {
        return era;
    }

    /**
     * @return the block body size the header declares: the encoded size of the body parts
     */
    public long size() {
        long size = 0;
        for (byte[] part : parts)
            size += part.length;
        return size;
    }

    /**
     * @return the block body hash the header declares, as {@link RawBlock#bodyHash()} computes it
     */
    public byte[] hash() {
        if (EraSpec.of(era).blockLayout == BlockLayout.UNIFIED)
            return Blake2bUtil.blake2bHash256(parts.get(0));
        return RawBlock.parallelBodyHash(parts);
    }

    /**
     * @return the indexes of the transactions whose {@code isValid} flag is false, ascending
     */
    public int[] invalidTxIndexes() {
        return invalidIndexes.clone();
    }

    /**
     * @param header the block header, {@code [header_body, body_signature]}, which declares this body's
     *               {@link #size()} and {@link #hash()}
     * @return the block in its hard-fork combinator envelope, {@code [era, [header, body parts...]]}, which
     * {@link RawBlock#of(byte[])} reads back
     * @throws CborRuntimeException if the header is not a single well-formed CBOR array of two items
     */
    public byte[] block(byte[] header) {
        CborSpan headerSpan = CborSpan.of(Objects.requireNonNull(header, "header is null"));
        if (headerSpan.majorType() != 4 || headerSpan.tag() != -1 || headerSpan.size() != 2)
            throw RawTx.error("A block header is an untagged array [header_body, body_signature]", headerSpan);
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(Integer.MAX_VALUE,
                size() + headerSpan.length() + 16));
        CborHead.write(out, 4, 2);
        CborHead.write(out, 0, era.value);
        CborHead.write(out, 4, parts.size() + 1L);
        out.writeBytes(headerSpan.bytes());
        parts.forEach(out::writeBytes);
        return out.toByteArray();
    }

    // An array (major type 4) or a map (5) of entries already encoded: definite-length up to 23 entries, indefinite
    // above, as the ledger's variable length encoding
    private static byte[] container(int major, int entries, ByteArrayOutputStream contents) {
        ByteArrayOutputStream out = new ByteArrayOutputStream(contents.size() + 9);
        boolean indefinite = startContainer(out, major, entries);
        out.writeBytes(contents.toByteArray());
        if (indefinite)
            out.write(0xff);
        return out.toByteArray();
    }

    // Returns whether the caller must close the container with a break.
    private static boolean startContainer(ByteArrayOutputStream out, int major, int entries) {
        if (entries <= 23) {
            CborHead.write(out, major, entries);
            return false;
        }
        out.write(major << 5 | 31);
        return true;
    }

}
