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
import com.bloxbean.cardano.client.quicktx.QuickTxBuilder;
import com.bloxbean.cardano.client.quicktx.Tx;
import com.bloxbean.cardano.client.quicktx.intent.CollectFromIntent;
import com.bloxbean.cardano.client.quicktx.intent.FlowOutputRef;
import com.bloxbean.cardano.client.quicktx.serialization.SignedSubTxRef;
import com.bloxbean.cardano.client.quicktx.serialization.TxPlan;
import com.bloxbean.cardano.client.transaction.spec.SignedSubTx;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.util.TransactionUtil;
import com.bloxbean.cardano.client.txflow.ChainingMode;
import com.bloxbean.cardano.client.txflow.FlowStep;
import com.bloxbean.cardano.client.txflow.TxFlow;
import com.bloxbean.cardano.client.txflow.config.ConfirmationConfig;
import com.bloxbean.cardano.client.txflow.config.RollbackStrategy;
import com.bloxbean.cardano.client.txflow.model.FlowOutputSelector;
import com.bloxbean.cardano.client.txflow.result.FlowStatus;
import com.bloxbean.cardano.client.txflow.result.FlowStepResult;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.bloxbean.cardano.client.function.helper.SignerProviders.subSignerFrom;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Keep predecessor outputs off-chain until both submissions, independently of block production speed. */
class NestedChainingTest {
    private static final String WORDS = "abandon ".repeat(11) + "about";
    private static final Account SENDER = Account.createFromMnemonic(Networks.preprod(), WORDS);
    private static final Account PAYER = Account.createFromMnemonic(Networks.preprod(), WORDS, 0, 1);
    private static final Account NEXT = Account.createFromMnemonic(Networks.preprod(), WORDS, 0, 2);
    private final UtxoSupplier supplier = mock(UtxoSupplier.class);
    private final TransactionProcessor processor = mock(TransactionProcessor.class);
    private final ChainDataSupplier chain = mock(ChainDataSupplier.class);
    private final BackendService backend = mock(BackendService.class);
    private final TransactionService transactions = mock(TransactionService.class);
    private final ProtocolParams params = ProtocolParams.builder().coinsPerUtxoSize("4310")
            .protocolMajorVer(12).minFeeA(44).minFeeB(155381).maxTxSize(16384).maxValSize("5000").build();
    private final List<String> events = new ArrayList<>();
    private final List<BatchSnapshot> prepared = new ArrayList<>();
    private final List<String> submitted = new ArrayList<>();
    private SignedSubTx first;
    private SignedSubTx second;
    private boolean mismatch;
    private Boolean valid = true;

    private static Utxo input(String prefix, Account account) {
        return Utxo.builder().txHash(prefix.repeat(32)).outputIndex(0).address(account.baseAddress())
                .amount(List.of(Amount.ada(15))).build();
    }

    @BeforeEach
    void setup() throws Exception {
        var a = input("aa", SENDER);
        var b = input("bb", SENDER);
        var fee = input("cc", PAYER);
        for (var utxo : List.of(a, b, fee))
            when(supplier.getTxOutput(utxo.getTxHash(), 0)).thenReturn(Optional.of(utxo));
        when(supplier.getPage(SENDER.baseAddress(), 100, 0, OrderEnum.asc)).thenReturn(List.of(a, b));
        when(supplier.getPage(PAYER.baseAddress(), 100, 0, OrderEnum.asc)).thenReturn(List.of(fee));
        var builder = new QuickTxBuilder(supplier, () -> params, null);
        first = builder.composeSubTx(new Tx().from(SENDER.baseAddress()).collectFrom(List.of(a))
                        .payToAddress(NEXT.baseAddress(), Amount.ada(7)))
                .validTo(100).withSigner(subSignerFrom(SENDER)).buildAndSign();
        second = builder.composeSubTx(new Tx().from(SENDER.baseAddress()).collectFrom(List.of(b))
                        .payToAddress(SENDER.enterpriseAddress(), Amount.ada(7)))
                .validTo(100).withSigner(subSignerFrom(SENDER)).buildAndSign();
        var blocks = mock(BlockService.class);
        when(backend.getBlockService()).thenReturn(blocks);
        when(blocks.getLatestBlock()).thenReturn(Result.success("tip").withValue(Block.builder().slot(50).build()));
        when(backend.getTransactionService()).thenReturn(transactions);
        when(transactions.getTransaction(anyString())).thenAnswer(call -> {
            String hash = call.getArgument(0);
            if (submitted.size() < 2) return Result.error("pending").code(404);
            return Result.success("found").withValue(TransactionContent.builder().hash(hash)
                    .block("block").validContract(valid).build());
        });
        when(processor.submitTransaction(any(byte[].class))).thenAnswer(call -> {
            byte[] bytes = call.getArgument(0);
            assertArrayEquals(prepared.get(submitted.size()).payload().cbor(), bytes);
            submitted.add(TransactionUtil.getTxHash(bytes));
            events.add("submit" + submitted.size());
            return Result.success("accepted").withValue(mismatch ? "wrong" : submitted.get(submitted.size() - 1));
        });
        when(chain.getTransactionInfo(anyString())).thenAnswer(call -> {
            String hash = call.getArgument(0);
            events.add("confirm" + (submitted.indexOf(hash) + 1));
            return Optional.of(TransactionInfo.builder().txHash(hash).blockHash("block").blockHeight(20L).build());
        });
    }

    private FlowExecutor executor(SignedSubTx next) {
        var refs = Map.of("store://one", first.toCbor(), "store://two", next.toCbor());
        return FlowExecutor.create(supplier, () -> params, processor, chain)
                .withBatches(new BatchRunner.Runtime(backend, refs::get, (id, candidate) -> {
                    var payer = id.equals("one") ? PAYER : NEXT;
                    candidate.feePayer(payer.baseAddress()).maxFee(Amount.ada(1)).withSigner(bytes -> {
                        events.add(id.equals("one") ? "sign1" : "sign2");
                        return subSignerFrom(payer).apply(bytes);
                    });
                }), prepared::add);
    }

    private TxFlow flow(ChainingMode mode, SignedSubTx next, boolean automatic) {
        var plan = TxPlan.nestedTransaction(SignedSubTxRef.of("store://two", next));
        var consumer = FlowStep.builder("two");
        if (automatic) {
            consumer.fundsFrom("one");
        } else {
            var tx = new Tx();
            tx.addIntention(CollectFromIntent.builder().utxoRefs(List.of(new FlowOutputRef("one", "funds"))).build());
            plan.addTransaction(tx);
            consumer.needs("one");
        }
        return TxFlow.builder("pending").withChainingMode(mode)
                .addStep(FlowStep.builder("one")
                        .withTxPlan(TxPlan.nestedTransaction(SignedSubTxRef.of("store://one", first)))
                        .bindOutput("funds", FlowOutputSelector.child(first.getTxId(), 0)).build())
                .addStep(consumer.withTxPlan(plan).build()).build();
    }

    @ParameterizedTest
    @EnumSource(value = ChainingMode.class, names = {"PIPELINED", "BATCH"})
    void usesTheExactChildBeforeEitherParentIsConfirmed(ChainingMode mode) {
        var result = executor(second).executeSync(flow(mode, second, false));
        assertTrue(result.isSuccessful(), () -> String.valueOf(result.getError()));
        assertEquals(mode == ChainingMode.BATCH
                ? List.of("sign1", "sign2", "submit1", "submit2", "confirm1", "confirm2")
                : List.of("sign1", "submit1", "sign2", "submit2", "confirm1", "confirm2"), events);
        assertTrue(result.getStepResults().get(1).getSpentInputs().contains(new TransactionInput(first.getTxId(), 0)));
        assertArrayEquals(first.toCbor(), prepared.get(0).children().get(0).toCbor());
    }

    @ParameterizedTest
    @EnumSource(value = ChainingMode.class, names = {"PIPELINED", "BATCH"})
    void independentlySignedChildCanSpendAPendingChildWithExplicitFunding(ChainingMode mode) {
        var payment = Utxo.builder().txHash(first.getTxId()).outputIndex(0).address(NEXT.baseAddress())
                .amount(List.of(Amount.ada(7))).build();
        var offline = mock(UtxoSupplier.class);
        when(offline.getTxOutput(first.getTxId(), 0)).thenReturn(Optional.of(payment));
        when(offline.getPage(NEXT.baseAddress(), 100, 0, OrderEnum.asc)).thenReturn(List.of(payment));
        var child = new QuickTxBuilder(offline, () -> params, null)
                .composeSubTx(new Tx().from(NEXT.baseAddress()).collectFrom(List.of(payment))
                        .payToAddress(SENDER.enterpriseAddress(), Amount.ada(5)))
                .validTo(100).withSigner(subSignerFrom(NEXT)).buildAndSign();
        var fees = input("dd", NEXT);
        when(supplier.getTxOutput(fees.getTxHash(), 0)).thenReturn(Optional.of(fees));
        when(supplier.getPage(NEXT.baseAddress(), 100, 0, OrderEnum.asc)).thenReturn(List.of(fees));
        var result = executor(child).executeSync(flow(mode, child, true));
        assertTrue(result.isSuccessful(), () -> String.valueOf(result.getError()));
        assertArrayEquals(child.toCbor(), prepared.get(1).children().get(0).toCbor());
        assertTrue(prepared.get(1).spends().contains(new TransactionInput(first.getTxId(), 0)));
    }

    @Test
    void orderingAloneDoesNotFundAPendingStep() {
        var producer = flow(ChainingMode.BATCH, second, true).getSteps().get(0);
        var consumer = FlowStep.builder("two").needs("one")
                .withTxPlan(TxPlan.nestedTransaction(SignedSubTxRef.of("store://two", second))).build();
        var ordered = TxFlow.builder("ordered").withChainingMode(ChainingMode.BATCH)
                .addStep(producer).addStep(consumer).build();
        var result = executor(second).executeSync(ordered);
        assertFalse(result.isSuccessful());
        assertEquals(1, prepared.size());
        assertTrue(submitted.isEmpty());
    }

    @Test
    void automaticFundingCanSelectAPendingChildByAddress() {
        var result = executor(second).executeSync(flow(ChainingMode.BATCH, second, true));
        assertTrue(result.isSuccessful(), () -> String.valueOf(result.getError()));
        assertTrue(prepared.get(1).spends().contains(new TransactionInput(first.getTxId(), 0)));
    }

    @ParameterizedTest
    @EnumSource(value = ChainingMode.class, names = {"PIPELINED", "BATCH"})
    void uncertainSubmissionStopsDependentsEvenWhenAlreadySigned(ChainingMode mode) {
        mismatch = true;
        var result = executor(second).executeSync(flow(mode, second, false));
        assertFalse(result.isSuccessful());
        assertEquals(1, submitted.size());
        assertEquals(mode == ChainingMode.BATCH ? 2 : 1, prepared.size());
        assertEquals(1, result.getStepResults().size());
        var step = result.getStepResults().get(0);
        assertEquals(FlowStatus.IN_PROGRESS, step.getStatus());
        assertTrue(step.getOutputUtxos().isEmpty());
        assertEquals(submitted.get(0), step.getTransactionHash());
    }

    @ParameterizedTest
    @EnumSource(value = ChainingMode.class, names = {"PIPELINED", "BATCH"})
    void cannotConsumeTheSameChildInputTwice(ChainingMode mode) {
        var result = executor(first).executeSync(flow(mode, first, false));
        assertFalse(result.isSuccessful());
        assertEquals(mode == ChainingMode.BATCH ? 0 : 1, submitted.size());
        assertEquals(1, prepared.size());
        assertTrue(result.getStepResults().stream().allMatch(step -> step.getOutputUtxos().isEmpty()));
    }

    @Test
    void missingValidityIsUncertainAndNeverPublishesPayments() {
        valid = null;
        var result = executor(second).executeSync(flow(ChainingMode.PIPELINED, second, false));
        assertFalse(result.isSuccessful());
        assertTrue(result.getError() instanceof ReconciliationUncertainException);
        assertTrue(result.getStepResults().stream().allMatch(step -> step.getStatus() == FlowStatus.IN_PROGRESS
                && step.getOutputUtxos().isEmpty()));
    }

    @Test
    void confirmedFailureSuppressesOutputsAndLeavesTheDependentUnsettled() {
        valid = false;
        var result = executor(second).executeSync(flow(ChainingMode.BATCH, second, false));
        assertFalse(result.isSuccessful());
        assertEquals(FlowStatus.FAILED, result.getStepResults().get(0).getStatus());
        assertEquals(prepared.get(0).collateral(), result.getStepResults().get(0).getSpentInputs());
        assertEquals(FlowStatus.IN_PROGRESS, result.getStepResults().get(1).getStatus());
        assertTrue(result.getStepResults().stream().allMatch(step -> step.getOutputUtxos().isEmpty()));
    }

    @ParameterizedTest
    @EnumSource(value = ChainingMode.class, names = {"PIPELINED", "BATCH"})
    void rejectsAutomaticRebuildBeforeSigning(ChainingMode mode) {
        var runner = executor(second).withConfirmationConfig(ConfirmationConfig.defaults())
                .withRollbackStrategy(RollbackStrategy.REBUILD_FROM_FAILED);
        var failure = assertThrows(FlowExecutionException.class, () -> runner.executeSync(flow(mode, second, false)));
        assertTrue(failure.getMessage().contains("reconciliation"));
        assertTrue(events.isEmpty());
    }

    @ParameterizedTest
    @EnumSource(value = ChainingMode.class, names = {"PIPELINED", "BATCH"})
    void failedParentBlocksTheNextSubmissionEvenIfAlreadySigned(ChainingMode mode) throws Exception {
        when(transactions.getTransaction(anyString())).thenAnswer(call -> {
            if (submitted.isEmpty()) return Result.error("pending").code(404);
            assertEquals(submitted.get(0), call.getArgument(0));
            return Result.success("failed").withValue(TransactionContent.builder()
                    .hash(submitted.get(0)).block("block").validContract(false).build());
        });
        var result = executor(second).executeSync(flow(mode, second, false));
        assertFalse(result.isSuccessful());
        assertEquals(1, submitted.size());
        assertEquals(mode == ChainingMode.BATCH ? 2 : 1, prepared.size());
        assertTrue(result.getStepResults().stream().allMatch(step -> step.getOutputUtxos().isEmpty()));
    }

    @Test
    void pendingPagesExcludeDuplicatesAndSkipFullyReservedPages() {
        var context = new FlowExecutionContext("pending");
        var address = NEXT.baseAddress();
        var predicted = input("aa", NEXT);
        var reserved = input("bb", NEXT);
        var live = input("cc", NEXT);
        context.recordStepResult("one", FlowStepResult.success("one", predicted.getTxHash(),
                List.of(predicted), List.of(new TransactionInput(reserved.getTxHash(), 0))));
        var view = new PendingBatchInputs(supplier, context, flow(ChainingMode.BATCH, second, true).getSteps().get(1));
        when(supplier.getPage(address, 1, 0, OrderEnum.asc)).thenReturn(List.of(reserved));
        when(supplier.getPage(address, 1, 1, OrderEnum.asc)).thenReturn(List.of(predicted));
        when(supplier.getPage(address, 1, 2, OrderEnum.asc)).thenReturn(List.of(live));
        assertEquals(List.of(predicted), view.getPage(address, 1, 0, OrderEnum.asc));
        assertEquals(List.of(live), view.getPage(address, 1, 1, OrderEnum.asc));
        assertTrue(view.getPage(address, 1, 2, OrderEnum.asc).isEmpty());
        assertTrue(view.getTxOutput(reserved.getTxHash(), 0).isEmpty());
    }

    @Test
    void confirmedThenMissingProducerCannotBeReintroducedFromLocalPredictions() throws Exception {
        var context = new FlowExecutionContext("pending");
        var utxo = input("ab", NEXT);
        context.recordStepResult("one", FlowStepResult.success("one", utxo.getTxHash(), List.of(utxo), List.of()));
        var view = new PendingBatchInputs(supplier, context, flow(ChainingMode.BATCH, second, true).getSteps().get(1));
        var tx = TransactionContent.builder().hash(utxo.getTxHash()).block("block").validContract(true).build();
        when(transactions.getTransaction(utxo.getTxHash())).thenReturn(Result.success("found").withValue(tx))
                .thenReturn(Result.<TransactionContent>error("missing").code(404));
        view.refresh(backend);
        assertTrue(view.getTxOutput(utxo.getTxHash(), 0).isEmpty());
        var later = new PendingBatchInputs(supplier, context, flow(ChainingMode.BATCH, second, true).getSteps().get(1));
        assertThrows(ReconciliationUncertainException.class, () -> later.refresh(backend));
    }
}
