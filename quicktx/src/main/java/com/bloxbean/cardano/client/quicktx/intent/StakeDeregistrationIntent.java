package com.bloxbean.cardano.client.quicktx.intent;

import com.bloxbean.cardano.client.function.TxBuilder;
import com.bloxbean.cardano.client.function.exception.TxBuildException;
import com.bloxbean.cardano.client.quicktx.IntentContext;
import com.bloxbean.cardano.client.quicktx.serialization.VariableResolver;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.client.transaction.spec.cert.Certificate;
import com.bloxbean.cardano.client.transaction.spec.cert.StakeCredential;
import com.bloxbean.cardano.client.transaction.spec.cert.StakeDeregistration;
import com.bloxbean.cardano.client.transaction.spec.cert.UnregCert;
import com.bloxbean.cardano.client.util.HexUtil;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.math.BigInteger;

/**
 * Intention for deregistering a stake address.
 * Captures the stake address to deregister and optional refund address.
 * <p>
 * Before protocol version 12 (default) the certificate is {@code StakeDeregistration} (tag 1); from protocol version 12
 * (Dijkstra), which removes tag 1, or with the Dijkstra era set, it is {@code UnregCert} (tag 8) carrying the refund.
 * The refund must equal the deposit paid at registration. If omitted, it defaults to the current key deposit.
 * Both forms need a witness from the stake credential.
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public class StakeDeregistrationIntent implements TxIntent {

    /**
     * Stake address to deregister.
     * Should be a base address or stake address with delegation credential.
     */
    @JsonProperty("stake_address")
    private String stakeAddress;

    /**
     * Optional refund address for the key deposit.
     * If not specified, refund goes to the change address.
     */
    @JsonProperty("refund_address")
    private String refundAddress;

    /** Deposit paid at registration, in lovelace. Defaults to the current key deposit. */
    @JsonProperty("refund_amount")
    private BigInteger refundAmount;

    /**
     * Optional redeemer for script-based deregistration (runtime object).
     */
    @JsonIgnore
    private PlutusData redeemer;

    /**
     * Optional redeemer as CBOR hex for serialization.
     */
    @JsonProperty("redeemer_hex")
    private String redeemerHex;

    public StakeDeregistrationIntent(String stakeAddress, String refundAddress, PlutusData redeemer, String redeemerHex) {
        this(stakeAddress, refundAddress, null, redeemer, redeemerHex);
    }

    @JsonProperty("redeemer_hex")
    public String getRedeemerHex() {
        return redeemer == null ? redeemerHex : redeemer.serializeToHex();
    }

    @Override
    public String getType() {
        return "stake_deregistration";
    }

    @Override
    public void validate() {
        TxIntent.super.validate();
        if (stakeAddress == null || stakeAddress.isEmpty()) {
            throw new IllegalStateException("Stake address is required for stake deregistration");
        }
        if (refundAmount != null && refundAmount.signum() < 0) {
            throw new IllegalStateException("Stake refund amount cannot be negative");
        }
        if (redeemerHex != null && !redeemerHex.isEmpty() && !redeemerHex.startsWith("${")) {
            try {
                HexUtil.decodeHexString(redeemerHex);
            } catch (Exception e) {
                throw new IllegalStateException("Invalid redeemer hex format");
            }
        }
    }

    @Override
    public TxIntent resolveVariables(java.util.Map<String, Object> variables) {
        if (variables == null || variables.isEmpty()) {
            return this;
        }

        String resolvedStakeAddress = VariableResolver.resolve(stakeAddress, variables);
        String resolvedRefundAddress = VariableResolver.resolve(refundAddress, variables);
        String resolvedRedeemerHex = VariableResolver.resolve(redeemerHex, variables);

        // Check if any variables were resolved
        if (!java.util.Objects.equals(resolvedStakeAddress, stakeAddress) ||
            !java.util.Objects.equals(resolvedRefundAddress, refundAddress) ||
            !java.util.Objects.equals(resolvedRedeemerHex, redeemerHex)) {
            return this.toBuilder()
                .stakeAddress(resolvedStakeAddress)
                .refundAddress(resolvedRefundAddress)
                .redeemerHex(resolvedRedeemerHex)
                .build();
        }

    return this;
    }

    /**
     * Create a stake deregistration intention.
     */
    public static StakeDeregistrationIntent deregister(String stakeAddress) {
        return StakeDeregistrationIntent.builder()
            .stakeAddress(stakeAddress)
            .build();
    }

    /**
     * Create a stake deregistration intention with refund address.
     */
    public static StakeDeregistrationIntent deregister(String stakeAddress, String refundAddress) {
        return StakeDeregistrationIntent.builder()
            .stakeAddress(stakeAddress)
            .refundAddress(refundAddress)
            .build();
    }

    @Override
    public TxBuilder preApply(IntentContext ic) {
        return (ctx, txn) -> {
            // Context-specific check only
            if (ic.getFromAddress() == null || ic.getFromAddress().isBlank()) {
                throw new TxBuildException("From address is required for stake deregistration");
            }
        };
    }

    @Override
    public TxBuilder apply(IntentContext ic) {
        return (ctx, txn) -> {
            try {
                String resolvedStake = stakeAddress;
                String resolvedRefund = refundAddress;
                String from = ic.getFromAddress();

                // Default refund to from address if not provided
                String targetRefundAddr = (resolvedRefund != null && !resolvedRefund.isBlank()) ? resolvedRefund : from;

                StakeCredential stakeCredential = StakeCertificates.stakeCredential(resolvedStake);

                BigInteger refund = refundAmount != null ? refundAmount : DepositHelper.getDepositAmount(
                        ctx.getProtocolParams(), DepositHelper.DepositType.STAKE_KEY_REGISTRATION);

                boolean depositCert = StakeCertificates.requiresDepositCertificates(ctx.getSerializationEra(),
                        ctx.getProtocolParams());
                Certificate cert = depositCert
                        ? new UnregCert(stakeCredential, refund)
                        : new StakeDeregistration(stakeCredential);
                int certIndex = StakeCertificates.addCertificate(txn, cert);

                // If redeemer provided, add to witness set with Cert tag
                PlutusData rdData = redeemer;
                if (rdData == null && redeemerHex != null && !redeemerHex.isEmpty()) {
                    rdData = PlutusData.deserialize(HexUtil.decodeHexString(redeemerHex));
                }
                if (rdData != null)
                    StakeCertificates.addCertRedeemer(txn, rdData, certIndex);

                // Use helper to add deposit refund to refund address
                DepositHelper.addRefundToOutputs(txn, targetRefundAddr, refund);
            } catch (Exception e) {
                throw new TxBuildException("Failed to apply StakeDeregistrationIntention: " + e.getMessage(), e);
            }
        };
    }

    @Override
    public boolean hasRedeemer() {
        return redeemer != null || (redeemerHex != null && !redeemerHex.isEmpty());
    }
}
