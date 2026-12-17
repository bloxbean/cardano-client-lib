package com.bloxbean.cardano.client.function.helper;

import com.bloxbean.cardano.client.exception.CborSerializationException;
import com.bloxbean.cardano.client.function.TxBuilder;
import com.bloxbean.cardano.client.function.exception.TxBuildException;
import com.bloxbean.cardano.client.plutus.spec.PlutusV1Script;
import com.bloxbean.cardano.client.plutus.spec.PlutusV2Script;
import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import com.bloxbean.cardano.client.plutus.spec.PlutusV4Script;
import com.bloxbean.cardano.client.spec.Script;
import com.bloxbean.cardano.client.transaction.spec.AuxiliaryData;
import com.bloxbean.cardano.client.transaction.spec.MultiAsset;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionWitnessSet;
import com.bloxbean.cardano.client.transaction.spec.script.NativeScript;
import com.bloxbean.cardano.client.transaction.util.UniqueList;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/**
 * Provides helper methods to transform a {@link Transaction} to add minting related data
 */
public class MintCreators {

    /**
     * Function to add mint related data to <code>{@link Transaction}</code>
     * <br>Adds <code>MultiAsset</code> to mint field of <code>TransactionBody</code>.
     * <br>Adds policy script to <code>TransactionWitnessSet</code>
     * @param script     Script instance
     * @param multiAsset MultiAsset to mint
     * @return <code>{@link TxBuilder}</code> function
     */
    public static TxBuilder mintCreator(Script script, MultiAsset multiAsset) {
        return mintCreator(script, multiAsset, false);
    }

    /**
     * Function to add mint related data to <code>{@link Transaction}</code>
     * <br>Adds <code>MultiAsset</code> to mint field of <code>TransactionBody</code>.
     * <br>Adds policy script to <code>TransactionWitnessSet</code>
     * <br>Optionally adds the policy script to <code>AuxiliaryData</code>.
     * @param script     Script instance
     * @param multiAsset MultiAsset to mint
     * @param inclScriptInAuxData Add the policy script to <code>AuxiliaryData</code> field
     * @return <code>{@link TxBuilder}</code> function
     */
    public static TxBuilder mintCreator(Script script, MultiAsset multiAsset, boolean inclScriptInAuxData) {
        Objects.requireNonNull(script);
        Objects.requireNonNull(multiAsset);

        return (context, transaction) -> {
            checkTransactionForNullValuesAndInitializeIfRequired(transaction, inclScriptInAuxData);

            if (transaction.getBody().getMint() == null) {
                transaction.getBody().setMint(List.of(multiAsset));
            } else {
                List<MultiAsset> multiAssets = transaction.getBody().getMint();
                // Check if a MultiAsset with the same policyId already exists. If yes, merge the assets
                MultiAsset existingMultiAsset = multiAssets.stream()
                        .filter(ma -> ma.getPolicyId().equals(multiAsset.getPolicyId()))
                        .findFirst()
                        .orElse(null);

                if (existingMultiAsset != null) {
                    multiAssets.remove(existingMultiAsset);
                    MultiAsset mergedMultiAsset = existingMultiAsset.add(multiAsset);
                    multiAssets.add(mergedMultiAsset);
                } else {
                    multiAssets.add(multiAsset);
                }
            }

            if (script instanceof PlutusV4Script v4) {
                attachV4Policy(transaction, v4, inclScriptInAuxData);
                return;
            }

            if (inclScriptInAuxData) {
                if (script instanceof NativeScript) {
                    if (!transaction.getAuxiliaryData().getNativeScripts().contains(script))
                        transaction.getAuxiliaryData().getNativeScripts().add((NativeScript) script);
                } else if (script instanceof PlutusV1Script) {
                    if (!transaction.getAuxiliaryData().getPlutusV1Scripts().contains(script))
                        transaction.getAuxiliaryData().getPlutusV1Scripts().add((PlutusV1Script) script);
                } else if (script instanceof PlutusV2Script) {
                    if (!transaction.getAuxiliaryData().getPlutusV2Scripts().contains(script))
                        transaction.getAuxiliaryData().getPlutusV2Scripts().add((PlutusV2Script) script);
                } else if (script instanceof PlutusV3Script) {
                    if (!transaction.getAuxiliaryData().getPlutusV3Scripts().contains(script))
                        transaction.getAuxiliaryData().getPlutusV3Scripts().add((PlutusV3Script) script);
                }
            }

            if (script instanceof NativeScript) {
                if (!transaction.getWitnessSet().getNativeScripts().contains(script))
                    transaction.getWitnessSet().getNativeScripts().add((NativeScript) script);
            } else if (script instanceof PlutusV1Script) {
                if (!transaction.getWitnessSet().getPlutusV1Scripts().contains(script))
                    transaction.getWitnessSet().getPlutusV1Scripts().add((PlutusV1Script) script);
            } else if (script instanceof PlutusV2Script) {
                if (!transaction.getWitnessSet().getPlutusV2Scripts().contains(script))
                    transaction.getWitnessSet().getPlutusV2Scripts().add((PlutusV2Script) script);
            } else if (script instanceof PlutusV3Script) {
                if (!transaction.getWitnessSet().getPlutusV3Scripts().contains(script))
                    transaction.getWitnessSet().getPlutusV3Scripts().add((PlutusV3Script) script);
            }
        };
    }

    private static void attachV4Policy(Transaction transaction, PlutusV4Script policy, boolean includeInAuxData) {
        TransactionWitnessSet witnesses = transaction.getWitnessSet();
        if (witnesses.getPlutusV4Scripts() == null)
            witnesses.setPlutusV4Scripts(new UniqueList<>());
        addV4PolicyOnce(witnesses.getPlutusV4Scripts(), policy);

        if (includeInAuxData) {
            AuxiliaryData auxiliaryData = transaction.getAuxiliaryData();
            if (auxiliaryData.getPlutusV4Scripts() == null)
                auxiliaryData.setPlutusV4Scripts(new ArrayList<>());
            addV4PolicyOnce(auxiliaryData.getPlutusV4Scripts(), policy);
        }
    }

    private static void addV4PolicyOnce(List<PlutusV4Script> scripts, PlutusV4Script policy) {
        // A restored script may have lost its description. Only the script bytes identify the V4 policy.
        try {
            byte[] body = policy.serializeScriptBody();
            for (PlutusV4Script existing : scripts) {
                if (Arrays.equals(body, existing.serializeScriptBody()))
                    return;
            }
            scripts.add(policy);
        } catch (CborSerializationException e) {
            throw new TxBuildException("Failed to serialize Plutus V4 minting policy", e);
        }
    }

    private static void checkTransactionForNullValuesAndInitializeIfRequired(Transaction transaction, boolean inclScriptToAuxData) {
        if (inclScriptToAuxData) {
            AuxiliaryData auxiliaryData = transaction.getAuxiliaryData();
            if (auxiliaryData == null) {
                transaction.setAuxiliaryData(new AuxiliaryData());
                auxiliaryData = transaction.getAuxiliaryData();
            }

            if (auxiliaryData.getNativeScripts() == null) {
                auxiliaryData.setNativeScripts(new ArrayList<>());
            }
        }

        if (transaction.getWitnessSet() == null)
            transaction.setWitnessSet(new TransactionWitnessSet());

        if (transaction.getWitnessSet().getNativeScripts() == null) {
            transaction.getWitnessSet().setNativeScripts(new ArrayList<>());
        }
    }
}
