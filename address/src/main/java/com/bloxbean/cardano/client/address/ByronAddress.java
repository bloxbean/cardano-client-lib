package com.bloxbean.cardano.client.address;

import com.bloxbean.cardano.client.common.model.Network;
import com.bloxbean.cardano.client.common.model.Networks;
import com.bloxbean.cardano.client.crypto.Base58;
import com.bloxbean.cardano.client.crypto.exception.AddressFormatException;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Byron era (bootstrap) address.
 * <p>
 * The address is validated the way the Byron ledger decodes it: the CBOR envelope, the CRC32 checksum, the
 * 28-byte root, the attributes and the address type are all checked. Any network is accepted; use
 * {@link #getNetwork()} or {@link #getProtocolMagic()} to restrict it.
 */
public class ByronAddress {
    private final byte[] bytes;
    // For an address built from bytes, encoded when it is first read: Base58 is quadratic in the address's length,
    // and the attributes may be large. Not volatile, and safe to share between threads: a String is seen whole
    // (JLS 17.5), and a thread that sees null encodes the same text again.
    private String address;
    private final byte[] root;
    private final byte[] derivationPath;
    private final Long protocolMagic;
    private final Map<Integer, byte[]> unknownAttributes;
    private final ByronAddressType byronType;

    /**
     * Create a ByronAddress from its Base58 encoding
     *
     * @param address Base58 encoded Byron address
     * @throws AddressFormatException if the address is not a valid Byron address
     */
    public ByronAddress(String address) {
        this(decodeBase58(address), address);
    }

    /**
     * Create a ByronAddress from its bytes
     *
     * @param bytes Byron address bytes
     * @throws AddressFormatException if the bytes are not a valid Byron address
     */
    public ByronAddress(byte[] bytes) {
        this(bytes, null);
    }

    private ByronAddress(byte[] bytes, String address) {
        ByronAddressDecoder.Decoded decoded = ByronAddressDecoder.decode(bytes);

        this.bytes = bytes.clone();
        this.address = address;
        this.root = decoded.root;
        this.derivationPath = decoded.derivationPath;
        this.protocolMagic = decoded.protocolMagic;
        this.unknownAttributes = decoded.unknownAttributes;
        this.byronType = decoded.type;
    }

    /**
     * Checks that the bytes are a Byron address, exactly as {@link #ByronAddress(byte[])} does, without building an
     * address. For a validator of received bytes, such as the Haskell-strict decoding policy.
     *
     * @param bytes Byron address bytes
     * @throws AddressFormatException if the bytes are not a valid Byron address
     */
    public static void validate(byte[] bytes) {
        if (bytes == null)
            throw new AddressFormatException("Invalid Byron address: null");
        ByronAddressDecoder.decode(bytes);
    }

    private static byte[] decodeBase58(String address) {
        if (address == null)
            throw new AddressFormatException("Invalid Byron address: null");

        return Base58.decode(address);
    }

    public byte[] getBytes() {
        return bytes;
    }

    /**
     * Get the address as the Byron ledger writes it back after decoding it ({@code ToCBOR Address}): every CBOR head in
     * its shortest form, the attributes in ascending key order, and the CRC32 computed over that payload.
     * <p>
     * For an address read in its canonical form, as every address a wallet or this library builds is, this equals
     * {@link #getBytes()}. An address read with wider heads than needed (which the ledger accepts) is written back in a
     * different, equivalent form with a different CRC. {@link #getBytes()} keeps the bytes as read, which a transaction
     * output must keep: its bytes are hashed, and the ledger stores an output's address as read.
     *
     * @return the canonical bytes of the address
     */
    public byte[] getCanonicalBytes() {
        return ByronAddressEncoder.encode(root, derivationPath, protocolMagic, unknownAttributes, byronType);
    }

    public String toBase58() {
        String base58 = address;
        if (base58 == null) {
            base58 = Base58.encode(bytes);
            address = base58;
        }
        return base58;
    }

    public String getAddress() {
        return toBase58();
    }

    /**
     * Get the address root, the 28-byte Blake2b-224 hash of the address type, spending data and attributes
     *
     * @return address root
     */
    public byte[] getRoot() {
        return root.clone();
    }

    /**
     * Get the address type
     *
     * @return {@link ByronAddressType#VerKey} or {@link ByronAddressType#Redeem}
     */
    public ByronAddressType getByronType() {
        return byronType;
    }

    /**
     * Get the protocol magic stored in the address attributes. Mainnet addresses don't carry one.
     *
     * @return protocol magic, or empty for a mainnet address
     */
    public OptionalLong getProtocolMagic() {
        return protocolMagic != null ? OptionalLong.of(protocolMagic) : OptionalLong.empty();
    }

    /**
     * Get the network of this address, derived from its protocol magic.
     *
     * @return {@link Networks#mainnet()} if the address has no protocol magic, the known network with a matching
     * protocol magic, or a testnet {@link Network} with the address's protocol magic otherwise
     */
    public Network getNetwork() {
        if (protocolMagic == null)
            return Networks.mainnet();

        for (Network network : new Network[]{Networks.testnet(), Networks.preprod(), Networks.preview()}) {
            if (network.getProtocolMagic() == protocolMagic)
                return network;
        }

        return new Network(Networks.testnet().getNetworkId(), protocolMagic);
    }

    /**
     * Get the encrypted HD derivation path stored in the address attributes. Only addresses of legacy random
     * wallets (e.g. Daedalus) carry one.
     *
     * @return encrypted derivation path payload, or empty if the address doesn't have one
     */
    public Optional<byte[]> getDerivationPath() {
        return Optional.ofNullable(derivationPath).map(byte[]::clone);
    }

    /**
     * Get the attributes the ledger does not interpret: every attribute other than the derivation path (1) and the
     * protocol magic (2), as the ledger's {@code unknownAttributes} keeps them. The ledger counts their sizes in a
     * bootstrap address's attribute size.
     *
     * @return the attribute values by key, in increasing key order; empty if there are none
     */
    public Map<Integer, byte[]> getUnknownAttributes() {
        Map<Integer, byte[]> copy = new LinkedHashMap<>();
        unknownAttributes.forEach((key, value) -> copy.put(key, value.clone()));
        return copy;
    }
}
