package com.bloxbean.cardano.client.transaction.spec.conformance;

import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.stream.Collectors;

/**
 * The layout of the cardano-cbor-dataset checkout given with {@code -PcborDataset=<dataset dir>}. Since f7833369 a
 * rule's samples are in a directory with a portable name (its GENERATION.md, "Output layout"): every run of characters
 * other than ASCII letters, digits, {@code -} and {@code .} becomes one {@code -}, and none starts or ends the name, so
 * {@code transaction_body} is in {@code transaction-body} and {@code %constr<plutus_data>} in
 * {@code constr-plutus-data}. The tests name rules, and the lists name samples, by the rule's CDDL name.
 */
final class CborDataset {

    private CborDataset() {
    }

    static Path root() {
        return Path.of(System.getProperty("cbor.dataset"));
    }

    /** @return the directory of the rule's samples in the era */
    static Path rule(String era, String rule) {
        return root().resolve(era).resolve(directory(rule));
    }

    /** @return the directory name of a rule, as the dataset's {@code ruleDirectoryName} makes it */
    static String directory(String rule) {
        return Arrays.stream(rule.split("[^A-Za-z0-9.\\-]+")).filter(part -> !part.isEmpty())
                .collect(Collectors.joining("-"));
    }

    /** @return the rule among these whose samples a sample file is one of, or null */
    static String ruleOf(Collection<String> rules, Path sample) {
        String directory = sample.getParent().getParent().getFileName().toString();
        return rules.stream().filter(rule -> directory(rule).equals(directory)).findFirst().orElse(null);
    }
}
