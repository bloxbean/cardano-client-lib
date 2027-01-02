package com.bloxbean.cardano.client.txflow.exec;

import com.bloxbean.cardano.client.api.UtxoSupplier;
import com.bloxbean.cardano.client.api.exception.ApiException;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.backend.api.BackendService;
import com.bloxbean.cardano.client.transaction.spec.Transaction;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.txflow.result.FlowStepResult;
import com.bloxbean.cardano.client.txflow.FlowStep;
import com.bloxbean.cardano.client.txflow.TxFlow;
import com.bloxbean.cardano.client.txflow.result.FlowResult;
import com.bloxbean.cardano.client.quicktx.intent.CollectFromIntent;
import com.bloxbean.cardano.client.quicktx.intent.ScriptCollectFromIntent;
import com.bloxbean.cardano.client.quicktx.intent.UtxoRef;
import com.bloxbean.cardano.client.quicktx.serialization.TxPlan;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Context object that manages state and data flow between flow steps.
 * <p>
 * The FlowExecutionContext provides a way for steps in a transaction flow to:
 * <ul>
 *     <li>Access outputs from previous steps</li>
 *     <li>Track the overall execution progress</li>
 * </ul>
 * <p>
 * This class is thread-safe and can be used for concurrent step execution.
 */
public class FlowExecutionContext {
    private final String flowId;
    private final String executionId;
    private final boolean nestedFlow;
    private final Set<String> includedProducers = ConcurrentHashMap.newKeySet();
    private final Map<String, Object> variables;
    private final Map<String, FlowStepResult> stepResults = new ConcurrentHashMap<>();
    private final Map<String, List<TransactionInput>> collateral = new ConcurrentHashMap<>();
    private final Map<String, BatchRunner.Prepared> pendingBatches = new ConcurrentHashMap<>();
    private final Map<String, Utxo> namedOutputs = new ConcurrentHashMap<>();
    private final Map<TxPlan, String> planSnapshots = Collections.synchronizedMap(new IdentityHashMap<>());

    /**
     * Create a new FlowExecutionContext for the given flow.
     *
     * @param flowId the flow identifier
     */
    public FlowExecutionContext(String flowId) {
        this(flowId, Collections.emptyMap());
    }

    /**
     * Create a new FlowExecutionContext with initial variables.
     *
     * @param flowId the flow identifier
     * @param variables initial variables for the flow
     */
    public FlowExecutionContext(String flowId, Map<String, Object> variables) {
        this(flowId, UUID.randomUUID().toString(), variables);
    }

    FlowExecutionContext(String flowId, String executionId, Map<String, Object> variables) {
        this(flowId, executionId, variables, false);
    }

    FlowExecutionContext(TxFlow flow, String executionId) {
        this(flow.getId(), executionId, flow.getVariables(), containsBatches(flow));
    }

    static boolean containsBatches(TxFlow flow) {
        return flow.getSteps().stream().anyMatch(step -> step.hasTxPlan() && step.getTxPlan().isNestedTransaction());
    }

    boolean isNestedFlow() {
        return nestedFlow;
    }

    private FlowExecutionContext(String flowId, String executionId, Map<String, Object> variables, boolean nestedFlow) {
        this.nestedFlow = nestedFlow;
        this.flowId = flowId;
        this.executionId = Objects.requireNonNull(executionId, "executionId");
        this.variables = new ConcurrentHashMap<>(variables != null ? variables : Collections.emptyMap());
    }

    /**
     * Resolve a child plan's named inputs from a completed flow for subsequent offline signing.
     * The result supplies references only. QuickTx resolves their values from its own UTxO view.
     * No step is added and no transaction is submitted.
     */
    public static TxPlan materializeSubTx(TxPlan plan, TxFlow flow, FlowResult result) {
        plan.getSubTransaction();
        return materializeInputs(plan, flow, result);
    }

    /** Resolve named sponsor inputs for offline construction. Signed children retain their original pins. */
    public static TxPlan materializeBatch(TxPlan plan, TxFlow flow, FlowResult result) {
        plan.getSubTransactions();
        return materializeInputs(plan, flow, result);
    }

    private static TxPlan materializeInputs(TxPlan plan, TxFlow flow, FlowResult result) {
        if (!result.isSuccessful() || !flow.getId().equals(result.getFlowId()))
            throw new IllegalArgumentException("Expected a completed result for flow " + flow.getId());
        var context = new FlowExecutionContext(flow.getId(), flow.getVariables());
        var materializer = new TxPlanExecutionMaterializer();
        var spent = new HashSet<TransactionInput>();
        for (var step : result.getStepResults())
            spent.addAll(step.getSpentInputs());
        for (String id : materializer.referencedStepIds(plan)) {
            var producer = flow.getStep(id).orElseThrow(() -> new FlowExecutionException("Unknown step " + id));
            var completed = result.getStepResult(id).filter(FlowStepResult::isSuccessful)
                    .orElseThrow(() -> new FlowExecutionException("Missing completed result for " + id));
            var indices = new HashMap<String, Integer>();
            indices.put(completed.getTransactionHash(), 0);
            if (producer.hasTxPlan() && producer.getTxPlan().isNestedTransaction())
                producer.getTxPlan().getSubTransactions().forEach(ref ->
                        indices.put(ref.expectedTxId().toLowerCase(Locale.ROOT), 0));
            for (Utxo output : completed.getOutputUtxos()) {
                var index = indices.computeIfPresent(output.getTxHash(), (hash, count) -> count + 1);
                if (index == null || output.getOutputIndex() != index - 1)
                    throw new FlowExecutionException("Output does not match the completed transaction for " + id);
            }
            context.recordStepResult(producer, completed);
        }
        TxPlan copy = materializer.materialize(plan, flow.getVariables(), context);
        if (copy.getTxs().isEmpty())
            return copy;
        for (var intent : copy.getTxs().get(0).getIntentions()) {
            List<UtxoRef> refs;
            if (intent instanceof CollectFromIntent collect)
                refs = collect.getUtxoRefs();
            else if (intent instanceof ScriptCollectFromIntent collect)
                refs = collect.getUtxoRefs();
            else
                continue;
            if (refs == null)
                throw new FlowExecutionException("Expected fixed input references");
            for (var ref : refs) {
                if (spent.contains(new TransactionInput(ref.getTxHash(), ref.asIntOutputIndex())))
                    throw new FlowExecutionException("Input was already spent in the flow");
            }
        }
        return copy;
    }

    static TxPlan materializeConfirmed(String stepId, Map<String, Utxo> outputs, TxPlan next) {
        var context = new FlowExecutionContext(stepId);
        outputs.forEach((name, utxo) -> context.namedOutputs.put(context.outputKey(stepId, name), utxo));
        return new TxPlanExecutionMaterializer().materialize(next, Map.of(), context);
    }

    String getExecutionId() {
        return executionId;
    }

    String snapshotPlan(TxPlan plan) {
        return snapshotPlan(plan, TxPlan::toYaml);
    }

    String snapshotPlan(TxPlan plan, java.util.function.Function<TxPlan, String> writer) {
        Objects.requireNonNull(plan, "plan");
        return planSnapshots.computeIfAbsent(plan, writer);
    }

    /**
     * Get the flow ID.
     *
     * @return the flow ID
     */
    public String getFlowId() {
        return flowId;
    }

    /**
     * Get a copy of the variables map.
     *
     * @return copy of variables
     */
    public Map<String, Object> getVariables() {
        return new HashMap<>(variables);
    }

    /**
     * Get a specific variable value.
     *
     * @param key the variable key
     * @return the variable value, or null if not found
     */
    public Object getVariable(String key) {
        return variables.get(key);
    }

    /**
     * Set a variable value.
     *
     * @param key the variable key
     * @param value the variable value
     */
    public void setVariable(String key, Object value) {
        variables.put(key, value);
    }

    /**
     * Record the result of a step execution.
     *
     * @param stepId the step ID
     * @param result the step result
     */
    public void recordStepResult(String stepId, FlowStepResult result) {
        stepResults.put(stepId, result);
    }

    void recordPendingBatch(FlowStep step, BatchRunner.Prepared prepared) {
        pendingBatches.put(step.getId(), prepared);
        collateral.put(step.getId(), prepared.snapshot().collateral());
        recordStepResult(step, prepared.result(step.getId()));
    }

    BatchRunner.Prepared pendingBatch(FlowStep step) {
        return pendingBatches.get(step.getId());
    }

    // Inclusion belongs to the parent, even when a consumer spends a child output.
    // A later 404 must never turn an observed output back into a local prediction.
    boolean producerIncluded(BackendService backend, String hash) {
        try {
            switch (BatchSnapshot.observe(backend, hash)) {
                case CONFIRMED -> includedProducers.add(hash);
                case PHASE_TWO_FAILED -> throw new FlowExecutionException("Predecessor failed phase two: " + hash);
                case UNOBSERVED -> {
                    if (includedProducers.contains(hash)) throw new ReconciliationUncertainException(hash);
                    return false;
                }
            }
            return true;
        } catch (ApiException e) {
            throw new ReconciliationUncertainException(hash, e);
        }
    }

    void verifyBatchInputs(BackendService backend, UtxoSupplier supplier, Transaction transaction) {
        if (pendingBatches.isEmpty()) return;
        var body = transaction.getBody();
        var inputs = new HashSet<>(body.getInputs());
        if (body.getCollateral() != null) inputs.addAll(body.getCollateral());
        if (body.getReferenceInputs() != null) inputs.addAll(body.getReferenceInputs());
        for (var entry : pendingBatches.entrySet()) {
            var parent = entry.getValue().snapshot().payload().transactionHash();
            Boolean included = null;
            for (var output : getStepOutputs(entry.getKey())) {
                var input = new TransactionInput(output.getTxHash(), output.getOutputIndex());
                if (!inputs.contains(input)) continue;
                if (included == null) included = producerIncluded(backend, parent);
                if (included) BatchSnapshot.findLive(supplier, output.getAddress(), input);
            }
        }
    }

    void reserveOrdinaryInputs(FlowStep step, Transaction transaction) {
        if (!nestedFlow) return;
        var body = transaction.getBody();
        var atRisk = body.getCollateral() == null ? List.<TransactionInput>of() : List.copyOf(body.getCollateral());
        var unavailable = new HashSet<>(getAllSpentInputs());
        collateral.forEach((id, inputs) -> {
            if (!id.equals(step.getId())) unavailable.addAll(inputs);
        });
        if (body.getInputs().stream().anyMatch(unavailable::contains) || atRisk.stream().anyMatch(unavailable::contains))
            throw new FlowExecutionException("Conflicting spend or collateral in step " + step.getId());
        collateral.put(step.getId(), atRisk);
    }

    List<TransactionInput> unavailableInputs() {
        var inputs = getAllSpentInputs();
        collateral.values().forEach(inputs::addAll);
        return inputs;
    }

    void recordStepResult(FlowStep step, FlowStepResult result) {
        recordStepResult(step.getId(), result);
        if (result != null && result.isSuccessful()) {
            step.getOutputBindings().forEach((name, selector) -> {
                var outputs = result.getOutputUtxos();
                if (step.hasTxPlan() && step.getTxPlan().isNestedTransaction() && selector.getChildId() == null)
                    outputs = outputs.stream().filter(u -> result.getTransactionHash().equals(u.getTxHash())).toList();
                List<Utxo> selected = selector.select(outputs);
                if (selected.size() == 1) {
                    namedOutputs.put(outputKey(step.getId(), name), selected.get(0));
                }
            });
        }
    }

    Optional<Utxo> getNamedOutput(String stepId, String outputName) {
        return Optional.ofNullable(namedOutputs.get(outputKey(stepId, outputName)));
    }

    private String outputKey(String stepId, String outputName) {
        return stepId + "\u0000" + outputName;
    }

    /**
     * Get the result of a specific step.
     *
     * @param stepId the step ID
     * @return the step result, or empty if not found
     */
    public Optional<FlowStepResult> getStepResult(String stepId) {
        return Optional.ofNullable(stepResults.get(stepId));
    }

    /**
     * Get the output UTXOs from a specific step.
     *
     * @param stepId the step ID
     * @return the list of output UTXOs, or empty list if step not found or no outputs
     */
    public List<Utxo> getStepOutputs(String stepId) {
        return Optional.ofNullable(stepResults.get(stepId))
                .map(FlowStepResult::getOutputUtxos)
                .orElse(Collections.emptyList());
    }

    /**
     * Get the spent inputs from a specific step.
     *
     * @param stepId the step ID
     * @return the list of spent transaction inputs, or empty list if step not found or no inputs
     */
    public List<TransactionInput> getStepSpentInputs(String stepId) {
        return Optional.ofNullable(stepResults.get(stepId))
                .map(FlowStepResult::getSpentInputs)
                .orElse(Collections.emptyList());
    }

    /**
     * Get all spent inputs from all completed steps in the flow.
     * This is useful for filtering out UTXOs that have been spent by previous steps.
     *
     * @return list of all spent transaction inputs from all completed steps
     */
    public List<TransactionInput> getAllSpentInputs() {
        List<TransactionInput> allSpentInputs = new ArrayList<>();

        for (FlowStepResult stepResult : stepResults.values()) {
            if (stepResult.isSuccessful()) {
                allSpentInputs.addAll(stepResult.getSpentInputs());
            }
        }

        return allSpentInputs;
    }

    /**
     * Check if a step completed successfully.
     *
     * @param stepId the step ID
     * @return true if the step completed successfully
     */
    public boolean hasSuccessfulStep(String stepId) {
        return Optional.ofNullable(stepResults.get(stepId))
                .map(FlowStepResult::isSuccessful)
                .orElse(false);
    }

    /**
     * Get all step results.
     *
     * @return map of step ID to step result
     */
    public Map<String, FlowStepResult> getAllStepResults() {
        return Map.copyOf(stepResults);
    }

    /**
     * Get the transaction hash for a specific step.
     *
     * @param stepId the step ID
     * @return the transaction hash, or empty if step not found or not successful
     */
    public Optional<String> getStepTransactionHash(String stepId) {
        return Optional.ofNullable(stepResults.get(stepId))
                .filter(FlowStepResult::isSuccessful)
                .map(FlowStepResult::getTransactionHash);
    }

    /**
     * Clear a specific step's result.
     * <p>
     * This is used during rollback recovery when a step needs to be rebuilt.
     * Clearing the result allows the step to be re-executed with fresh UTXOs.
     *
     * @param stepId the step ID to clear
     */
    public void clearStepResult(String stepId) {
        stepResults.remove(stepId);
    }

    /**
     * Clear all step results.
     * <p>
     * This is used during rollback recovery when the entire flow needs to be
     * restarted. All previous step results are cleared to allow fresh execution.
     */
    public void clearAllStepResults() {
        stepResults.clear();
    }

    /**
     * Get the number of completed step results.
     *
     * @return the count of recorded step results
     */
    public int getCompletedStepCount() {
        return stepResults.size();
    }
}
