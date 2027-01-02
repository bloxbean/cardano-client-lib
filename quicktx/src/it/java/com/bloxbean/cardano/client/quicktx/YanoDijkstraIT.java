package com.bloxbean.cardano.client.quicktx;

import com.bloxbean.cardano.client.account.Account;
import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.api.model.Result;
import com.bloxbean.cardano.client.backend.blockfrost.service.BFBackendService;
import com.bloxbean.cardano.client.backend.model.TransactionContent;
import com.bloxbean.cardano.client.common.model.Networks;
import com.bloxbean.cardano.client.crypto.VerificationKey;
import com.bloxbean.cardano.client.function.exception.TxBuildException;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import com.bloxbean.cardano.client.plutus.spec.PlutusV4Script;
import com.bloxbean.cardano.client.plutus.spec.RedeemerTag;
import com.bloxbean.cardano.client.quicktx.intent.CollectFromIntent;
import com.bloxbean.cardano.client.quicktx.intent.FlowOutputRef;
import com.bloxbean.cardano.client.quicktx.serialization.SignedSubTxRef;
import com.bloxbean.cardano.client.quicktx.serialization.TxPlan;
import com.bloxbean.cardano.client.quicktx.signing.DefaultSignerRegistry;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.spec.Asset;
import com.bloxbean.cardano.client.transaction.spec.SignedSubTx;
import com.bloxbean.cardano.client.transaction.spec.TransactionInput;
import com.bloxbean.cardano.client.transaction.spec.script.ScriptPubkey;
import com.bloxbean.cardano.client.txflow.ChainingMode;
import com.bloxbean.cardano.client.txflow.FlowStep;
import com.bloxbean.cardano.client.txflow.TxFlow;
import com.bloxbean.cardano.client.txflow.codec.FlowFormat;
import com.bloxbean.cardano.client.txflow.codec.FlowParseOptions;
import com.bloxbean.cardano.client.txflow.codec.FlowSchemaVersion;
import com.bloxbean.cardano.client.txflow.codec.FlowWriteOptions;
import com.bloxbean.cardano.client.txflow.codec.TxFlowCodec;
import com.bloxbean.cardano.client.txflow.exec.BatchSnapshot;
import com.bloxbean.cardano.client.txflow.exec.FlowEngine;
import com.bloxbean.cardano.client.txflow.exec.FlowExecutionException;
import com.bloxbean.cardano.client.txflow.exec.FlowExecutionRequest;
import com.bloxbean.cardano.client.txflow.exec.FlowExecutionState;
import com.bloxbean.cardano.client.txflow.model.FlowOutputSelector;
import com.bloxbean.cardano.client.txflow.recovery.FlowRecoveryRequest;
import com.bloxbean.cardano.client.txflow.store.AttemptState;
import com.bloxbean.cardano.client.txflow.store.FlowExecutionSnapshot;
import com.bloxbean.cardano.client.txflow.store.FlowStoreException;
import com.bloxbean.cardano.client.txflow.store.InMemoryFlowExecutionStore;
import com.bloxbean.cardano.client.txflow.store.SignedPayload;
import com.bloxbean.cardano.client.util.HexUtil;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.math.BigInteger;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.bloxbean.cardano.client.function.helper.SignerProviders.signerFrom;
import static com.bloxbean.cardano.client.function.helper.SignerProviders.subSignerFrom;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Opt in with a local Yano devnet-dijkstra HTTP port. Uses only fresh test accounts. */
@EnabledIfEnvironmentVariable(named = "YANO_DIJKSTRA_PORT", matches = ".+")
class YanoDijkstraIT {
    private static final Logger log = LoggerFactory.getLogger(YanoDijkstraIT.class);
    private static final int MAX_REF_SCRIPT_SIZE = 204_800; // Parameter 35 on pre23 devnet-dijkstra

    private final String url = "http://127.0.0.1:" + Integer.parseInt(System.getenv("YANO_DIJKSTRA_PORT")) + "/api/v1/";
    private final BFBackendService backend = new BFBackendService(url, "devnet");
    private final QuickTxBuilder builder = new QuickTxBuilder(backend);
    private final HttpClient client = HttpClient.newHttpClient();
    private ProtocolParams params;
    private long expiry;

    @BeforeEach
    void requireDijkstra() throws Exception {
        // pre23 temporarily rejects admission with 503 CATCHING_UP at epoch boundaries.
        // Wait before constructing a test case. Never retry a submitted transaction here.
        var genesis = HttpRequest.newBuilder(URI.create(url + "genesis")).timeout(Duration.ofSeconds(10)).build();
        var response = client.send(genesis, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        int epochLength = new ObjectMapper().readTree(response.body()).required("epoch_length").asInt();
        var deadline = Instant.now().plusSeconds(20);
        while (true) {
            var tip = value(backend.getBlockService().getLatestBlock());
            int slot = tip.getEpochSlot();
            if (slot >= 5 && slot < epochLength - 30) {
                // Keep Plutus validity bounds inside the current epoch's forecast horizon.
                expiry = tip.getSlot() + Math.min(600, epochLength - slot - 1);
                break;
            }
            if (Instant.now().isAfter(deadline))
                throw new AssertionError("Yano did not leave the epoch transition window");
            Thread.sleep(250);
        }
        params = value(backend.getEpochService().getProtocolParameters());
        assertThat(params.getProtocolMajorVer()).isEqualTo(12);
    }

    @ParameterizedTest
    @EnumSource(ChainingMode.class)
    void durableFlowSubmitsPinnedBatchesAndSpendsNamedChildOutput(ChainingMode mode) throws Exception {
        var sponsor = fundedAccount();
        var nextPayer = new Account(Networks.testnet());
        var recipient = new Account(Networks.testnet());
        var first = payment(fundedAccount(), nextPayer.baseAddress());
        var second = payment(fundedAccount(), recipient.baseAddress());
        var artifacts = Map.of("store://first", first.toCbor(), "store://second", second.toCbor());
        var funding = new Tx();
        funding.addIntention(CollectFromIntent.builder().utxoRefs(List.of(new FlowOutputRef("first", "funds"))).build());
        var flow = TxFlow.builder("nested").withChainingMode(mode)
                .addStep(FlowStep.builder("first")
                        .withTxPlan(TxPlan.nestedTransaction(SignedSubTxRef.of("store://first", first)))
                        .bindOutput("funds", FlowOutputSelector.child(first.getTxId(), 0))
                        .bindOutput("fee_change", FlowOutputSelector.atIndex(0)).build())
                .addStep(FlowStep.builder("second").needs("first")
                        .withTxPlan(TxPlan.nestedTransaction(SignedSubTxRef.of("store://second", second))
                                .addTransaction(funding)).build())
                .build();
        var codec = TxFlowCodec.standard();
        String yaml = codec.write(flow, FlowWriteOptions.of(FlowFormat.YAML, FlowSchemaVersion.V1));
        var restored = codec.parse(yaml, FlowParseOptions.serverDefaults()).requireFlow();
        assertThat(restored.getExecutionSettings().getChainingMode()).isEqualTo(mode);
        var store = new InMemoryFlowExecutionStore();
        var workers = Executors.newFixedThreadPool(2);
        try {
            var engine = FlowEngine.builder(backend).executor(workers).maintenanceExecutor(workers).store(store)
                    .nestedTransactions(artifacts::get, (step, batch) -> {
                        var payer = step.equals("first") ? sponsor : nextPayer;
                        batch.feePayer(payer.baseAddress()).maxFee(Amount.ada(1)).withSigner(subSignerFrom(payer));
                    }).build();
            var input = first.getInputs().get(0);
            String resource = "utxo:" + input.getTransactionId() + "#" + input.getIndex();
            store.createOrGet("test", "competitor", new FlowExecutionSnapshot("other", "definition", "request",
                    FlowExecutionState.RUNNING, 0, 0, 0, Instant.now(), Map.of()));
            var lease = store.acquireResourceLease(resource, "other", "owner", Instant.now(), Duration.ofMinutes(2));
            try {
                var blocked = engine.executeSync(FlowExecutionRequest.builder(restored).build());
                assertThat(blocked.isSuccessful()).isFalse();
                assertThat(blocked.attempts()).isEmpty();
                assertThat(backend.getTransactionService().getTransaction(first.getTxId()).code()).isEqualTo(404);
            } finally {
                store.releaseResourceLease(lease);
            }
            var request = FlowExecutionRequest.builder(restored).build();
            var result = engine.executeSync(request);
            assertThat(result.isSuccessful()).as("Flow result %s", result.error()).isTrue();
            assertThat(result.steps()).hasSize(2);
            assertThat(result.attempts()).hasSize(2).allMatch(a -> a.state() == AttemptState.CONFIRMED);
            for (var attempt : result.attempts()) {
                var snapshot = BatchSnapshot.recover(attempt.signedPayload(), null);
                assertThat(snapshot.observe(backend)).isEqualTo(BatchSnapshot.Outcome.CONFIRMED);
                assertThat(snapshot.children().get(0).toCbor()).isEqualTo(artifacts.get("store://" + attempt.stepId()));
                assertThat(attempt.spentInputs()).hasSize(2);
                var recovery = engine.recover(new FlowRecoveryRequest(attempt, currentSlot(), 20, null));
                assertThat(recovery.state()).isEqualTo(AttemptState.IN_BLOCK);
                assertThat(recovery.identicalPayloadResubmitted()).isFalse();
            }
            assertThat(result.steps().get(1).getSpentInputs()).contains(new TransactionInput(first.getTxId(), 0));
            assertOutput(recipient.baseAddress(), second.getTxId(), 0, Amount.ada(7));
        } finally {
            workers.shutdownNow();
        }
    }

    @ParameterizedTest
    @EnumSource(value = ChainingMode.class, names = {"PIPELINED", "BATCH"})
    void refusedSecondApprovalPreservesOnlyTheFirstAttempt(ChainingMode mode) throws Exception {
        var firstPayer = fundedAccount();
        var secondPayer = fundedAccount();
        var first = payment(fundedAccount(), firstPayer.enterpriseAddress());
        var second = payment(fundedAccount(), secondPayer.enterpriseAddress());
        var artifacts = Map.of("store://first", first.toCbor(), "store://second", second.toCbor());
        var flow = TxFlow.builder("refused").withChainingMode(mode)
                .addStep(FlowStep.builder("first").withTxPlan(TxPlan.nestedTransaction(
                        SignedSubTxRef.of("store://first", first))).build())
                .addStep(FlowStep.builder("second").needs("first").withTxPlan(TxPlan.nestedTransaction(
                        SignedSubTxRef.of("store://second", second))).build()).build();
        var workers = Executors.newFixedThreadPool(2);
        try {
            var engine = FlowEngine.builder(backend).executor(workers).maintenanceExecutor(workers)
                    .store(new InMemoryFlowExecutionStore())
                    .nestedTransactions(artifacts::get, (id, batch) -> {
                        var payer = id.equals("first") ? firstPayer : secondPayer;
                        batch.feePayer(payer.baseAddress()).withSigner(subSignerFrom(payer))
                                .maxFee(id.equals("first") ? Amount.ada(1) : Amount.lovelace(BigInteger.ONE));
                    }).build();
            var result = engine.executeSync(FlowExecutionRequest.builder(flow).build());
            assertThat(result.isSuccessful()).isFalse();
            assertThat(result.steps()).allMatch(step -> step.getOutputUtxos().isEmpty());
            assertThat(result.attempts()).hasSize(1);
            var attempt = result.attempts().get(0);
            assertThat(attempt.stepId()).isEqualTo("first");
            var payload = BatchSnapshot.recover(attempt.signedPayload(), null).payload();
            if (mode == ChainingMode.BATCH) {
                assertThat(attempt.state()).isEqualTo(AttemptState.SIGNED);
                assertThat(backend.getTransactionService().getTransaction(payload.transactionHash()).code()).isEqualTo(404);
            } else {
                assertThat(attempt.state()).isEqualTo(AttemptState.SUBMITTED);
                assertThat(result.state()).isEqualTo(FlowExecutionState.RECOVERY_REQUIRED);
                var fee = RawTx.of(payload.cbor()).body(Era.Dijkstra).fee().orElseThrow();
                assertConfirmedChild(awaitConfirmation(payload.transactionHash(), fee), first);
            }
            assertThat(backend.getTransactionService().getTransaction(second.getTxId()).code()).isEqualTo(404);
        } finally {
            workers.shutdownNow();
        }
    }

    @ParameterizedTest
    @EnumSource(value = ChainingMode.class, names = {"PIPELINED", "BATCH"})
    void chainAnOrdinaryPaymentThroughANestedStepAndBack(ChainingMode mode) throws Exception {
        var funder = fundedAccount();
        var sponsor = new Account(Networks.testnet());
        var recipient = new Account(Networks.testnet());
        var child = payment(fundedAccount(), recipient.baseAddress());
        var funding = new Tx().fromRef("account://funder").payToAddress(sponsor.baseAddress(), Amount.ada(10));
        var parent = new Tx();
        parent.addIntention(CollectFromIntent.builder().utxoRefs(List.of(new FlowOutputRef("fund", "fees"))).build());
        var spend = new Tx().fromRef("account://recipient").payToAddress(recipient.enterpriseAddress(), Amount.ada(4));
        spend.addIntention(CollectFromIntent.builder().utxoRefs(List.of(new FlowOutputRef("pay", "payment"))).build());
        var flow = TxFlow.builder("mixed").withChainingMode(mode)
                .addStep(FlowStep.builder("fund").withTxPlan(TxPlan.from(funding).withSigner("account://funder"))
                        .bindOutput("fees", FlowOutputSelector.atIndex(0)).build())
                .addStep(FlowStep.builder("pay").needs("fund").withTxPlan(TxPlan.nestedTransaction(
                                SignedSubTxRef.of("store://child", child)).addTransaction(parent))
                        .bindOutput("payment", FlowOutputSelector.child(child.getTxId(), 0)).build())
                .addStep(FlowStep.builder("spend").needs("pay")
                        .withTxPlan(TxPlan.from(spend).withSigner("account://recipient")).build()).build();
        var workers = Executors.newFixedThreadPool(2);
        try {
            var engine = FlowEngine.builder(backend).executor(workers).maintenanceExecutor(workers)
                    .store(new InMemoryFlowExecutionStore()).signerRegistry(new DefaultSignerRegistry()
                            .addAccount("account://funder", funder).addAccount("account://recipient", recipient))
                    .nestedTransactions(ref -> child.toCbor(), (id, batch) -> batch.feePayer(sponsor.baseAddress())
                            .maxFee(Amount.ada(1)).withSigner(subSignerFrom(sponsor))).build();
            var result = engine.executeSync(FlowExecutionRequest.builder(flow).build());
            assertThat(result.isSuccessful()).as("Flow result %s", result.error()).isTrue();
            assertThat(result.attempts()).hasSize(3).allMatch(a -> a.state() == AttemptState.CONFIRMED);
            assertThat(result.steps().get(1).getSpentInputs())
                    .contains(new TransactionInput(result.steps().get(0).getTransactionHash(), 0));
            assertThat(result.steps().get(2).getSpentInputs()).contains(new TransactionInput(child.getTxId(), 0));
            var parentTx = value(backend.getTransactionService().getTransaction(result.steps().get(1).getTransactionHash()));
            assertConfirmedChild(parentTx, child);
            assertOutput(recipient.enterpriseAddress(), result.steps().get(2).getTransactionHash(), 0, Amount.ada(4));
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void sponsorTwoIndependentPayments() throws Exception {
        var alice = fundedAccount();
        var bob = fundedAccount();
        var sponsor = fundedAccount();
        var firstRecipient = new Account(Networks.testnet()).baseAddress();
        var secondRecipient = new Account(Networks.testnet()).baseAddress();
        long slot = currentSlot();

        var first = payment(alice, firstRecipient);
        var second = payment(bob, secondRecipient);
        var store = Map.of("store://alice", first.toCbor(), "store://bob", second.toCbor());
        var plan = TxPlan.nestedTransaction(SignedSubTxRef.of("store://alice", first),
                        SignedSubTxRef.of("store://bob", second))
                .feePayer(sponsor.baseAddress()).maxFee(BigInteger.valueOf(500_000));
        byte[] signed = builder.composeBatch(TxPlan.from(plan.toYaml()), store::get)
                .currentSlot(slot).feePayer(sponsor.baseAddress()).maxFee(Amount.ada(1))
                .withSigner(subSignerFrom(sponsor)).buildAndSign();

        var fee = RawTx.of(signed).body(Era.Dijkstra).fee().orElseThrow();
        assertThat(fee).isEqualTo(params.getMinFeeB() + params.getMinFeeA() * signed.length);

        assertThatThrownBy(() -> builder.composeBatch(first, second).feePayer(sponsor.baseAddress())
                .currentSlot(slot).maxFee(Amount.lovelace(fee.subtract(BigInteger.ONE)))
                .withSigner(bytes -> { throw new AssertionError("Over-budget batch reached the signer"); })
                .buildAndSign()).isInstanceOf(TxBuildException.class).hasMessageContaining("exceeds maxFee");

        var snapshot = BatchSnapshot.capture(signed);
        assertThat(snapshot.observe(backend)).isEqualTo(BatchSnapshot.Outcome.UNOBSERVED);
        assertThat(snapshot.reservations()).hasSize(3);
        var parent = confirmBatch(signed, sponsor, first, second);
        var recovered = BatchSnapshot.recover(snapshot.payload(), null);
        assertThat(recovered.payload().transactionHash()).isEqualTo(parent.getHash());
        assertThat(recovered.consumedInputs(backend)).containsExactlyElementsOf(snapshot.reservations());
        assertThat(recovered.children().get(0).toCbor()).isEqualTo(first.toCbor());
        var next = new Tx().from(alice.baseAddress()).payToAddress(secondRecipient, Amount.ada(5));
        next.addIntention(CollectFromIntent.builder().utxoRefs(List.of(new FlowOutputRef("batch", "change"))).build());
        var template = TxPlan.from(TxPlan.subTransaction(next).toYaml());
        var bindings = Map.of("change", new TransactionInput(first.getTxId(), 1));
        var resolved = recovered.materialize("batch", bindings, template, backend);
        var continuation = builder.composeSubTx(resolved).withSigner(subSignerFrom(alice)).buildAndSign();
        assertThat(continuation.getInputs()).containsExactly(bindings.get("change"));
        assertThatThrownBy(() -> recovered.materialize("batch",
                Map.of("change", new TransactionInput(parent.getHash(), 1)), template, backend))
                .isInstanceOf(FlowExecutionException.class);
        assertOutput(firstRecipient, first.getTxId(), 0, Amount.ada(7));
        assertOutput(alice.baseAddress(), first.getTxId(), 1, Amount.ada(13));
        assertOutput(secondRecipient, second.getTxId(), 0, Amount.ada(7));
        assertOutput(bob.baseAddress(), second.getTxId(), 1, Amount.ada(13));

        assertThatThrownBy(() -> builder.composeBatch(first).feePayer(sponsor.baseAddress())
                .currentSlot(parent.getSlot()).maxFee(Amount.ada(1))
                .withSigner(bytes -> { throw new AssertionError("Already spent child reached the signer"); })
                .buildAndSign()).isInstanceOf(TxBuildException.class).hasMessageContaining("Spent or missing input");
    }

    @Test
    void rejectBatchAtomicallyWhenOneChildIsSpentAfterSigning() throws Exception {
        var firstSponsor = fundedAccount();
        var secondSponsor = fundedAccount();
        var recipient = new Account(Networks.testnet()).baseAddress();
        var otherRecipient = new Account(Networks.testnet()).baseAddress();
        var first = payment(fundedAccount(), recipient);
        var other = payment(fundedAccount(), otherRecipient);
        byte[] competing = signBatch(secondSponsor, first, other);
        byte[] winner = signBatch(firstSponsor, first);
        confirmBatch(winner, firstSponsor, first);

        var approval = builder.composeBatch(first, other).feePayer(secondSponsor.baseAddress()).maxFee(Amount.ada(1));
        assertThatThrownBy(() -> BatchSnapshot.capture(competing).reauthorize(backend, approval))
                .hasMessageContaining("Spent or missing input");
        var rejected = backend.getTransactionService().submitTransaction(competing);
        assertThat(rejected.code()).as("Stale batch response %s", rejected.getResponse()).isEqualTo(400);
        assertThat(rejected.getResponse()).containsIgnoringCase("BadInputs");

        // The unaffected child's exact bytes and the second sponsor's funds are still usable.
        byte[] retry = signBatch(secondSponsor, other);
        confirmBatch(retry, secondSponsor, other);
        assertOutput(recipient, first.getTxId(), 0, Amount.ada(7));
        assertOutput(otherRecipient, other.getTxId(), 0, Amount.ada(7));
    }

    @Test
    void chargeForReferenceScriptOnSpentChildInput() throws Exception {
        var funder = fundedAccount();
        var sender = new Account(Networks.testnet());
        var recipient = new Account(Networks.testnet()).baseAddress();
        var sponsor = fundedAccount();
        var script = PlutusV3Script.builder().cborHex("46450101002499").build();
        var funding = new Tx().from(funder.baseAddress()).payToAddress(sender.baseAddress(), Amount.ada(15), script);
        var setup = builder.compose(funding).withSerializationEra(Era.Dijkstra)
                .withSigner(signerFrom(funder)).buildAndSign();
        submitAndConfirm(setup.serialize());
        var inputs = value(backend.getUtxoService().getUtxos(sender.baseAddress(), 10, 1));
        assertThat(inputs).singleElement().extracting(input -> input.getReferenceScriptHash())
                .isEqualTo(script.getPolicyId());

        var payment = new Tx().from(sender.baseAddress()).collectFrom(inputs).payToAddress(recipient, Amount.ada(7));
        var child = builder.composeSubTx(payment).withSigner(subSignerFrom(sender)).buildAndSign();
        long slot = currentSlot();
        byte[] signed = builder.composeBatch(child).feePayer(sponsor.baseAddress()).currentSlot(slot)
                .maxRefScriptSizePerTx(MAX_REF_SCRIPT_SIZE)
                .maxFee(Amount.ada(1)).withSigner(subSignerFrom(sponsor)).buildAndSign();
        long baseFee = params.getMinFeeB() + params.getMinFeeA() * signed.length;
        long scriptFee = params.getMinFeeRefScriptCostPerByte().longValueExact() * script.serializeScriptBody().length;
        assertThat(RawTx.of(signed).body(Era.Dijkstra).fee()).hasValue(BigInteger.valueOf(baseFee + scriptFee));
        // A cap covering only the encoded bytes excludes the fee for the spent script.
        assertThatThrownBy(() -> builder.composeBatch(child).feePayer(sponsor.baseAddress()).currentSlot(slot)
                .maxRefScriptSizePerTx(MAX_REF_SCRIPT_SIZE).maxFee(Amount.lovelace(BigInteger.valueOf(baseFee)))
                .withSigner(bytes -> { throw new AssertionError("Script cost was ignored"); })
                .buildAndSign()).isInstanceOf(TxBuildException.class).hasMessageContaining("exceeds maxFee");
        confirmBatch(signed, sponsor, child);
        assertOutput(recipient, child.getTxId(), 0, Amount.ada(7));
        assertOutput(sender.baseAddress(), child.getTxId(), 1, Amount.ada(8));
    }

    @Test
    void acceptAnExternalChildWithReversedBodyKeysAndNoChange() throws Exception {
        var sender = fundedAccount();
        var sponsor = fundedAccount();
        String recipient = new Account(Networks.testnet()).baseAddress();
        var payment = new Tx().from(sender.baseAddress()).payToAddress(recipient, Amount.ada(20));
        var original = builder.composeSubTx(payment).withSigner(subSignerFrom(sender)).buildAndSign();

        // Simulate a wallet writing outputs before inputs. Rebuilding from the model changes the ID.
        var body = RawTx.of(original.toCbor()).body();
        assertThat(body.size()).isEqualTo(2);
        var external = new ByteArrayOutputStream();
        external.writeBytes(HexUtil.decodeHexString("83a201")); // [ { 1: outputs, 0: inputs }, {}, null ]
        external.writeBytes(body.field(1).orElseThrow().bytes());
        external.write(0);
        external.writeBytes(body.field(0).orElseThrow().bytes());
        external.writeBytes(HexUtil.decodeHexString("a0f6"));
        var child = SignedSubTx.fromCbor(subSignerFrom(sender).apply(external.toByteArray()));
        assertThat(child.getTxId()).isNotEqualTo(original.getTxId());

        byte[] batch = signBatch(sponsor, child);
        confirmBatch(batch, sponsor, child);
        assertOutput(recipient, child.getTxId(), 0, Amount.ada(20));
        assertThat(value(backend.getUtxoService().getUtxos(sender.baseAddress(), 10, 1))).isEmpty();
    }

    @Test
    void matchAnExactSaleAndAutomaticPurchase() throws Exception {
        var seller = new Account(Networks.testnet());
        var buyer = fundedAccount();
        var sponsor = fundedAccount();
        String unit = mintTo(seller);
        var inputs = value(backend.getUtxoService().getUtxos(seller.baseAddress(), 10, 1));
        var order = new Tx().collectFrom(inputs).payToAddress(seller.baseAddress(),
                List.of(Amount.ada(15), Amount.asset(unit, 50)));
        var prepared = builder.composeSubTx(TxPlan.from(TxPlan.subTransaction(order).exact().validTo(expiry).toYaml()))
                .prepareExact();
        var expected = SubTxDelta.ZERO.offer(Amount.asset(unit, 100)).request(Amount.ada(10));
        var sell = prepared.sign(subSignerFrom(seller), expected);
        var buyPlan = TxPlan.subTransaction(new Tx().from(buyer.baseAddress())).offer(Amount.ada(10))
                .request(Amount.asset(unit, 100)).validTo(expiry);
        var buy = builder.composeSubTx(TxPlan.from(buyPlan.toYaml())).withSigner(subSignerFrom(buyer)).buildAndSign();
        assertThatThrownBy(() -> signBatch(sponsor, sell)).hasMessageContaining("settlement");
        confirmBatch(signBatch(sponsor, sell, buy), sponsor, sell, buy);
        assertOutput(seller.baseAddress(), sell.getTxId(), 0, Amount.ada(15), Amount.asset(unit, 50));
        assertOutput(buyer.baseAddress(), buy.getTxId(), 0, Amount.ada(10), Amount.asset(unit, 100));
    }

    @Test
    void threePartyExchangeCanReferenceAnotherChildsExistingSpend() throws Exception {
        var alice = new Account(Networks.testnet());
        var bob = fundedAccount();
        var carol = new Account(Networks.testnet());
        var sponsor = fundedAccount();
        var xyz = mintTo(alice);
        var abc = mintTo(carol);
        var first = builder.composeSubTx(new Tx().from(alice.baseAddress()))
                .offer(Amount.asset(xyz, 100)).request(Amount.ada(10)).validTo(expiry)
                .withSigner(subSignerFrom(alice)).buildAndSign();
        var bid = TxPlan.subTransaction(new Tx().from(bob.baseAddress()).readFrom(first.getInputs().get(0)))
                .offer(Amount.ada(10)).request(Amount.asset(abc, 50)).validTo(expiry);
        var second = builder.composeSubTx(TxPlan.from(bid.toYaml())).withSigner(subSignerFrom(bob)).buildAndSign();
        var third = builder.composeSubTx(new Tx().from(carol.baseAddress()))
                .offer(Amount.asset(abc, 50)).request(Amount.asset(xyz, 100)).validTo(expiry)
                .withSigner(subSignerFrom(carol)).buildAndSign();
        assertThatThrownBy(() -> signBatch(sponsor, first, second)).hasMessageContaining("settlement");
        confirmBatch(signBatch(sponsor, first, second, third), sponsor, first, second, third);
        assertOutput(alice.baseAddress(), first.getTxId(), 0, Amount.ada(15), Amount.asset(xyz, 50));
        assertOutput(bob.baseAddress(), second.getTxId(), 0, Amount.ada(10), Amount.asset(abc, 50));
        assertOutput(carol.baseAddress(), third.getTxId(), 0, Amount.ada(5), Amount.asset(xyz, 100), Amount.asset(abc, 100));
    }

    @Test
    void settleTokenCompensationAndExplicitAdaSubsidy() throws Exception {
        var sender = new Account(Networks.testnet());
        var receiver = new Account(Networks.testnet());
        var provider = fundedAccount();
        String unit = mintTo(sender);
        var payment = new Tx().from(sender.baseAddress())
                .payToAddress(receiver.baseAddress(), List.of(Amount.ada(2), Amount.asset(unit, 30)));
        var child = builder.composeSubTx(payment).offer(Amount.asset(unit, 10)).request(Amount.ada(2))
                .validTo(expiry).withSigner(subSignerFrom(sender)).buildAndSign();
        var exchange = SubTxDelta.ZERO.offer(Amount.ada(2)).request(Amount.asset(unit, 10));
        var plan = TxPlan.nestedTransaction(SignedSubTxRef.of("store://sale", child)).settle(exchange);
        var batch = builder.composeBatch(TxPlan.from(plan.toYaml()), ref -> child.toCbor())
                .feePayer(provider.baseAddress()).currentSlot(currentSlot()).maxFee(Amount.ada(1))
                .withSigner(subSignerFrom(provider));
        assertThatThrownBy(batch::buildAndSign).hasMessageContaining("settlement");
        var signed = batch.settle(exchange).buildAndSign();
        assertThat(RawTx.of(signed).body(Era.Dijkstra).subTransactions().get(0).span().bytes()).isEqualTo(child.toCbor());
        var parent = submitAndConfirm(signed);
        assertConfirmedChild(parent, child);
        assertOutput(receiver.baseAddress(), child.getTxId(), 0, Amount.ada(2), Amount.asset(unit, 30));
        assertOutput(sender.baseAddress(), child.getTxId(), 1, Amount.ada(5), Amount.asset(unit, 110));
        var remaining = Amount.ada(18).getQuantity().subtract(new BigInteger(parent.getFees()));
        assertOutput(provider.baseAddress(), parent.getHash(), 0, Amount.lovelace(remaining), Amount.asset(unit, 10));
    }

    @Test
    void requireExplicitSponsorKeyGuardApproval() throws Exception {
        var sender = fundedAccount();
        var recipient = new Account(Networks.testnet());
        var sponsor = fundedAccount();
        var key = HexUtil.encodeHexString(sponsor.getBaseAddress().getPaymentCredentialHash().orElseThrow());
        var tx = new Tx().from(sender.baseAddress()).payToAddress(recipient.baseAddress(), Amount.ada(7));
        var plan = TxPlan.subTransaction(tx).requireTopLevelKey(key);
        var child = builder.composeSubTx(TxPlan.from(plan.toYaml())).withSigner(subSignerFrom(sender)).buildAndSign();
        var parent = TxPlan.nestedTransaction(SignedSubTxRef.of("store://guarded", child)).requireTopLevelKey(key);
        var batch = builder.composeBatch(TxPlan.from(parent.toYaml()), ref -> child.toCbor())
                .currentSlot(currentSlot()).feePayer(sponsor.baseAddress()).maxFee(Amount.ada(1))
                .withSigner(subSignerFrom(sponsor));
        assertThatThrownBy(batch::buildAndSign).hasMessageContaining("guard");
        confirmBatch(batch.approveKeyGuard(key).buildAndSign(), sponsor, child);
        assertOutput(recipient.baseAddress(), child.getTxId(), 0, Amount.ada(7));
    }

    @Test
    void v3ParentMintsOnlyWithAnIndependentlyBalancedParent() throws Exception {
        var sponsor = fundedAccount();
        fund(sponsor, 3);
        var sender = fundedAccount();
        var recipient = new Account(Networks.testnet());
        var script = PlutusV3Script.builder().cborHex("46450101002499").build();
        var mint = new Tx().mintAsset(script, new Asset("Parent", BigInteger.ONE), ConstrPlutusData.of(0));
        long slot = currentSlot();
        var unbalanced = builder.composeSubTx(new Tx().from(sender.baseAddress())).request(Amount.ada(2))
                .validTo(expiry).withSigner(subSignerFrom(sender)).buildAndSign();
        var exchange = SubTxDelta.ZERO.offer(Amount.ada(2));
        var invalid = builder.composeBatch(unbalanced).settle(exchange).parent(mint, 100_000, 10_000_000)
                .currentSlot(slot).feePayer(sponsor.baseAddress()).maxFee(Amount.ada(1))
                .maxCollateral(Amount.ada(3)).withEvaluator(this::evaluate).withSigner(subSignerFrom(sponsor));
        assertThatThrownBy(invalid::buildAndSign).hasMessageContaining("balance independently");

        var child = payment(sender, recipient.baseAddress());
        var plan = TxPlan.nestedTransaction(SignedSubTxRef.of("store://payment", child))
                .addTransaction(mint).scriptBudget(100_000, 10_000_000);
        var batch = builder.composeBatch(TxPlan.from(plan.toYaml()), ref -> child.toCbor())
                .currentSlot(slot).feePayer(sponsor.baseAddress()).maxFee(Amount.ada(1))
                .maxCollateral(Amount.ada(3)).withEvaluator(this::evaluate).withSigner(subSignerFrom(sponsor));
        assertThatThrownBy(batch::buildAndSign).hasMessageContaining("local approval");
        assertThatThrownBy(() -> batch.parent(mint, 100_001, 10_000_000).buildAndSign())
                .hasMessageContaining("differs");
        var signed = batch.parent(mint, 100_000, 10_000_000).buildAndSign();
        var parent = submitAndConfirm(signed);
        assertConfirmedChild(parent, child);
        var change = value(backend.getUtxoService().getTxOutput(parent.getHash(), 0));
        assertThat(change.getAmount()).contains(Amount.asset(script.getPolicyId(), "Parent", 1));
    }

    @Test
    void v4ParentMintCanSupplyAnExplicitlyApprovedChildRequest() throws Exception {
        var sponsor = fundedAccount();
        fund(sponsor, 3);
        var sender = fundedAccount();
        var script = PlutusV4Script.builder().cborHex("46450102002499").build();
        var asset = Amount.asset(script.getPolicyId(), "Claim", 1);
        var mint = new Tx().mintAsset(script, new Asset("Claim", BigInteger.ONE), ConstrPlutusData.of(0));
        long slot = currentSlot();
        var child = builder.composeSubTx(new Tx().from(sender.baseAddress())).request(asset)
                .validTo(expiry).withSigner(subSignerFrom(sender)).buildAndSign();
        var batch = builder.composeBatch(child).parent(mint, 100_000, 10_000_000)
                .currentSlot(slot).feePayer(sponsor.baseAddress()).maxFee(Amount.ada(1))
                .maxCollateral(Amount.ada(3)).withEvaluator(this::evaluate).withSigner(subSignerFrom(sponsor));
        assertThatThrownBy(batch::buildAndSign).hasMessageContaining("settlement");
        var parent = submitAndConfirm(batch.settle(SubTxDelta.ZERO.offer(asset)).buildAndSign());
        assertConfirmedChild(parent, child);
        assertOutput(sender.baseAddress(), child.getTxId(), 0, Amount.ada(20), asset);
    }

    @ParameterizedTest
    @EnumSource(ChainingMode.class)
    void portableFlowSpendsTwoParentEscrowsAlongsideAChildMint(ChainingMode mode) throws Exception {
        var sponsor = fundedAccount();
        fund(sponsor, 3);
        var owner = fundedAccount();
        var script = PlutusV4Script.builder().cborHex("46450102002499").build();
        var escrow = AddressProvider.getEntAddress(script, Networks.testnet()).toBech32();
        var lock = new Tx().from(owner.baseAddress())
                .payToContract(escrow, Amount.ada(6), ConstrPlutusData.of(0))
                .payToContract(escrow, Amount.ada(7), ConstrPlutusData.of(1));
        var locked = submitAndConfirm(builder.compose(lock).mergeOutputs(false).withSerializationEra(Era.Dijkstra)
                .withSigner(signerFrom(owner)).buildAndSign().serialize());
        var first = value(backend.getUtxoService().getTxOutput(locked.getHash(), 0));
        var second = value(backend.getUtxoService().getTxOutput(locked.getHash(), 1));
        var tx = new Tx().collectFrom(second, ConstrPlutusData.of(1)).collectFrom(first, ConstrPlutusData.of(0))
                .attachSpendingValidator(script).payToAddress(owner.enterpriseAddress(), Amount.ada(13));
        var mint = mintChild(fundedAccount(), script, 10_000_000);
        var plan = TxPlan.nestedTransaction(SignedSubTxRef.of("store://mint", mint))
                .addTransaction(tx).scriptBudget(100_000, 10_000_000);
        var flow = TxFlow.builder("claims").withChainingMode(mode)
                .addStep(FlowStep.builder("claim").withTxPlan(plan).build()).build();
        var codec = TxFlowCodec.standard();
        var yaml = codec.write(flow, FlowWriteOptions.of(FlowFormat.YAML, FlowSchemaVersion.V1));
        var restored = codec.parse(yaml, FlowParseOptions.serverDefaults()).requireFlow();
        var workers = Executors.newFixedThreadPool(2);
        try {
            var engine = FlowEngine.builder(backend).executor(workers).maintenanceExecutor(workers)
                    .store(new InMemoryFlowExecutionStore())
                    .nestedTransactions(ref -> mint.toCbor(), (id, batch) -> batch.parent(tx, 100_000, 10_000_000)
                            .maxFee(Amount.ada(1)).maxCollateral(Amount.ada(3)).feePayer(sponsor.baseAddress())
                            .withEvaluator(this::evaluate).withSigner(subSignerFrom(sponsor))).build();
            var result = engine.executeSync(FlowExecutionRequest.builder(restored).build());
            assertThat(result.isSuccessful()).as("Flow result %s", result.error()).isTrue();
            var attempt = result.attempts().get(0);
            assertThat(attempt.spentInputs()).hasSize(4);
            var snapshot = BatchSnapshot.recover(attempt.signedPayload(), null);
            assertThat(snapshot.observe(backend)).isEqualTo(BatchSnapshot.Outcome.CONFIRMED);
            var hash = snapshot.payload().transactionHash();
            assertConfirmedChild(value(backend.getTransactionService().getTransaction(hash)), mint);
            assertOutput(owner.enterpriseAddress(), hash, 0, Amount.ada(13));
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void parentSpendsMintsAndGuardsWithOneValidator() throws Exception {
        var sponsor = fundedAccount();
        fund(sponsor, 3);
        var owner = fundedAccount();
        var sender = fundedAccount();
        var script = PlutusV4Script.builder().cborHex("46450102002499").build();
        var escrow = AddressProvider.getEntAddress(script, Networks.testnet()).toBech32();
        var setup = new Tx().from(owner.baseAddress()).payToContract(escrow, Amount.ada(12), ConstrPlutusData.of(0));
        var locked = submitAndConfirm(builder.compose(setup).withSerializationEra(Era.Dijkstra)
                .withSigner(signerFrom(owner)).buildAndSign().serialize());
        var input = value(backend.getUtxoService().getTxOutput(locked.getHash(), 0));
        var tx = new Tx().collectFrom(input, ConstrPlutusData.of(0)).attachSpendingValidator(script)
                .mintAsset(script, new Asset("Parent", BigInteger.ONE), ConstrPlutusData.of(0));
        var child = builder.composeSubTx(new Tx().from(sender.baseAddress()).payToAddress(owner.baseAddress(), Amount.ada(2)))
                .requireTopLevelScript(script.getPolicyId(), ConstrPlutusData.of(0))
                .withSigner(subSignerFrom(sender)).buildAndSign();
        var plan = TxPlan.nestedTransaction(SignedSubTxRef.of("store://guarded", child))
                .addTransaction(tx).scriptBudget(100_000, 10_000_000);
        var batch = builder.composeBatch(TxPlan.from(plan.toYaml()), ref -> child.toCbor())
                .currentSlot(currentSlot()).feePayer(sponsor.baseAddress()).maxFee(Amount.ada(1))
                .approveScriptGuard(script, ConstrPlutusData.of(0), 100_000, 10_000_000)
                .maxCollateral(Amount.ada(3)).withEvaluator(this::evaluate).withSigner(subSignerFrom(sponsor));
        assertThatThrownBy(batch::buildAndSign).hasMessageContaining("local approval");
        var signed = batch.parent(tx, 100_000, 10_000_000).buildAndSign();
        var direct = builder.composeBatch(child).currentSlot(currentSlot()).feePayer(sponsor.baseAddress())
                .maxFee(Amount.ada(1)).approveScriptGuard(script, ConstrPlutusData.of(0), 100_000, 10_000_000)
                .maxCollateral(Amount.ada(3)).withEvaluator(this::evaluate).withSigner(subSignerFrom(sponsor))
                .parent(tx, 100_000, 10_000_000).buildAndSign();
        assertThat(signed).isEqualTo(direct);
        assertThat(RawTx.of(signed).witnessSet(Era.Dijkstra).plutusV4Scripts().orElseThrow()).hasSize(1);
        assertThat(evaluate(signed)).extracting(BatchEvaluator.Usage::tag)
                .containsExactlyInAnyOrder(RedeemerTag.Mint, RedeemerTag.Spend, RedeemerTag.Guarding);
        var confirmed = submitAndConfirm(signed);
        assertConfirmedChild(confirmed, child);
        var change = value(backend.getUtxoService().getTxOutput(confirmed.getHash(), 0));
        assertThat(change.getAmount()).contains(Amount.asset(script.getPolicyId(), "Parent", 1),
                Amount.lovelace(Amount.ada(32).getQuantity().subtract(new BigInteger(confirmed.getFees()))));
    }

    @Test
    void scriptGuardUsesParentPointerAfterKeyGuard() throws Exception {
        var sponsor = fundedAccount();
        fund(sponsor, 3);
        var issuer = fundedAccount();
        var second = fundedAccount();
        var script = PlutusV4Script.builder().cborHex("46450102002499").build();
        String key = HexUtil.encodeHexString(sponsor.getBaseAddress().getPaymentCredentialHash().orElseThrow());
        var plan = TxPlan.subTransaction(new Tx().from(issuer.baseAddress()).payToAddress(second.baseAddress(), Amount.ada(3)))
                .requireTopLevelScript(script.getPolicyId(), ConstrPlutusData.of(0));
        var first = builder.composeSubTx(TxPlan.from(plan.toYaml())).withSigner(subSignerFrom(issuer)).buildAndSign();
        var other = builder.composeSubTx(new Tx().from(second.baseAddress()).payToAddress(issuer.baseAddress(), Amount.ada(3)))
                .requireTopLevelKey(key).withSigner(subSignerFrom(second)).buildAndSign();
        var batch = builder.composeBatch(first, other).feePayer(sponsor.baseAddress()).currentSlot(currentSlot())
                .maxFee(Amount.ada(1)).approveKeyGuard(key).maxCollateral(Amount.ada(3))
                .withEvaluator(this::evaluate).withSigner(subSignerFrom(sponsor));
        assertThatThrownBy(batch::buildAndSign).hasMessageContaining("script guard");
        byte[] signed = batch.approveScriptGuard(script, ConstrPlutusData.of(0), 100_000, 10_000_000).buildAndSign();
        assertThat(RawTx.of(signed).redeemers().get(0).index()).isEqualTo(1);
        var parent = submitAndConfirm(signed);
        assertConfirmedChild(parent, first);
        assertConfirmedChild(parent, other);
    }

    @Test
    void useV4ScriptOnNewOutputWithoutReferencingThatOutput() throws Exception {
        spendWithReferenceScript(true);
    }

    @Test
    void spendWithV4ScriptFromExistingReferenceInput() throws Exception {
        spendWithReferenceScript(false);
    }

    private void spendWithReferenceScript(boolean publish) throws Exception {
        var owner = fundedAccount();
        var issuer = fundedAccount();
        var sponsor = fundedAccount();
        fund(sponsor, 3);
        var script = PlutusV4Script.builder().cborHex("46450102002499").build();
        var escrow = AddressProvider.getEntAddress(script, Networks.testnet()).toBech32();
        var setup = new Tx().from(owner.baseAddress()).payToContract(escrow, Amount.ada(12), ConstrPlutusData.of(0));
        SignedSubTx published = null;
        if (!publish) {
            var publisher = fundedAccount();
            var output = new Tx().from(publisher.baseAddress()).payToAddress(owner.enterpriseAddress(), Amount.ada(4), script);
            published = builder.composeSubTx(output).withSigner(subSignerFrom(publisher)).buildAndSign();
            var payer = fundedAccount();
            confirmBatch(signBatch(payer, published), payer, published);
        }
        var locked = submitAndConfirm(builder.compose(setup).withSerializationEra(Era.Dijkstra)
                .withSigner(signerFrom(owner)).buildAndSign().serialize());
        var input = value(backend.getUtxoService().getTxOutput(locked.getHash(), 0));
        var claim = new Tx().from(issuer.baseAddress())
                .collectFrom(List.of(value(backend.getUtxoService().getUtxos(issuer.baseAddress(), 10, 1)).get(0)))
                .collectFrom(input, ConstrPlutusData.of(0));
        if (publish)
            claim.payToAddress(issuer.baseAddress(), Amount.ada(32), script);
        else
            claim.readFrom(published.getTxId(), 0).payToAddress(issuer.baseAddress(), Amount.ada(32));
        var plan = TxPlan.subTransaction(claim).scriptBudget(100_000, 10_000_000);
        var signed = builder.composeSubTx(TxPlan.from(plan.toYaml())).withSigner(subSignerFrom(issuer)).buildAndSign();
        var raw = RawTx.of(signed.toCbor());
        assertThat(raw.witnessField(8)).isEmpty();
        assertThat(raw.body(Era.Dijkstra).referenceInputs().isPresent()).isEqualTo(!publish);
        var bytes = builder.composeBatch(signed).currentSlot(currentSlot()).feePayer(sponsor.baseAddress())
                .maxFee(Amount.ada(1)).maxRefScriptSizePerTx(MAX_REF_SCRIPT_SIZE).maxCollateral(Amount.ada(3))
                .withEvaluator(this::evaluate).withSigner(subSignerFrom(sponsor)).buildAndSign();
        assertThat(evaluate(bytes)).singleElement().satisfies(usage -> {
            assertThat(usage.childIndex()).isZero();
            assertThat(usage.tag()).isEqualTo(RedeemerTag.Spend);
        });
        var confirmed = submitAndConfirm(bytes);
        assertConfirmedChild(confirmed, signed);
        assertOutput(issuer.baseAddress(), signed.getTxId(), 0, Amount.ada(32));
        if (!publish)
            assertOutput(owner.enterpriseAddress(), published.getTxId(), 0, Amount.ada(4));
    }

    @Test
    void spendAndMintWithOneValidatorInOneChild() throws Exception {
        var owner = fundedAccount();
        var issuer = fundedAccount();
        var sponsor = fundedAccount();
        fund(sponsor, 3);
        var script = PlutusV4Script.builder().cborHex("46450102002499").build();
        var escrow = AddressProvider.getEntAddress(script, Networks.testnet()).toBech32();
        var setup = new Tx().from(owner.baseAddress()).payToContract(escrow, Amount.ada(12), ConstrPlutusData.of(0));
        var locked = submitAndConfirm(builder.compose(setup).withSerializationEra(Era.Dijkstra)
                .withSigner(signerFrom(owner)).buildAndSign().serialize());
        var input = value(backend.getUtxoService().getTxOutput(locked.getHash(), 0));
        var claim = new Tx().from(issuer.baseAddress())
                .collectFrom(List.of(value(backend.getUtxoService().getUtxos(issuer.baseAddress(), 10, 1)).get(0)))
                .collectFrom(input, ConstrPlutusData.of(0))
                .mintAsset(script, new Asset("Test", BigInteger.ONE), ConstrPlutusData.of(0));
        var plan = TxPlan.subTransaction(claim).scriptBudget(100_000, 10_000_000);
        var signed = builder.composeSubTx(TxPlan.from(plan.toYaml())).withSigner(subSignerFrom(issuer)).buildAndSign();
        assertThat(RawTx.of(signed.toCbor()).redeemers()).hasSize(2);
        var parent = submitAndConfirm(signScriptBatch(sponsor, signed).payload().cbor());
        assertConfirmedChild(parent, signed);
        assertOutput(issuer.baseAddress(), signed.getTxId(), 0, Amount.ada(32), Amount.asset(script.getPolicyId(), "Test", 1));
    }

    @Test
    void sponsorTwoV4MintsWithTheSameRedeemerPointer() throws Exception {
        var first = fundedAccount();
        var second = fundedAccount();
        var sponsor = fundedAccount();
        fund(sponsor, 3);
        var script = PlutusV4Script.builder().cborHex("46450102002499").build();
        var a = mintChild(first, script, 10_000_000);
        var b = mintChild(second, script, 10_000_000);
        var store = Map.of("store://a", a.toCbor(), "store://b", b.toCbor());
        var plan = TxPlan.nestedTransaction(SignedSubTxRef.of("store://a", a), SignedSubTxRef.of("store://b", b))
                .maxCollateral(BigInteger.valueOf(3_000_000));
        var batch = builder.composeBatch(TxPlan.from(plan.toYaml()), store::get)
                .currentSlot(currentSlot()).feePayer(sponsor.baseAddress())
                .maxFee(Amount.ada(1)).withSigner(subSignerFrom(sponsor));
        assertThatThrownBy(batch::buildAndSign).hasMessageContaining("maxCollateral");
        batch.withEvaluator(this::evaluate).maxCollateral(Amount.ada(2));
        assertThatThrownBy(batch::buildAndSign).hasMessageContaining("maxCollateral");
        batch.maxCollateral(Amount.ada(3)).withEvaluator(bytes -> List.of());
        assertThatThrownBy(batch::buildAndSign).hasMessageContaining("Missing batch evaluation");
        var usage = new BatchEvaluator.Usage(0, RedeemerTag.Mint, 0, 1, 1);
        batch.withEvaluator(bytes -> List.of(usage, usage));
        assertThatThrownBy(batch::buildAndSign).hasMessageContaining("duplicate");
        batch.withEvaluator(bytes -> List.of(new BatchEvaluator.Usage(0, RedeemerTag.Mint, 0, 100_001, 1)));
        assertThatThrownBy(batch::buildAndSign).hasMessageContaining("over-budget");
        byte[] signed = batch.withEvaluator(this::evaluate).buildAndSign();
        var parent = submitAndConfirm(signed);
        assertConfirmedChild(parent, a);
        assertConfirmedChild(parent, b);
        var nft = Amount.asset(script.getPolicyId(), "Test", 1);
        assertOutput(first.baseAddress(), a.getTxId(), 0, Amount.ada(20), nft);
        assertOutput(second.baseAddress(), b.getTxId(), 0, Amount.ada(20), nft);
        var remaining = value(backend.getUtxoService().getUtxos(sponsor.baseAddress(), 10, 1));
        assertThat(remaining).hasSize(2);
        assertThat(remaining).anyMatch(utxo -> utxo.getAmount().equals(List.of(Amount.ada(3))));
    }

    @Test
    void recoverAfterSubmittingProcessExitsWithoutRecordingTheResponse(@TempDir Path dir) throws Exception {
        var sponsor = fundedAccount();
        var child = payment(fundedAccount(), new Account(Networks.testnet()).baseAddress());
        var signed = signBatch(sponsor, child);
        var payload = BatchSnapshot.capture(signed).payload();
        var file = Files.write(dir.resolve("batch.cbor"), signed);
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("yano.it.classpath", System.getProperty("java.class.path")),
                SubmitOnce.class.getName(), file.toString(), payload.sha256(), payload.transactionHash(),
                sponsor.baseAddress(), child.getTxId()).inheritIO().start();
        try {
            assertThat(process.waitFor(30, TimeUnit.SECONDS)).isTrue();
            assertThat(process.exitValue()).isEqualTo(17);
        } finally {
            if (process.isAlive())
                process.destroyForcibly();
        }
        var external = new SignedPayload.ExternalCbor(file.toString(), payload.sha256(), payload.transactionHash());
        var stored = Files.readAllBytes(file);
        var recovered = BatchSnapshot.recover(external, ignored -> stored);
        var parent = awaitConfirmation(payload.transactionHash(), RawTx.of(signed).body(Era.Dijkstra).fee().orElseThrow());
        assertConfirmedChild(parent, child);
        assertThat(recovered.observe(backend)).isEqualTo(BatchSnapshot.Outcome.CONFIRMED);
        assertThatThrownBy(() -> recovered.reauthorize(backend, builder.composeBatch(child)
                .feePayer(sponsor.baseAddress()).maxFee(Amount.ada(1)))).hasMessageContaining("included");
    }

    // This JVM has the journal and local approvals but no signing keys. Exit between network I/O and recording success.
    public static class SubmitOnce {
        public static void main(String[] args) throws Exception {
            var test = new YanoDijkstraIT();
            var external = new SignedPayload.ExternalCbor(args[0], args[1], args[2]);
            byte[] bytes = Files.readAllBytes(Path.of(args[0]));
            var recovered = BatchSnapshot.recover(external, ignored -> bytes);
            assertThat(recovered.children()).singleElement().extracting(SignedSubTx::getTxId).isEqualTo(args[4]);
            var approval = test.builder.composeBatch(recovered.children().get(0)).feePayer(args[3]).maxFee(Amount.ada(1));
            byte[] replay = recovered.reauthorize(test.backend, approval);
            assertThat(replay).isEqualTo(bytes);
            assertThat(value(test.backend.getTransactionService().submitTransaction(replay))).isEqualTo(args[2]);
            Runtime.getRuntime().halt(17);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "YANO_DIJKSTRA_DISPOSABLE", matches = "true")
    void rollbackRemovesBothIdsAndAllowsExplicitIdenticalReplay() throws Exception {
        var sponsor = fundedAccount();
        var nextSponsor = fundedAccount();
        var recipient = new Account(Networks.testnet());
        var child = payment(fundedAccount(), recipient.baseAddress());
        byte[] signed = signBatch(sponsor, child);
        var snapshot = BatchSnapshot.capture(signed);
        var parent = confirmBatch(signed, sponsor, child);

        var payment = new Tx().from(recipient.baseAddress()).payToAddress(recipient.enterpriseAddress(), Amount.ada(7));
        payment.addIntention(CollectFromIntent.builder().utxoRefs(List.of(new FlowOutputRef("first", "funds"))).build());
        var next = TxPlan.subTransaction(payment).validTo(expiry);
        var bindings = Map.of("funds", new TransactionInput(child.getTxId(), 0));
        var resolved = snapshot.materialize("first", bindings, next, backend);
        var dependent = builder.composeSubTx(resolved).withSigner(subSignerFrom(recipient)).buildAndSign();
        assertThat(dependent.getInputs()).containsExactly(bindings.get("funds"));
        var second = BatchSnapshot.capture(signBatch(nextSponsor, dependent));
        confirmBatch(second.payload().cbor(), nextSponsor, dependent);

        var request = HttpRequest.newBuilder(URI.create(url + "devnet/rollback"))
                .timeout(Duration.ofSeconds(30)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"slot\":" + (parent.getSlot() - 1) + "}")).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("Rollback response %s", response.body()).isEqualTo(200);
        assertThat(snapshot.observe(backend)).isEqualTo(BatchSnapshot.Outcome.UNOBSERVED);
        assertThat(backend.getTransactionService().getTransaction(child.getTxId()).code()).isEqualTo(404);
        assertThatThrownBy(() -> snapshot.consumedInputs(backend)).isInstanceOf(FlowExecutionException.class);
        assertThatThrownBy(() -> snapshot.materialize("first", bindings, next, backend))
                .isInstanceOf(FlowExecutionException.class);
        assertThat(second.observe(backend)).isEqualTo(BatchSnapshot.Outcome.UNOBSERVED);
        assertThat(backend.getTransactionService().getTransaction(dependent.getTxId()).code()).isEqualTo(404);
        var secondApproval = builder.composeBatch(dependent).feePayer(nextSponsor.baseAddress()).maxFee(Amount.ada(1));
        assertThatThrownBy(() -> second.reauthorize(backend, secondApproval)).isInstanceOf(TxBuildException.class);
        var approval = builder.composeBatch(child).feePayer(sponsor.baseAddress()).maxFee(Amount.ada(1));
        var replay = snapshot.reauthorize(backend, approval);
        assertThat(replay).isEqualTo(signed);
        var restored = confirmBatch(replay, sponsor, child);
        assertThat(restored.getHash()).isEqualTo(parent.getHash());
        assertThat(restored.getBlock()).isNotEqualTo(parent.getBlock());
        var secondReplay = second.reauthorize(backend, secondApproval);
        assertThat(secondReplay).isEqualTo(second.payload().cbor());
        confirmBatch(secondReplay, nextSponsor, dependent);
        assertOutput(recipient.enterpriseAddress(), dependent.getTxId(), 0, Amount.ada(7));
    }

    @Test
    void burnFromAnEarlierV4MintUsingASignedChild() throws Exception {
        var issuer = fundedAccount();
        var sponsor = fundedAccount();
        fund(sponsor, 3);
        var script = PlutusV4Script.builder().cborHex("46450102002499").build();
        var mint = mintChild(issuer, script, 10_000_000);
        assertConfirmedChild(submitAndConfirm(signScriptBatch(sponsor, mint).payload().cbor()), mint);
        var burn = new Tx().from(issuer.baseAddress())
                .mintAsset(script, new Asset("Test", BigInteger.ONE.negate()), ConstrPlutusData.of(0));
        var plan = TxPlan.subTransaction(burn).scriptBudget(100_000, 10_000_000);
        var child = builder.composeSubTx(TxPlan.from(plan.toYaml())).withSigner(subSignerFrom(issuer)).buildAndSign();
        var parent = submitAndConfirm(signScriptBatch(sponsor, child).payload().cbor());
        assertConfirmedChild(parent, child);
        assertOutput(issuer.baseAddress(), child.getTxId(), 0, Amount.ada(20));
    }

    @Test
    void rejectAFailingTopLevelGuardBeforeSigning() throws Exception {
        var sponsor = fundedAccount();
        fund(sponsor, 3);
        var sender = fundedAccount();
        var script = PlutusV4Script.builder().cborHex("454401020061").build(); // (program 1.2.0 (error))
        var tx = new Tx().from(sender.baseAddress()).payToAddress(sponsor.baseAddress(), Amount.ada(3));
        var child = builder.composeSubTx(tx).requireTopLevelScript(script.getPolicyId(), ConstrPlutusData.of(0))
                .withSigner(subSignerFrom(sender)).buildAndSign();
        var batch = builder.composeBatch(child).feePayer(sponsor.baseAddress()).currentSlot(currentSlot())
                .approveScriptGuard(script, ConstrPlutusData.of(0), 100_000, 10_000_000)
                .maxFee(Amount.ada(1)).maxCollateral(Amount.ada(3)).withEvaluator(this::evaluate)
                .withSigner(bytes -> { throw new AssertionError("Failing guard reached the signer"); });
        assertThatThrownBy(batch::buildAndSign).isInstanceOf(TxBuildException.class).hasMessageContaining("EvaluationFailure");
        assertThat(backend.getTransactionService().getTransaction(child.getTxId()).code()).isEqualTo(404);
    }

    @Test
    void phaseTwoRejectionLeavesCollateralAndChildInputsLive() throws Exception {
        var issuer = fundedAccount();
        var sponsor = fundedAccount();
        fund(sponsor, 3);
        var script = PlutusV4Script.builder().cborHex("46450102002499").build();
        var shortBudget = mintChild(issuer, script, 1);
        var candidate = builder.composeBatch(shortBudget).feePayer(sponsor.baseAddress()).currentSlot(currentSlot())
                .maxFee(Amount.ada(1)).maxCollateral(Amount.ada(3)).withSigner(subSignerFrom(sponsor));
        assertThatThrownBy(() -> candidate.withEvaluator(this::evaluate).buildAndSign()).hasMessageContaining("over-budget");
        // Deliberately under-report consumption in this negative fixture to exercise the node's own validation.
        byte[] invalid = candidate.withEvaluator(bytes ->
                List.of(new BatchEvaluator.Usage(0, RedeemerTag.Mint, 0, 1, 1))).buildAndSign();
        var result = backend.getTransactionService().submitTransaction(invalid);
        assertThat(result.code()).as("Admission %s", result.getResponse()).isEqualTo(400);
        assertThat(result.getResponse()).containsIgnoringCase("ValidationTagMismatch");
        assertThat(BatchSnapshot.capture(invalid).observe(backend)).isEqualTo(BatchSnapshot.Outcome.UNOBSERVED);
        assertThat(value(backend.getUtxoService().getUtxos(sponsor.baseAddress(), 10, 1))).hasSize(2);
        var repaired = mintChild(issuer, script, 10_000_000);
        var parent = submitAndConfirm(signScriptBatch(sponsor, repaired).payload().cbor());
        assertConfirmedChild(parent, repaired);
    }

    @Test
    void recoverReorderedBatchAndReplaceOnlyTheChildWithANewBudget() throws Exception {
        var issuer = fundedAccount();
        var sponsor = fundedAccount();
        fund(sponsor, 3);
        var script = PlutusV4Script.builder().cborHex("46450102002499").build();
        var payment = payment(fundedAccount(), issuer.baseAddress());
        var mint = mintChild(issuer, script, 10_000_000);
        var original = signScriptBatch(sponsor, payment, mint);
        var reordered = signScriptBatch(sponsor, mint, payment);
        assertThat(reordered.payload().transactionHash()).isNotEqualTo(original.payload().transactionHash());
        assertThat(reordered.children().get(0).toCbor()).isEqualTo(mint.toCbor());
        assertThat(reordered.children().get(1).toCbor()).isEqualTo(payment.toCbor());

        var replacement = mintChild(issuer, script, 11_000_000);
        assertThat(replacement.getTxId()).isNotEqualTo(mint.getTxId());
        var updated = signScriptBatch(sponsor, replacement, payment);
        var payload = updated.payload();
        var external = new SignedPayload.ExternalCbor("store://batch", payload.sha256(), payload.transactionHash());
        assertThatThrownBy(() -> BatchSnapshot.recover(external, ref -> reordered.payload().cbor()))
                .isInstanceOf(FlowStoreException.class);
        var recovered = BatchSnapshot.recover(external, ref -> payload.cbor());
        assertThat(recovered.children().get(1).toCbor()).isEqualTo(payment.toCbor());
        assertThat(recovered.payload().cbor()).isEqualTo(payload.cbor());
        // Only the final candidate is submitted. The first two share its spending inputs.
        var confirmed = submitAndConfirm(recovered.payload().cbor());
        assertConfirmedChild(confirmed, replacement);
        assertConfirmedChild(confirmed, payment);
        assertThat(recovered.observe(backend)).isEqualTo(BatchSnapshot.Outcome.CONFIRMED);
        assertThat(original.observe(backend)).isEqualTo(BatchSnapshot.Outcome.UNOBSERVED);
    }

    private BatchSnapshot signScriptBatch(Account sponsor, SignedSubTx... children) throws Exception {
        return BatchSnapshot.capture(builder.composeBatch(children).feePayer(sponsor.baseAddress())
                .currentSlot(currentSlot()).maxFee(Amount.ada(1)).maxCollateral(Amount.ada(3))
                .withEvaluator(this::evaluate).withSigner(subSignerFrom(sponsor)).buildAndSign());
    }

    @Test
    void sponsorV4SpendAlongsideKeyPayment() throws Exception {
        var issuer = fundedAccount();
        var claimant = fundedAccount();
        var sponsor = fundedAccount();
        fund(sponsor, 3);
        var script = PlutusV4Script.builder().cborHex("46450102002499").build();
        var escrow = AddressProvider.getEntAddress(script, Networks.testnet()).toBech32();
        var lock = new Tx().from(issuer.baseAddress()).payToContract(escrow, Amount.ada(12), ConstrPlutusData.of(0));
        var setup = builder.compose(lock).withSerializationEra(Era.Dijkstra)
                .withSigner(signerFrom(issuer)).buildAndSign();
        var locked = submitAndConfirm(setup.serialize());
        var input = value(backend.getUtxoService().getTxOutput(locked.getHash(), 0));
        var claim = new Tx().from(claimant.baseAddress())
                .collectFrom(List.of(value(backend.getUtxoService().getUtxos(claimant.baseAddress(), 10, 1)).get(0)))
                .collectFrom(input, ConstrPlutusData.of(0)).attachSpendingValidator(script)
                .payToAddress(claimant.baseAddress(), Amount.ada(32));
        var plan = TxPlan.subTransaction(claim).scriptBudget(100_000, 10_000_000);
        var signed = builder.composeSubTx(TxPlan.from(plan.toYaml())).withSigner(subSignerFrom(claimant)).buildAndSign();
        var payment = payment(fundedAccount(), new Account(Networks.testnet()).baseAddress());
        byte[] bytes = builder.composeBatch(payment, signed).feePayer(sponsor.baseAddress())
                .currentSlot(currentSlot()).maxFee(Amount.ada(1)).maxCollateral(Amount.ada(3))
                .withEvaluator(this::evaluate).withSigner(subSignerFrom(sponsor)).buildAndSign();
        var parent = submitAndConfirm(bytes);
        assertConfirmedChild(parent, signed);
        assertConfirmedChild(parent, payment);
        assertOutput(claimant.baseAddress(), signed.getTxId(), 0, Amount.ada(32));
    }

    private SignedSubTx mintChild(Account issuer, PlutusV4Script script, long steps) {
        var tx = new Tx().from(issuer.baseAddress()).mintAsset(script, new Asset("Test", BigInteger.ONE),
                ConstrPlutusData.of(0));
        var plan = TxPlan.subTransaction(tx).scriptBudget(100_000, steps);
        var child = builder.composeSubTx(plan).withSigner(subSignerFrom(issuer)).buildAndSign();
        var restored = builder.composeSubTx(TxPlan.from(plan.toYaml())).withSigner(subSignerFrom(issuer)).buildAndSign();
        assertThat(restored.toCbor()).isEqualTo(child.toCbor());
        return restored;
    }

    private List<BatchEvaluator.Usage> evaluate(byte[] bytes) {
        var request = HttpRequest.newBuilder(URI.create(url + "utils/txs/evaluate"))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/cbor")
                .POST(HttpRequest.BodyPublishers.ofByteArray(bytes)).build();
        try {
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            var result = new ObjectMapper().readTree(response.body()).path("result").path("EvaluationResult");
            if (response.statusCode() != 200 || !result.isObject())
                throw new TxBuildException("Yano evaluation failed: " + response.body());
            var usages = new ArrayList<BatchEvaluator.Usage>();
            result.fields().forEachRemaining(entry -> {
                String[] fields = entry.getKey().split(":");
                assertThat(fields.length).isIn(2, 4);
                Integer child = null;
                if (fields.length == 4) {
                    assertThat(fields[0]).isEqualTo("child");
                    child = Integer.valueOf(fields[1]);
                }
                var cost = entry.getValue();
                usages.add(new BatchEvaluator.Usage(child, RedeemerTag.convert(fields[fields.length - 2]),
                        Long.parseLong(fields[fields.length - 1]), cost.required("memory").longValue(), cost.required("steps").longValue()));
            });
            return usages;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private String mintTo(Account recipient) throws Exception {
        var issuer = fundedAccount();
        var policy = ScriptPubkey.create(VerificationKey.create(issuer.publicKeyBytes()));
        var tokens = Amount.asset(policy.getPolicyId(), "XYZ", 150);
        var funding = new Tx().from(issuer.baseAddress())
                .mintAssets(policy, new Asset("XYZ", BigInteger.valueOf(150)))
                .payToAddress(recipient.baseAddress(), List.of(Amount.ada(5), tokens));
        var tx = builder.compose(funding).withSerializationEra(Era.Dijkstra)
                .withSigner(signerFrom(issuer)).buildAndSign();
        submitAndConfirm(tx.serialize());
        return tokens.getUnit();
    }

    private long currentSlot() throws Exception {
        return value(backend.getBlockService().getLatestBlock()).getSlot();
    }

    private byte[] signBatch(Account payer, SignedSubTx... children) throws Exception {
        return builder.composeBatch(children).currentSlot(currentSlot()).feePayer(payer.baseAddress())
                .maxFee(Amount.ada(1)).withSigner(subSignerFrom(payer)).buildAndSign();
    }

    private SignedSubTx payment(Account sender, String recipient) {
        var tx = new Tx().from(sender.baseAddress()).payToAddress(recipient, Amount.ada(7));
        var plan = TxPlan.subTransaction(tx).validTo(expiry);
        return builder.composeSubTx(TxPlan.from(plan.toYaml())).withSigner(subSignerFrom(sender)).buildAndSign();
    }

    private Account fundedAccount() throws Exception {
        var account = new Account(Networks.testnet());
        fund(account, 20);
        return account;
    }

    private void fund(Account account, int ada) throws Exception {
        var request = HttpRequest.newBuilder(URI.create(url + "devnet/fund"))
                .timeout(Duration.ofSeconds(10)).header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"address":"%s","ada":%d}
                        """.formatted(account.baseAddress(), ada))).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).as("Faucet response %s", response.body()).isEqualTo(200);
    }

    private TransactionContent confirmBatch(byte[] signed, Account sponsor, SignedSubTx... children) throws Exception {
        // The confirmed parent ID commits to the full signed children, including their witnesses.
        var embedded = RawTx.of(signed).body(Era.Dijkstra).subTransactions();
        assertThat(embedded).hasSize(children.length);
        for (int i = 0; i < children.length; i++)
            assertThat(embedded.get(i).span().bytes()).isEqualTo(children[i].toCbor());

        var parent = submitAndConfirm(signed);
        for (var child : children)
            assertConfirmedChild(parent, child);
        var change = Amount.ada(20).getQuantity().subtract(new BigInteger(parent.getFees()));
        assertOutput(sponsor.baseAddress(), parent.getHash(), 0, Amount.lovelace(change));
        return parent;
    }

    private TransactionContent submitAndConfirm(byte[] signed) throws Exception {
        var raw = RawTx.of(signed);
        String hash = HexUtil.encodeHexString(raw.txId());
        var fee = raw.body(Era.Dijkstra).fee().orElseThrow();
        var service = backend.getTransactionService();
        assertThat(value(service.submitTransaction(signed))).isEqualTo(hash);
        return awaitConfirmation(hash, fee);
    }

    private TransactionContent awaitConfirmation(String hash, BigInteger fee) throws Exception {
        var service = backend.getTransactionService();
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (System.nanoTime() < deadline) {
            var result = service.getTransaction(hash);
            if (result.code() != 404) {
                var tx = value(result);
                assertThat(tx.getHash()).isEqualTo(hash);
                assertThat(tx.getBlock()).isNotBlank();
                assertThat(tx.getValidContract()).isTrue();
                assertThat(tx.getFees()).isEqualTo(fee.toString());
                log.info("Confirmed transaction {} in block {} with fee {} lovelace", hash, tx.getBlockHeight(), fee);
                return tx;
            }
            Thread.sleep(250);
        }
        throw new AssertionError("Timed out waiting for " + hash);
    }

    private void assertConfirmedChild(TransactionContent parent, SignedSubTx child) throws Exception {
        var confirmed = value(backend.getTransactionService().getTransaction(child.getTxId()));
        assertThat(confirmed.getHash()).isEqualTo(child.getTxId());
        assertThat(confirmed.getBlock()).isEqualTo(parent.getBlock());
        assertThat(confirmed.getValidContract()).isTrue();
        assertThat(confirmed.getFees()).isEqualTo("0");
        log.info("Confirmed child {} in block {}", child.getTxId(), confirmed.getBlockHeight());
    }

    private void assertOutput(String address, String hash, int index, Amount... amounts) throws Exception {
        var outputs = value(backend.getUtxoService().getUtxos(address, 10, 1));
        assertThat(outputs).singleElement().satisfies(output -> {
            assertThat(output.getTxHash()).isEqualTo(hash);
            assertThat(output.getOutputIndex()).isEqualTo(index);
            assertThat(output.getAmount()).containsExactlyInAnyOrder(amounts);
        });
    }

    private static <T> T value(Result<T> result) {
        assertThat(result.isSuccessful()).as("HTTP %s: %s", result.code(), result.getResponse()).isTrue();
        return result.getValue();
    }
}
