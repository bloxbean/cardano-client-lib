package com.bloxbean.cardano.client.metadata.cbor;

import com.bloxbean.cardano.client.test.InterpretedJvm;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Runs {@link MetadataDepthFixtures} on a platform thread with the default stack, in a forked interpreted-only JVM and on
 * a virtual thread. No test sets {@code -Xss}.
 */
class MetadataDepthTest {

    @Test
    void onPlatformThreadWithDefaultStack() throws Throwable {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = new Thread(() -> runFixtures(failure), "metadata-depth-default-stack");
        thread.start();
        thread.join();
        rethrow(failure);
    }

    @Test
    void inForkedInterpretedJvm(@TempDir Path tempDir) throws IOException, InterruptedException {
        String output = InterpretedJvm.run(MetadataDepthFixtures.class, tempDir);
        assertThat(output).contains("ok: nested lists (100,000 levels)");
    }

    // Created reflectively so the class compiles on Java 17; the JDK 21 CI job runs it.
    @Test
    @EnabledIf("javaAtLeast21")
    void onVirtualThread() throws Throwable {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread thread = (Thread) Thread.class.getMethod("startVirtualThread", Runnable.class)
                .invoke(null, (Runnable) () -> runFixtures(failure));
        thread.join();
        rethrow(failure);
    }

    static boolean javaAtLeast21() {
        return Runtime.version().feature() >= 21;
    }

    private static void runFixtures(AtomicReference<Throwable> failure) {
        try {
            MetadataDepthFixtures.all().forEach(MetadataDepthFixtures::verify);
        } catch (Throwable t) {
            failure.set(t);
        }
    }

    private static void rethrow(AtomicReference<Throwable> failure) throws Throwable {
        if (failure.get() != null)
            throw failure.get();
    }
}
