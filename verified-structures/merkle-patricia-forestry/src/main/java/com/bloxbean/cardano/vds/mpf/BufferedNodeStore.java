package com.bloxbean.cardano.vds.mpf;

import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.vds.core.api.NodeStore;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Write buffer over a read-only base store, used by one subtree task of {@link MpfTrie#applyBatch}.
 *
 * <p>Writes stay in memory, in insertion order; reads see the buffer first and then the base store. The base store
 * is never written. A node that is referenced but found in neither raises {@link MissingNodeException}, so the
 * batch can fall back to the serial loop, which handles a missing node exactly as a single {@code put} or
 * {@code delete} does.</p>
 *
 * <p>Not thread-safe: each task owns its buffer.</p>
 */
final class BufferedNodeStore implements NodeStore {
    private final NodeStore base;
    private final LinkedHashMap<Key, byte[]> writes = new LinkedHashMap<>();

    BufferedNodeStore(NodeStore base) {
        this.base = Objects.requireNonNull(base, "base");
    }

    @Override
    public byte[] get(byte[] hash) {
        byte[] buffered = writes.get(new Key(hash));
        if (buffered != null) return buffered;
        byte[] stored = base.get(hash);
        if (stored == null) throw new MissingNodeException(hash);
        return stored;
    }

    @Override
    public void put(byte[] hash, byte[] nodeBytes) {
        Objects.requireNonNull(nodeBytes, "nodeBytes");
        writes.put(new Key(hash.clone()), nodeBytes);
    }

    @Override
    public void delete(byte[] hash) {
        throw new UnsupportedOperationException("trie updates only add nodes");
    }

    /**
     * The buffered nodes reachable from {@code top}, in the order they were first written.
     *
     * <p>The walk stops at nodes that are not buffered: those come from the base store, and so does everything
     * below them. Intermediate nodes that later updates replaced are left out.</p>
     *
     * @param top the subtree root after the updates, or {@code null} when the subtree is now empty
     * @return {@code [hash, encoded node]} pairs to write to the base store
     */
    List<byte[][]> reachableWrites(byte[] top) {
        if (top == null || writes.isEmpty()) return Collections.emptyList();
        Set<Key> reachable = new HashSet<>();
        Deque<byte[]> pending = new ArrayDeque<>();
        pending.push(top);
        while (!pending.isEmpty()) {
            Key key = new Key(pending.pop());
            byte[] encoded = writes.get(key);
            if (encoded == null || !reachable.add(key)) continue;
            Node node = TrieEncoding.decode(encoded);
            if (node instanceof BranchNode) {
                BranchNode branch = (BranchNode) node;
                for (int i = 0; i < 16; i++) {
                    byte[] child = branch.getChild(i);
                    if (child != null && child.length > 0) pending.push(child);
                }
            } else if (node instanceof ExtensionNode) {
                byte[] child = ((ExtensionNode) node).getChild();
                if (child != null && child.length > 0) pending.push(child);
            }
        }
        List<byte[][]> out = new ArrayList<>(reachable.size());
        for (Map.Entry<Key, byte[]> e : writes.entrySet()) {
            if (reachable.contains(e.getKey())) out.add(new byte[][]{e.getKey().bytes, e.getValue()});
        }
        return out;
    }

    /** A node referenced by the trie is in neither the buffer nor the base store (as seen from this thread). */
    static final class MissingNodeException extends RuntimeException {
        MissingNodeException(byte[] hash) {
            super("Node " + HexUtil.encodeHexString(hash) + " not found in the node store", null, false, false);
        }
    }

    private static final class Key {
        private final byte[] bytes;
        private final int hash;

        Key(byte[] bytes) {
            this.bytes = Objects.requireNonNull(bytes, "hash");
            this.hash = Arrays.hashCode(bytes);
        }

        @Override
        public boolean equals(Object o) {
            return o instanceof Key && Arrays.equals(bytes, ((Key) o).bytes);
        }

        @Override
        public int hashCode() {
            return hash;
        }
    }
}
