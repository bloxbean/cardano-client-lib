package com.bloxbean.cardano.client.txflow.exec;

import com.bloxbean.cardano.client.api.TransactionProcessor;
import com.bloxbean.cardano.client.api.exception.ApiException;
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

    record Prepared(BatchContext approval, BatchSnapshot snapshot, PendingBatchInputs inputs) {
        FlowStepResult result(String id) {
            return FlowStepResult.success(id, snapshot.payload().transactionHash(), snapshot.outputs(), snapshot.spends());
        }

        // Internal success lets the outer strategy advance. Never publish tentative outputs on a partial run.
        FlowStepResult provisional(String id) {
            return FlowStepResult.success(id, snapshot.payload().transactionHash(), List.of(), snapshot.reservations());
        }
    }

    Prepared prepare(FlowStep step, FlowExecutionContext context, Map<String, Object> variables,
                     QuickTxBuilder builder, SignerRegistry registry, PendingBatchInputs inputs) throws ApiException {
        var plan = new TxPlanExecutionMaterializer().materialize(step.getTxPlan(), variables, context);
        if (inputs != null) {
            inputs.includeFixedInputs(plan);
            inputs.refresh(runtime.backend());
        }
        var candidate = builder.composeBatch(plan, runtime.resolver()).withSignerRegistry(registry)
                .currentSlot(BatchSnapshot.currentSlot(runtime.backend()));
        runtime.authorize().accept(step.getId(), candidate);
        var batch = BatchSnapshot.capture(candidate.buildAndSign());
        String hash = batch.payload().transactionHash();
        var outputs = batch.outputs();
        var parentOutputs = outputs.stream().filter(output -> hash.equals(output.getTxHash())).toList();
        for (var selector : step.getOutputBindings().values())
            selector.select(selector.getChildId() == null ? parentOutputs : outputs);
        reserve.accept(batch);
        persistence.onBatchPrepared(step, batch);
        return new Prepared(candidate, batch, inputs);
    }

    FlowStepResult submit(FlowStep step, Prepared prepared, BooleanSupplier cancelled) {
        var batch = prepared.snapshot();
        var hash = batch.payload().transactionHash();
        boolean attempted = false;
        try {
            if (cancelled.getAsBoolean()) throw new CancellationException();
            if (prepared.inputs() != null)
                prepared.inputs().refresh(runtime.backend());
            // The signature and authorizations must still match after signing, leasing and any earlier submissions.
            prepared.approval().currentSlot(BatchSnapshot.currentSlot(runtime.backend()))
                    .verifyForResubmission(batch.payload().cbor());
            if (cancelled.getAsBoolean()) throw new CancellationException();
            persistence.onBatchSubmitting(step);
            if (cancelled.getAsBoolean()) throw new CancellationException();
            attempted = true;
            var submission = processor.submitTransaction(batch.payload().cbor());
            if (!submission.isSuccessful() || !hash.equals(submission.getValue()))
                throw new FlowExecutionException("Cannot establish submission for " + hash + ": " + submission.getResponse());
            persistence.onSubmitted(step, hash);
            return prepared.provisional(step.getId());
        } catch (Exception failure) {
            if (attempted)
                return uncertain(step, batch, failure);
            return stopped(step, failure);
        }
    }

    private FlowStepResult stopped(FlowStep step, Exception failure) {
        if (failure instanceof CancellationException)
            return FlowStepResult.cancelledAt(step.getId(), failure, scheduler.now());
        return FlowStepResult.failure(step.getId(), failure);
    }

    private FlowStepResult uncertain(FlowStep step, BatchSnapshot batch, Exception failure) {
        var hash = batch.payload().transactionHash();
        return FlowStepResult.submissionPendingAt(step.getId(), hash, List.of(), batch.reservations(),
                new ReconciliationUncertainException(hash, failure), scheduler.now());
    }

    FlowStepResult run(FlowStep step, FlowExecutionContext context, Map<String, Object> variables,
                       QuickTxBuilder builder, SignerRegistry registry, BooleanSupplier cancelled,
                       Duration timeout, Duration interval) {
        Prepared prepared;
        try {
            if (cancelled.getAsBoolean()) throw new CancellationException();
            prepared = prepare(step, context, variables, builder, registry, null);
        } catch (Exception failure) {
            return stopped(step, failure);
        }
        var submitted = submit(step, prepared, cancelled);
        if (!submitted.isSuccessful()) return submitted;
        var batch = prepared.snapshot();
        try {
            listener.onTransactionSubmitted(step, submitted.getTransactionHash());
            var deadline = scheduler.now().plus(timeout);
            while (!cancelled.getAsBoolean()) {
                var outcome = batch.observe(runtime.backend());
                if (outcome == BatchSnapshot.Outcome.PHASE_TWO_FAILED) {
                    persistence.onBatchFailed(step, batch);
                    return FlowStepResult.failureAfterSubmissionAt(step.getId(), submitted.getTransactionHash(),
                            List.of(), batch.collateral(), new FlowExecutionException("Batch failed phase-two validation"),
                            scheduler.now());
                }
                if (outcome == BatchSnapshot.Outcome.CONFIRMED) {
                    var result = prepared.result(step.getId());
                    context.recordStepResult(step, result);
                    return result;
                }
                if (!scheduler.now().isBefore(deadline) || !scheduler.sleep(interval, cancelled)) break;
            }
            return uncertain(step, batch, null);
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            return uncertain(step, batch, failure);
        }
    }
}
