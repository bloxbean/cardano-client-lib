package com.bloxbean.cardano.client.quicktx.serialization;

import com.bloxbean.cardano.client.quicktx.intent.TxInputIntent;
import com.bloxbean.cardano.client.quicktx.intent.TxIntent;
import com.bloxbean.cardano.client.quicktx.intent.TxScriptAttachmentIntent;
import com.bloxbean.cardano.client.quicktx.extension.ExtensionMetadata;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonSetter;
import com.fasterxml.jackson.annotation.Nulls;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.annotation.JsonDeserialize;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Root document structure for unified transaction YAML format.
 * Supports both single and multiple transactions in a single document.
 */
@Data
@NoArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
public class TransactionDocument {

    @JsonProperty("version")
    private String version = "1.0";

    @JsonSetter(nulls = Nulls.FAIL)
    private String mode;

    @JsonSetter(nulls = Nulls.FAIL)
    private JsonNode balance;

    @JsonSetter(nulls = Nulls.FAIL)
    private JsonNode settle;

    @JsonProperty("required_top_level_key")
    @JsonSetter(nulls = Nulls.FAIL)
    private String requiredTopLevelKey;

    @JsonProperty("required_top_level_script")
    @JsonSetter(nulls = Nulls.FAIL)
    private JsonNode requiredTopLevelScript;

    @JsonProperty("script_budget")
    @JsonSetter(nulls = Nulls.FAIL)
    private JsonNode scriptBudget;

    @JsonProperty("max_collateral")
    @JsonSetter(nulls = Nulls.FAIL)
    private JsonNode maxCollateral;

    @JsonProperty("sub_transactions")
    @JsonSetter(nulls = Nulls.FAIL, contentNulls = Nulls.FAIL)
    private List<SignedSubTxRef> subTransactions;

    @JsonProperty("variables")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)  // Don't show if empty
    private Map<String, Object> variables = new HashMap<>();

    @JsonProperty("extensions")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private Map<String, ExtensionMetadata> extensions = new HashMap<>();

    @JsonProperty("context")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private TxContext context;

    @JsonProperty("transaction")
    private List<TxEntry> transaction = new ArrayList<>();

    /**
     * Entry in the transaction list.
     */
    @Data
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class TxEntry {
        @JsonProperty("tx")
        private TxContent tx;

        @JsonProperty("scriptTx")
        private ScriptTxContent scriptTx;

        public TxEntry() {
        }

        public TxEntry(TxContent tx) {
            this.tx = tx;
        }

        /**
         * Check if this entry contains a regular transaction
         */
        public boolean isTx() {
            return tx != null;
        }

        /**
         * Check if this entry contains a legacy script transaction (unsupported)
         */
        public boolean isScriptTx() {
            return scriptTx != null;
        }
    }

    /**
     * Regular transaction content with attributes and intents
     */
    @Data
    @NoArgsConstructor
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class TxContent {
        @JsonProperty("from")
        private String from;

        @JsonProperty("from_ref")
        private String fromRef;

        @JsonProperty("change_address")
        private String changeAddress;

        @JsonProperty("change_datum")
        private String changeDatum;

        @JsonProperty("change_datum_hash")
        private String changeDatumHash;

        @JsonProperty("inputs")
        private List<TxInputIntent> inputs;

        @JsonProperty("intents")
        private List<TxIntent> intents;

        @JsonProperty("scripts")
        private List<TxScriptAttachmentIntent> scripts;

        public void setIntents(List<TxIntent> intents) {
            this.intents = intents;
        }
    }

    /**
     * Retained for backward-compatible deserialization of legacy YAML with scriptTx entries.
     * Attempting to deserialize a scriptTx entry will throw UnsupportedOperationException.
     */
    @Data
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class ScriptTxContent {
    }

    /**
     * Transaction context properties for serialization.
     */
    @Data
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class TxContext {
        @JsonProperty("fee_payer")
        private String feePayer;

        @JsonProperty("fee_payer_ref")
        private String feePayerRef;

        @JsonProperty("max_fee")
        @JsonSetter(nulls = Nulls.FAIL)
        private JsonNode maxFee;

        @JsonProperty("collateral_payer")
        private String collateralPayer;

        @JsonProperty("collateral_payer_ref")
        private String collateralPayerRef;

        @JsonProperty("required_signers")
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        private Set<String> requiredSigners;

        @JsonProperty("valid_from_slot")
        private Long validFromSlot;

        @JsonProperty("valid_to_slot")
        private Long validToSlot;

        @JsonProperty("signers")
        @JsonInclude(JsonInclude.Include.NON_EMPTY)
        private java.util.List<SignerRef> signers;

        @JsonProperty("additional_signers_count")
        @JsonDeserialize(using = StrictIntegerDeserializer.class)
        private Integer additionalSignersCount;

        @JsonProperty("deposit_payer")
        private String depositPayer;

        @JsonProperty("deposit_mode")
        private String depositMode;
    }

    @Data
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class SignerRef {
        @JsonProperty("ref")
        private String ref;  // e.g., account://alice

        @JsonProperty("scope")
        private String scope; // payment|stake|drep|committeeCold|committeeHot|policy
    }
}
