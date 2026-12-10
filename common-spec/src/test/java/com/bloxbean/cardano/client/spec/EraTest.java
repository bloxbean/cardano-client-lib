package com.bloxbean.cardano.client.spec;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class EraTest {

    @ParameterizedTest
    @CsvSource({
            "2, Shelley",
            "3, Allegra",
            "4, Mary",
            "5, Alonzo",
            "6, Alonzo",
            "7, Babbage",
            "8, Babbage",
            "9, Conway",
            "10, Conway",
            "11, Conway",
            "12, Dijkstra",
            "13, Dijkstra"
    })
    void fromProtocolVersion(int major, Era expected) {
        assertThat(Era.fromProtocolVersion(major)).isEqualTo(expected);
    }

    @Test
    void fromProtocolVersion_rejectsByronAndNegative() {
        assertThatThrownBy(() -> Era.fromProtocolVersion(0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Era.fromProtocolVersion(1)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> Era.fromProtocolVersion(-1)).isInstanceOf(IllegalArgumentException.class);
    }
}
