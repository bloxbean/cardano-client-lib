package com.bloxbean.cardano.client.quicktx;

import co.nstant.in.cbor.model.Array;
import co.nstant.in.cbor.model.Map;
import co.nstant.in.cbor.model.UnsignedInteger;
import com.bloxbean.cardano.client.account.Account;
import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.api.TransactionProcessor;
import com.bloxbean.cardano.client.api.UtxoSupplier;
import com.bloxbean.cardano.client.api.impl.StaticTransactionEvaluator;
import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.common.cbor.CborSerializationUtil;
import com.bloxbean.cardano.client.common.model.Networks;
import com.bloxbean.cardano.client.crypto.Blake2bUtil;
import com.bloxbean.cardano.client.function.exception.TxBuildException;
import com.bloxbean.cardano.client.function.helper.SignerProviders;
import com.bloxbean.cardano.client.plutus.spec.BigIntPlutusData;
import com.bloxbean.cardano.client.plutus.spec.ExUnits;
import com.bloxbean.cardano.client.plutus.spec.PlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import com.bloxbean.cardano.client.plutus.spec.RedeemerTag;
import com.bloxbean.cardano.client.quicktx.intent.StakeRegistrationIntent;
import com.bloxbean.cardano.client.quicktx.serialization.TxPlan;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.spec.TransactionOutput;
import com.bloxbean.cardano.client.transaction.spec.cert.RegCert;
import com.bloxbean.cardano.client.transaction.spec.cert.StakeDeregistration;
import com.bloxbean.cardano.client.transaction.spec.cert.StakeRegistration;
import com.bloxbean.cardano.client.transaction.spec.cert.UnregCert;
import lombok.SneakyThrows;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mock;
import org.mockito.MockitoAnnotations;

import java.math.BigInteger;
import java.util.List;

import static com.bloxbean.cardano.client.common.ADAConversionUtil.adaToLovelace;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.given;

/**
 * Stake (de)registration certificates by protocol version and the era QuickTx builds in: tags 7/8 from protocol
 * version 12 or with the Dijkstra era set, in the default (Conway) transaction form unless the era is set.
 */
class DijkstraStakeCertTest extends QuickTxBaseTest {
    private static final BigInteger KEY_DEPOSIT = BigInteger.valueOf(2_000_000);

    @Mock
    private UtxoSupplier utxoSupplier;
    @Mock
    private TransactionProcessor transactionProcessor;

    private final Account account = new Account();
    private final String address = account.baseAddress();

    private ProtocolParams conwayParams;
    private ProtocolParams dijkstraParams;

    @BeforeEach
    @SneakyThrows
    void setup() {
        MockitoAnnotations.openMocks(this);
        protocolParamJsonFile = "protocol-params.json";
        conwayParams = (ProtocolParams) loadObjectFromJson("protocol-parameters", ProtocolParams.class);
        conwayParams.setProtocolMajorVer(10);
        dijkstraParams = (ProtocolParams) loadObjectFromJson("protocol-parameters", ProtocolParams.class);
        dijkstraParams.setProtocolMajorVer(12);

        given(utxoSupplier.getPage(eq(address), anyInt(), any(), any())).willReturn(
                List.of(
                        Utxo.builder()
                                .address(address)
                                .txHash("5c6e2d88f7eeff25871e3572fdb994df65170aa406b211652537ee0c2c360a3f")
                                .outputIndex(0)
                                .amount(List.of(Amount.ada(50)))
                                .build()
                )
        );
    }

    private QuickTxBuilder builder(ProtocolParams pp) {
        return new QuickTxBuilder(utxoSupplier, () -> pp, transactionProcessor);
    }

    private PlutusV3Script stakeValidator() {
        return PlutusV3Script.builder()
                .type("PlutusScriptV3")
                .cborHex("49480100002221200101")
                .build();
    }

    private StaticTransactionEvaluator stakeEvaluator() {
        return new StaticTransactionEvaluator(List.of(ExUnits.builder()
                .mem(BigInteger.valueOf(800))
                .steps(BigInteger.valueOf(1000000))
                .build()));
    }

    // ---- registration ----

    @Test
    void registration_conway_usesStakeRegistration() {
        Tx tx = new Tx().registerStakeAddress(address).from(address);

        Transaction transaction = builder(conwayParams).compose(tx).build();

        assertThat(transaction.getBody().getCerts()).hasSize(1);
        assertThat(transaction.getBody().getCerts().get(0)).isExactlyInstanceOf(StakeRegistration.class);
        assertBalanced(transaction, KEY_DEPOSIT.negate());
    }

    @Test
    @SneakyThrows
    void registration_pv12_usesRegCertWithDeposit_inConwayForm() {
        Tx tx = new Tx().registerStakeAddress(address).from(address);

        Transaction transaction = builder(dijkstraParams).compose(tx).build();

        assertThat(transaction.getEra()).isNull();
        assertThat(transaction.getBody().getCerts()).hasSize(1);
        RegCert cert = (RegCert) transaction.getBody().getCerts().get(0);
        assertThat(cert.getCoin()).isEqualTo(KEY_DEPOSIT);
        assertThat(cert.getStakeCredential().getHash()).isEqualTo(account.stakeHdKeyPair().getPublicKey().getKeyHash());
        // The deposit is taken once: inputs = outputs + fee + deposit
        assertBalanced(transaction, KEY_DEPOSIT.negate());
        assertWireForm(transaction, 4, 7);
    }

    @Test
    void registration_pv10_usesStakeRegistrationTag0() {
        Transaction transaction = builder(conwayParams)
                .compose(new Tx().registerStakeAddress(address).from(address))
                .build();

        assertWireForm(transaction, 4, 0);
    }

    @Test
    void registration_explicitConwayEra_pv12_stillUsesRegCert() {
        // Tag 0 is gone at PV 12 whatever form the transaction is written in
        Tx tx = new Tx().registerStakeAddress(address).from(address);

        Transaction transaction = builder(dijkstraParams).compose(tx)
                .withSerializationEra(Era.Conway)
                .build();

        assertThat(transaction.getEra()).isEqualTo(Era.Conway);
        assertThat(transaction.getBody().getCerts().get(0)).isExactlyInstanceOf(RegCert.class);
        assertWireForm(transaction, 4, 7);
    }

    @Test
    void registration_explicitDijkstraEra_pv12_usesDijkstraForm() {
        Tx tx = new Tx().registerStakeAddress(address).from(address);

        Transaction transaction = builder(dijkstraParams).compose(tx)
                .withSerializationEra(Era.Dijkstra)
                .build();

        assertThat(transaction.getEra()).isEqualTo(Era.Dijkstra);
        assertWireForm(transaction, 3, 7);
    }

    @Test
    void registration_explicitDijkstraEra_pv10_usesRegCert() {
        // A network that enters Dijkstra by configuration keeps an earlier protocol version
        Tx tx = new Tx().registerStakeAddress(address).from(address);

        Transaction transaction = builder(conwayParams).compose(tx)
                .withSerializationEra(Era.Dijkstra)
                .build();

        assertThat(transaction.getEra()).isEqualTo(Era.Dijkstra);
        assertThat(transaction.getBody().getCerts().get(0)).isExactlyInstanceOf(RegCert.class);
        assertWireForm(transaction, 3, 7);
    }

    @Test
    @SneakyThrows
    void registration_dijkstra_stakeKeyWitnessIsSignedAndCountedInFee() {
        byte[] stakeKeyHash = account.stakeHdKeyPair().getPublicKey().getKeyHash();

        // Payment key only: one witness counted
        Transaction paymentOnly = builder(dijkstraParams)
                .compose(new Tx().registerStakeAddress(address).from(address))
                .withSigner(SignerProviders.signerFrom(account))
                .buildAndSign();

        // RegCert needs the stake key witness too: two witnesses counted
        Transaction signed = builder(dijkstraParams)
                .compose(new Tx().registerStakeAddress(address).from(address))
                .withSigner(SignerProviders.signerFrom(account))
                .withSigner(SignerProviders.stakeKeySignerFrom(account))
                .buildAndSign();

        assertThat(signed.getBody().getCerts().get(0)).isInstanceOf(RegCert.class);
        assertThat(signed.getWitnessSet().getVkeyWitnesses()).hasSize(2);
        assertThat(signed.getWitnessSet().getVkeyWitnesses())
                .anySatisfy(w -> assertThat(Blake2bUtil.blake2bHash224(w.getVkey())).isEqualTo(stakeKeyHash));

        BigInteger minFee = BigInteger.valueOf((long) dijkstraParams.getMinFeeA() * signed.serialize().length
                + dijkstraParams.getMinFeeB());
        assertThat(signed.getBody().getFee()).isGreaterThanOrEqualTo(minFee);
        assertThat(signed.getBody().getFee()).isGreaterThan(paymentOnly.getBody().getFee());
        assertBalanced(signed, KEY_DEPOSIT.negate());
    }

    @Test
    @SneakyThrows
    void registration_scriptCredential_withRedeemer_usesRegCertAndCertRedeemer() {
        PlutusV3Script plutusScript = stakeValidator();
        String scriptStakeAddress = AddressProvider.getRewardAddress(plutusScript, Networks.testnet()).toBech32();

        for (ProtocolParams pp : List.of(conwayParams, dijkstraParams)) {
            Tx tx = new Tx()
                    .registerStakeAddress(scriptStakeAddress, BigIntPlutusData.of(1))
                    .attachCertificateValidator(plutusScript);

            Transaction transaction = builder(pp).compose(tx)
                    .feePayer(address)
                    .withTxEvaluator(stakeEvaluator())
                    .build();

            RegCert cert = (RegCert) transaction.getBody().getCerts().get(0);
            assertThat(cert.getCoin()).isEqualTo(KEY_DEPOSIT);
            assertThat(cert.getStakeCredential().getHash()).isEqualTo(plutusScript.getScriptHash());
            assertThat(transaction.getWitnessSet().getRedeemers()).hasSize(1);
            assertThat(transaction.getWitnessSet().getRedeemers().get(0).getTag()).isEqualTo(RedeemerTag.Cert);
            assertThat(transaction.getWitnessSet().getRedeemers().get(0).getIndex()).isEqualTo(BigInteger.ZERO);
            assertThat(transaction.getWitnessSet().getPlutusV3Scripts()).contains(plutusScript);
        }
    }

    @Test
    void txPlan_pv12_buildsRegCert() {
        String yaml = TxPlan.from(new Tx().registerStakeAddress(address).from(address)).toYaml();

        Transaction transaction = builder(dijkstraParams).compose(TxPlan.from(yaml)).build();

        assertThat(transaction.getEra()).isNull();
        assertThat(transaction.getBody().getCerts().get(0)).isExactlyInstanceOf(RegCert.class);
    }

    @Test
    void registrationRedeemer_roundTripsThroughYaml() {
        String yaml = TxPlan.from(new Tx().registerStakeAddress(address, BigIntPlutusData.of(5))).toYaml();
        assertThat(yaml).contains("type: stake_registration");
        assertThat(yaml).contains("redeemer_hex:");

        AbstractTx<?> restored = TxPlan.getTxs(yaml).get(0);
        StakeRegistrationIntent intent = (StakeRegistrationIntent) restored.getIntentions().get(0);
        assertThat(intent.getRedeemerHex()).isEqualTo(BigIntPlutusData.of(5).serializeToHex());
        assertThat(intent.hasRedeemer()).isTrue();

        // A registration without a redeemer writes no redeemer field
        assertThat(TxPlan.from(new Tx().registerStakeAddress(address).from(address)).toYaml())
                .doesNotContain("redeemer_hex");
    }

    @Test
    void txPlan_rejectsUnencodableStakeRedeemers() {
        PlutusData broken = () -> {
            throw new IllegalStateException("Cannot encode redeemer");
        };
        for (Tx tx : List.of(new Tx().registerStakeAddress(address, broken),
                new Tx().deregisterStakeAddress(address, broken))) {
            TxPlan plan = TxPlan.from(tx);
            assertThatThrownBy(plan::toYaml).hasRootCauseMessage("Cannot encode redeemer");
        }
    }

    @Test
    void registration_rejectsDuplicateCredentialAcrossBaseAndRewardAddresses() {
        Tx tx = new Tx().registerStakeAddress(address).registerStakeAddress(account.stakeAddress()).from(address);

        for (ProtocolParams pp : List.of(conwayParams, dijkstraParams)) {
            assertThatThrownBy(() -> builder(pp).compose(tx).build())
                    .isInstanceOf(TxBuildException.class)
                    .hasMessageContaining("Duplicate stake certificate");
        }
    }

    @Test
    @SneakyThrows
    void registration_conway_rejectsBothCertificateFormsForOneScriptCredential() {
        PlutusV3Script script = stakeValidator();
        String stake = AddressProvider.getRewardAddress(script, Networks.testnet()).toBech32();
        Tx tx = new Tx().from(address)
                .registerStakeAddress(stake)
                .registerStakeAddress(stake, BigIntPlutusData.of(1))
                .attachCertificateValidator(script);

        assertThatThrownBy(() -> builder(conwayParams).compose(tx).withTxEvaluator(stakeEvaluator()).build())
                .isInstanceOf(TxBuildException.class)
                .hasMessageContaining("Duplicate stake certificate");
    }

    @Test
    void deregistration_rejectsDuplicateCredentialAcrossBaseAndRewardAddresses() {
        Tx tx = new Tx().deregisterStakeAddress(address).deregisterStakeAddress(account.stakeAddress()).from(address);

        for (ProtocolParams pp : List.of(conwayParams, dijkstraParams)) {
            assertThatThrownBy(() -> builder(pp).compose(tx).build())
                    .isInstanceOf(TxBuildException.class)
                    .hasMessageContaining("Duplicate stake certificate");
        }
    }

    // ---- deregistration ----

    @Test
    void deregistration_rejectsDifferentRefundsForOneCredential() {
        dijkstraParams.setKeyDeposit("3000000");
        Tx tx = new Tx().from(address)
                .deregisterStakeAddress(address, KEY_DEPOSIT)
                .deregisterStakeAddress(account.stakeAddress());

        assertThatThrownBy(() -> builder(dijkstraParams).compose(tx).build())
                .isInstanceOf(TxBuildException.class)
                .hasMessageContaining("Duplicate stake certificate");
    }

    @Test
    void deregistration_ignoresInterveningRegistrationOfAnotherCredential() {
        dijkstraParams.setKeyDeposit("3000000");
        Tx tx = new Tx().from(address)
                .deregisterStakeAddress(address, KEY_DEPOSIT)
                .registerStakeAddress(new Account().stakeAddress())
                .deregisterStakeAddress(account.stakeAddress());

        assertThatThrownBy(() -> builder(dijkstraParams).compose(tx).build())
                .isInstanceOf(TxBuildException.class)
                .hasMessageContaining("Duplicate stake certificate");
    }

    @Test
    void deregistration_allowsNewRefundAfterReregistration() {
        dijkstraParams.setKeyDeposit("3000000");
        Tx tx = new Tx().from(address)
                .deregisterStakeAddress(address, KEY_DEPOSIT)
                .registerStakeAddress(account.stakeAddress())
                .deregisterStakeAddress(address);

        Transaction transaction = builder(dijkstraParams).compose(tx).build();

        var certs = transaction.getBody().getCerts();
        assertThat(certs).hasSize(3);
        assertThat(((UnregCert) certs.get(0)).getCoin()).isEqualTo(KEY_DEPOSIT);
        assertThat(((RegCert) certs.get(1)).getCoin()).isEqualTo(adaToLovelace(3));
        assertThat(((UnregCert) certs.get(2)).getCoin()).isEqualTo(adaToLovelace(3));
        assertBalanced(transaction, KEY_DEPOSIT);
    }

    @Test
    void deregistration_rejectsIdenticalCertificateEvenAfterReregistration() {
        Tx tx = new Tx().from(address)
                .deregisterStakeAddress(address)
                .registerStakeAddress(address)
                .deregisterStakeAddress(account.stakeAddress());

        assertThatThrownBy(() -> builder(dijkstraParams).compose(tx).build())
                .isInstanceOf(TxBuildException.class)
                .hasMessageContaining("Duplicate stake certificate");
    }

    @Test
    void deregistration_usesRecordedDepositAfterParameterChange() {
        dijkstraParams.setKeyDeposit("3000000");
        Tx tx = new Tx().deregisterStakeAddress(address, KEY_DEPOSIT).from(address);

        Transaction transaction = builder(dijkstraParams).compose(tx).build();

        assertThat(((UnregCert) transaction.getBody().getCerts().get(0)).getCoin()).isEqualTo(KEY_DEPOSIT);
        assertBalanced(transaction, KEY_DEPOSIT);
    }

    @Test
    void deregistration_roundTripsRecordedDepositAndRefundAddressThroughYaml() {
        String recipient = new Account().baseAddress();
        Tx tx = new Tx().deregisterStakeAddress(address, recipient, KEY_DEPOSIT).from(address);
        String yaml = TxPlan.from(tx).toYaml();
        assertThat(yaml).contains("refund_amount: 2000000");
        assertThat(TxPlan.from(new Tx().deregisterStakeAddress(address)).toYaml()).doesNotContain("refund_amount");

        for (ProtocolParams pp : List.of(conwayParams, dijkstraParams)) {
            pp.setKeyDeposit("3000000");
            Transaction transaction = builder(pp).compose(TxPlan.from(yaml)).build();

            assertThat(transaction.getBody().getOutputs())
                    .filteredOn(output -> recipient.equals(output.getAddress()))
                    .singleElement().satisfies(output -> assertThat(output.getValue().getCoin()).isEqualTo(KEY_DEPOSIT));
            assertBalanced(transaction, KEY_DEPOSIT);
            if (pp == dijkstraParams)
                assertThat(((UnregCert) transaction.getBody().getCerts().get(0)).getCoin()).isEqualTo(KEY_DEPOSIT);
        }
    }

    @Test
    void deregistration_rejectsNegativeRefund() {
        Tx tx = new Tx().deregisterStakeAddress(address, BigInteger.valueOf(-1)).from(address);

        assertThatThrownBy(() -> builder(dijkstraParams).compose(tx).build())
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Stake refund amount cannot be negative");
    }

    @Test
    void deregistration_conway_usesStakeDeregistration() {
        Tx tx = new Tx().deregisterStakeAddress(address).from(address);

        Transaction transaction = builder(conwayParams).compose(tx)
                .withSigner(SignerProviders.signerFrom(account))
                .withSigner(SignerProviders.stakeKeySignerFrom(account))
                .buildAndSign();

        assertThat(transaction.getBody().getCerts()).hasSize(1);
        assertThat(transaction.getBody().getCerts().get(0)).isExactlyInstanceOf(StakeDeregistration.class);
        assertBalanced(transaction, KEY_DEPOSIT);
        assertWireForm(transaction, 4, 1);
    }

    @Test
    @SneakyThrows
    void deregistration_pv12_usesUnregCertWithRefund_inConwayForm() {
        Tx tx = new Tx().deregisterStakeAddress(address).from(address);

        Transaction transaction = builder(dijkstraParams).compose(tx)
                .withSigner(SignerProviders.signerFrom(account))
                .withSigner(SignerProviders.stakeKeySignerFrom(account))
                .buildAndSign();

        assertThat(transaction.getEra()).isNull();
        assertThat(transaction.getBody().getCerts()).hasSize(1);
        UnregCert cert = (UnregCert) transaction.getBody().getCerts().get(0);
        assertThat(cert.getCoin()).isEqualTo(KEY_DEPOSIT);
        // The refund is counted once: inputs + refund = outputs + fee
        assertBalanced(transaction, KEY_DEPOSIT);
        assertWireForm(transaction, 4, 8);
    }

    @Test
    void deregistration_explicitDijkstraEra_usesUnregCert_inDijkstraForm() {
        for (ProtocolParams pp : List.of(conwayParams, dijkstraParams)) {
            Transaction transaction = builder(pp)
                    .compose(new Tx().deregisterStakeAddress(address).from(address))
                    .withSerializationEra(Era.Dijkstra)
                    .withSigner(SignerProviders.signerFrom(account))
                    .withSigner(SignerProviders.stakeKeySignerFrom(account))
                    .buildAndSign();

            assertThat(transaction.getEra()).isEqualTo(Era.Dijkstra);
            assertThat(((UnregCert) transaction.getBody().getCerts().get(0)).getCoin()).isEqualTo(KEY_DEPOSIT);
            assertBalanced(transaction, KEY_DEPOSIT);
            assertWireForm(transaction, 3, 8);
        }
    }

    @Test
    void stakeRegistrationCert_cannotBeWrittenInDijkstra() {
        // Why the era gate matters: tag 0 is rejected when written in Dijkstra
        Transaction transaction = builder(conwayParams)
                .compose(new Tx().registerStakeAddress(address).from(address))
                .build();
        assertThatThrownBy(() -> transaction.serialize(Era.Dijkstra)).isInstanceOf(Exception.class);
    }

    /**
     * Asserts the serialized transaction has {@code items} top-level items (4 Conway, 3 Dijkstra) and that its first
     * certificate has tag {@code certTag}.
     */
    @SneakyThrows
    private void assertWireForm(Transaction transaction, int items, int certTag) {
        Array array = (Array) CborSerializationUtil.deserialize(transaction.serialize());
        assertThat(array.getDataItems()).hasSize(items);
        Map body = (Map) array.getDataItems().get(0);
        Array certs = (Array) body.get(new UnsignedInteger(4));
        Array cert = (Array) certs.getDataItems().get(0);
        assertThat(((UnsignedInteger) cert.getDataItems().get(0)).getValue()).isEqualTo(BigInteger.valueOf(certTag));
    }

    /**
     * Asserts inputs + delta = outputs + fee, where delta is the refund (positive) or minus the deposit.
     */
    private void assertBalanced(Transaction transaction, BigInteger delta) {
        BigInteger in = BigInteger.ZERO;
        for (TransactionInput input : transaction.getBody().getInputs()) {
            assertThat(input.getTransactionId()).isEqualTo("5c6e2d88f7eeff25871e3572fdb994df65170aa406b211652537ee0c2c360a3f");
            in = in.add(adaToLovelace(50));
        }
        BigInteger out = transaction.getBody().getOutputs().stream()
                .map(TransactionOutput::getValue)
                .map(v -> v.getCoin())
                .reduce(BigInteger.ZERO, BigInteger::add);
        assertThat(in.add(delta)).isEqualTo(out.add(transaction.getBody().getFee()));
    }
}
