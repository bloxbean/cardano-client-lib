package com.bloxbean.cardano.client.test;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class InterpretedJvmTest {
    @Test
    void capturesMoreThanAPipeBufferBeforeExit(@TempDir Path tempDir) throws Exception {
        assertThat(InterpretedJvm.run(VerboseFixture.class, tempDir))
                .contains("start of stderr", "end of stdout");
    }

    @Test
    void reportsTheChildFailure(@TempDir Path tempDir) {
        assertThatThrownBy(() -> InterpretedJvm.run(FailingFixture.class, tempDir))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("exited with code")
                .hasMessageContaining("fixture failure");
    }

    static class VerboseFixture {
        public static void main(String[] args) throws IOException {
            System.err.write("start of stderr\n".getBytes(StandardCharsets.UTF_8));
            System.err.write(new byte[1024 * 1024]);
            System.out.write("end of stdout\n".getBytes(StandardCharsets.UTF_8));
        }
    }

    static class FailingFixture {
        public static void main(String[] args) {
            throw new AssertionError("fixture failure");
        }
    }
}
