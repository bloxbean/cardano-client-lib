package com.bloxbean.cardano.client.quicktx;

import com.bloxbean.cardano.client.account.Account;
import com.bloxbean.cardano.client.address.AddressProvider;
import com.bloxbean.cardano.client.api.UtxoSupplier;
import com.bloxbean.cardano.client.api.common.OrderEnum;
import com.bloxbean.cardano.client.api.model.Amount;
import com.bloxbean.cardano.client.api.model.ProtocolParams;
import com.bloxbean.cardano.client.api.model.Utxo;
import com.bloxbean.cardano.client.common.model.Networks;
import com.bloxbean.cardano.client.function.exception.TxBuildException;
import com.bloxbean.cardano.client.plutus.spec.ConstrPlutusData;
import com.bloxbean.cardano.client.plutus.spec.PlutusV3Script;
import com.bloxbean.cardano.client.plutus.spec.PlutusV4Script;
import com.bloxbean.cardano.client.plutus.spec.RedeemerTag;
import com.bloxbean.cardano.client.quicktx.serialization.SignedSubTxRef;
import com.bloxbean.cardano.client.quicktx.serialization.TxPlan;
import com.bloxbean.cardano.client.quicktx.serialization.TxPlanCodec;
import com.bloxbean.cardano.client.quicktx.signing.DefaultSignerRegistry;
import com.bloxbean.cardano.client.spec.Era;
import com.bloxbean.cardano.client.transaction.TransactionSigner;
import com.bloxbean.cardano.client.transaction.raw.RawTx;
import com.bloxbean.cardano.client.transaction.spec.Asset;
import com.bloxbean.cardano.client.transaction.spec.SignedSubTx;
import com.bloxbean.cardano.client.util.HexUtil;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static com.bloxbean.cardano.client.function.helper.SignerProviders.subSignerFrom;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BatchContextTest {
    private static final String WORDS = "abandon ".repeat(11) + "about";
    private static final Account ALICE = Account.createFromMnemonic(Networks.preprod(), WORDS);
    private static final Account BOB = Account.createFromMnemonic(Networks.preprod(), WORDS, 0, 1);
    private static final String UNIT = "ca".repeat(28) + "ff";
    private final ProtocolParams params = ProtocolParams.builder().protocolMajorVer(12)
            .minFeeA(44).minFeeB(155381).maxTxSize(16384).coinsPerUtxoSize("4310").maxValSize("5000")
            .refScriptCostStride(4).refScriptCostMultiplier(BigDecimal.valueOf(2))
            .minFeeRefScriptCostPerByte(BigDecimal.TEN).build();
    private final Utxo payment = utxo("ab", ALICE, Amount.ada(15), Amount.asset(UNIT, 9));
    private final Utxo sponsor = utxo("cd", BOB, Amount.ada(5), Amount.asset(UNIT, 3));
    private final List<Utxo> live = new ArrayList<>(List.of(payment, sponsor));
    private final List<Utxo> history = new ArrayList<>(live);
    private final PlutusV3Script script = PlutusV3Script.builder().cborHex("43010203").build();
    private int sponsorReads;
    private boolean stale;
    private boolean incomplete;
    private final UtxoSupplier supplier = new UtxoSupplier() {
        @Override
        public List<Utxo> getPage(String address, Integer count, Integer page, OrderEnum order) {
            if (incomplete)
                return null;
            if (address.equals(BOB.baseAddress()) && ++sponsorReads > 1 && stale)
                return List.of();
            // One item per page, even when the requested page size is larger.
            return live.stream().filter(u -> u.getAddress().equals(address)).skip(page).limit(1).toList();
        }

        @Override
        public Optional<Utxo> getTxOutput(String hash, int index) {
            return history.stream().filter(u -> u.getTxHash().equals(hash) && u.getOutputIndex() == index).findFirst();
        }
    };
    private final QuickTxBuilder builder = new QuickTxBuilder(supplier, () -> params, hash -> Optional.of(script), null);

    private static Utxo utxo(String id, Account account, Amount... amounts) {
        return Utxo.builder().address(account.baseAddress()).txHash(id.repeat(32))
                .outputIndex(0).amount(List.of(amounts)).build();
    }

    private SignedSubTx child(Utxo input, long end) {
        var tx = new Tx().from(ALICE.baseAddress()).collectFrom(List.of(input))
                .payToAddress(BOB.baseAddress(), Amount.ada(10));
        return builder.composeSubTx(tx).validFrom(10).validTo(end).withSigner(subSignerFrom(ALICE)).buildAndSign();
    }

    private BatchContext batch(SignedSubTx... children) {
        return authorize(builder.composeBatch(children));
    }

    private BatchContext authorize(BatchContext context) {
        return context.feePayer(BOB.baseAddress()).currentSlot(20).maxFee(Amount.ada(1)).withSigner(subSignerFrom(BOB));
    }

    @Test
    void parentSpendingRequiresTheApprovedInputValidatorRedeemerAndBudget() throws Exception {
        var child = child(payment, 100);
        var validator = PlutusV4Script.builder().cborHex("46450102002499").build();
        var escrow = fund("ef", ALICE, Amount.ada(6));
        escrow.setAddress(AddressProvider.getEntAddress(validator, Networks.preprod()).toBech32());
        escrow.setInlineDatum(ConstrPlutusData.of(0).serializeToHex());
        fund("bc", BOB, Amount.ada(2));
        var claim = new Tx().collectFrom(escrow, ConstrPlutusData.of(0)).attachSpendingValidator(validator)
                .withChangeAddress(CHARLIE.baseAddress());
        var plan = TxPlan.nestedTransaction(SignedSubTxRef.of("store://child", child))
                .addTransaction(claim).scriptBudget(100_000, 10_000_000);
        var batch = authorize(builder.composeBatch(TxPlan.from(plan.toYaml()), ref -> child.toCbor()))
                .maxCollateral(Amount.ada(2)).withEvaluator(bytes ->
                        List.of(new BatchEvaluator.Usage(null, RedeemerTag.Spend, 1, 100_000, 10_000_000)));
        assertThatThrownBy(batch::buildAndSign).hasMessageContaining("local approval");
        var other = new Tx().collectFrom(escrow, ConstrPlutusData.of(1)).attachSpendingValidator(validator)
                .withChangeAddress(CHARLIE.baseAddress());
        assertThatThrownBy(() -> batch.parent(other, 100_000, 10_000_000).buildAndSign()).hasMessageContaining("differs");
        assertThatThrownBy(() -> batch.parent(claim, 99_999, 10_000_000).buildAndSign()).hasMessageContaining("differs");
        params.setMaxTxExMem("99999");
        params.setMaxTxExSteps("10000000");
        batch.parent(claim, 100_000, 10_000_000);
        assertThatThrownBy(batch::buildAndSign).hasMessageContaining("aggregate execution budget");
        params.setMaxTxExMem("100000");
        params.setPriceMem(BigDecimal.valueOf(0.05));
        params.setPriceStep(BigDecimal.valueOf(0.0001));
        params.setCollateralPercent(BigDecimal.valueOf(150));
        params.setMaxCollateralInputs(3);
        params.setCostModelsRaw(new LinkedHashMap<>(Map.of("PlutusV4", Collections.nCopies(369, 0L))));
        var signed = batch.buildAndSign();
        var body = RawTx.of(signed);
        assertThat(body.outputs().get(0).addressBytes().orElseThrow()).isEqualTo(CHARLIE.getBaseAddress().getBytes());
        assertThat(body.redeemers()).singleElement().satisfies(r -> assertThat(r.index()).isEqualTo(1));
        batch.verifyForResubmission(signed);
        escrow.setInlineDatum(null);
        assertThatThrownBy(batch::buildAndSign).hasMessageContaining("validator and inline datum");
        escrow.setInlineDatum(ConstrPlutusData.of(0).serializeToHex());
        escrow.setAddress(ALICE.baseAddress());
        assertThatThrownBy(batch::buildAndSign).hasMessageContaining("validator and inline datum");
    }

    @Test
    void parentPolicyAndBudgetMustMatchLocalApprovalBeforeEvaluation() {
        var signed = child(payment, 100);
        var asset = new Asset("Claim", BigInteger.ONE);
        var mint = new Tx().mintAsset(script, asset, ConstrPlutusData.of(0));
        var plan = TxPlan.nestedTransaction(SignedSubTxRef.of("store://child", signed))
                .addTransaction(mint).scriptBudget(100_000, 10_000_000);
        var batch = authorize(builder.composeBatch(TxPlan.from(plan.toYaml()), ref -> signed.toCbor()));
        assertThatThrownBy(batch::buildAndSign).hasMessageContaining("local approval");
        assertThatThrownBy(() -> batch.parent(mint, 100_001, 10_000_000).buildAndSign()).hasMessageContaining("differs");
        asset.setValue(BigInteger.TWO);
        assertThatThrownBy(() -> batch.parent(mint, 100_000, 10_000_000).buildAndSign()).hasMessageContaining("differs");
        assertThatThrownBy(() -> batch.parent(mint)).hasMessageContaining("budget");
    }

    @Test
    void exactBytesArePricedAndOrderedWithOnlySponsorChange() {
        var other = utxo("ef", ALICE, Amount.ada(12));
        live.add(other);
        history.add(other);
        var first = child(other, 150);
        var second = child(payment, 100);
        byte[] signed = batch(first, second).buildAndSign();
        RawTx raw = RawTx.of(signed);
        var body = raw.body(Era.Dijkstra);
        assertThat(body.ttl()).hasValue(100);
        assertThat(body.validityStart()).hasValue(10);
        assertThat(body.inputs()).hasSize(1);
        assertThat(HexUtil.encodeHexString(body.inputs().get(0).transactionId())).isEqualTo(sponsor.getTxHash());
        assertThat(body.subTransactions()).hasSize(2);
        assertThat(body.subTransactions().get(0).span().bytes()).isEqualTo(first.toCbor());
        assertThat(body.subTransactions().get(1).span().bytes()).isEqualTo(second.toCbor());
        assertThat(raw.vkeyWitnesses()).hasSize(1);
        var fee = body.fee().orElseThrow();
        assertThat(fee).isEqualTo(155381 + 44 * signed.length);
        assertThat(raw.outputs()).hasSize(1);
        var change = raw.outputs().get(0);
        assertThat(change.addressBytes().orElseThrow()).isEqualTo(BOB.getBaseAddress().getBytes());
        assertThat(change.amount().orElseThrow().coin().add(fee)).isEqualTo(5_000_000);
        assertThat(change.amount().orElseThrow().multiAssets().get(0).assets().get(0).quantity()).isEqualTo(3);
    }

    @Test
    void javaYamlAndCodecPinBothHashesAndCannotAuthorizeSpending() {
        var signed = child(payment, 100);
        var plan = TxPlan.nestedTransaction(SignedSubTxRef.of("store://alice", signed))
                .feePayerRef("account://sponsor").maxFee(BigInteger.valueOf(500000));
        var registry = new DefaultSignerRegistry().addAccount("account://sponsor", BOB);
        var expected = batch(signed).buildAndSign();
        var codec = TxPlanCodec.builder().build();
        assertThat(plan.toYaml()).contains("mode: nested_transaction", "signed_ref: store://alice", "max_fee: 500000");
        for (var copy : List.of(plan, TxPlan.from(plan.toYaml()), codec.copy(plan), codec.fromYaml(codec.toYaml(plan)))) {
            var context = builder.composeBatch(copy, ref -> signed.toCbor()).withSignerRegistry(registry);
            assertThatThrownBy(context::buildAndSign).hasMessageContaining("local");
            assertThat(authorize(context).buildAndSign()).isEqualTo(expected);
            assertThatThrownBy(() -> builder.compose(copy)).hasMessageContaining("composeBatch");
        }
        byte[] substituted = TransactionSigner.INSTANCE.sign(signed.toCbor(), BOB.hdKeyPair());
        assertThatThrownBy(() -> builder.composeBatch(plan, ref -> substituted)).hasMessageContaining("CBOR hash");
        assertThatThrownBy(() -> TxPlan.from(plan.toYaml().replace("500000", "1.5"))).hasMessageContaining("max_fee");
        assertThatThrownBy(() -> TxPlan.from(plan.toYaml().replace("mode: nested_transaction", "")))
                .hasMessageContaining("mode");
        plan.maxFee(BigInteger.ONE);
        assertThatThrownBy(() -> authorize(builder.composeBatch(plan, ref -> signed.toCbor()))
                .withSignerRegistry(registry).buildAndSign()).hasMessageContaining("maxFee");
    }

    @Test
    void signedReferencesCannotLoseTheirModeOrBeReboundByTemplates() {
        var signed = child(payment, 100);
        var yaml = TxPlan.nestedTransaction(SignedSubTxRef.of("store://a", signed)).toYaml();
        assertThatThrownBy(() -> TxPlan.getTxs(yaml.replace("mode: nested_transaction", "")))
                .hasMessageContaining("mode");
        var template = yaml.replace("store://a", "${order}");
        assertThatThrownBy(() -> TxPlan.from(template)).hasMessageContaining("literal");
        assertThatThrownBy(() -> TxPlanCodec.builder().build().fromYaml(template)).hasMessageContaining("literal");
    }

    @Test
    void failsBeforeSigningWhenPayerLimitEraOrSizeIsInvalid() {
        var signed = child(payment, 100);
        var ctx = batch(signed).withSigner(bytes -> { throw new AssertionError("Signer invoked"); });
        var plan = TxPlan.nestedTransaction(SignedSubTxRef.of("a", signed)).feePayer(ALICE.baseAddress());
        assertThatThrownBy(() -> authorize(builder.composeBatch(plan, ref -> signed.toCbor())).buildAndSign())
                .hasMessageContaining("authorization");
        assertThatThrownBy(() -> ctx.maxFee(Amount.lovelace(BigInteger.ONE)).buildAndSign()).hasMessageContaining("maxFee");
        ctx.maxFee(Amount.ada(1));
        params.setProtocolMajorVer(11);
        assertThatThrownBy(ctx::buildAndSign).hasMessageContaining("Dijkstra");
        params.setProtocolMajorVer(12);
        params.setMaxTxSize(150);
        assertThatThrownBy(ctx::buildAndSign).hasMessageContaining("size");
    }

    @Test
    void replayRequiresTheSameAuthorizationAndFreshInputsButNoNewSignature() {
        var signed = child(payment, 100);
        var bytes = batch(signed).buildAndSign();
        var local = builder.composeBatch(signed).feePayer(BOB.baseAddress()).maxFee(Amount.ada(1)).currentSlot(30);
        local.verifyForResubmission(bytes);
        assertThatThrownBy(() -> local.currentSlot(100).verifyForResubmission(bytes)).hasMessageContaining("validity");
        assertThatThrownBy(() -> local.currentSlot(50).maxFee(Amount.lovelace(BigInteger.ONE)).verifyForResubmission(bytes))
                .hasMessageContaining("maxFee");
        local.maxFee(Amount.ada(1));
        var altered = bytes.clone();
        altered[altered.length - 3] ^= 1;
        assertThatThrownBy(() -> local.verifyForResubmission(altered)).isInstanceOf(RuntimeException.class);
        live.remove(payment);
        assertThatThrownBy(() -> local.verifyForResubmission(bytes)).hasMessageContaining("Spent");
    }

    @Test
    void anUnboundedSeriesOfDistinctPagesCannotKeepAnInputLookupRunning() {
        var signed = child(payment, 100);
        live.clear();
        for (int i = 0; i < 101; i++)
            live.add(utxo("%02x".formatted(i), ALICE, Amount.ada(2)));
        live.add(payment);
        assertThatThrownBy(() -> batch(signed).buildAndSign()).hasMessageContaining("page limit");
    }

    @Test
    void detectsMissingSpentUnknownAndStaleInputs() {
        var signed = child(payment, 100);
        var ctx = batch(signed).withSigner(bytes -> { throw new AssertionError("Signer invoked"); });
        incomplete = true;
        assertThatThrownBy(ctx::buildAndSign).hasMessageContaining("Unknown");
        incomplete = false;
        live.remove(payment);
        assertThatThrownBy(ctx::buildAndSign).hasMessageContaining("Spent");
        history.remove(payment);
        assertThatThrownBy(ctx::buildAndSign).hasMessageContaining("Missing");
        live.add(payment);
        history.add(payment);
        stale = true;
        assertThatThrownBy(ctx::buildAndSign).hasMessageContaining("Spent");
    }

    @Test
    void comparesInlineDatumBytesEvenWhenOnlyOneEndpointProvidesTheDerivedHash() {
        var signed = child(payment, 100);
        var current = utxo("ab", ALICE, Amount.ada(15), Amount.asset(UNIT, 9));
        live.set(0, current);
        payment.setInlineDatum("d87980");
        current.setInlineDatum("d87980");
        current.setDataHash("923918e403bf43c34b4ef6b48eb2ee04babed17320d8d1b9ff9ad086e86f44ec");
        assertThat(batch(signed).analyzeBalance().aggregate()).isEqualTo(SubTxDelta.ZERO);
        current.setInlineDatum("d87a80");
        assertThatThrownBy(() -> batch(signed).analyzeBalance()).hasMessageContaining("datum");
        payment.setInlineDatum(null);
        current.setInlineDatum(null);
        assertThatThrownBy(() -> batch(signed).analyzeBalance()).hasMessageContaining("datum");
    }

    @Test
    void checksEachChildBalanceOwnershipAndValidity() {
        var first = child(payment, 100);
        var second = child(payment, 101);
        assertThatThrownBy(() -> batch(first, first)).hasMessageContaining("Duplicate");
        assertThatThrownBy(() -> batch(first, second).buildAndSign()).hasMessageContaining("Conflicting");
        assertThatThrownBy(() -> batch(first).currentSlot(100).buildAndSign()).hasMessageContaining("validity");
        assertThatThrownBy(() -> batch(first).currentSlot(9).buildAndSign()).hasMessageContaining("validity");
        payment.setAddress(BOB.baseAddress());
        assertThatThrownBy(() -> batch(first).buildAndSign()).hasMessageContaining("witness");
        payment.setAddress(ALICE.baseAddress());
        payment.setAmount(List.of(Amount.ada(15), Amount.asset(UNIT, 8)));
        assertThatThrownBy(() -> batch(first).buildAndSign()).hasMessageContaining("Unbalanced");
    }

    @Test
    void countsIdenticalReferenceScriptsOnBothSpendsAndAppliesTiersOnce() throws Exception {
        payment.setReferenceScriptHash(script.getPolicyId());
        sponsor.setReferenceScriptHash(script.getPolicyId());
        var signed = child(payment, 100);
        assertThatThrownBy(() -> batch(signed).buildAndSign()).hasMessageContaining("maxRefScriptSizePerTx");
        assertThatThrownBy(() -> batch(signed).maxRefScriptSizePerTx(5).buildAndSign())
                .hasMessageContaining("maxRefScriptSizePerTx");
        var bytes = batch(signed).maxRefScriptSizePerTx(6).buildAndSign();
        var fee = RawTx.of(bytes).body(Era.Dijkstra).fee().orElseThrow();
        assertThat(fee).isEqualTo(155381 + 44 * bytes.length + 4 * 10 + 2 * 20);
        assertThatThrownBy(() -> batch(signed).maxRefScriptSizePerTx(6)
                .maxFee(Amount.lovelace(fee.subtract(BigInteger.ONE))).buildAndSign())
                .hasMessageContaining("maxFee");
        var noScripts = new QuickTxBuilder(supplier, () -> params, null);
        assertThatThrownBy(() -> authorize(noScripts.composeBatch(signed)).buildAndSign()).hasMessageContaining("script");
        payment.setReferenceScriptHash("00".repeat(28));
        assertThatThrownBy(() -> batch(signed).buildAndSign()).hasMessageContaining("hash mismatch");
    }

    @Test
    void excludesChildSpendsForAutomaticAndExplicitSponsorInputs() {
        var signed = child(payment, 100);
        var additional = utxo("de", ALICE, Amount.ada(3));
        live.add(additional);
        byte[] bytes = batch(signed).feePayer(ALICE.baseAddress()).withSigner(subSignerFrom(ALICE)).buildAndSign();
        var input = RawTx.of(bytes).body(Era.Dijkstra).inputs().get(0);
        assertThat(HexUtil.encodeHexString(input.transactionId())).isEqualTo(additional.getTxHash());
        var plan = TxPlan.nestedTransaction(SignedSubTxRef.of("a", signed))
                .addTransaction(new Tx().collectFrom(List.of(payment)));
        assertThatThrownBy(() -> authorize(builder.composeBatch(plan, ref -> signed.toCbor()))
                .feePayer(ALICE.baseAddress()).withSigner(subSignerFrom(ALICE)).buildAndSign())
                .hasMessageContaining("Conflicting");
    }

    @Test
    void exactFeeNeedsNoChangeAndDustCannotBeDonated() {
        params.setMinFeeA(0);
        var fee = BigInteger.valueOf(params.getMinFeeB());
        sponsor.setAmount(List.of(Amount.lovelace(fee)));
        var signed = child(payment, 100);
        var exact = RawTx.of(batch(signed).maxFee(Amount.lovelace(fee)).buildAndSign());
        assertThat(exact.outputs()).isEmpty();
        assertThat(exact.body(Era.Dijkstra).inputs()).hasSize(1);

        sponsor.setAmount(List.of(Amount.lovelace(fee.add(BigInteger.ONE))));
        var fixed = TxPlan.nestedTransaction(SignedSubTxRef.of("a", signed))
                .addTransaction(new Tx().collectFrom(List.of(sponsor)));
        assertThatThrownBy(() -> authorize(builder.composeBatch(fixed, ref -> signed.toCbor())).buildAndSign())
                .hasMessageContaining("minimum change");
        live.add(utxo("ff", BOB, Amount.ada(2)));
        var toppedUp = RawTx.of(batch(signed).buildAndSign());
        assertThat(toppedUp.body(Era.Dijkstra).inputs()).hasSize(2);
        assertThat(toppedUp.body(Era.Dijkstra).fee()).hasValue(fee);
        assertThat(toppedUp.outputs().get(0).amount().orElseThrow().coin()).isEqualTo(2_000_001);
    }

    @Test
    void rejectsChainingAndUnsupportedSponsorPayments() {
        var first = child(payment, 100);
        var predicted = utxo("00", ALICE, Amount.ada(15));
        predicted.setTxHash(first.getTxId());
        history.add(predicted);
        var chained = child(predicted, 101);
        assertThatThrownBy(() -> batch(first, chained).buildAndSign()).hasMessageContaining("same batch");
        var extra = TxPlan.nestedTransaction(SignedSubTxRef.of("a", first))
                .addTransaction(new Tx().payToAddress(ALICE.baseAddress(), Amount.ada(3)));
        assertThatThrownBy(() -> builder.composeBatch(extra, ref -> first.toCbor())).hasMessageContaining("collect_from");
    }

    @Test
    void checksTheActualNetworkAndProtocolOutputLimits() {
        var signed = child(payment, 100);
        var mainnet = Account.createFromMnemonic(Networks.mainnet(), WORDS);
        assertThatThrownBy(() -> batch(signed).feePayer(mainnet.baseAddress()).buildAndSign())
                .hasMessageContaining("network");
        params.setMaxValSize("1");
        assertThatThrownBy(() -> batch(signed).buildAndSign()).hasMessageContaining("value size");
        params.setMaxValSize("5000");
        params.setCoinsPerUtxoSize("200000");
        assertThatThrownBy(() -> batch(signed).buildAndSign()).hasMessageContaining("minimum ADA");
    }

    @Test
    void refusesWrongSignerAndMutationOfFrozenParent() {
        var signed = child(payment, 100);
        assertThatThrownBy(() -> batch(signed).withSigner(subSignerFrom(ALICE)).buildAndSign())
                .isInstanceOf(TxBuildException.class).hasMessageContaining("signature");
        assertThatThrownBy(() -> batch(signed).withSigner(bytes -> {
            var fee = RawTx.of(bytes).bodyField(2).orElseThrow();
            bytes[fee.offset() + fee.length() - 1] ^= 1;
            return subSignerFrom(BOB).apply(bytes);
        }).buildAndSign()).hasMessageContaining("changed frozen batch");
    }

    private static final Account CHARLIE = Account.createFromMnemonic(Networks.preprod(), WORDS, 0, 2);
    private static final Account DAVID = Account.createFromMnemonic(Networks.preprod(), WORDS, 0, 3);
    private static final String ABC = "bb".repeat(28) + "11";

    private Utxo fund(String hash, Account account, Amount... amounts) {
        var utxo = utxo(hash, account, amounts);
        live.add(utxo);
        history.add(utxo);
        return utxo;
    }

    private SignedSubTx sell() {
        payment.setAmount(List.of(Amount.ada(5), Amount.asset(UNIT, 150)));
        return builder.composeSubTx(new Tx().from(ALICE.baseAddress()))
                .offer(Amount.asset(UNIT, 100)).request(Amount.ada(20))
                .validTo(100).withSigner(subSignerFrom(ALICE)).buildAndSign();
    }

    @Test
    void automaticAndExactOrdersAgreeAcrossJavaYamlAndSignedImport() {
        var seller = sell();
        var delta = SubTxDelta.ZERO.offer(Amount.asset(UNIT, 100)).request(Amount.ada(20));
        var plan = TxPlan.subTransaction(new Tx().from(ALICE.baseAddress()))
                .offer(Amount.asset(UNIT, 100)).request(Amount.ada(20)).validTo(100);
        var codec = TxPlanCodec.builder().build();
        for (var copy : List.of(plan, TxPlan.from(plan.toYaml()), codec.copy(plan), codec.fromYaml(codec.toYaml(plan)))) {
            assertThat(builder.composeSubTx(copy).withSigner(subSignerFrom(ALICE)).buildAndSign().toCbor())
                    .isEqualTo(seller.toCbor());
        }
        var exact = new Tx().collectFrom(List.of(payment)).payToAddress(ALICE.baseAddress(),
                List.of(Amount.ada(25), Amount.asset(UNIT, 50)));
        var exactPlan = TxPlan.subTransaction(exact).validTo(100).exact();
        var prepared = builder.composeSubTx(TxPlan.from(exactPlan.toYaml())).prepareExact();
        assertThat(prepared.analyzeBalance()).isEqualTo(delta);
        assertThat(prepared.getTxId()).isEqualTo(seller.getTxId());
        prepared.toCbor()[0] = 0;
        assertThatThrownBy(() -> prepared.sign(bytes -> { throw new AssertionError(); }))
                .hasMessageContaining("approved delta");
        assertThatThrownBy(() -> prepared.sign(bytes -> { throw new AssertionError(); },
                delta.offer(Amount.asset(ABC, 1)))).hasMessageContaining("approved delta");
        var signed = prepared.sign(subSignerFrom(ALICE), delta);
        assertThat(signed.toCbor()).isEqualTo(seller.toCbor());
        assertThat(signed.getValidTo()).hasValue(100);
        assertThat(signed.getInputs()).hasSize(1);
        assertThatThrownBy(() -> builder.composeSubTx(exactPlan).withSigner(subSignerFrom(ALICE)).buildAndSign())
                .hasMessageContaining("prepareExact");
        var imported = SignedSubTx.fromCbor(signed.toCbor());
        assertThat(batch(imported).analyzeBalance().aggregate()).isEqualTo(delta);
        assertThatThrownBy(() -> batch(imported).buildAndSign()).hasMessageContaining("Unbalanced");
    }

    @Test
    void twoAndThreeWayExchangesConserveEachAsset() {
        var seller = sell();
        fund("dd", CHARLIE, Amount.ada(25));
        var buyer = builder.composeSubTx(new Tx().from(CHARLIE.baseAddress()))
                .offer(Amount.ada(20)).request(Amount.asset(UNIT, 100)).validTo(110)
                .withSigner(subSignerFrom(CHARLIE)).buildAndSign();
        var matched = batch(seller, buyer);
        assertThat(matched.analyzeBalance().aggregate()).isEqualTo(SubTxDelta.ZERO);
        assertThat(matched.analyzeBalance().validTo()).isEqualTo(100);
        assertThat(RawTx.of(matched.buildAndSign()).body(Era.Dijkstra).subTransactions()).hasSize(2);

        var second = builder.composeSubTx(new Tx().from(CHARLIE.baseAddress())).offer(Amount.ada(20))
                .request(Amount.asset(ABC, 50)).validTo(120).withSigner(subSignerFrom(CHARLIE)).buildAndSign();
        fund("ee", DAVID, Amount.ada(5), Amount.asset(ABC, 50));
        var third = builder.composeSubTx(new Tx().from(DAVID.baseAddress())).offer(Amount.asset(ABC, 50))
                .request(Amount.asset(UNIT, 100)).validTo(90).withSigner(subSignerFrom(DAVID)).buildAndSign();
        assertThatThrownBy(() -> batch(seller, second).buildAndSign()).hasMessageContaining("Unbalanced");
        var result = RawTx.of(batch(seller, second, third).buildAndSign()).body(Era.Dijkstra);
        assertThat(result.ttl()).hasValue(90);
        assertThat(result.subTransactions()).hasSize(3);
    }

    @Test
    void requestOnlyStillSpendsAndSelfPaymentDoesNotDoubleCount() {
        payment.setAmount(List.of(Amount.ada(5), Amount.asset(UNIT, 150), Amount.asset(ABC, 7)));
        var request = builder.composeSubTx(new Tx().from(ALICE.baseAddress())).request(Amount.ada(2))
                .validTo(80).withSigner(subSignerFrom(ALICE)).buildAndSign();
        assertThat(request.getInputs()).hasSize(1);
        assertThat(batch(request).analyzeBalance().aggregate()).isEqualTo(SubTxDelta.ZERO.request(Amount.ada(2)));
        var sale = builder.composeSubTx(new Tx().from(ALICE.baseAddress()).payToAddress(ALICE.baseAddress(), Amount.ada(20)))
                .offer(Amount.asset(UNIT, 100)).request(Amount.ada(20))
                .validTo(100).withSigner(subSignerFrom(ALICE)).buildAndSign();
        var outputs = RawTx.of(sale.toCbor()).outputs();
        assertThat(outputs).hasSize(2);
        assertThat(outputs.get(1).amount().orElseThrow().coin()).isEqualTo(5_000_000);
        assertThat(outputs.get(1).amount().orElseThrow().multiAssets()).hasSize(2);
        assertThat(batch(sale).analyzeBalance().aggregate())
                .isEqualTo(SubTxDelta.ZERO.offer(Amount.asset(UNIT, 100)).request(Amount.ada(20)));
    }

    @Test
    void neverSilentlyApproveForgottenChangeMissingExpiryOrInvalidExactOutputs() {
        var forgotten = new Tx().collectFrom(List.of(payment)).payToAddress(ALICE.baseAddress(), Amount.ada(5));
        assertThatThrownBy(() -> builder.composeSubTx(forgotten).prepareExact()).hasMessageContaining("validTo");
        var prepared = builder.composeSubTx(forgotten).validTo(100).prepareExact();
        assertThatThrownBy(() -> prepared.sign(bytes -> { throw new AssertionError(); }, SubTxDelta.ZERO.offer(Amount.ada(10))))
                .hasMessageContaining("approved delta");
        var dust = new Tx().collectFrom(List.of(payment)).payToAddress(ALICE.baseAddress(), Amount.lovelace(BigInteger.ONE));
        assertThatThrownBy(() -> builder.composeSubTx(dust).validTo(100).prepareExact()).hasMessageContaining("minimum ADA");
        assertThatThrownBy(() -> builder.composeSubTx(new Tx().from(ALICE.baseAddress())).offer(Amount.ada(1))
                .withSigner(bytes -> { throw new AssertionError(); }).buildAndSign()).hasMessageContaining("validTo");
        assertThatThrownBy(() -> builder.composeSubTx(forgotten).offer(Amount.ada(1)).prepareExact())
                .hasMessageContaining("Exact mode");
        assertThatThrownBy(() -> TxPlan.from("balance: {exact: true}")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TxPlan.subTransaction(forgotten).offer(Amount.asset(UNIT, 1))
                .request(Amount.asset(UNIT.toUpperCase(), 1))).hasMessageContaining("one positive");
    }

    @Test
    void settlementApprovesExactDeltaAndDestinationsSeparatelyFromFeesAndPlan() {
        var seller = sell();
        sponsor.setAmount(List.of(Amount.ada(50), Amount.asset(UNIT, 3)));
        var exchange = SubTxDelta.ZERO.offer(Amount.ada(20)).request(Amount.asset(UNIT, 100));
        var route = new Tx().from(BOB.baseAddress()).withChangeAddress(CHARLIE.baseAddress())
                .payToAddress(BOB.baseAddress(), Amount.ada(5));
        var plan = TxPlan.nestedTransaction(SignedSubTxRef.of("store://order", seller))
                .settle(exchange).addTransaction(route);
        var yaml = TxPlan.from(plan.toYaml());
        var pending = authorize(builder.composeBatch(yaml, ref -> seller.toCbor()));
        assertThatThrownBy(pending::buildAndSign).hasMessageContaining("settlement");
        assertThatThrownBy(() -> pending.settle(exchange).buildAndSign()).hasMessageContaining("approval");
        assertThatThrownBy(() -> pending.parent(new Tx().from(BOB.baseAddress())).buildAndSign())
                .hasMessageContaining("locally approved");
        var signed = pending.parent(route).buildAndSign();
        assertThat(signed).isEqualTo(batch(seller).parent(route).settle(exchange).buildAndSign());
        var raw = RawTx.of(signed);
        assertThat(raw.outputs()).hasSize(2);
        assertThat(raw.outputs().get(0).amount().orElseThrow().coin()).isEqualTo(5_000_000);
        var change = raw.outputs().get(1);
        assertThat(change.addressBytes().orElseThrow()).isEqualTo(CHARLIE.getBaseAddress().getBytes());
        assertThat(change.amount().orElseThrow().coin().add(raw.body(Era.Dijkstra).fee().orElseThrow())).isEqualTo(25_000_000);
        assertThat(change.amount().orElseThrow().multiAssets().get(0).assets().get(0).quantity()).isEqualTo(103);
        var wrong = SubTxDelta.ZERO.offer(Amount.lovelace(BigInteger.valueOf(20_000_001))).request(Amount.asset(UNIT, 100));
        assertThatThrownBy(() -> batch(seller).settle(wrong).withSigner(bytes -> { throw new AssertionError(); })
                .buildAndSign()).hasMessageContaining("settlement");
    }
}
