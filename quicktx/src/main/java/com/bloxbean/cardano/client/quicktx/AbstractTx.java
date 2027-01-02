package com.bloxbean.cardano.client.quicktx;

import com.bloxbean.cardano.client.api.UtxoSupplier;
import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.function.TxBuilder;
import com.bloxbean.cardano.client.function.TxOutputBuilder;
import com.bloxbean.cardano.client.function.exception.TxBuildException;
import com.bloxbean.cardano.client.function.helper.InputBuilders;
import com.bloxbean.cardano.client.function.helper.MintUtil;
import com.bloxbean.cardano.client.function.helper.RedeemerUtil;
import com.bloxbean.cardano.client.function.helper.WithdrawalUtil;
import com.bloxbean.cardano.client.metadata.Metadata;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.client.plutus.spec.Redeemer;
import com.bloxbean.cardano.client.plutus.spec.RedeemerTag;
import com.bloxbean.cardano.client.quicktx.intent.*;
import com.bloxbean.cardano.client.spec.Script;
import com.bloxbean.cardano.client.transaction.spec.*;
import com.bloxbean.cardano.client.util.HexUtil;
import com.bloxbean.cardano.hdwallet.Wallet;
import lombok.NonNull;
import lombok.extern.slf4j.Slf4j;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

@Slf4j
public abstract class AbstractTx<T> {
    protected String changeAddress;

    //Required for script
    protected PlutusData changeData;
    protected String changeDatahash;

    protected boolean hasMultiAssetMinting;

    // Function-based lazy UTXO resolver for script transactions
    protected Function<UtxoSupplier, List<Utxo>> lazyUtxoResolver;

    protected List<TxIntent> intentions;

    /**
     * Build-local overlay of intents prepared by QuickTx extensions for the current build. Never
     * part of {@link #getIntentions()}, so a plan is not changed by building it. Installed by
     * {@link #preparedIntents(List)} for exactly one build and cleared again when that build ends,
     * whether it succeeded or failed, so it is empty whenever no build is running.
     */
    private List<TxIntent> preparedIntents = List.of();

    // Deposit resolution configuration (set via QuickTxBuilder.TxContext)
    protected String depositPayerAddress;
    protected DepositMode depositMode = DepositMode.AUTO;

    void setDepositPayer(String address) {
        this.depositPayerAddress = address;
    }

    void setDepositMode(DepositMode mode) {
        this.depositMode = mode != null ? mode : DepositMode.AUTO;
    }

    /**
     * Install the intents an extension prepared for this build. Package-private: called by
     * {@code QuickTxBuilder} once extensions have run, before this transaction is completed, and
     * again with an empty list once the build has finished.
     */
    void preparedIntents(List<TxIntent> prepared) {
        this.preparedIntents = prepared == null ? List.of() : List.copyOf(prepared);
    }

    /**
     * The intents this build evaluates: the authored ones followed by the prepared overlay.
     * {@link #getIntentions()} deliberately stays authored-only.
     *
     * @return authored intents plus the build-local prepared intents, in that order
     */
    protected List<TxIntent> effectiveIntentions() {
        List<TxIntent> authored = getIntentions();
        if (preparedIntents.isEmpty()) return authored;
        List<TxIntent> all = new ArrayList<>(authored.size() + preparedIntents.size());
        all.addAll(authored);
        all.addAll(preparedIntents);
        return all;
    }

    /**
     * Add an output to the transaction. This method can be called multiple times to add multiple outputs.
     *
     * @param address Address to send the output
     * @param amount  Amount to send
     * @return T
     */
    public T payToAddress(String address, Amount amount) {
        return payToAddress(address, List.of(amount), null, null, null, null);
    }

    /**
     * Add an output to the transaction. This method can be called multiple times to add multiple outputs.
     *
     * @param address Address to send the output
     * @param amounts List of Amount to send
     * @return T
     */
    public T payToAddress(String address, List<Amount> amounts) {
        return payToAddress(address, amounts, null, null, null, null);
    }

    /**
     * Add an output to the transaction. This method can be called multiple times to add multiple outputs.
     *
     * @param address address
     * @param amounts List of Amount to send
     * @param script  Reference Script
     * @return T
     */
    public T payToAddress(String address, List<Amount> amounts, Script script) {
        return payToAddress(address, amounts, null, null, script, null);
    }

    /**
     * Add an output to the transaction. This method can be called multiple times to add multiple outputs.
     *
     * @param address address
     * @param amount  Amount to send
     * @param script  Reference Script
     * @return T
     */
    public T payToAddress(String address, Amount amount, Script script) {
        return payToAddress(address, List.of(amount), null, null, script, null);
    }

    /**
     * Add an output to the transaction. This method can be called multiple times to add multiple outputs.
     *
     * @param address        address
     * @param amounts        List of Amount to send
     * @param scriptRefBytes Reference Script bytes
     * @return T
     */
    public T payToAddress(String address, List<Amount> amounts, byte[] scriptRefBytes) {
        return payToAddress(address, amounts, null, null, null, scriptRefBytes);
    }

    /**
     * Add an output at contract address with amount and inline datum.
     *
     * @param address contract address
     * @param amount  amount
     * @param datum   inline datum
     * @return T
     */
    public T payToContract(String address, Amount amount, PlutusData datum) {
        return payToAddress(address, List.of(amount), null, datum, null, null);
    }

    /**
     * Add an output at contract address with amounts and inline datum.
     *
     * @param address contract address
     * @param amounts amounts
     * @param datum   inline datum
     * @return T
     */
    public T payToContract(String address, List<Amount> amounts, PlutusData datum) {
        return payToAddress(address, amounts, null, datum, null, null);
    }

    /**
     * Add an output at contract address with amount and datum hash.
     *
     * @param address   contract address
     * @param amount    amount
     * @param datumHash datum hash
     * @return T
     */
    public T payToContract(String address, Amount amount, String datumHash) {
        return payToAddress(address, List.of(amount), HexUtil.decodeHexString(datumHash), null, null, null);
    }

    /**
     * Add an output at contract address with amount and datum hash.
     *
     * @param address   contract address
     * @param amounts   list of amounts
     * @param datumHash datum hash
     * @return T
     */
    public T payToContract(String address, List<Amount> amounts, String datumHash) {
        return payToAddress(address, amounts, HexUtil.decodeHexString(datumHash), null, null, null);
    }

    /**
     * Add an output at contract address with amounts, inline datum and reference script.
     *
     * @param address   address
     * @param amounts   List of Amount to send
     * @param datum     Plutus data
     * @param refScript Reference Script
     * @return T
     */
    public T payToContract(String address, List<Amount> amounts, PlutusData datum, Script refScript) {
        return payToAddress(address, amounts, null, datum, refScript, null);
    }

    /**
     * Add an output at a contract address with specified amount, inline datum, and a reference script.
     *
     * @param address   the contract address to which the amount will be sent
     * @param amount    the amount to be sent to the contract address
     * @param datum     Plutus data
     * @param refScript Reference Script
     * @return T
     */
    public T payToContract(String address, Amount amount, PlutusData datum, Script refScript) {
        return payToAddress(address, List.of(amount), null, datum, refScript, null);
    }

    /**
     * Add an output at contract address with amounts, inline datum and reference script bytes.
     *
     * @param address        address
     * @param amounts        List of Amount to send
     * @param datum          Plutus data
     * @param scriptRefBytes Reference Script bytes
     * @return T
     */
    public T payToContract(String address, List<Amount> amounts, PlutusData datum, byte[] scriptRefBytes) {
        return payToAddress(address, amounts, null, datum, null, scriptRefBytes);
    }

    /**
     * Add an output to the transaction.
     *
     * @param address        address
     * @param amounts        List of Amount to send
     * @param datumHash      datum hash
     * @param datum          inline datum
     * @param scriptRef      Reference Script
     * @param scriptRefBytes Reference Script bytes
     * @return T
     */
    protected T payToAddress(String address, List<Amount> amounts, byte[] datumHash, PlutusData datum, Script scriptRef, byte[] scriptRefBytes) {
        if (scriptRef != null && scriptRefBytes != null && scriptRefBytes.length > 0)
            throw new TxBuildException("Both scriptRef and scriptRefBytes cannot be set. Only one of them can be set");

        if (datumHash != null && datumHash.length > 0 && datum != null)
            throw new TxBuildException("Both datumHash and datum cannot be set. Only one of them can be set");

        // Create and store payment intention with original objects
        PaymentIntent.PaymentIntentBuilder builder = PaymentIntent.builder()
            .address(address)
            .amounts(amounts);

        if (datum != null) {
            builder.datum(datum);
        } else if (datumHash != null) {
            builder.datumHashBytes(datumHash);
        }

        if (scriptRef != null) {
            builder.refScript(scriptRef);
        } else if (scriptRefBytes != null) {
            builder.scriptRefBytes(scriptRefBytes);
        }

        PaymentIntent intention = builder.build();

        if (intentions == null) {
            intentions = new ArrayList<>();
        }
        intentions.add(intention);

        return (T) this;
    }

    /**
     * Donate to treasury
     * @param currentTreasuryValue current treasury value
     * @param donationAmount donation amount in lovelace
     * @return T
     */
    public T donateToTreasury(@NonNull BigInteger currentTreasuryValue, @NonNull BigInteger donationAmount) {
        // Create and store donation intention
        DonationIntent intention = DonationIntent.of(currentTreasuryValue, donationAmount);

        if (intentions == null) {
            intentions = new ArrayList<>();
        }
        intentions.add(intention);

        return (T) this;
    }

    // ========== Intent-Based Recording ==========

    /**
     * Process all recorded intentions using three-phase architecture.
     * This is called automatically at the beginning of complete().
     *
     * Phase 1: Collect and compose all TxOutputBuilders from intentions
     * Phase 2: Build inputs (UTXO selection) - handled in complete()
     * Phase 3: Apply all transaction transformations - handled in complete()
     */
    protected TxOutputBuilder preComplete() {
        List<TxIntent> allIntentions = effectiveIntentions();
        if (allIntentions.isEmpty()) {
            return null;
        }

        // Create IntentContext for intention processing
        IntentContext intentContext = IntentContext.builder()
            .fromAddress(getFromAddress())
            .changeAddress(getChangeAddress())
            .build();

        // Phase 1: Collect and compose all TxOutputBuilders
        TxOutputBuilder composedOutputBuilder = allIntentions.stream()
            .map(intention -> intention.outputBuilder(intentContext))
            .filter(Objects::nonNull)
            .reduce(TxOutputBuilder::and)
            .orElse(null);

        return composedOutputBuilder;
    }

    /**
     * Apply all intention transformations (Phase 3).
     * This is called after UTXO selection in complete().
     */
    protected TxBuilder applyIntentions() {
        List<TxIntent> allIntentions = effectiveIntentions();
        if (allIntentions.isEmpty()) {
            return (ctx, txn) -> { /* no-op */ };
        }

        // Create IntentContext for intention processing
        IntentContext intentContext = IntentContext.builder()
            .fromAddress(getFromAddress())
            .changeAddress(getChangeAddress())
            .build();

        // This ensures all intents are valid before any transaction building begins
        for (TxIntent intention : allIntentions) {
            intention.validate();
        }

        // Phase 3: Apply all transformations (pre-processing + transaction changes)
        TxBuilder combinedBuilder = (ctx, txn) -> { /* no-op base */ };

        for (TxIntent intention : allIntentions) {
            combinedBuilder = combinedBuilder.andThen(intention.preApply(intentContext));
        }

        // Add a central sorting step here to ensure consistent ordering of mint and withdrawal entries before any transformations.
        // This is crucial for correct redeemer index assignment in script transactions, as it ensures the transaction body is
        // in a predictable state before any intent applies transformations that may rely on that order.
        //
        // Limitation: All script based mints or withdrawals should be in one Tx, as the sorting is done at Tx level.
        // If there are multiple Txs with script based mint or withdrawal, the sorting may not work as expected.
        // This is because the sorting is done at Tx level. So, if there are multiple Txs with script based mint or withdrawal, the sorting may not work as expected.
        // This is a known limitation and we will consider improving it in future if there is a demand for it as it needs architectural changes.
        // The same applies to votes: VotingIntent adds voters in preApply and computes Voting redeemer indices in apply, so all
        // voting intents should be in one Tx. A voter added by a later Tx (script or key) can shift an index computed earlier.
        combinedBuilder = combinedBuilder.andThen((context, txn) -> {
            if (txn.getBody().getMint() != null)
                txn.getBody().setMint(MintUtil.getSortedMultiAssets(txn.getBody().getMint()));
            if (txn.getBody().getWithdrawals() != null)
                txn.getBody().setWithdrawals(WithdrawalUtil.getSortedWithdrawals(txn.getBody().getWithdrawals()));
        });

        for (TxIntent intention : allIntentions) {
            combinedBuilder = combinedBuilder.andThen(intention.apply(intentContext));     // Transformations
        }

        return combinedBuilder;
    }

    /**
     * This is an optional method. By default, the change address is same as the sender address.<br>
     * This method is used to set a different change address.
     * <br><br>
     * By default, if there is a single Tx during a transaction with a custom change address, the default fee payer is set to the
     * custom change address in Tx. So that the fee is deducted from the change output.
     * <br><br>
     * But for a custom change address in Tx and a custom fee payer, make sure feePayer address (which is set through {@link QuickTxBuilder})
     * has enough balance to pay the fee after all outputs .
     *
     * @param changeAddress
     * @return T
     */
    public T withChangeAddress(String changeAddress) {
        this.changeAddress = changeAddress;
        return (T) this;
    }

    /**
     * Add metadata to the transaction.
     *
     * @param metadata
     * @return Tx
     */
    public T attachMetadata(Metadata metadata) {
        // Create and store metadata intention
        MetadataIntent intention = MetadataIntent.from(metadata);

        if (intentions == null) {
            intentions = new ArrayList<>();
        }
        intentions.add(intention);

        return (T) this;
    }

    /**
     * Checks if the transaction has any multi-asset minting or burning.
     *
     * @return true if there are multi-assets to be minted; false otherwise
     */
    boolean hasMultiAssetMinting() {
        if (hasMultiAssetMinting) return true;
        return preparedIntents.stream().anyMatch(intent ->
                intent instanceof MintingIntent || intent instanceof ScriptMintingIntent);
    }

    /**
     * Checks if this transaction contains any script-related intents that require
     * Plutus infrastructure (collateral inputs, script cost evaluation, ex-unit estimation).
     * Detects both inherently script-based intents (ScriptCollectFromIntent, ScriptMintingIntent)
     * and any intent that has a redeemer set (e.g., staking/governance intents with script witnesses).
     *
     * @return true if the transaction has script intents
     */
    public boolean hasScriptIntents() {
        return effectiveIntentions().stream().anyMatch(intent ->
                intent instanceof ScriptCollectFromIntent ||
                intent instanceof ScriptMintingIntent ||
                intent.hasRedeemer()
        );
    }

    TxBuilder complete() {
        return complete(false);
    }

    TxBuilder complete(boolean selectWithoutOutputs) {
        List<TxIntent> allIntentions = effectiveIntentions();
        if (!allIntentions.isEmpty()) {
            java.util.List<com.bloxbean.cardano.client.quicktx.utxostrategy.LazyUtxoStrategy> strategies = allIntentions.stream()
                    .filter(i -> i instanceof TxInputIntent)
                    .map(i -> (TxInputIntent) i)
                    .map(TxInputIntent::utxoStrategy)
                    .filter(Objects::nonNull)
                    .collect(java.util.stream.Collectors.toList());

            if (!strategies.isEmpty()) {
                this.lazyUtxoResolver = (supplier) -> {
                    java.util.List<com.bloxbean.cardano.client.api.model.Utxo> resolved = new java.util.ArrayList<>();
                    for (var s : strategies) {
                        resolved.addAll(s.resolve(supplier));
                    }
                    return resolved;
                };
            }
        }

        TxOutputBuilder txOutputBuilder = preComplete();
        if (selectWithoutOutputs && txOutputBuilder == null)
            txOutputBuilder = (context, outputs) -> {};

        // Phase 2: Build inputs (UTXO selection)
        TxBuilder txBuilder;
        if (txOutputBuilder == null) {
            txBuilder = (context, txn) -> {
            };
        } else {
            if (lazyUtxoResolver != null) {
                // Handle function-based lazy UTXO resolution for script transactions
                ContextAwareSupplier contextSupplier = new ContextAwareSupplier(lazyUtxoResolver);
                txBuilder = buildInputBuildersFromUtxoSupplier(txOutputBuilder, contextSupplier);
            } else {
                txBuilder = buildInputBuilders(txOutputBuilder);
            }
        }

        // Phase 3: Apply intention transformations
        txBuilder = txBuilder.andThen(applyIntentions());

        // Phase 4: Resolve deposits — runs for ALL Txs with deposit intents
        txBuilder = txBuilder.andThen(
                DepositResolvers.resolveDeposits(allIntentions, depositPayerAddress, getFromAddress(), depositMode)
        );

        return txBuilder;
    }

    private TxBuilder buildInputBuilders(TxOutputBuilder txOutputBuilder) {
        String _changeAddress = getChangeAddress();
        String _fromAddress = getFromAddress();
        Wallet _fromWallet = getFromWallet();
        TxBuilder txBuilder = null;

        if (_fromWallet != null) {
            txBuilder = txOutputBuilder.buildInputs(InputBuilders.createFromSender(_fromWallet, _changeAddress));
        } else {
            txBuilder = txOutputBuilder.buildInputs(InputBuilders.createFromSender(_fromAddress, _changeAddress));
        }

        return txBuilder;
    }

    private TxBuilder buildInputBuildersFromUtxoSupplier(TxOutputBuilder txOutputBuilder, Supplier<List<Utxo>> utxoSupplier) {
        String _changeAddr = getChangeAddress();

        TxBuilder txBuilder;

        // Check if we need to inject context for ContextAwareSupplier
        if (utxoSupplier instanceof ContextAwareSupplier) {
            ContextAwareSupplier contextSupplier = (ContextAwareSupplier) utxoSupplier;

            // Create a TxBuilder that first injects context, then builds inputs
            txBuilder = (context, transaction) -> {
                // Inject the context's UtxoSupplier into our lazy supplier
                contextSupplier.setContextSupplier(context.getUtxoSupplier());

                // Now build inputs using the context-aware supplier
                TxBuilder inputBuilder = txOutputBuilder.buildInputs(
                    InputBuilders.createFromUtxos(utxoSupplier, _changeAddr, changeData, changeDatahash)
                );

                // Execute the input builder
                inputBuilder.apply(context, transaction);
            };
        } else {
            // Regular supplier - no context injection needed
            txBuilder = txOutputBuilder.buildInputs(
                InputBuilders.createFromUtxos(utxoSupplier, _changeAddr, changeData, changeDatahash)
            );
        }

        return txBuilder;
    }

    /**
     * Return change address
     *
     * @return String
     */
    protected abstract String getChangeAddress();

    /**
     * Return from address
     *
     * @return String
     */
    protected abstract String getFromAddress();

    protected abstract Wallet getFromWallet();

    /**
     * Perform pre Tx evaluation action. This is called before Script evaluation if any.
     * When the transaction has script intents, verifies and adjusts redeemer indexes.
     * @param transaction
     */
    protected void preTxEvaluation(Transaction transaction) {
        if (hasScriptIntents()) {
            verifyAndAdjustRedeemerIndexes(transaction);
        }
    }

    /**
     * Perform post balanceTx action.
     * When the transaction has script intents, verifies and adjusts redeemer indexes.
     *
     * @param transaction
     */
    protected void postBalanceTx(Transaction transaction) {
        if (hasScriptIntents()) {
            verifyAndAdjustRedeemerIndexes(transaction);
        }
    }

    /**
     * Set a default from address. Package-private, called by {@code QuickTxBuilder} when a
     * transaction has script intents but no explicit sender ({@code getFromAddress() == null}).
     *
     * <p>This method exists because calling the public {@code from()} would throw or set the
     * {@code senderAdded} flag, conflicting with any prior user call to {@code from()}.
     * Subclasses must override this to set the from address <em>only</em> when the user has
     * not already provided one — i.e., guard against overriding an explicit sender.</p>
     *
     * <ul>
     *   <li>{@link Tx} — guards with {@code !senderAdded && sender == null}; preserves user's explicit {@code from()} call.</li>
     *   <li>{@link ScriptTx} — delegates directly to {@code from()}; always overwrites, matching legacy ScriptTx behaviour.</li>
     * </ul>
     *
     * @param address the default from address (typically the fee-payer address)
     */
    void setDefaultFrom(String address) {
        // Default no-op; overridden in subclasses
    }

    /**
     * Set a default from wallet. Package-private, called by {@code QuickTxBuilder} when a
     * transaction has script intents but no explicit sender ({@code getFromAddress() == null}).
     *
     * <p>Same contract as {@link #setDefaultFrom(String)}: subclasses must not override an
     * explicit user-provided sender.</p>
     *
     * @param wallet the default from wallet (typically the fee-payer wallet)
     */
    void setDefaultFrom(Wallet wallet) {
        // Default no-op; overridden in subclasses
    }

    /**
     * Verify and adjust redeemer indexes in the transaction to match the sorted input order.
     * Moved from ScriptTx to support unified Tx with script intents.
     *
     * @param transaction the transaction to adjust
     */
    protected void verifyAndAdjustRedeemerIndexes(Transaction transaction) {
        if (transaction.getWitnessSet().getRedeemers() == null) return;
        for (Redeemer redeemer : transaction.getWitnessSet().getRedeemers()) {
            if (redeemer.getTag() == RedeemerTag.Spend) {
                Optional<Utxo> scriptUtxo = getUtxoForRedeemer(redeemer);
                if (scriptUtxo.isPresent()) {
                    int scriptInputIndex = RedeemerUtil.getScriptInputIndex(scriptUtxo.get(), transaction);
                    if (redeemer.getIndex().intValue() != scriptInputIndex && scriptInputIndex != -1) {
                        redeemer.setIndex(scriptInputIndex);
                    }
                    log.debug("Sorting done for redeemer : " + redeemer);
                } else {
                    log.warn("No utxo found for redeemer. Something went wrong." + redeemer);
                }
            }
            // Mint and Reward redeemer indexes are set correctly in apply() of corresponding intents via sorted lookup,
            // so no post-hoc adjustment is needed here.
        }
    }

    /**
     * Find the UTXO associated with a given redeemer by searching ScriptCollectFromIntent intentions.
     * Includes fix for P0 bug: filters for present Optionals before findFirst().
     *
     * @param redeemer the redeemer to find the UTXO for
     * @return the matching UTXO if found
     */
    protected Optional<Utxo> getUtxoForRedeemer(Redeemer redeemer) {
        return effectiveIntentions().stream()
                .filter(intention -> intention instanceof ScriptCollectFromIntent)
                .map(intention -> ((ScriptCollectFromIntent) intention).getUtxoForRedeemer(redeemer))
                .filter(Optional::isPresent)
                .map(Optional::get)
                .findFirst();
    }

    /**
     * Verify if the data is valid
     */
    protected abstract void verifyData();

    /**
     * Return fee payer
     *
     * @return String
     */
    protected abstract String getFeePayer();

    /**
     * Context-aware supplier that can resolve lazy UTXO strategies when context is available
     */
    private static class ContextAwareSupplier implements Supplier<List<Utxo>> {
        private final Function<UtxoSupplier, List<Utxo>> resolver;
        private UtxoSupplier contextSupplier;

        ContextAwareSupplier(Function<UtxoSupplier, List<Utxo>> resolver) {
            this.resolver = resolver;
        }

        void setContextSupplier(UtxoSupplier supplier) {
            this.contextSupplier = supplier;
        }

        @Override
        public List<Utxo> get() {
            if (contextSupplier == null) {
                throw new TxBuildException("ContextAwareSupplier called without injected UtxoSupplier");
            }
            return resolver.apply(contextSupplier);
        }
    }

    /**
     * Add an intention to this transaction.
     * This is used internally by the YAML deserialization process.
     * @param intention the intention to add
     */
    public void addIntention(TxIntent intention) {
        if (intentions == null) {
            intentions = new ArrayList<>();
        }
        intentions.add(intention);
    }

    /**
     * Get the list of intentions for this transaction.
     * @return list of intentions, or empty list if none
     */
    public java.util.List<TxIntent> getIntentions() {
        return intentions != null ? intentions : new ArrayList<>();
    }

    /**
     * Get the change address for this transaction.
     * @return change address or null if not set
     */
    public String getPublicChangeAddress() {
        return getChangeAddress();
    }

    /**
     * Get change inline datum as hex if present; null otherwise.
     */
    public String getChangeDatumHex() {
        if (changeData != null) {
            try {
                return changeData.serializeToHex();
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    /**
     * Get change datum hash if present; null otherwise.
     */
    public String getChangeDatumHash() {
        return changeDatahash;
    }
}
