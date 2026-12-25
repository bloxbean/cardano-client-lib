package com.bloxbean.cardano.client.cip.cip67;

import com.bloxbean.cardano.client.crypto.Utils;
import org.junit.jupiter.api.Test;

import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

public class CIP67AssetNameUtilTest {

    @Test
    void labelToPrefixTest() {
        byte[] prefixAsBytes = CIP67AssetNameUtil.labelToPrefix(222);
        byte[] expectedValue = {0, 13, -31, 64};
        assertTrue(Arrays.equals(prefixAsBytes, expectedValue)); // corresponding to 0x000de140
    }

    @Test
    void prefixToLabelTest() {
        int label = 0;
        label = CIP67AssetNameUtil.prefixToLabel(new byte[]{0, 13, -31, 64});
        assertEquals(222, label);
    }

    @Test
    void isValidAssetNameFromBytes() {
        byte[] assetName = new byte[4];
        Utils.uint32ToByteArrayBE(0x000de140, assetName, 0);
        boolean isValid = CIP67AssetNameUtil.isValidAssetName(assetName);
        assertEquals(true, isValid);
    }

    @Test
    void isValidAssetNameTestCorrectName() {
        boolean isValid = CIP67AssetNameUtil.isValidAssetName(0x000de140);
        assertEquals(true, isValid);
    }

    @Test
    void isValidAssetNameTestWrongPadding() {
        boolean isValid = CIP67AssetNameUtil.isValidAssetName(0x000de141);
        assertEquals(false, isValid);

        isValid = CIP67AssetNameUtil.isValidAssetName(0x100de140);
        assertEquals(false, isValid);
    }

    @Test
    void isValidAssetNameChecksEveryPaddingBit() {
        for (int bit : new int[]{0, 1, 2, 3, 28, 29, 30, 31}) {
            assertEquals(false, CIP67AssetNameUtil.isValidAssetName(0x000de140 | (1 << bit)), "bit " + bit);
        }
    }

    @Test
    void isValidAssetNameWrongChecksum() {
        boolean isValid = CIP67AssetNameUtil.isValidAssetName(0x000de130);
        assertEquals(false, isValid);
    }
}
