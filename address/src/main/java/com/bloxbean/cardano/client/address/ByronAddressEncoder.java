package com.bloxbean.cardano.client.address;

import java.io.ByteArrayOutputStream;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.CRC32;

/**
 * Canonical encoder of a Byron address, the bytes the Byron ledger's {@code ToCBOR Address} writes for an address it
 * decoded (cardano-ledger {@code eras/byron/ledger/impl/src/Cardano/Chain/Common/Address.hs}, {@code toCBOR}):
 * <pre>
 * address    = [ #6.24(bytes .cbor payload), crc32 of payload ]       ; encodeCrcProtected (Common/CBOR.hs)
 * payload    = [ root, attributes, type ]
 * attributes = { 1 =&gt; bytes .cbor bytes, 2 =&gt; bytes .cbor uint32, * other key =&gt; its bytes as read }
 * </pre>
 * Every head is written in its shortest form, the attributes in ascending key order ({@code encCBORAttributes},
 * Common/Attributes.hs, a {@code Map Word8}), and the CRC is computed over the payload written here. An address read
 * with a wider head than needed is therefore written back in a different, equivalent form, as the ledger does.
 */
final class ByronAddressEncoder {
    private static final int MAJOR_UINT = 0;
    private static final int MAJOR_BYTES = 2;
    private static final int MAJOR_ARRAY = 4;
    private static final int MAJOR_MAP = 5;
    private static final int MAJOR_TAG = 6;
    private static final long CBOR_IN_CBOR_TAG = 24;
    private static final int ATTR_DERIVATION_PATH = 1;
    private static final int ATTR_PROTOCOL_MAGIC = 2;

    private ByronAddressEncoder() {
    }

    static byte[] encode(byte[] root, byte[] derivationPath, Long protocolMagic, Map<Integer, byte[]> unknownAttributes,
                         ByronAddressType type) {
        Map<Integer, byte[]> attributes = new TreeMap<>(unknownAttributes);
        if (derivationPath != null)
            attributes.put(ATTR_DERIVATION_PATH, bytes(derivationPath));
        if (protocolMagic != null)
            attributes.put(ATTR_PROTOCOL_MAGIC, head(MAJOR_UINT, protocolMagic));

        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        payload.writeBytes(head(MAJOR_ARRAY, 3));
        payload.writeBytes(bytes(root));
        payload.writeBytes(head(MAJOR_MAP, attributes.size()));
        for (Map.Entry<Integer, byte[]> attribute : attributes.entrySet()) {
            payload.writeBytes(head(MAJOR_UINT, attribute.getKey()));
            payload.writeBytes(bytes(attribute.getValue()));
        }
        payload.writeBytes(head(MAJOR_UINT, type.getValue()));
        byte[] body = payload.toByteArray();

        CRC32 crc32 = new CRC32();
        crc32.update(body);

        ByteArrayOutputStream address = new ByteArrayOutputStream();
        address.writeBytes(head(MAJOR_ARRAY, 2));
        address.writeBytes(head(MAJOR_TAG, CBOR_IN_CBOR_TAG));
        address.writeBytes(bytes(body));
        address.writeBytes(head(MAJOR_UINT, crc32.getValue()));
        return address.toByteArray();
    }

    private static byte[] bytes(byte[] value) {
        byte[] head = head(MAJOR_BYTES, value.length);
        byte[] item = new byte[head.length + value.length];
        System.arraycopy(head, 0, item, 0, head.length);
        System.arraycopy(value, 0, item, head.length, value.length);
        return item;
    }

    /** The shortest head of the major type with the argument, an unsigned value of at most 64 bits. */
    private static byte[] head(int majorType, long argument) {
        int major = majorType << 5;
        if (argument >= 0 && argument < 24)
            return new byte[]{(byte) (major | argument)};
        int width;
        int info;
        if (argument >= 0 && argument <= 0xFFL) {
            width = 1;
            info = 24;
        } else if (argument >= 0 && argument <= 0xFFFFL) {
            width = 2;
            info = 25;
        } else if (argument >= 0 && argument <= 0xFFFFFFFFL) {
            width = 4;
            info = 26;
        } else {
            width = 8;
            info = 27;
        }
        byte[] head = new byte[1 + width];
        head[0] = (byte) (major | info);
        for (int i = 0; i < width; i++)
            head[width - i] = (byte) (argument >>> (8 * i));
        return head;
    }
}
