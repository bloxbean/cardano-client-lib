package com.bloxbean.cardano.client.test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;

/** Runs a depth fixture in an interpreted JVM with the test's classpath and the default stack size. */
public final class InterpretedJvm {
    private InterpretedJvm() {
    }

    /**
     * @param fixture class with a main method that runs the depth checks
     * @param tempDir temporary directory owned by the test
     * @return combined standard output and standard error
     * @throws IOException if the JVM cannot be started or its output cannot be read
     * @throws InterruptedException if the test is interrupted while waiting for the JVM
     * @throws AssertionError if the JVM times out or exits unsuccessfully
     */
    public static String run(Class<?> fixture, Path tempDir) throws IOException, InterruptedException {
        Path java = Path.of(System.getProperty("java.home"), "bin", "java");
        Path output = Files.createTempFile(tempDir, fixture.getSimpleName(), ".log");
        // A child writing to an unread pipe can block before it exits, even on startup warnings.
        Process process = new ProcessBuilder(java.toString(), "-Xint", "-cp", System.getProperty("java.class.path"),
                fixture.getName())
                .redirectErrorStream(true)
                .redirectOutput(output.toFile())
                .start();
        try {
            if (!process.waitFor(5, TimeUnit.MINUTES))
                throw new AssertionError(fixture.getName() + " timed out after 5 minutes in -Xint mode");
        } finally {
            if (process.isAlive())
                process.destroyForcibly();
        }
        String log = Files.readString(output);
        if (process.exitValue() != 0)
            throw new AssertionError(fixture.getName() + " exited with code " + process.exitValue() + "\n" + log);
        return log;
    }
}
