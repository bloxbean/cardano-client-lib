package com.bloxbean.cardano.client.quicktx.serialization;

import com.bloxbean.cardano.client.exception.CborDeserializationException;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.client.quicktx.AbstractTx;
import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.quicktx.SubTxDelta;
import com.bloxbean.cardano.client.quicktx.Tx;
import com.bloxbean.cardano.client.quicktx.intent.CollectFromIntent;
import com.bloxbean.cardano.client.quicktx.intent.PaymentIntent;
import com.bloxbean.cardano.client.quicktx.intent.ScriptCollectFromIntent;
import com.bloxbean.cardano.client.quicktx.intent.ScriptValidatorAttachmentIntent;
import com.bloxbean.cardano.client.quicktx.intent.ScriptMintingIntent;
import com.bloxbean.cardano.client.quicktx.intent.TxInputIntent;
import com.bloxbean.cardano.client.quicktx.intent.TxIntent;
import com.bloxbean.cardano.client.quicktx.intent.TxScriptAttachmentIntent;
import com.bloxbean.cardano.client.quicktx.signing.SignerScopes;
import com.bloxbean.cardano.client.quicktx.extension.ExtensionIntent;
import com.bloxbean.cardano.client.quicktx.extension.ExtensionMetadata;
import com.bloxbean.cardano.client.util.HexUtil;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.BigIntegerNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * Plan for handling multiple Txs in a single YAML document.
 * This is the main entry point for all YAML serialization/deserialization operations.
 */
public class TxPlan {

    /**
     * Upper bound for {@code additional_signers_count}. Fee estimation adds one dummy witness per signer, so a portable
     * plan must not be able to request unbounded work. A vkey witness is about 101 bytes, so a transaction within the
     * current 16,384-byte max_tx_size carries at most about 160; 1000 leaves room for a larger limit.
     */
    public static final int MAX_ADDITIONAL_SIGNERS_COUNT = 1000;

    private Map<String, Object> variables = new HashMap<>();
    private Map<String, ExtensionMetadata> extensions = new java.util.LinkedHashMap<>();
    private List<AbstractTx<?>> txList = new ArrayList<>();

    // TxContext properties for serialization
    private String feePayer;
    private String collateralPayer;
    private String feePayerRef;
    private String collateralPayerRef;
    private Set<String> requiredSigners = new HashSet<>();
    private Long validFromSlot;
    private Long validToSlot;
    private List<TransactionDocument.SignerRef> signerRefs = new ArrayList<>();
    private Integer additionalSignersCount;
    private String depositPayer;
    private String depositMode;

    private static final String SUB_TRANSACTION = "sub_transaction";
    private static final String NESTED_TRANSACTION = "nested_transaction";
    private final String mode;
    private final List<SignedSubTxRef> subTransactions;
    private BigInteger maxFee;
    private SubTxDelta balance = SubTxDelta.ZERO;
    private SubTxDelta settlement;
    private boolean exact;
    private String requiredTopLevelKey;
    private String guardScript;
    private String guardArgument;
    private Long memory;
    private Long steps;
    private BigInteger maxCollateral;

    /** Fixed budget per child redeemer or per parent mint and spend in a nested plan. */
    public TxPlan scriptBudget(long memory, long steps) {
        if (!isNestedTransaction())
            requireAutomatic();
        if (memory <= 0 || steps <= 0)
            throw new IllegalArgumentException("Expected positive memory and steps");
        this.memory = memory;
        this.steps = steps;
        return this;
    }

    public Long getBudgetMemory() {
        return memory;
    }

    public Long getBudgetSteps() {
        return steps;
    }

    public TxPlan maxCollateral(BigInteger lovelace) {
        if (!isNestedTransaction() || lovelace == null || lovelace.signum() <= 0)
            throw new IllegalArgumentException("Expected a positive nested collateral limit");
        maxCollateral = lovelace;
        return this;
    }

    public BigInteger getMaxCollateral() {
        return maxCollateral;
    }

    /** Require the fee payer's key as a Dijkstra guard. A plan never grants the key's approval. */
    public TxPlan requireTopLevelKey(String hash) {
        if (mode == null || guardScript != null || hash == null || !hash.matches("[0-9a-f]{56}"))
            throw new IllegalArgumentException("Expected a lowercase payment key hash in a child or batch plan");
        requiredTopLevelKey = hash;
        return this;
    }

    public String getRequiredTopLevelKey() {
        return requiredTopLevelKey;
    }

    /** Require a V4 guard on the parent with a body-local argument. */
    public TxPlan requireTopLevelScript(String hash, PlutusData argument) {
        if (!isSubTransaction() || requiredTopLevelKey != null || hash == null
                || !hash.matches("[0-9a-f]{56}") || argument == null)
            throw new IllegalArgumentException("Expected a script guard hash and argument on a child");
        guardScript = hash;
        guardArgument = argument.serializeToHex();
        return this;
    }

    public String getRequiredTopLevelScript() {
        return guardScript;
    }

    public PlutusData getGuardArgument() {
        return guardArgument == null ? null : guardData(guardArgument);
    }

    private static PlutusData guardData(String hex) {
        try {
            var data = PlutusData.deserialize(HexUtil.decodeHexString(hex));
            if (!data.serializeToHex().equalsIgnoreCase(hex))
                throw new IllegalArgumentException("Guard argument does not round-trip");
            return data;
        } catch (CborDeserializationException e) {
            throw new IllegalArgumentException("Invalid guard argument", e);
        }
    }

    public TxPlan offer(Amount amount) {
        requireAutomatic();
        balance = balance.offer(amount);
        return this;
    }

    public TxPlan request(Amount amount) {
        requireAutomatic();
        balance = balance.request(amount);
        return this;
    }

    private void requireAutomatic() {
        if (!isSubTransaction() || exact)
            throw new IllegalArgumentException("Automatic balance requires a non-exact sub_transaction");
    }

    public TxPlan exact() {
        if (!isSubTransaction() || memory != null || !balance.equals(SubTxDelta.ZERO))
            throw new IllegalArgumentException("Exact mode cannot include automatic balance terms");
        exact = true;
        return this;
    }

    public boolean isExact() {
        return exact;
    }

    public SubTxDelta getBalance() {
        return balance;
    }

    /** A portable settlement constraint never authorizes a parent contribution. */
    public TxPlan settle(SubTxDelta expected) {
        if (!isNestedTransaction() || expected == null || expected.equals(SubTxDelta.ZERO))
            throw new IllegalArgumentException("settle requires a nonzero nested_transaction exchange");
        settlement = expected;
        return this;
    }

    public SubTxDelta getSettlement() {
        return settlement;
    }

    private static ObjectNode terms(SubTxDelta delta) {
        var node = JsonNodeFactory.instance.objectNode();
        delta.quantities().entrySet().stream().sorted(Map.Entry.comparingByKey()).forEach(entry -> {
            var value = entry.getValue();
            node.withArray(value.signum() > 0 ? "offer" : "request").addObject()
                    .put("unit", entry.getKey()).put("quantity", value.abs());
        });
        return node;
    }

    private static SubTxDelta readTerms(JsonNode node) {
        if (!node.isObject() || node.isEmpty())
            throw new IllegalArgumentException("Expected a nonempty offer/request mapping");
        var delta = SubTxDelta.ZERO;
        var names = node.fieldNames();
        while (names.hasNext()) {
            String side = names.next();
            JsonNode list = node.get(side);
            if (!(side.equals("offer") || side.equals("request")) || !list.isArray() || list.isEmpty())
                throw new IllegalArgumentException("Expected a nonempty offer or request list");
            for (var item : list) {
                if (item.size() != 2 || !item.path("unit").isTextual() || !item.path("quantity").isIntegralNumber())
                    throw new IllegalArgumentException("Expected unit and integer quantity");
                var amount = new Amount(item.get("unit").textValue(), item.get("quantity").bigIntegerValue());
                delta = side.equals("offer") ? delta.offer(amount) : delta.request(amount);
            }
        }
        return delta;
    }

    public TxPlan() {
        this(null, List.of());
    }

    private TxPlan(String mode, List<SignedSubTxRef> children) {
        this.mode = mode;
        this.subTransactions = List.copyOf(children);
    }

    /** Create a plan for offline signing. It cannot be submitted as a transaction. */
    public static TxPlan subTransaction(Tx tx) {
        return new TxPlan(SUB_TRANSACTION, List.of()).addTransaction(tx);
    }

    public boolean isSubTransaction() {
        return SUB_TRANSACTION.equals(mode);
    }

    /** Ordered, independently signed children. Local authorization is required at build time. */
    public static TxPlan nestedTransaction(SignedSubTxRef... children) {
        if (children.length == 0)
            throw new IllegalArgumentException("A nested_transaction requires signed children");
        return new TxPlan(NESTED_TRANSACTION, List.of(children));
    }

    public boolean isNestedTransaction() {
        return NESTED_TRANSACTION.equals(mode);
    }

    /** A portable ceiling can only tighten the runtime limit. The unit is lovelace. */
    public TxPlan maxFee(BigInteger lovelace) {
        if (!isNestedTransaction() || lovelace == null || lovelace.signum() <= 0)
            throw new IllegalArgumentException("max_fee requires a nested_transaction and a positive lovelace value");
        this.maxFee = lovelace;
        return this;
    }

    public BigInteger getMaxFee() {
        return maxFee;
    }

    public List<SignedSubTxRef> getSubTransactions() {
        if (!isNestedTransaction() || subTransactions.isEmpty())
            throw new IllegalArgumentException("Expected a nested_transaction with signed children");
        if (txList.size() > 1 || collateralPayer != null || collateralPayerRef != null
                || !requiredSigners.isEmpty() || !signerRefs.isEmpty() || additionalSignersCount != null
                || depositPayer != null || depositMode != null || hasExtensions()
                || (feePayer != null && feePayerRef != null))
            throw new IllegalArgumentException("Unsupported sponsored batch context");
        if (memory != null && (txList.isEmpty()
                || txList.get(0).getIntentions().stream().noneMatch(i ->
                i instanceof ScriptMintingIntent || i instanceof ScriptCollectFromIntent)))
            throw new IllegalArgumentException("Parent script_budget requires a mint or spend");
        for (var entry : txList) {
            if (!(entry instanceof Tx tx) || tx.getFromRef() != null)
                throw new IllegalArgumentException("Expected a parent tx funded by the fee payer");
            boolean sponsorOnly = settlement == null && memory == null;
            if (sponsorOnly && (tx.getSender() != null || tx.getIntentions().isEmpty()))
                throw new IllegalArgumentException("A sponsor may only specify collect_from inputs");
            for (var intent : tx.getIntentions()) {
                if (intent.getClass() == CollectFromIntent.class
                        || (!sponsorOnly && intent.getClass() == PaymentIntent.class)
                        || (memory != null && (intent.getClass() == ScriptMintingIntent.class
                        || intent.getClass() == ScriptCollectFromIntent.class
                        || intent.getClass() == ScriptValidatorAttachmentIntent.class)))
                    continue;
                throw new IllegalArgumentException(sponsorOnly ? "A sponsor may only specify collect_from inputs"
                        : "Unsupported parent intent " + intent.getType());
            }
        }
        return subTransactions;
    }

    /** Require a single child with no implicit parent or signer authority. */
    public Tx getSubTransaction() {
        if (!isSubTransaction() || txList.size() != 1 || !(txList.get(0) instanceof Tx tx))
            throw new IllegalArgumentException("Expected a sub_transaction plan with exactly one Tx");
        if (feePayer != null || feePayerRef != null || collateralPayer != null || collateralPayerRef != null
                || !requiredSigners.isEmpty() || !signerRefs.isEmpty() || additionalSignersCount != null
                || depositPayer != null || depositMode != null || hasExtensions())
            throw new IllegalArgumentException("Only validity bounds are supported in a sub_transaction context");
        return tx;
    }

    /**
     * Add a variable to the plan.
     * @param key variable name
     * @param value variable value
     * @return this plan for method chaining
     */
    public TxPlan addVariable(String key, Object value) {
        variables.put(key, value);
        return this;
    }

    /**
     * Set all variables at once.
     * @param variables the variables map
     * @return this document for method chaining
     */
    public TxPlan setVariables(Map<String, Object> variables) {
        this.variables = new HashMap<>(variables);
        return this;
    }

    /**
     * Add a transaction to the plan.
     * @param transaction the transaction to add
     * @return this plan for method chaining
     */
    public TxPlan addTransaction(AbstractTx<?> transaction) {
        this.txList.add(transaction);
        return this;
    }

    /**
     * Get all variables.
     * @return variables map
     */
    public Map<String, Object> getVariables() {
        return variables;
    }

    /**
     * Bind an extension to a document namespace.
     *
     * <p><b>Experimental:</b> part of the QuickTx extension SPI and may change in a minor release.</p>
     */
    public TxPlan withExtension(String namespace, ExtensionMetadata metadata) {
        if (namespace == null || !namespace.matches("[a-z][a-z0-9_-]{0,31}"))
            throw new IllegalArgumentException("Invalid extension namespace: " + namespace);
        if (java.util.Set.of("tx", "core", "context", "transaction", "variables", "extensions")
                .contains(namespace))
            throw new IllegalArgumentException("Reserved extension namespace: " + namespace);
        if (metadata == null || metadata.getExtension() == null || metadata.getExtension().isBlank())
            throw new IllegalArgumentException("Extension metadata and extension id are required");
        if (extensions.values().stream().anyMatch(existing ->
                metadata.getExtension().equals(existing.getExtension())))
            throw new IllegalArgumentException("Extension already bound to another namespace: "
                    + metadata.getExtension());
        if (extensions.putIfAbsent(namespace, metadata) != null)
            throw new IllegalArgumentException("Duplicate extension namespace: " + namespace);
        return this;
    }

    /**
     * Extensions bound to this plan, by document namespace.
     *
     * <p><b>Experimental:</b> part of the QuickTx extension SPI and may change in a minor release.</p>
     */
    public Map<String, ExtensionMetadata> getExtensions() {
        return java.util.Collections.unmodifiableMap(extensions);
    }

    /**
     * Get all transactions.
     * @return list of transactions
     */
    public List<AbstractTx<?>> getTxs() {
        return txList;
    }

    /**
     * Set the fee payer address.
     * Naming aligned with QuickTxBuilder.TxContext for consistency.
     * @param address the fee payer address
     * @return this plan for method chaining
     */
    public TxPlan feePayer(String address) {
        this.feePayer = address;
        return this;
    }

    /**
     * Get the fee payer address.
     * @return fee payer address
     */
    public String getFeePayer() {
        return feePayer;
    }

    /**
     * Set the collateral payer address.
     * Naming aligned with QuickTxBuilder.TxContext for consistency.
     * @param address the collateral payer address
     * @return this plan for method chaining
     */
    public TxPlan collateralPayer(String address) {
        this.collateralPayer = address;
        return this;
    }

    /**
     * Get the collateral payer address.
     * @return collateral payer address
     */
    public String getCollateralPayer() {
        return collateralPayer;
    }

    /**
     * Set the fee payer reference.
     */
    public TxPlan feePayerRef(String ref) {
        this.feePayerRef = ref;
        return this;
    }

    /**
     * Get the fee payer reference.
     */
    public String getFeePayerRef() {
        return feePayerRef;
    }

    /**
     * Set the collateral payer reference.
     */
    public TxPlan collateralPayerRef(String ref) {
        this.collateralPayerRef = ref;
        return this;
    }

    /**
     * Get the collateral payer reference.
     */
    public String getCollateralPayerRef() {
        return collateralPayerRef;
    }

    /**
     * Add required signers (as hex-encoded credential hashes).
     * Naming aligned with QuickTxBuilder.TxContext for consistency.
     * @param credentials required signer credentials as hex strings
     * @return this plan for method chaining
     */
    public TxPlan withRequiredSigners(String... credentials) {
        if (credentials != null) {
            for (String credential : credentials) {
                this.requiredSigners.add(credential);
            }
        }
        return this;
    }

    /**
     * Set all required signers at once.
     * @param requiredSigners set of required signer credentials as hex strings
     * @return this plan for method chaining
     */
    public TxPlan setRequiredSigners(Set<String> requiredSigners) {
        this.requiredSigners = new HashSet<>(requiredSigners);
        return this;
    }

    /**
     * Get required signers.
     * @return set of required signer credentials as hex strings
     */
    public Set<String> getRequiredSigners() {
        return requiredSigners;
    }


    /**
     * Add a payment scope signer reference to context.
     * Equivalent to {@code withSigner(ref, SignerScopes.PAYMENT)}.
     *
     * @param ref the signer reference URI (e.g., account://alice, wallet://ops)
     * @return this TxPlan instance for method chaining
     */
    public TxPlan withSigner(String ref) {
        TransactionDocument.SignerRef sr = new TransactionDocument.SignerRef();
        sr.setRef(ref);
        sr.setScope(SignerScopes.PAYMENT);
        this.signerRefs.add(sr);
        return this;
    }

    /**
     * Add a signer reference with a specific scope to context.
     *
     * @param ref the signer reference URI (e.g., account://alice, wallet://ops, policy://nft)
     * @param scope the signer scope - use constants from {@link SignerScopes}
     *              (payment, stake, drep, committeeCold, committeeHot, policy)
     * @return this TxPlan instance for method chaining
     */
    public TxPlan withSigner(String ref, String scope) {
        TransactionDocument.SignerRef sr = new TransactionDocument.SignerRef();
        sr.setRef(ref);
        sr.setScope(scope);
        this.signerRefs.add(sr);
        return this;
    }

    public List<TransactionDocument.SignerRef> getSignerRefs() {
        return signerRefs;
    }

    /**
     * Set the number of additional signers to account for in fee calculation.
     * Use this for signers that are not attached when the transaction is built, e.g. a
     * multisig built in one step and signed later by several parties.
     * Naming aligned with QuickTxBuilder.TxContext for consistency.
     * @param count number of additional signers, from 0 to {@link #MAX_ADDITIONAL_SIGNERS_COUNT}
     * @return this plan for method chaining
     */
    public TxPlan additionalSignersCount(int count) {
        if (count < 0)
            throw new IllegalArgumentException("additional_signers_count must not be negative: " + count);
        if (count > MAX_ADDITIONAL_SIGNERS_COUNT)
            throw new IllegalArgumentException("additional_signers_count must not exceed "
                    + MAX_ADDITIONAL_SIGNERS_COUNT + ": " + count);
        this.additionalSignersCount = count;
        return this;
    }

    /**
     * Get the number of additional signers to account for in fee calculation.
     * @return additional signers count (null if not set)
     */
    public Integer getAdditionalSignersCount() {
        return additionalSignersCount;
    }

    /**
     * Set the deposit payer address.
     * @param address the deposit payer address
     * @return this plan for method chaining
     */
    public TxPlan depositPayer(String address) {
        this.depositPayer = address;
        return this;
    }

    /**
     * Get the deposit payer address.
     * @return deposit payer address
     */
    public String getDepositPayer() {
        return depositPayer;
    }

    /**
     * Set the deposit mode.
     * @param mode the deposit mode name (AUTO, CHANGE_OUTPUT, ANY_OUTPUT, NEW_UTXO_SELECTION)
     * @return this plan for method chaining
     */
    public TxPlan depositMode(String mode) {
        this.depositMode = mode;
        return this;
    }

    /**
     * Get the deposit mode.
     * @return deposit mode name
     */
    public String getDepositMode() {
        return depositMode;
    }

    /**
     * Set validity window start slot.
     * Naming aligned with QuickTxBuilder.TxContext for consistency.
     * @param slot the start slot
     * @return this plan for method chaining
     */
    public TxPlan validFrom(long slot) {
        this.validFromSlot = slot;
        return this;
    }

    /**
     * Get validity window start slot.
     * @return start slot (null if no lower bound)
     */
    public Long getValidFromSlot() {
        return validFromSlot;
    }

    /**
     * Set validity window end slot.
     * Naming aligned with QuickTxBuilder.TxContext for consistency.
     * @param slot the end slot
     * @return this plan for method chaining
     */
    public TxPlan validTo(long slot) {
        this.validToSlot = slot;
        return this;
    }

    /**
     * Get validity window end slot.
     * @return end slot (null if no upper bound)
     */
    public Long getValidToSlot() {
        return validToSlot;
    }

    TransactionDocument toDocument() {
        TransactionDocument doc = new TransactionDocument();
        doc.setMode(mode);
        doc.setRequiredTopLevelKey(requiredTopLevelKey);
        if (guardScript != null)
            doc.setRequiredTopLevelScript(JsonNodeFactory.instance.objectNode().put("hash", guardScript)
                    .put("argument_cbor", guardArgument));
        if (memory != null)
            doc.setScriptBudget(JsonNodeFactory.instance.objectNode().put("memory", memory).put("steps", steps));
        if (maxCollateral != null)
            doc.setMaxCollateral(BigIntegerNode.valueOf(maxCollateral));
        if (exact)
            doc.setBalance(JsonNodeFactory.instance.objectNode().put("exact", true));
        else if (!balance.equals(SubTxDelta.ZERO))
            doc.setBalance(terms(balance));
        if (settlement != null)
            doc.setSettle(terms(settlement));
        if (isSubTransaction())
            getSubTransaction();
        if (isNestedTransaction())
            doc.setSubTransactions(getSubTransactions());
        doc.setVariables(variables);
        doc.setExtensions(new java.util.LinkedHashMap<>(extensions));

        // Set context properties if any are specified
        if (feePayer != null || collateralPayer != null || feePayerRef != null || collateralPayerRef != null ||
            !requiredSigners.isEmpty() || (signerRefs != null && !signerRefs.isEmpty()) ||
            validFromSlot != null || validToSlot != null || additionalSignersCount != null ||
            depositPayer != null || depositMode != null || maxFee != null) {
            TransactionDocument.TxContext context = new TransactionDocument.TxContext();
            context.setFeePayer(feePayer);
            if (maxFee != null)
                context.setMaxFee(BigIntegerNode.valueOf(maxFee));
            context.setCollateralPayer(collateralPayer);
            context.setFeePayerRef(feePayerRef);
            context.setCollateralPayerRef(collateralPayerRef);
            if (!requiredSigners.isEmpty()) {
                context.setRequiredSigners(requiredSigners);
            }
            context.setValidFromSlot(validFromSlot);
            context.setValidToSlot(validToSlot);
            if (signerRefs != null && !signerRefs.isEmpty()) {
                context.setSigners(signerRefs);
            }
            context.setAdditionalSignersCount(additionalSignersCount);
            context.setDepositPayer(depositPayer);
            context.setDepositMode(depositMode);
            doc.setContext(context);
        }

        // Convert each transaction to TxEntry
        List<TransactionDocument.TxEntry> entries = new ArrayList<>();

        for (AbstractTx<?> tx : txList) {

            List<TxIntent> intentions = tx.getIntentions();
            if (intentions != null) {
                intentions.forEach(txIntent -> txIntent.checkSerializable());
            }

            if (tx instanceof Tx) {
                // Tx always serializes as tx: (with or without script intents)
                Tx regularTx = (Tx) tx;
                TransactionDocument.TxContent content = new TransactionDocument.TxContent();

                // Separate input intentions from regular intentions
                List<TxInputIntent> inputIntentions = new ArrayList<>();
                List<TxIntent> regularIntentions = new ArrayList<>();
                List<TxScriptAttachmentIntent> scriptIntentions = new ArrayList<>();

                if (regularTx.getIntentions() != null) {
                    for (TxIntent intention : regularTx.getIntentions()) {
                        if (intention instanceof TxInputIntent) {
                            inputIntentions.add((TxInputIntent) intention);
                        } else if (intention instanceof TxScriptAttachmentIntent) {
                            scriptIntentions.add((TxScriptAttachmentIntent) intention);
                        } else {
                            regularIntentions.add(intention);
                        }
                    }
                }

                // Set inputs and intentions separately
                if (!inputIntentions.isEmpty()) {
                    content.setInputs(inputIntentions);
                }
                if (!regularIntentions.isEmpty()) {
                    content.setIntents(regularIntentions);
                }
                if (!scriptIntentions.isEmpty()) {
                    content.setScripts(scriptIntentions);
                }

                // Set attributes from the transaction
                content.setFrom(regularTx.getSender());
                if (regularTx.getFromRef() != null && !regularTx.getFromRef().isEmpty())
                    content.setFromRef(regularTx.getFromRef());
                try {
                    content.setChangeAddress(regularTx.getPublicChangeAddress());
                } catch (Exception e) {
                    // No change address set — valid for script-only Tx
                }

                // Set change datum attributes if present
                try {
                    String changeDatumHex = regularTx.getChangeDatumHex();
                    if (changeDatumHex != null && !changeDatumHex.isEmpty())
                        content.setChangeDatum(changeDatumHex);
                } catch (Exception e) {
                    // ignore serialization error for datum
                }
                String changeDatumHash = regularTx.getChangeDatumHash();
                if (changeDatumHash != null && !changeDatumHash.isEmpty())
                    content.setChangeDatumHash(changeDatumHash);

                entries.add(new TransactionDocument.TxEntry(content));

            } else {
                throw new UnsupportedOperationException(
                    "Only Tx is supported for YAML serialization. " +
                    "ScriptTx is deprecated — all script operations (collectFrom, mintAsset, attachValidator, etc.) " +
                    "are now available on Tx."
                );
            }
        }

        doc.setTransaction(entries);
        return doc;
    }

    /**
     * Serialize this plan to YAML format.
     *
     * <p>Only core intents are supported. A plan that declares extensions or holds extension
     * intents must be written with a {@link TxPlanCodec} configured with those extensions:
     * plain {@link #from(String)} could not read the result back.</p>
     *
     * @return YAML string representation
     * @throws IllegalStateException if the plan declares extensions or holds extension intents
     */
    public String toYaml() {
        if (hasExtensions()) {
            String extensionType = firstExtensionIntentType();
            throw new IllegalStateException("TxPlan.toYaml() supports core intents only, but this plan "
                    + (extensionType != null ? "contains extension intent '" + extensionType + "'"
                            : "declares extensions " + extensions.keySet())
                    + ". Serialize it with a TxPlanCodec configured with the extension.");
        }
        return YamlSerializer.serialize(toDocument());
    }

    /**
     * Whether this plan declares extensions or holds extension intents. Such a plan can only be
     * serialized with a {@link TxPlanCodec}.
     *
     * <p><b>Experimental:</b> part of the QuickTx extension SPI and may change in a minor release.</p>
     */
    public boolean hasExtensions() {
        return !extensions.isEmpty() || firstExtensionIntentType() != null;
    }

    private String firstExtensionIntentType() {
        return txList.stream()
                .flatMap(tx -> tx.getIntentions().stream())
                .filter(ExtensionIntent.class::isInstance)
                .map(TxIntent::getType)
                .findFirst().orElse(null);
    }

    /**
     * Deserialize YAML string to a complete TxPlan with context.
     * <p>The document is read strictly (see {@link StrictReading}): an unknown or misspelled intent field, a fractional
     * number for an integer field, a numeric enum index, an explicit null, a malformed UTxO reference, a YAML alias or
     * a number not written in plain decimal fails instead of being dropped or coerced. Use
     * {@code TxPlanCodec.builder().strictReading(false)} to read such a document leniently.
     * @param yaml the YAML string
     * @return reconstructed TxPlan with all properties restored
     * @throws IllegalArgumentException if the document declares extensions or uses extension intents;
     *         read those with a {@link TxPlanCodec}
     * @throws RuntimeException if deserialization fails
     */
    public static TxPlan from(String yaml) {
        AtomicReference<Map<String, Object>> declaredVariables = new AtomicReference<>();
        TransactionDocument doc = readDocument(yaml, declaredVariables::set);
        TxPlan plan = from(doc);
        if (declaredVariables.get() != null) {
            plan.setVariables(declaredVariables.get());
        }
        return plan;
    }

    /**
     * Reads YAML written by {@link #toYaml()} back into an independent copy of a plan.
     *
     * <p>Unlike {@link #from(String)}, this uses the lenient, pre-strict-reading textual variable reader
     * ({@link YamlSerializer#deserialize(String, Class)}): it skips strict authoring rules so internal snapshots of
     * Java-built core plans keep their historical behavior, including resolving variables declared on the plan itself.
     * Because it runs textual variable substitution, unbound or cyclic template-valued variables still fail during
     * resolution. For lossless literal copies that never expand placeholders (such as extension plans or plans with
     * literal {@code ${...}} values), use {@link TxPlanCodec#copy(TxPlan)} or {@link TxPlanCodec#readLiteral(String)}.</p>
     *
     * @param yaml YAML produced by {@link #toYaml()}
     * @return the reconstructed plan
     */
    public static TxPlan fromSnapshot(String yaml) {
        TransactionDocument doc = YamlSerializer.deserialize(yaml, TransactionDocument.class);
        if (doc == null) throw new IllegalArgumentException("TxPlan YAML root must be a mapping");
        return from(doc);
    }

    static TxPlan from(TransactionDocument doc) {
        boolean nested = NESTED_TRANSACTION.equals(doc.getMode());
        if (doc.getMode() != null && !SUB_TRANSACTION.equals(doc.getMode()) && !nested)
            throw new IllegalArgumentException("Unsupported TxPlan mode " + doc.getMode());
        if (nested != (doc.getSubTransactions() != null))
            throw new IllegalArgumentException("mode nested_transaction requires sub_transactions and vice versa");
        TxPlan plan = new TxPlan(doc.getMode(), nested ? doc.getSubTransactions() : List.of());
        if (doc.getScriptBudget() != null) {
            var budget = doc.getScriptBudget();
            if (budget.size() != 2 || !budget.path("memory").isIntegralNumber() || !budget.path("memory").canConvertToLong()
                    || !budget.path("steps").isIntegralNumber() || !budget.path("steps").canConvertToLong())
                throw new IllegalArgumentException("Expected integer memory and steps");
            plan.scriptBudget(budget.get("memory").longValue(), budget.get("steps").longValue());
        }
        if (doc.getMaxCollateral() != null) {
            if (!doc.getMaxCollateral().isIntegralNumber())
                throw new IllegalArgumentException("Expected integer max_collateral");
            plan.maxCollateral(doc.getMaxCollateral().bigIntegerValue());
        }
        if (doc.getRequiredTopLevelKey() != null)
            plan.requireTopLevelKey(doc.getRequiredTopLevelKey());
        if (doc.getRequiredTopLevelScript() != null) {
            var guard = doc.getRequiredTopLevelScript();
            if (guard.size() != 2 || !guard.path("hash").isTextual() || !guard.path("argument_cbor").isTextual())
                throw new IllegalArgumentException("Expected hash and argument_cbor for top-level script");
            plan.requireTopLevelScript(guard.get("hash").textValue(), guardData(guard.get("argument_cbor").textValue()));
        }
        if (doc.getBalance() != null) {
            plan.requireAutomatic();
            if (doc.getBalance().size() == 1 && doc.getBalance().path("exact").isBoolean()
                    && doc.getBalance().path("exact").booleanValue())
                plan.exact();
            else
                plan.balance = readTerms(doc.getBalance());
        }
        if (doc.getSettle() != null)
            plan.settle(readTerms(doc.getSettle()));

        if (doc.getExtensions() != null) {
            doc.getExtensions().forEach(plan::withExtension);
        }

        // Restore variables
        if (doc.getVariables() != null) {
            plan.setVariables(doc.getVariables());
        }

        // Restore context properties
        if (doc.getContext() != null) {
            TransactionDocument.TxContext context = doc.getContext();
            if (context.getMaxFee() != null) {
                if (!context.getMaxFee().isIntegralNumber())
                    throw new IllegalArgumentException("max_fee must be an integer in lovelace");
                plan.maxFee(context.getMaxFee().bigIntegerValue());
            }
            if (context.getFeePayer() != null) {
                plan.feePayer(context.getFeePayer());
            }
            if (context.getCollateralPayer() != null) {
                plan.collateralPayer(context.getCollateralPayer());
            }
            if (context.getFeePayerRef() != null) {
                plan.feePayerRef(context.getFeePayerRef());
            }
            if (context.getCollateralPayerRef() != null) {
                plan.collateralPayerRef(context.getCollateralPayerRef());
            }
            if (context.getRequiredSigners() != null) {
                plan.setRequiredSigners(context.getRequiredSigners());
            }
            if (context.getValidFromSlot() != null) {
                plan.validFrom(context.getValidFromSlot());
            }
            if (context.getValidToSlot() != null) {
                plan.validTo(context.getValidToSlot());
            }
            if (context.getSigners() != null && !context.getSigners().isEmpty()) {
                plan.signerRefs.addAll(context.getSigners());
            }
            if (context.getAdditionalSignersCount() != null) {
                plan.additionalSignersCount(context.getAdditionalSignersCount());
            }
            if (context.getDepositPayer() != null) {
                plan.depositPayer(context.getDepositPayer());
            }
            if (context.getDepositMode() != null) {
                plan.depositMode(context.getDepositMode());
            }
        }

        // Restore transactions (reuse existing logic)
        List<AbstractTx<?>> transactions = getTxs(doc);
        for (AbstractTx<?> tx : transactions) {
            plan.addTransaction(tx);
        }
        if (plan.isSubTransaction())
            plan.getSubTransaction();
        if (plan.isNestedTransaction())
            plan.getSubTransactions();

        return plan;
    }

    /**
     * Deserialize YAML string to a collection of transactions.
     * @param yaml the YAML string
     * @return list of reconstructed transactions
     * @throws RuntimeException if deserialization fails
     */
    public static List<AbstractTx<?>> getTxs(String yaml) {
        TransactionDocument doc = readDocument(yaml, null);
        if (doc.getMode() != null || doc.getScriptBudget() != null || doc.getMaxCollateral() != null
                || doc.getRequiredTopLevelKey() != null || doc.getBalance() != null || doc.getSettle() != null || doc.getSubTransactions() != null
                || (doc.getContext() != null && doc.getContext().getMaxFee() != null))
            throw new IllegalArgumentException("Use TxPlan.from to retain the transaction mode");
        return getTxs(doc);
    }

    private static void requirePresent(TxIntent intention, String array) {
        // A null element (e.g. `intents: [null]` or an empty `-`) is malformed input, not a programming error.
        if (intention == null) throw new IllegalArgumentException("tx." + array + " contains an empty entry");
    }

    static void checkSignedReferences(JsonNode root) {
        if (root != null && root.has("sub_transactions")
                && VariableResolver.containsResolvedPlaceholder(root.get("sub_transactions")))
            throw new IllegalArgumentException("Signed child references and pins must be literal");
    }

    private static TransactionDocument readDocument(String yaml, Consumer<Map<String, Object>> variablesConsumer) {
        TransactionDocument doc = YamlSerializer.deserializeStrict(
                yaml, TransactionDocument.class, TxPlan::rejectExtensionDocument, variablesConsumer);
        // An empty or null YAML document binds to null; report it like TxPlanCodec does.
        if (doc == null) throw new IllegalArgumentException("TxPlan YAML root must be a mapping");
        return doc;
    }

    /**
     * Core deserialization only knows core intent types. Without this check an extension-aware
     * document fails deep inside Jackson with an unknown type id that does not say what to use.
     */
    private static void rejectExtensionDocument(JsonNode root) {
        checkSignedReferences(root);
        if (root == null || !root.isObject()) return;

        String reason = null;
        JsonNode declared = root.get("extensions");
        if (declared != null && !declared.isNull() && !declared.isEmpty()) {
            List<String> namespaces = new ArrayList<>();
            declared.fieldNames().forEachRemaining(namespaces::add);
            reason = "declares extensions " + namespaces;
        } else {
            for (JsonNode entry : root.path("transaction")) {
                for (JsonNode intent : entry.path("tx").path("intents")) {
                    String type = intent.path("type").asText("");
                    // A ${...} placeholder may itself contain ':'; it is expanded later and the
                    // resolved type is checked by deserialization.
                    if (type.indexOf(':') > 0 && !type.contains("${")) {
                        reason = "uses extension intent '" + type + "'";
                        break;
                    }
                }
                if (reason != null) break;
            }
        }
        if (reason != null)
            throw new IllegalArgumentException("TxPlan.from() supports core intents only, but this document "
                    + reason + ". Read it with a TxPlanCodec configured with the extension.");
    }

    /**
     * Internal method to extract transactions from TransactionDocument.
     * @param doc the parsed document
     * @return list of reconstructed transactions
     */
    private static List<AbstractTx<?>> getTxs(TransactionDocument doc) {
        List<AbstractTx<?>> transactions = new ArrayList<>();
        Map<String, Object> vars = doc.getVariables();
        // An explicit `transaction: null` means no transactions, like an absent key.
        if (doc.getTransaction() == null) return transactions;

        for (int index = 0; index < doc.getTransaction().size(); index++) {
            TransactionDocument.TxEntry entry = doc.getTransaction().get(index);
            if (entry == null)
                throw new IllegalArgumentException("transaction[" + index + "] is empty; each entry must be a mapping with tx");
            if (entry.isScriptTx() && entry.isTx())
                throw new IllegalArgumentException("transaction[" + index + "] has both tx and scriptTx; scriptTx YAML format"
                        + " is not supported, use tx only");
            if (entry.isTx()) {
                // Create Tx from TxContent (no variable resolution, no legacy processing)
                Tx tx = new Tx();
                TransactionDocument.TxContent content = entry.getTx();

                if (NESTED_TRANSACTION.equals(doc.getMode()) && ((doc.getSettle() == null
                        && doc.getScriptBudget() == null && content.getChangeAddress() != null)
                        || content.getChangeDatum() != null || content.getChangeDatumHash() != null))
                    throw new IllegalArgumentException("Sponsor change must return to the fee payer");
                if (SUB_TRANSACTION.equals(doc.getMode())) {
                    if (content.getFromRef() != null && content.getFrom() != null)
                        throw new IllegalArgumentException("Specify only one of from and from_ref in a sub_transaction");
                    if (content.getChangeDatum() != null || content.getChangeDatumHash() != null)
                        throw new IllegalArgumentException("Payment sub-transactions require plain change");
                }
                // Prefer from_ref when present; else use from address
                if (content.getFromRef() != null && !content.getFromRef().isEmpty()) {
                    tx.fromRef(content.getFromRef());
                } else if (content.getFrom() != null) {
                    String resolvedFrom = VariableResolver.resolve(content.getFrom(), vars);
                    tx.from(resolvedFrom);
                }
                if (content.getChangeAddress() != null) {
                    String resolvedChangeAddr = VariableResolver.resolve(content.getChangeAddress(), vars);
                    if (content.getChangeDatum() != null && !content.getChangeDatum().isEmpty()) {
                        String resolvedDatumHex = VariableResolver.resolve(content.getChangeDatum(), vars);
                        try {
                            var pd = PlutusData.deserialize(HexUtil.decodeHexString(resolvedDatumHex));
                            tx.withChangeAddress(resolvedChangeAddr, pd);
                        } catch (Exception e) {
                            throw new RuntimeException("Failed to deserialize change_datum", e);
                        }
                    } else if (content.getChangeDatumHash() != null && !content.getChangeDatumHash().isEmpty()) {
                        String resolvedHash = VariableResolver.resolve(content.getChangeDatumHash(), vars);
                        tx.withChangeAddress(resolvedChangeAddr, resolvedHash);
                    } else {
                        tx.withChangeAddress(resolvedChangeAddr);
                    }
                }

                // Add input intentions first (if present)
                if (content.getInputs() != null) {
                    for (var inputIntention : content.getInputs()) {
                        requirePresent(inputIntention, "inputs");
                        // Resolve variables using each intention's own resolveVariables method
                        var resolvedIntention = inputIntention.resolveVariables(vars);
                        tx.addIntention(resolvedIntention);
                    }
                }

                // Then add regular intentions
                if (content.getIntents() != null) {
                    for (var intention : content.getIntents()) {
                        requirePresent(intention, "intents");
                        // Resolve variables using each intention's own resolveVariables method
                        var resolvedIntention = intention.resolveVariables(vars);
                        tx.addIntention(resolvedIntention);
                    }
                }

                // Script intentions
                if (content.getScripts() != null) {
                    for (var scriptIntention : content.getScripts()) {
                        requirePresent(scriptIntention, "scripts");
                        // Resolve variables using each intention's own resolveVariables method
                        var resolvedIntention = scriptIntention.resolveVariables(vars);
                        tx.addIntention(resolvedIntention);
                    }
                }

                transactions.add(tx);

            } else if (entry.isScriptTx()) {
                throw new IllegalArgumentException(
                    "scriptTx YAML format is not supported. Use tx format instead — " +
                    "all script operations are now available in the unified Tx."
                );
            }
        }

        return transactions;
    }

    /**
     * Create a plan from a single transaction.
     * @param transaction the transaction
     * @return plan with single transaction
     */
    public static TxPlan from(AbstractTx<?> transaction) {
        return new TxPlan().addTransaction(transaction);
    }


    /**
     * Create a plan from multiple transactions.
     * @param transactions the transactions
     * @return plan with all transactions
     */
    public static TxPlan from(List<AbstractTx<?>> transactions) {
        TxPlan doc = new TxPlan();
        transactions.forEach(doc::addTransaction);
        return doc;
    }

    /**
     * Convenience method to directly convert a Tx to YAML.
     * Note: This produces YAML without any context properties (no fee_payer, collateral_payer, etc).
     * For YAML with context properties, use TxPlan.from(transaction).feePayer(...).toYaml()
     * @param transaction the transaction to serialize
     * @return YAML string representation of the transaction without context
     */
    public static String toYaml(AbstractTx<?> transaction) {
        return from(transaction).toYaml();
    }

    /**
     * Convenience method to directly convert multiple transactions to YAML.
     * Note: This produces YAML without any context properties (no fee_payer, collateral_payer, etc).
     * For YAML with context properties, use TxPlan.from(transactions).feePayer(...).toYaml()
     * @param transactions the list of transactions to serialize
     * @return YAML string representation of the transactions without context
     */
    public static String toYaml(List<AbstractTx<?>> transactions) {
        return from(transactions).toYaml();
    }
}
