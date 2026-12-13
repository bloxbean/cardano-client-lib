package com.bloxbean.cardano.client.quicktx.intent;

import com.bloxbean.cardano.client.address.Address;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.function.exception.TxBuildException;
import com.bloxbean.cardano.client.plutus.spec.ExUnits;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.client.plutus.spec.Redeemer;
import com.bloxbean.cardano.client.plutus.spec.RedeemerTag;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionWitnessSet;
import com.bloxbean.cardano.client.transaction.spec.cert.Certificate;
import com.bloxbean.cardano.client.transaction.spec.cert.StakeCredential;
import com.bloxbean.cardano.client.transaction.spec.cert.StakeDeregistration;
import com.bloxbean.cardano.client.transaction.spec.cert.StakeRegistration;
import com.bloxbean.cardano.client.transaction.util.UniqueList;

import java.math.BigInteger;

/**
 * Shared steps of the stake (de)registration intents: the stake credential of an address, the era rule for the
 * certificate form, and the certificate redeemer.
 */
final class StakeCertificates {

    private StakeCertificates() {
    }

    /**
     * The first protocol major version of Dijkstra.
     */
    private static final int DIJKSTRA_PROTOCOL_MAJOR_VERSION = 12;

    /**
     * Whether stake (de)registration must use the deposit-carrying certificates {@code RegCert}/{@code UnregCert}
     * (tags 7/8). Dijkstra removes {@code StakeRegistration}/{@code StakeDeregistration} (tags 0/1), but still accepts
     * the Conway transaction form, so only the certificates change with the protocol version, not the era the
     * transaction is written in.
     *
     * @param era            the era the transaction is built in; null is the default (Conway)
     * @param protocolParams the protocol parameters the transaction is built with, or null
     * @return true when the era is Dijkstra or later, or the protocol major version is 12 or later
     */
    static boolean requiresDepositCertificates(Era era, ProtocolParams protocolParams) {
        if (era != null && era.compareTo(Era.Dijkstra) >= 0)
            return true;
        return protocolParams != null && protocolParams.getProtocolMajorVer() != null
                && protocolParams.getProtocolMajorVer() >= DIJKSTRA_PROTOCOL_MAJOR_VERSION;
    }

    /**
     * @param stakeAddress a stake or base address
     * @return the stake credential of the address's delegation part
     */
    static StakeCredential stakeCredential(String stakeAddress) {
        Address addr = new Address(stakeAddress);
        byte[] delegationHash = addr.getDelegationCredentialHash()
                .orElseThrow(() -> new TxBuildException("Invalid stake address. No delegation credential"));

        if (addr.isStakeKeyHashInDelegationPart())
            return StakeCredential.fromKeyHash(delegationHash);
        else if (addr.isScriptHashInDelegationPart())
            return StakeCredential.fromScriptHash(delegationHash);
        else
            throw new TxBuildException("Unsupported delegation credential type in address");
    }

    /**
     * Adds a certificate to the transaction body and returns its index.
     */
    static int addCertificate(Transaction txn, Certificate certificate) {
        if (txn.getBody().getCerts() == null)
            txn.getBody().setCerts(new UniqueList<>());

        var certs = txn.getBody().getCerts();
        if (certs.stream().anyMatch(existing -> sameCertificate(existing, certificate)) || !certs.add(certificate))
            throw new TxBuildException("Duplicate stake certificate");
        return certs.size() - 1;
    }

    private static boolean sameCertificate(Certificate existing, Certificate candidate) {
        // The legacy tag 0 and 1 models use identity equality, even for the same stake credential.
        if (existing instanceof StakeRegistration a && candidate instanceof StakeRegistration b)
            return a.getStakeCredential().equals(b.getStakeCredential());
        if (existing instanceof StakeDeregistration a && candidate instanceof StakeDeregistration b)
            return a.getStakeCredential().equals(b.getStakeCredential());
        return existing.equals(candidate);
    }

    /**
     * Adds a {@code Cert} redeemer for the certificate at {@code certIndex}, with placeholder ex-units that script cost
     * evaluation replaces.
     */
    static void addCertRedeemer(Transaction txn, PlutusData redeemerData, int certIndex) {
        if (txn.getWitnessSet() == null)
            txn.setWitnessSet(new TransactionWitnessSet());
        Redeemer rd = Redeemer.builder()
                .tag(RedeemerTag.Cert)
                .data(redeemerData)
                .index(BigInteger.valueOf(certIndex))
                .exUnits(ExUnits.builder()
                        .mem(BigInteger.valueOf(10000))
                        .steps(BigInteger.valueOf(1000))
                        .build())
                .build();
        txn.getWitnessSet().getRedeemers().add(rd);
    }
}
