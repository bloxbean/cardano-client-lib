package com.bloxbean.cardano.client.transaction.spec;

import co.nstant.in.cbor.CborException;
import com.bloxbean.cardano.client.common.cbor.CborSerializationUtil;
import com.bloxbean.cardano.client.common.cbor.CborSpan;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.crypto.config.CryptoConfiguration;
import com.bloxbean.cardano.client.exception.CborRuntimeException;
import com.bloxbean.cardano.client.exception.CborSerializationException;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.HaskellPolicy;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.raw.RawVkeyWitness;
import com.bloxbean.cardano.client.transaction.raw.TxBodyField;
import com.bloxbean.cardano.client.transaction.raw.WitnessSetField;
import com.bloxbean.cardano.client.util.HexUtil;

import java.io.ByteArrayOutputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import java.util.function.UnaryOperator;

/**
 * An immutable, independently signed Dijkstra child. Experimental, for offline use only.
 * Signature verification alone establishes neither input ownership nor balance or availability.
 * The original bytes, including witness encoding, are part of the parent's signed body.
 */
public final class SignedSubTx {
    private static final Set<Long> PAYMENT_FIELDS = Set.of(TxBodyField.INPUTS.key(), TxBodyField.OUTPUTS.key(),
            TxBodyField.TTL.key(), TxBodyField.VALIDITY_START.key(), TxBodyField.NETWORK.key(),
            TxBodyField.REFERENCE_INPUTS.key(), TxBodyField.REQUIRED_TOP_LEVEL_GUARDS.key(), TxBodyField.MINT.key(), TxBodyField.SCRIPT_DATA_HASH.key());

    private final byte[] cbor;
    private final String txId;
    private final Set<String> signerHashes;

    private SignedSubTx(byte[] cbor, byte[] id, Set<String> signerHashes) {
        this.cbor = cbor;
        this.txId = HexUtil.encodeHexString(id);
        this.signerHashes = Set.copyOf(signerHashes);
    }

    /** Check each signer before passing the complete encoded child to the next one. */
    public static SignedSubTx sign(SubTransaction child, List<UnaryOperator<byte[]>> signers) {
        if (signers.isEmpty())
            throw new IllegalArgumentException("A payment sub-transaction requires a signer");
        byte[] bytes;
        try {
            bytes = CborSerializationUtil.serialize(child.serialize(Era.Dijkstra));
        } catch (CborException | CborSerializationException e) {
            throw new CborRuntimeException("Cannot encode payment sub-transaction", e);
        }
        return signEncoded(bytes, signers);
    }

    /** Sign the original, frozen encoding and verify every witness before progressing. */
    public static SignedSubTx signEncoded(byte[] bytes, List<UnaryOperator<byte[]>> signers) {
        if (signers.isEmpty())
            throw new IllegalArgumentException("A payment sub-transaction requires a signer");
        bytes = bytes.clone();
        RawTx unsigned = payment(bytes);
        if (!unsigned.vkeyWitnesses().isEmpty())
            throw new IllegalArgumentException("Expected an unsigned sub-transaction");
        byte[] body = unsigned.body().bytes();
        byte[] redeemers = unsigned.witnessField(5).map(item -> item.bytes()).orElse(null);
        byte[] scripts = unsigned.witnessField(8).map(item -> item.bytes()).orElse(null);
        var ordered = List.copyOf(signers);
        SignedSubTx signed = verify(ordered.get(0).apply(bytes), body);
        signed.requireFrozenScripts(redeemers, scripts);
        for (int i = 1; i < ordered.size(); i++) {
            SignedSubTx next = verify(ordered.get(i).apply(signed.toCbor()), body);
            next.requireFrozenScripts(redeemers, scripts);
            if (!next.signerHashes.containsAll(signed.signerHashes))
                throw new IllegalArgumentException("Signer removed an earlier sub-transaction witness");
            signed = next;
        }
        return signed;
    }

    /** Read exactly one signed payment child, verifying every supplied signature over its original body. */
    public static SignedSubTx fromCbor(byte[] bytes) {
        return verify(bytes, null);
    }

    /** Resolve a pinned artifact. A matching body ID alone would allow witness substitution. */
    public static SignedSubTx fromCbor(byte[] bytes, String expectedTxId, String expectedCborHash) {
        SignedSubTx child = fromCbor(bytes);
        if (!child.getTxId().equalsIgnoreCase(expectedTxId))
            throw new IllegalArgumentException("Sub-transaction ID mismatch");
        if (!child.getCborHash().equalsIgnoreCase(expectedCborHash))
            throw new IllegalArgumentException("Sub-transaction CBOR hash mismatch");
        return child;
    }

    private static SignedSubTx verify(byte[] bytes, byte[] expectedBody) {
        byte[] copy = bytes.clone();
        RawTx raw = payment(copy);
        if (expectedBody != null && !Arrays.equals(expectedBody, raw.body().bytes()))
            throw new IllegalArgumentException("Signer changed the sub-transaction body");
        byte[] id = raw.txId();
        Set<String> signers = new HashSet<>();
        var verifier = CryptoConfiguration.INSTANCE.getEd25519Verifier();
        for (var span : raw.vkeyWitnesses()) {
            RawVkeyWitness witness = RawVkeyWitness.of(span);
            if (!verifier.verify(witness.signature(), id, witness.vkey()))
                throw new IllegalArgumentException("Invalid sub-transaction signature");
            if (!signers.add(HexUtil.encodeHexString(Blake2bUtil.blake2bHash224(witness.vkey()))))
                throw new IllegalArgumentException("Repeated sub-transaction verification key");
        }
        if (signers.isEmpty())
            throw new IllegalArgumentException("Missing sub-transaction signature");
        return new SignedSubTx(copy, id, signers);
    }

    private void requireFrozenScripts(byte[] redeemers, byte[] scripts) {
        var raw = RawTx.of(cbor);
        if (!Arrays.equals(redeemers, raw.witnessField(5).map(item -> item.bytes()).orElse(null))
                || !Arrays.equals(scripts, raw.witnessField(8).map(item -> item.bytes()).orElse(null)))
            throw new IllegalArgumentException("Signer changed frozen script witnesses");
    }

    private static RawTx payment(byte[] bytes) {
        RawTx raw = RawTx.of(bytes);
        if (raw.span().size() != 3 || !raw.span().get(2).isNull())
            throw new IllegalArgumentException("Expected [payment body, witnesses, null]");
        for (var entry : raw.body().entries()) {
            long key = entry.getKey().asLong();
            if (!PAYMENT_FIELDS.contains(key))
                throw new IllegalArgumentException("Unsupported payment sub-transaction body key " + key);
        }
        checkPaymentBody(raw);
        checkWitnesses(raw);
        var body = raw.body(Era.Dijkstra);
        if (body.inputs().isEmpty() || body.outputs().isEmpty())
            throw new IllegalArgumentException("A payment child requires inputs and outputs");
        if (body.ttl().isPresent() && Long.compareUnsigned(body.validityStart().orElse(0), body.ttl().getAsLong()) >= 0)
            throw new IllegalArgumentException("Empty sub-transaction validity interval");
        for (var output : body.outputs()) {
            if (output.datumHash().isPresent() || output.inlineDatum().isPresent()
                    || output.scriptRef().filter(script -> script.type() != 4 || script.span().byteString().length == 0).isPresent())
                throw new IllegalArgumentException("Only plain payment outputs are supported");
        }
        return raw;
    }

    private static void checkWitnesses(RawTx raw) {
        boolean script = raw.witnessField(5).isPresent();
        if (script != raw.bodyField(11).isPresent()
                || (!script && (raw.witnessField(8).isPresent() || raw.bodyField(9).isPresent())))
            throw new IllegalArgumentException("Incomplete V4 child witnesses");
        var entries = raw.witnessSet().entries();
        if (raw.witnessSet().majorType() != 5 || entries.size() > 3)
            throw new IllegalArgumentException("Invalid child witnesses");
        var shared = new ByteArrayOutputStream();
        shared.write(0xa0 + entries.size());
        for (var entry : entries) {
            long key = entry.getKey().asLong();
            if (entry.getKey().majorType() != 0 || (key != 0 && key != 5 && key != 8))
                throw new IllegalArgumentException("Unsupported child witness " + key);
            // Keys 7 and 8 have the same nonempty set of byte strings shape. Only the validation
            // copy uses the older table. Hashes and script languages always use the original key.
            shared.write(key == 8 ? 7 : (int) key);
            shared.writeBytes(entry.getValue().bytes());
        }
        HaskellPolicy.CONWAY.walk(WitnessSetField.RECORD, shared.toByteArray());
        if (script && raw.witnessField(5).orElseThrow().size() != raw.redeemers().size())
            throw new IllegalArgumentException("Duplicate V4 redeemer");
    }

    private static void checkPaymentBody(RawTx raw) {
        // V4 and V3 reference scripts share the same byte-string shape. Validate
        // only a copy, replacing the exact language field of each V4 script.
        var languages = new ArrayList<CborSpan>();
        var replacements = new ArrayList<byte[]>();
        for (var output : raw.outputs()) {
            if (output.scriptRef().filter(script -> script.type() == 4).isPresent()) {
                var ref = output.span().field(3).orElseThrow();
                if (ref.untag().isIndefinite())
                    throw new IllegalArgumentException("Expected a definite embedded V4 script");
                var language = ref.embedded().get(0);
                if (language.length() != 1 || language.majorType() != 0)
                    throw new IllegalArgumentException("Expected a canonical V4 language");
                languages.add(language);
                replacements.add(new byte[]{3});
            }
        }
        var body = languages.isEmpty() ? raw.body() : CborSpan.of(raw.body().replacing(languages, replacements));
        if (raw.bodyField(24).isEmpty()) {
            HaskellPolicy.CONWAY.walk(TxBodyField.SUB_RECORD, body);
            return;
        }
        // Guard credentials and arguments use the original Dijkstra spans.
        // Validate the remaining fields as a shared payment record. Never sign or hash this projection.
        var entries = body.entries();
        if (raw.body().majorType() != 5 || entries.size() > PAYMENT_FIELDS.size())
            throw new IllegalArgumentException("Invalid guarded payment body");
        var shared = new ByteArrayOutputStream();
        shared.write(0xa0 + entries.size() - 1);
        int guards = 0;
        for (var entry : entries) {
            if (entry.getKey().asLong() == TxBodyField.REQUIRED_TOP_LEVEL_GUARDS.key()) {
                if (++guards != 1 || entry.getKey().majorType() != 0 || entry.getValue().size() != 1)
                    throw new IllegalArgumentException("Expected one top-level guard");
                var guard = raw.body(Era.Dijkstra).requiredTopLevelGuards().get(0);
                if (guard.credential().hash().length != 28 || guard.credential().isScript() != (guard.data() != null))
                    throw new IllegalArgumentException("Invalid guard credential or argument");
                if (guard.data() != null) {
                    // Reuse the ledger reader's Plutus data rule via a single-item datum set.
                    var witness = new ByteArrayOutputStream();
                    witness.writeBytes(new byte[]{(byte) 0xa1, 4, (byte) 0x81});
                    witness.writeBytes(guard.data().span().bytes());
                    HaskellPolicy.CONWAY.walk(WitnessSetField.RECORD, witness.toByteArray());
                }
            } else {
                shared.writeBytes(entry.getKey().bytes());
                shared.writeBytes(entry.getValue().bytes());
            }
        }
        HaskellPolicy.CONWAY.walk(TxBodyField.SUB_RECORD, shared.toByteArray());
    }

    /** Detached spending references for tracking or cancelling an order. */
    public List<TransactionInput> getInputs() {
        return RawTx.of(cbor).body(Era.Dijkstra).inputs().stream()
                .map(input -> new TransactionInput(HexUtil.encodeHexString(input.transactionId()), input.index())).toList();
    }

    public OptionalLong getValidTo() {
        return RawTx.of(cbor).body(Era.Dijkstra).ttl();
    }

    public byte[] toCbor() {
        return cbor.clone();
    }

    /** Hex-encoded hash of the original body. */
    public String getTxId() {
        return txId;
    }

    /** Hex-encoded hash of the whole artifact, including witnesses. */
    public String getCborHash() {
        return HexUtil.encodeHexString(Blake2bUtil.blake2bHash256(cbor));
    }

    public Set<String> getSignerHashes() {
        return signerHashes;
    }
}
