package com.bloxbean.cardano.client.ledger.conformance;

import com.bloxbean.cardano.client.transaction.raw.LedgerDecodingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * ADR 0005's gate (D6): every Conway sample of cardano-cbor-dataset, valid and invalid, through CCL's Haskell-strict
 * reads, models and writers. The outcomes are exact, per sample: any change to any sample's line fails the gate until
 * the pinned file is updated after review (J4), and no stage may be an error (J11).
 *
 * <p>Run with {@code -PcborDataset=<checkout>/dataset}; the checkout must be {@link CborConformance#DATASET_REVISION},
 * clean (D8). Each run writes its outcomes to {@code build/cbor-conformance/}, the file to review and pin when an
 * outcome changes on purpose.</p>
 */
@EnabledIfSystemProperty(named = "cbor.dataset", matches = ".+")
class ConwayOutcomesGateTest {

    private static List<SampleOutcome> outcomes;
    private static List<String> lines;

    private static synchronized List<SampleOutcome> outcomes() throws IOException {
        if (outcomes == null) {
            outcomes = CborConformance.run(Path.of(System.getProperty("cbor.dataset")));
            lines = CborConformance.outcomesFile(outcomes);
            Path out = Path.of("build", "cbor-conformance", "outcomes-"
                    + CborConformance.DATASET_REVISION.substring(0, 8) + ".txt");
            Files.createDirectories(out.getParent());
            Files.write(out, lines);
        }
        return outcomes;
    }

    @Test
    void theNormalizationMatchesTheDatasetsVectors() {
        assertThat(CborConformance.normalizationDifferences(Path.of(System.getProperty("cbor.dataset")))).isEmpty();
    }

    @Test
    void theOutcomesAreExactlyThePinnedFile() throws IOException {
        outcomes();
        List<String> differences = CborConformance.differences(CborConformance.expectedOutcomes(), lines);
        assertThat(differences).as("outcomes that differ from the pinned file (the run's file is in "
                + "build/cbor-conformance/)").isEmpty();
    }

    /**
     * cardano-node's report, the one the node-diversity site scores cardano-node with, is in the pinned checkout
     * ({@code dataset/reports/conway/haskell-latest.json}). CCL passes or fails each sample as Haskell does, except on
     * the reviewed divergences of {@code cardano-node-divergences-<pin>.txt}; any other difference, or a divergence that
     * is gone, fails, so a change to CCL or a dataset bump that moves CCL away from Haskell, or closer, is seen.
     */
    @Test
    void matchesCardanoNodesReport() throws IOException {
        JsonNode report = new ObjectMapper().readTree(Path.of(System.getProperty("cbor.dataset"))
                .resolve("reports/conway/haskell-latest.json").toFile());
        assertThat(report.path("implementation_commit").asText()).isEqualTo(CARDANO_NODE_LEDGER);
        JsonNode results = report.path("results");

        List<SampleOutcome> all = outcomes();
        assertThat(all.stream().map(SampleOutcome::path).collect(Collectors.toSet()))
                .as("the report and the dataset have the same samples")
                .isEqualTo(iterate(results.fieldNames()));
        Set<String> divergences = all.stream()
                .filter(o -> o.passes() != results.path(o.path()).booleanValue()) // a failure is a message
                .map(SampleOutcome::path).collect(Collectors.toCollection(TreeSet::new));
        assertThat(divergences).as("samples where CCL and cardano-node differ").isEqualTo(reviewedDivergences());
    }

    /** cardano-ledger of cardano-node 11.1.3, which made the pin's Conway samples and its Conway report. */
    private static final String CARDANO_NODE_LEDGER = "048b78d2807ce9644dbe483c605625824f6be88f";

    private static Set<String> reviewedDivergences() throws IOException {
        String name = "cardano-node-divergences-" + CborConformance.DATASET_REVISION.substring(0, 8) + ".txt";
        try (InputStream in = ConwayOutcomesGateTest.class.getResourceAsStream(name)) {
            assertThat(in).as(name).isNotNull();
            return new String(in.readAllBytes(), StandardCharsets.UTF_8).lines()
                    .filter(l -> !l.isBlank() && !l.startsWith("#"))
                    .collect(Collectors.toCollection(TreeSet::new));
        }
    }

    private static Set<String> iterate(Iterator<String> names) {
        Set<String> set = new TreeSet<>();
        names.forEachRemaining(set::add);
        return set;
    }

    @Test
    void noStageIsAnError() throws IOException {
        assertThat(outcomes().stream().filter(SampleOutcome::hasError)
                .map(o -> o.line() + " " + o.detail()).collect(Collectors.toList())).isEmpty();
    }

    /**
     * The baseline at the pin (ADR 0005 section 1.2, re-pinned to {@code a5ce5c28}): what Yano reported at
     * {@code de892d95} on CCL 0.8.0-pre8, changed only by J1's corrections and Q4. 64 valid samples are missed, the
     * indefinite Allegra auxiliary data arrays; the Byron address with a wide head, a miss before, is written back as
     * Haskell's {@code Addr} writes it ({@code ByronAddress.getCanonicalBytes}). The pin's Conway samples are made with
     * the ledger of cardano-node 11.1.3, where a Praos header is a {@code RecD} record, so its indefinite-length
     * headers and header bodies are invalid, and rejected. The pinned file holds it sample by sample; this says it in
     * numbers.
     */
    @Test
    void theBaselineHolds() throws IOException {
        List<SampleOutcome> all = outcomes();
        assertThat(all).hasSize(50_644);
        assertThat(all.stream().filter(o -> !o.valid())).hasSize(39_052).allMatch(SampleOutcome::passes);
        List<String> misses = all.stream().filter(o -> !o.passes()).map(SampleOutcome::path)
                .collect(Collectors.toList());
        assertThat(misses).hasSize(64);
        assertThat(misses.stream().filter(p -> p.startsWith("auxiliary-data/valid/")
                || p.startsWith("auxiliary-data-array/valid/"))).hasSize(64);
        assertThat(misses).doesNotContain("address/manual-valid/byron-payload-array-with-a-wide-head.input.cbor");
        assertThat(all.stream().filter(o -> o.model() == SampleOutcome.Model.FAILED)).isEmpty();
        assertThat(all.stream().filter(o -> o.path().matches("header(-body)?/manual-invalid/indefinite-.*")))
                .hasSize(57).allMatch(o -> o.strict() == SampleOutcome.Strict.REJECTED
                        && o.reason() == LedgerDecodingException.Reason.INDEFINITE_RECORD);
    }
}
