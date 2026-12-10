package com.bloxbean.cardano.client.quicktx.intent;

import com.bloxbean.cardano.client.function.TxBuilder;
import com.bloxbean.cardano.client.function.TxOutputBuilder;
import com.bloxbean.cardano.client.function.exception.TxBuildException;
import com.bloxbean.cardano.client.quicktx.IntentContext;
import com.bloxbean.cardano.client.quicktx.serialization.VariableResolver;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.client.transaction.spec.cert.RegCert;
import com.bloxbean.cardano.client.transaction.spec.cert.StakeCredential;
import com.bloxbean.cardano.client.transaction.spec.cert.StakeRegistration;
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
import java.util.Objects;

/**
 * Intention for registering a stake address.
 * Captures the stake address that needs to be registered.
 * <p>
 * The certificate depends on the protocol version and the era the transaction is built in:
 * <ul>
 *     <li>Before protocol version 12 (default): {@code StakeRegistration} (tag 0), which needs no witness. With a
 *     redeemer, {@code RegCert} (tag 7) instead, the registration a script credential can witness.</li>
 *     <li>Protocol version 12 (Dijkstra) or later, or the Dijkstra era set: {@code RegCert} (tag 7) with the key
 *     deposit, as Dijkstra removes tag 0. {@code RegCert} needs a witness from the stake credential: for a key, sign
 *     with the stake key (e.g. {@code withSigner(SignerProviders.stakeKeySignerFrom(account))}), which also counts the
 *     witness in the fee; for a script, a redeemer and the attached certificate validator (or the native script).</li>
 * </ul>
 * The deposit is the protocol parameters' key deposit in both forms, and is funded by deposit resolution.
 */
@Data
@Builder(toBuilder = true)
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public class StakeRegistrationIntent implements TxIntent {

    /**
     * Stake address to register.
     * Should be a base address or stake address with delegation credential.
     */
    @JsonProperty("stake_address")
    private String stakeAddress;

    /**
     * Optional redeemer for registering a script stake credential (runtime object).
     */
    @JsonIgnore
    private PlutusData redeemer;

    /**
     * Optional redeemer as CBOR hex for serialization.
     */
    @JsonProperty("redeemer_hex")
    private String redeemerHex;

    public StakeRegistrationIntent(String stakeAddress) {
        this.stakeAddress = stakeAddress;
    }

    @JsonProperty("redeemer_hex")
    public String getRedeemerHex() {
        if (redeemer != null) {
            try {
                return redeemer.serializeToHex();
            } catch (Exception e) {
                // ignore and fall through
            }
        }
        return redeemerHex;
    }

    @Override
    public String getType() {
        return "stake_registration";
    }


    @Override
    public void validate() {
        TxIntent.super.validate();
        if (stakeAddress == null || stakeAddress.isEmpty()) {
            throw new IllegalStateException("Stake address is required for stake registration");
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
        String resolvedRedeemerHex = VariableResolver.resolve(redeemerHex, variables);

        if (!Objects.equals(resolvedStakeAddress, stakeAddress)
                || !Objects.equals(resolvedRedeemerHex, redeemerHex)) {
            return this.toBuilder()
                .stakeAddress(resolvedStakeAddress)
                .redeemerHex(resolvedRedeemerHex)
                .build();
        }

        return this;
    }

    /**
     * Create a stake registration intention.
     */
    public static StakeRegistrationIntent register(String stakeAddress) {
        return StakeRegistrationIntent.builder()
            .stakeAddress(stakeAddress)
            .build();
    }

    @Override
    public TxOutputBuilder outputBuilder(IntentContext ic) {
        return null; // Deposits resolved in Phase 4
    }

    @Override
    public TxBuilder preApply(IntentContext ic) {
        return (ctx, txn) -> {
            // Context-specific check only
            if (ic.getFromAddress() == null || ic.getFromAddress().isBlank()) {
                throw new TxBuildException("From address is required for stake registration");
            }
        };
    }

    @Override
    public TxBuilder apply(IntentContext ic) {
        return (ctx, txn) -> {
            try {
                // stakeAddress already resolved during YAML parsing
                StakeCredential stakeCredential = StakeCertificates.stakeCredential(stakeAddress);

                PlutusData rdData = redeemer;
                if (rdData == null && redeemerHex != null && !redeemerHex.isEmpty()) {
                    rdData = PlutusData.deserialize(HexUtil.decodeHexString(redeemerHex));
                }

                // Dijkstra removes tag 0; a script can witness only the deposit-carrying form, in any era.
                // The deposit equals the one deposit resolution funds, so balancing does not change.
                int certIndex;
                boolean depositCert = StakeCertificates.requiresDepositCertificates(ctx.getSerializationEra(),
                        ctx.getProtocolParams());
                if (depositCert || rdData != null) {
                    BigInteger keyDeposit = DepositHelper.getDepositAmount(
                            ctx.getProtocolParams(), DepositHelper.DepositType.STAKE_KEY_REGISTRATION);
                    certIndex = StakeCertificates.addCertificate(txn, new RegCert(stakeCredential, keyDeposit));
                } else {
                    certIndex = StakeCertificates.addCertificate(txn, new StakeRegistration(stakeCredential));
                }

                if (rdData != null)
                    StakeCertificates.addCertRedeemer(txn, rdData, certIndex);
            } catch (Exception e) {
                throw new TxBuildException("Failed to apply StakeRegistrationIntention: " + e.getMessage(), e);
            }
        };
    }

    @Override
    public boolean hasRedeemer() {
        return redeemer != null || (redeemerHex != null && !redeemerHex.isEmpty());
    }
}
