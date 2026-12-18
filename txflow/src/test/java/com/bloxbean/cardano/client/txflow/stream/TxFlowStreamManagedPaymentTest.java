package com.bloxbean.cardano.client.txflow.stream;

import com.bloxbean.cardano.client.api.exception.ApiException;
import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.api.model.Result;
import com.bloxbean.cardano.client.backend.api.BackendService;
import com.bloxbean.cardano.client.backend.api.BlockService;
import com.bloxbean.cardano.client.backend.api.EpochService;
import com.bloxbean.cardano.client.backend.api.TransactionService;
import com.bloxbean.cardano.client.backend.api.UtxoService;
import com.bloxbean.cardano.client.backend.model.TransactionContent;
import com.bloxbean.cardano.client.quicktx.Tx;
import com.bloxbean.cardano.client.quicktx.serialization.TxPlan;
import com.bloxbean.cardano.client.transaction.util.TransactionUtil;
import com.bloxbean.cardano.client.txflow.FlowRuntime;
import com.bloxbean.cardano.client.txflow.testsupport.FakeChain;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Exercise the production compiler, account registry and engine against a local backend fixture. */
class TxFlowStreamManagedPaymentTest {
    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private final FakeChain chain = new FakeChain();
    private final BackendService backend = mock(BackendService.class);
    private final TransactionService transactions = mock(TransactionService.class);

    @BeforeEach
    void backendServices() throws ApiException {
        UtxoService utxos = mock(UtxoService.class);
        EpochService epochs = mock(EpochService.class);
        when(backend.getBlockService()).thenReturn(mock(BlockService.class));
        when(backend.getTransactionService()).thenReturn(transactions);
        when(backend.getUtxoService()).thenReturn(utxos);
        when(backend.getEpochService()).thenReturn(epochs);
        when(epochs.getProtocolParameters())
                .thenAnswer(call -> success(chain.protocolParamsSupplier.getProtocolParams()));
        when(utxos.getUtxos(eq(FakeChain.SENDER), anyInt(), eq(1), any()))
                .thenAnswer(call -> success(chain.utxoSupplier.getAll(FakeChain.SENDER)));
        chain.confirmOnSubmit = true;
        when(utxos.getTxOutput(anyString(), anyInt())).thenAnswer(call -> success(chain.utxoSupplier
                .getTxOutput(call.getArgument(0), call.getArgument(1)).orElse(null)));
        when(transactions.submitTransaction(any(byte[].class))).thenAnswer(call ->
                chain.transactionProcessor.submitTransaction(call.getArgument(0)));
        when(transactions.getTransaction(anyString())).thenAnswer(call -> inclusion(call.getArgument(0)));
    }

    private static Result<TransactionContent> inclusion(String hash) {
        return success(TransactionContent.builder().hash(hash).block("block").blockHeight(10L)
                .blockTime(100L).slot(50L).validContract(true).build());
    }

    @SuppressWarnings("unchecked")
    private static <T> Result<T> success(T value) {
        Result<T> result = Result.success("ok");
        result.withValue(value);
        return result;
    }

    private FlowRuntime runtime() {
        return FlowRuntime.builder(backend).account(FakeChain.SIGNER, FakeChain.ACCOUNT).build();
    }

    private TxPlan payment() {
        return TxPlan.from(new Tx().payToAddress(FakeChain.RECEIVER, Amount.ada(2))
                        .from(FakeChain.SENDER))
                .withSigner(FakeChain.SIGNER);
    }

    @Test
    void bootstrapSignsAndSubmitsTheSplit() {
        PartitionedLanes lanes = PartitionedLanes.fromRef(FakeChain.SIGNER)
                .lane(FakeChain.RECEIVER).lane(FakeChain.PROTOCOL).seedPerLane(Amount.ada(3)).build();
        try (FlowRuntime runtime = runtime();
             TxFlowStream stream = TxFlowStream.builder("bootstrap", runtime.engine())
                     .lanes(LanePolicy.partitioned(lanes)).open()) {
            assertEquals(BootstrapReport.Outcome.RAN, stream.bootstrap().outcome());
            assertEquals(1, chain.submitted.size());
        }
    }

    @Test
    void twoAddressPaymentsProduceOneSignedTransaction() {
        try (FlowRuntime runtime = runtime();
             TxFlowStream stream = TxFlowStream.builder("batch", runtime.engine())
                     .planner(TxStreamPlanner.batching()).window(WindowPolicy.count(2)).open()) {
            TxStreamReceipt first = stream.submit("a", payment());
            TxStreamReceipt second = stream.submit("b", payment());
            String hash = first.awaitConfirmed(TIMEOUT).transactionHash();
            assertEquals(hash, second.awaitConfirmed(TIMEOUT).transactionHash());
            assertEquals(1, chain.submitted.size());
            assertEquals(chain.submitted.get(0), hash);
        }
    }

    @Test
    void managedRuntimeResolvesLostSubmissionResponseWithoutSubmittingAgain() throws Exception {
        doAnswer(call -> {
            chain.submitted.add(TransactionUtil.getTxHash((byte[]) call.getArgument(0)));
            throw new ApiException("response lost");
        }).when(transactions).submitTransaction(any(byte[].class));
        doThrow(new ApiException("backend unavailable")).when(transactions).getTransaction(anyString());
        try (FlowRuntime runtime = runtime(); TxFlowStream stream = runtime.open("payment")) {
            TxStreamReceipt receipt = stream.submit("a", payment());
            TxStreamUncertainException uncertain = assertThrows(TxStreamUncertainException.class,
                    () -> receipt.awaitConfirmed(TIMEOUT));
            String hash = chain.submitted.get(0);
            assertEquals(hash, uncertain.result().transactionHash());
            doReturn(inclusion(hash)).when(transactions).getTransaction(hash);
            assertEquals(TxStreamItemStatus.CONFIRMED, stream.awaitResolution("a", TIMEOUT,
                    Duration.ofMillis(10)).status());
            verify(transactions).submitTransaction(any(byte[].class));
        }
    }
}
