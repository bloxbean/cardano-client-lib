package com.bloxbean.cardano.client.txflow.exec;

import com.bloxbean.cardano.client.api.TransactionProcessor;
import com.bloxbean.cardano.client.backend.api.BackendService;
import com.bloxbean.cardano.client.quicktx.BatchContext;
import com.bloxbean.cardano.client.quicktx.QuickTxBuilder;
import com.bloxbean.cardano.client.quicktx.signing.SignerRegistry;
import com.bloxbean.cardano.client.txflow.FlowStep;
import com.bloxbean.cardano.client.txflow.result.FlowStepResult;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.function.BiConsumer;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Function;

/** One signed payload and one submission outcome for the complete ordered batch. */
record BatchRunner(Runtime runtime, TransactionProcessor processor, PersistencePort persistence,
                   FlowScheduler scheduler, FlowListener listener, Consumer<BatchSnapshot> reserve) {
    record Runtime(BackendService backend, Function<String, byte[]> resolver, BiConsumer<String, BatchContext> authorize) {}

    FlowStepResult run(FlowStep step, FlowExecutionContext context, Map<String, Object> variables,
                       QuickTxBuilder builder, SignerRegistry registry, BooleanSupplier cancelled,
                       Duration timeout, Duration interval) {
        String id = step.getId();
        BatchSnapshot batch = null;
        boolean attempted = false;
        try {
            if (cancelled.getAsBoolean()) throw new CancellationException();
            var plan = new TxPlanExecutionMaterializer().materialize(step.getTxPlan(), variables, context);
            var tip = runtime.backend().getBlockService().getLatestBlock();
            if (!tip.isSuccessful() || tip.getValue() == null || tip.getValue().getSlot() < 0)
                throw new FlowExecutionException("Cannot establish current slot");
            var candidate = builder.composeBatch(plan, runtime.resolver()).withSignerRegistry(registry)
                    .currentSlot(tip.getValue().getSlot());
            runtime.authorize().accept(id, candidate);
            batch = BatchSnapshot.capture(candidate.buildAndSign());
            String hash = batch.payload().transactionHash();
            var outputs = batch.outputs();
            var parentOutputs = outputs.stream().filter(output -> hash.equals(output.getTxHash())).toList();
            for (var selector : step.getOutputBindings().values())
                selector.select(selector.getChildId() == null ? parentOutputs : outputs);
            reserve.accept(batch);
            persistence.onBatchPrepared(step, batch);
            if (cancelled.getAsBoolean()) throw new CancellationException();
            persistence.onBatchSubmitting(step);
            attempted = true;
            var submission = processor.submitTransaction(batch.payload().cbor());
            if (!submission.isSuccessful() || !hash.equals(submission.getValue()))
                throw new FlowExecutionException("Cannot establish submission for " + hash + ": " + submission.getResponse());
            persistence.onSubmitted(step, hash);
            listener.onTransactionSubmitted(step, hash);
            var deadline = scheduler.now().plus(timeout);
            while (!cancelled.getAsBoolean()) {
                var outcome = batch.observe(runtime.backend());
                if (outcome == BatchSnapshot.Outcome.PHASE_TWO_FAILED) {
                    persistence.onBatchFailed(step, batch);
                    return FlowStepResult.failureAfterSubmissionAt(id, hash, List.of(), batch.collateral(),
                            new FlowExecutionException("Batch failed phase-two validation"), scheduler.now());
                }
                if (outcome == BatchSnapshot.Outcome.CONFIRMED) {
                    var result = FlowStepResult.success(id, hash, outputs, batch.spends());
                    context.recordStepResult(step, result);
                    return result;
                }
                if (!scheduler.now().isBefore(deadline) || !scheduler.sleep(interval, cancelled)) break;
            }
            return FlowStepResult.submissionPendingAt(id, hash, List.of(), batch.reservations(),
                    new ReconciliationUncertainException(hash), scheduler.now());
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            if (attempted) {
                String hash = batch.payload().transactionHash();
                return FlowStepResult.submissionPendingAt(id, hash, List.of(), batch.reservations(),
                        new ReconciliationUncertainException(hash, failure), scheduler.now());
            }
            if (failure instanceof CancellationException)
                return FlowStepResult.cancelledAt(id, failure, scheduler.now());
            return FlowStepResult.failure(id, failure);
        }
    }
}
