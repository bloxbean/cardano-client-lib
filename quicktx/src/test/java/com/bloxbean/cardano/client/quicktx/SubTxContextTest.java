package com.bloxbean.cardano.client.quicktx;

import com.bloxbean.cardano.client.account.Account;
import com.bloxbean.cardano.client.api.UtxoSupplier;
import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.function.exception.TxBuildException;
import com.bloxbean.cardano.client.quicktx.serialization.TxPlan;
import com.bloxbean.cardano.client.quicktx.serialization.TxPlanCodec;
import com.bloxbean.cardano.client.quicktx.signing.DefaultSignerRegistry;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.spec.SignedSubTx;
import org.junit.jupiter.api.Test;

import java.math.BigInteger;
import java.util.List;
import java.util.Optional;

import static com.bloxbean.cardano.client.function.helper.SignerProviders.subSignerFrom;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SubTxContextTest {
    private static final String WORDS = "abandon ".repeat(11) + "about";
    private static final Account ALICE = new Account(WORDS);
    private static final Account BOB = new Account(WORDS, 1);
    private static final String HASH = "ab".repeat(32);
    private final UtxoSupplier supplier = mock(UtxoSupplier.class);
    private final QuickTxBuilder builder = new QuickTxBuilder(supplier,
            () -> ProtocolParams.builder().coinsPerUtxoSize("4310").build(), null);

    private Utxo input(Amount... amounts) {
        return Utxo.builder().txHash(HASH).outputIndex(1).address(ALICE.baseAddress()).amount(List.of(amounts)).build();
    }

    private Tx payment() {
        return new Tx().from(ALICE.baseAddress()).payToAddress(BOB.baseAddress(), Amount.ada(10));
    }

    private SignedSubTx sign(TxPlan plan) {
        return builder.composeSubTx(plan).withSigner(subSignerFrom(ALICE)).buildAndSign();
    }

    @Test
    void javaAndYamlProduceTheSameFeeFreeChildWithChange() {
        when(supplier.getPage(anyString(), anyInt(), anyInt(), any())).thenReturn(List.of(input(Amount.ada(15))));
        TxPlan plan = TxPlan.subTransaction(payment()).validFrom(10).validTo(200);
        SignedSubTx signed = builder.composeSubTx(payment()).validFrom(10).validTo(200)
                .withSigner(subSignerFrom(ALICE)).buildAndSign();
        assertThat(plan.toYaml()).contains("mode: sub_transaction");
        assertThat(sign(plan).toCbor()).isEqualTo(signed.toCbor());
        assertThat(sign(TxPlan.from(plan.toYaml())).toCbor()).isEqualTo(signed.toCbor());
        assertThat(sign(TxPlanCodec.builder().build().copy(plan)).toCbor()).isEqualTo(signed.toCbor());
        RawTx raw = RawTx.of(signed.toCbor());
        assertThat(raw.bodyField(2)).isEmpty();
        assertThat(raw.body(Era.Dijkstra).ttl()).hasValue(200);
        assertThat(raw.body(Era.Dijkstra).validityStart()).hasValue(10);
        assertThat(raw.outputs()).hasSize(2);
        assertThat(raw.outputs().get(0).amount().orElseThrow().coin()).isEqualTo(10_000_000);
        assertThat(raw.outputs().get(1).amount().orElseThrow().coin()).isEqualTo(5_000_000);
        assertThat(raw.outputs().get(1).addressBytes().orElseThrow()).isEqualTo(ALICE.getBaseAddress().getBytes());
    }

    @Test
    void exactPaymentNeedsNoExtraInputOrEmptyChange() {
        when(supplier.getPage(anyString(), anyInt(), anyInt(), any())).thenReturn(List.of(input(Amount.ada(10))));
        var raw = RawTx.of(sign(TxPlan.subTransaction(payment())).toCbor());
        assertThat(raw.body(Era.Dijkstra).inputs()).hasSize(1);
        assertThat(raw.outputs()).hasSize(1);
    }

    @Test
    void fixedInputsAreResolvedLocallyAndUnrelatedTokensAreReturnedEvenForSelfPayment() {
        String unit = "ab".repeat(28) + "01";
        when(supplier.getTxOutput(HASH, 1)).thenReturn(Optional.of(input(Amount.ada(15), Amount.asset(unit, 8))));
        var tx = new Tx().from(ALICE.baseAddress()).collectFrom(List.of(input(Amount.ada(999))))
                .payToAddress(ALICE.baseAddress(), List.of(Amount.ada(10), Amount.asset(unit, 3)));
        TxPlan plan = TxPlan.subTransaction(tx);
        var signed = sign(plan);
        assertThat(sign(TxPlan.from(plan.toYaml())).toCbor()).isEqualTo(signed.toCbor());
        var outputs = RawTx.of(signed.toCbor()).outputs();
        assertThat(outputs).hasSize(2);
        var change = outputs.get(1).amount().orElseThrow();
        assertThat(change.coin()).isEqualTo(5_000_000);
        assertThat(change.multiAssets().get(0).assets().get(0).quantity()).isEqualTo(5);
    }

    @Test
    void senderReferenceResolvesPerBuildWithoutMutatingThePlan() {
        when(supplier.getPage(anyString(), anyInt(), anyInt(), any())).thenReturn(List.of(input(Amount.ada(15))));
        TxPlan plan = TxPlan.subTransaction(new Tx().fromRef("account://alice")
                .payToAddress(BOB.baseAddress(), Amount.ada(10)));
        var registry = new DefaultSignerRegistry().addAccount("account://alice", ALICE);
        var restored = TxPlan.from(plan.toYaml());
        var context = builder.composeSubTx(restored).withSignerRegistry(registry);
        assertThatThrownBy(context::buildAndSign).hasMessageContaining("signer");
        context.withSigner(subSignerFrom(ALICE));
        var first = context.buildAndSign();
        assertThat(first.getTxId()).isEqualTo(context.buildAndSign().getTxId());
        assertThat(restored.getSubTransaction().getSender()).isNull();
        var yaml = """
                mode: sub_transaction
                transaction:
                  - tx:
                      from_ref: account://alice
                      intents:
                        - type: payment
                          address: %s
                          amounts:
                            - unit: lovelace
                              quantity: 10000000
                """.formatted(BOB.baseAddress());
        assertThat(builder.composeSubTx(TxPlan.from(yaml)).withSignerRegistry(registry)
                .withSigner(subSignerFrom(ALICE)).buildAndSign().toCbor()).isEqualTo(first.toCbor());
    }

    @Test
    void rejectsUnsupportedIntentsBoundsAndWrongSigner() {
        var invalid = payment().donateToTreasury(BigInteger.TEN, BigInteger.ONE);
        assertThatThrownBy(() -> sign(TxPlan.subTransaction(invalid))).hasMessageContaining("Unsupported");
        assertThatThrownBy(() -> sign(TxPlan.subTransaction(payment()).validFrom(4).validTo(4)))
                .hasMessageContaining("validity");
        when(supplier.getPage(anyString(), anyInt(), anyInt(), any())).thenReturn(List.of(input(Amount.ada(15))));
        assertThatThrownBy(() -> builder.composeSubTx(payment()).withSigner(subSignerFrom(BOB)).buildAndSign())
                .isInstanceOf(TxBuildException.class).hasMessageContaining("witness");
    }

    @Test
    void rejectsMissingMismatchedDuplicateAndUnderfundedFixedInputs() {
        var requested = input(Amount.ada(15));
        var plan = TxPlan.subTransaction(payment().collectFrom(List.of(requested)));
        var other = input(Amount.ada(15));
        other.setOutputIndex(2);
        when(supplier.getTxOutput(HASH, 1)).thenReturn(Optional.empty(), Optional.of(other),
                Optional.of(input(Amount.lovelace(BigInteger.valueOf(10_000_001)))), Optional.of(requested));
        assertThatThrownBy(() -> sign(plan)).hasMessageContaining("not found");
        assertThatThrownBy(() -> sign(plan)).hasMessageContaining("differ");
        assertThatThrownBy(() -> sign(plan)).hasMessageContaining("minimum ADA");
        assertThatThrownBy(() -> sign(TxPlan.subTransaction(payment().collectFrom(List.of(requested, requested)))))
                .hasMessageContaining("repeated");
    }

    @Test
    void checksTheFrozenBodyBeforeInvokingAnotherSigner() {
        when(supplier.getPage(anyString(), anyInt(), anyInt(), any())).thenReturn(List.of(input(Amount.ada(15))));
        var other = sign(TxPlan.subTransaction(payment()).validTo(200));
        var context = builder.composeSubTx(payment()).validTo(100)
                .withSigner(bytes -> other.toCbor())
                .withSigner(bytes -> { throw new AssertionError("Second signer received a substituted body"); });
        assertThatThrownBy(context::buildAndSign).hasMessageContaining("changed");
        var two = builder.composeSubTx(payment()).validTo(200)
                .withSigner(subSignerFrom(ALICE)).withSigner(subSignerFrom(BOB)).buildAndSign();
        assertThat(two.getSignerHashes()).hasSize(2);
        assertThat(two.getTxId()).isEqualTo(other.getTxId());
    }

    @Test
    void modesNeverSilentlyDowngrade() {
        var plan = TxPlan.subTransaction(payment());
        assertThatThrownBy(() -> builder.compose(plan)).hasMessageContaining("composeSubTx");
        assertThatThrownBy(() -> TxPlan.getTxs(plan.toYaml())).hasMessageContaining("retain");
        assertThatThrownBy(() -> TxPlan.from("mode: nested_transaction\ntransaction: []")).hasMessageContaining("mode");
        assertThatThrownBy(() -> TxPlan.from("mode: null\ntransaction: []")).isInstanceOf(RuntimeException.class);
        assertThatThrownBy(() -> builder.composeSubTx(TxPlan.from(payment()))).hasMessageContaining("sub_transaction");
        assertThatThrownBy(() -> plan.feePayer(ALICE.baseAddress()).toYaml()).hasMessageContaining("validity");
        assertThat(TxPlan.from(payment()).toYaml()).doesNotContain("mode:");
    }
}
