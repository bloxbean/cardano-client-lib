package com.bloxbean.cardano.client.txflow.exec;

import com.bloxbean.cardano.client.account.Account;
import com.bloxbean.cardano.client.api.ChainDataSupplier;
import com.bloxbean.cardano.client.api.TransactionProcessor;
import com.bloxbean.cardano.client.api.UtxoSupplier;
import com.bloxbean.cardano.client.api.common.OrderEnum;
import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.api.model.Result;
import com.bloxbean.cardano.client.api.model.TransactionInfo;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.backend.api.BackendService;
import com.bloxbean.cardano.client.backend.api.BlockService;
import com.bloxbean.cardano.client.backend.api.TransactionService;
import com.bloxbean.cardano.client.backend.model.Block;
import com.bloxbean.cardano.client.backend.model.TransactionContent;
import com.bloxbean.cardano.client.common.model.Networks;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusV4Script;
import com.bloxbean.cardano.client.plutus.spec.RedeemerTag;
import com.bloxbean.cardano.client.quicktx.BatchEvaluator;
import com.bloxbean.cardano.client.quicktx.QuickTxBuilder;
import com.bloxbean.cardano.client.quicktx.Tx;
import com.bloxbean.cardano.client.quicktx.intent.CollectFromIntent;
import com.bloxbean.cardano.client.quicktx.intent.FlowOutputRef;
import com.bloxbean.cardano.client.quicktx.serialization.SignedSubTxRef;
import com.bloxbean.cardano.client.quicktx.serialization.TxPlan;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.spec.Asset;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.txflow.FlowStep;
import com.bloxbean.cardano.client.txflow.TxFlow;
import com.bloxbean.cardano.client.txflow.model.FlowOutputSelector;
import com.bloxbean.cardano.client.txflow.recovery.FlowRecoveryCoordinator;
import com.bloxbean.cardano.client.txflow.recovery.FlowRecoveryRequest;
import com.bloxbean.cardano.client.txflow.result.FlowResult;
import com.bloxbean.cardano.client.txflow.result.FlowStepResult;
import com.bloxbean.cardano.client.txflow.store.AttemptState;
import com.bloxbean.cardano.client.txflow.store.FlowAttemptSnapshot;
import com.bloxbean.cardano.client.txflow.store.FlowStoreException;
import com.bloxbean.cardano.client.txflow.store.SignedPayload;
import com.bloxbean.cardano.client.txflow.stream.TxWorkItem;
import com.bloxbean.cardano.client.util.HexUtil;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static com.bloxbean.cardano.client.function.helper.SignerProviders.subSignerFrom;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SubTxPlanTest {
    private static final String ID = "ab".repeat(32);
    private static final Account ALICE = Account.createFromMnemonic(Networks.preprod(), "abandon ".repeat(11) + "about");
    private final FlowStep step = FlowStep.builder("prepare")
            .withTxPlan(TxPlan.from(new Tx().from("sender").payToAddress("alice", Amount.ada(15))))
            .bindOutput("funds", FlowOutputSelector.atIndex(0)).build();
    private final TxFlow flow = TxFlow.builder("payments").addStep(step).build();
    private final FlowStepResult completed = FlowStepResult.success("prepare", ID,
            List.of(Utxo.builder().txHash(ID).outputIndex(0).build()), List.of());

    @Test
    void rollbackInvalidatesConsumersAcrossChildIdsAndTheirDescendants() {
        String child = "12".repeat(32);
        String next = "34".repeat(32);
        var results = List.of(
                FlowStepResult.success("producer", ID, List.of(Utxo.builder().txHash(child).outputIndex(0).build()), List.of()),
                FlowStepResult.success("consumer", next, List.of(), List.of(new TransactionInput(child, 0))),
                FlowStepResult.success("last", "56".repeat(32), List.of(), List.of(new TransactionInput(next, 0))));
        var rollback = new RollbackCoordinator();
        assertTrue(rollback.hasActualConsumer(ID, results));
        var expected = Set.of("producer", "consumer", "last");
        assertEquals(expected, rollback.invalidatedLiveClosure("producer", results));
        var attempts = results.stream().map(result -> new FlowAttemptSnapshot(result.getStepId(), 1,
                AttemptState.CONFIRMED, new SignedPayload.InlineCbor(new byte[0], "digest", result.getTransactionHash()),
                null, null, result.getSpentInputs().stream().map(input -> input.getTransactionId() + "#0").toList(),
                List.of(), Instant.EPOCH, null)).toList();
        assertEquals(expected, rollback.invalidatedAttempts("producer", ID, attempts,
                Map.of(), Map.of(ID, Set.of(child))).stepIds());
    }

    private TxPlan plan() {
        Tx tx = new Tx().from(ALICE.baseAddress()).payToAddress(ALICE.enterpriseAddress(), Amount.ada(10));
        tx.addIntention(CollectFromIntent.builder().utxoRefs(List.of(new FlowOutputRef("prepare", "funds"))).build());
        return TxPlan.subTransaction(tx).validTo(100);
    }

    @Test
    void resolvesCompletedOutputWithoutMutatingTheChildPlan() {
        var result = FlowResult.builder("payments").addStepResult(completed).success();
        var source = TxPlan.from(plan().toYaml());
        var resolved = FlowExecutionContext.materializeSubTx(source, flow, result);
        assertTrue(resolved.isSubTransaction());
        assertEquals(100L, resolved.getValidToSlot());
        var collect = (CollectFromIntent) resolved.getSubTransaction().getIntentions().get(0);
        assertEquals(ID, collect.getUtxoRefs().get(0).getTxHash());
        assertEquals(0, collect.getUtxoRefs().get(0).getOutputIndex());
        assertTrue(source.toYaml().contains("flow_output"));

        // The step result supplied only the reference. Values must come from the builder's supplier.
        var supplier = mock(UtxoSupplier.class);
        when(supplier.getTxOutput(ID, 0)).thenReturn(Optional.of(Utxo.builder()
                .txHash(ID).outputIndex(0).address(ALICE.baseAddress()).amount(List.of(Amount.ada(15))).build()));
        var builder = new QuickTxBuilder(supplier, () -> ProtocolParams.builder().coinsPerUtxoSize("4310").build(), null);
        var child = builder.composeSubTx(resolved).withSigner(subSignerFrom(ALICE)).buildAndSign();
        assertEquals(1, child.getSignerHashes().size());
    }

    @Test
    void completedNamedOutputCanSponsorAPinnedBatchWithoutRebuildingTheChild() throws Exception {
        var supplier = mock(UtxoSupplier.class);
        var childInput = Utxo.builder().txHash("cd".repeat(32)).outputIndex(0)
                .address(ALICE.baseAddress()).amount(List.of(Amount.ada(15))).build();
        var funding = Utxo.builder().txHash(ID).outputIndex(0)
                .address(ALICE.baseAddress()).amount(List.of(Amount.ada(5))).build();
        when(supplier.getTxOutput(childInput.getTxHash(), 0)).thenReturn(Optional.of(childInput));
        when(supplier.getTxOutput(ID, 0)).thenReturn(Optional.of(funding));
        when(supplier.getPage(ALICE.baseAddress(), 100, 0, OrderEnum.asc)).thenReturn(List.of(childInput, funding));
        var builder = new QuickTxBuilder(supplier, () -> ProtocolParams.builder().coinsPerUtxoSize("4310")
                .protocolMajorVer(12).minFeeA(44).minFeeB(155381).maxTxSize(16384).maxValSize("5000").build(), null);
        var payment = new Tx().from(ALICE.baseAddress()).collectFrom(List.of(childInput))
                .payToAddress(ALICE.enterpriseAddress(), Amount.ada(10));
        var child = builder.composeSubTx(payment).withSigner(subSignerFrom(ALICE)).buildAndSign();
        var sponsor = new Tx();
        sponsor.addIntention(CollectFromIntent.builder().utxoRefs(List.of(new FlowOutputRef("prepare", "funds"))).build());
        var plan = TxPlan.nestedTransaction(SignedSubTxRef.of("store://payment", child)).addTransaction(sponsor);
        var result = FlowResult.builder("payments").addStepResult(completed).success();
        var resolved = FlowExecutionContext.materializeBatch(TxPlan.from(plan.toYaml()), flow, result);
        assertEquals(plan.getSubTransactions(), resolved.getSubTransactions());
        var bytes = builder.composeBatch(resolved, ref -> child.toCbor()).feePayer(ALICE.baseAddress())
                .maxFee(Amount.ada(1)).currentSlot(50).withSigner(subSignerFrom(ALICE)).buildAndSign();
        var body = RawTx.of(bytes).body(Era.Dijkstra);
        assertEquals(ID, HexUtil.encodeHexString(body.inputs().get(0).transactionId()));
        assertEquals(child.getTxId(), HexUtil.encodeHexString(body.subTransactions().get(0).txId()));
        var snapshot = BatchSnapshot.capture(bytes);
        var payload = snapshot.payload();
        var hash = payload.transactionHash();
        bytes[0] = 0;
        assertThrows(FlowStoreException.class, () -> BatchSnapshot.recover(
                new SignedPayload.InlineCbor(bytes, payload.sha256(), hash), null));
        var recovered = BatchSnapshot.recover(payload, null);
        assertEquals(child.getTxId(), recovered.children().get(0).getTxId());
        assertEquals(List.of(new TransactionInput(childInput.getTxHash(), 0),
                new TransactionInput(ID, 0)), recovered.reservations());
        var backend = mock(BackendService.class);
        var service = mock(TransactionService.class);
        when(backend.getTransactionService()).thenReturn(service);
        var content = TransactionContent.builder().hash(hash).block("block").build();
        when(service.getTransaction(hash)).thenReturn(Result.success("found").withValue(content));
        assertThrows(FlowExecutionException.class, () -> recovered.observe(backend));
        content.setValidContract(true);
        assertEquals(recovered.reservations(), recovered.consumedInputs(backend));
        when(service.getTransaction(hash)).thenReturn(Result.error("rolled back").code(404));
        assertEquals(BatchSnapshot.Outcome.UNOBSERVED, recovered.observe(backend));
        assertThrows(FlowExecutionException.class, () -> recovered.consumedInputs(backend));
        assertThrows(FlowExecutionException.class, () -> recovered.materialize("prepare",
                Map.of("funds", new TransactionInput(child.getTxId(), 0)), plan(), backend));
        assertTrue(plan.toYaml().contains("flow_output"));
        assertTrue(FlowStep.builder("batch").withTxPlan(plan).build().getTxPlan().isNestedTransaction());
        assertThrows(IllegalArgumentException.class, () -> TxWorkItem.fromTxPlan("batch", plan));
    }

    @Test
    void expiryBetweenSigningAndSubmissionStopsTheBatch() throws Exception {
        var supplier = mock(UtxoSupplier.class);
        var input = Utxo.builder().txHash(ID).outputIndex(0)
                .address(ALICE.baseAddress()).amount(List.of(Amount.ada(15))).build();
        var fee = Utxo.builder().txHash("cd".repeat(32)).outputIndex(0)
                .address(ALICE.baseAddress()).amount(List.of(Amount.ada(5))).build();
        when(supplier.getTxOutput(ID, 0)).thenReturn(Optional.of(input));
        when(supplier.getPage(ALICE.baseAddress(), 100, 0, OrderEnum.asc)).thenReturn(List.of(input, fee));
        var builder = new QuickTxBuilder(supplier, () -> ProtocolParams.builder().coinsPerUtxoSize("4310")
                .protocolMajorVer(12).minFeeA(44).minFeeB(155381).maxTxSize(16384).maxValSize("5000").build(), null);
        var payment = new Tx().from(ALICE.baseAddress()).collectFrom(List.of(input))
                .payToAddress(ALICE.enterpriseAddress(), Amount.ada(10));
        var child = builder.composeSubTx(payment).validTo(51).withSigner(subSignerFrom(ALICE)).buildAndSign();
        var plan = TxPlan.nestedTransaction(SignedSubTxRef.of("store://payment", child));
        var step = FlowStep.builder("payment").withTxPlan(plan).build();
        var backend = mock(BackendService.class);
        var blocks = mock(BlockService.class);
        when(backend.getBlockService()).thenReturn(blocks);
        when(blocks.getLatestBlock()).thenReturn(Result.success("tip").withValue(Block.builder().slot(50).build()))
                .thenReturn(Result.success("tip").withValue(Block.builder().slot(51).build()));
        var processor = mock(TransactionProcessor.class);
        var persistence = mock(PersistencePort.class);
        var runtime = new BatchRunner.Runtime(backend, ref -> child.toCbor(), (id, batch) -> batch
                .feePayer(ALICE.baseAddress()).maxFee(Amount.ada(1)).withSigner(subSignerFrom(ALICE)));
        var runner = new BatchRunner(runtime, processor, persistence, FlowScheduler.system(), mock(FlowListener.class),
                snapshot -> {});
        var result = runner.run(step, new FlowExecutionContext("expiry"), Map.of(), builder, null, () -> false,
                Duration.ofSeconds(1), Duration.ofMillis(10));
        assertFalse(result.isSuccessful());
        assertTrue(result.getError().getMessage().contains("validity interval"));
        verify(persistence).onBatchPrepared(eq(step), any(BatchSnapshot.class));
        verify(persistence, never()).onBatchSubmitting(step);
        verifyNoInteractions(processor);
    }

    @Test
    void confirmedPhaseTwoFailureConsumesOnlyCollateralAndExposesNoPayments() throws Exception {
        var supplier = mock(UtxoSupplier.class);
        var mintInput = Utxo.builder().txHash(ID).outputIndex(0)
                .address(ALICE.baseAddress()).amount(List.of(Amount.ada(15))).build();
        var fee = Utxo.builder().txHash("cd".repeat(32)).outputIndex(0)
                .address(ALICE.baseAddress()).amount(List.of(Amount.ada(5))).build();
        var collateral = Utxo.builder().txHash("ef".repeat(32)).outputIndex(0)
                .address(ALICE.baseAddress()).amount(List.of(Amount.ada(2))).build();
        when(supplier.getTxOutput(ID, 0)).thenReturn(Optional.of(mintInput));
        when(supplier.getPage(ALICE.baseAddress(), 100, 0, OrderEnum.asc)).thenReturn(List.of(mintInput, fee, collateral));
        var params = ProtocolParams.builder().coinsPerUtxoSize("4310").protocolMajorVer(12)
                .minFeeA(44).minFeeB(155381).maxTxSize(16384).maxValSize("5000")
                .maxCollateralInputs(3).collateralPercent(BigDecimal.valueOf(150))
                .maxTxExMem("500000").maxTxExSteps("50000000")
                .priceMem(BigDecimal.valueOf(0.05)).priceStep(BigDecimal.valueOf(0.0001))
                .costModelsRaw(new LinkedHashMap<>(Map.of("PlutusV4", Collections.nCopies(369, 0L)))).build();
        var builder = new QuickTxBuilder(supplier, () -> params, null);
        var script = PlutusV4Script.builder().cborHex("46450102002499").build();
        var mint = new Tx().from(ALICE.baseAddress()).collectFrom(List.of(mintInput))
                .mintAsset(script, new Asset("Test", BigInteger.ONE), ConstrPlutusData.of(0));
        var child = builder.composeSubTx(mint).scriptBudget(100_000, 10_000_000)
                .withSigner(subSignerFrom(ALICE)).buildAndSign();
        var batch = builder.composeBatch(child).feePayer(ALICE.baseAddress()).currentSlot(50)
                .maxFee(Amount.ada(1)).maxCollateral(Amount.ada(5))
                .withEvaluator(bytes -> List.of(new BatchEvaluator.Usage(0, RedeemerTag.Mint, 0, 1, 1)))
                .withSigner(subSignerFrom(ALICE)).buildAndSign();
        var snapshot = BatchSnapshot.capture(batch);
        assertEquals(3, snapshot.reservations().size());
        var backend = mock(BackendService.class);
        var service = mock(TransactionService.class);
        when(backend.getTransactionService()).thenReturn(service);
        var id = snapshot.payload().transactionHash();
        var content = TransactionContent.builder().hash(id).block("block").validContract(false).build();
        when(service.getTransaction(id)).thenReturn(Result.success("found").withValue(content));
        var chain = mock(ChainDataSupplier.class);
        var processor = mock(TransactionProcessor.class);
        var coordinator = new FlowRecoveryCoordinator(chain, processor);
        var attempt = new FlowAttemptSnapshot("batch", 1, AttemptState.SUBMITTING, snapshot.payload(), null, null,
                List.of(), List.of(), Instant.EPOCH, null);
        var request = new FlowRecoveryRequest(attempt, 50, 10, null);
        assertEquals(AttemptState.RECOVERY_REQUIRED, coordinator.recover(request).state());
        var info = TransactionInfo.builder().txHash(id).blockHash("block").blockHeight(10L);
        when(chain.getTransactionInfo(id)).thenReturn(Optional.of(info.build()));
        assertEquals(AttemptState.RECOVERY_REQUIRED, coordinator.recover(request).state());
        when(chain.getTransactionInfo(id)).thenReturn(Optional.of(info.validContract(false).build()));
        assertEquals(AttemptState.FAILED, coordinator.recover(request).state());
        verifyNoInteractions(processor);
        assertEquals(BatchSnapshot.Outcome.PHASE_TWO_FAILED, snapshot.observe(backend));
        assertEquals(List.of(new TransactionInput(collateral.getTxHash(), 0)), snapshot.consumedInputs(backend));

        var blocks = mock(BlockService.class);
        when(backend.getBlockService()).thenReturn(blocks);
        when(blocks.getLatestBlock()).thenReturn(Result.success("tip").withValue(Block.builder().slot(50).build()));
        when(processor.submitTransaction(batch)).thenReturn(Result.success("accepted").withValue(id));
        var runtime = new BatchRunner.Runtime(backend, ref -> child.toCbor(), (stepId, candidate) -> candidate
                .feePayer(ALICE.baseAddress()).maxFee(Amount.ada(1)).maxCollateral(Amount.ada(5))
                .withEvaluator(bytes -> List.of(new BatchEvaluator.Usage(0, RedeemerTag.Mint, 0, 1, 1)))
                .withSigner(subSignerFrom(ALICE)));
        var persistence = mock(PersistencePort.class);
        var runner = new BatchRunner(runtime, processor, persistence, FlowScheduler.system(), mock(FlowListener.class),
                reserved -> {});
        var plan = TxPlan.nestedTransaction(SignedSubTxRef.of("store://mint", child));
        var claim = FlowStep.builder("claim").withTxPlan(plan).build();
        var result = runner.run(claim, new FlowExecutionContext("failure"), Map.of(), builder, null, () -> false,
                Duration.ofSeconds(1), Duration.ofMillis(10));
        verify(persistence).onBatchFailed(eq(claim), any(BatchSnapshot.class));
        assertFalse(result.isSuccessful());
        assertEquals(id, result.getTransactionHash());
        assertEquals(snapshot.collateral(), result.getSpentInputs());
        assertTrue(result.getOutputUtxos().isEmpty());
        assertThrows(FlowExecutionException.class, () -> snapshot.materialize("prepare",
                Map.of("funds", new TransactionInput(child.getTxId(), 0)), plan(), backend));
    }

    @Test
    void rejectsMissingAndSpentPredecessors() {
        var empty = FlowResult.builder("payments").success();
        assertThrows(FlowExecutionException.class, () -> FlowExecutionContext.materializeSubTx(plan(), flow, empty));
        var spent = FlowResult.builder("payments").addStepResult(completed)
                .addStepResult(FlowStepResult.success("spend", "cd".repeat(32), List.of(),
                        List.of(new TransactionInput(ID, 0)))).success();
        assertThrows(FlowExecutionException.class, () -> FlowExecutionContext.materializeSubTx(plan(), flow, spent));
    }

    @Test
    void childCannotBeExecutedOrMergedAsAnOrdinaryTransaction() {
        assertThrows(IllegalArgumentException.class, () -> FlowStep.builder("child").withTxPlan(plan()));
        assertThrows(IllegalArgumentException.class, () -> TxWorkItem.fromTxPlan("child", plan()));
    }
}
