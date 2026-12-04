package io.github.classgraph.features;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.classgraph.ClassGraph;
import io.github.classgraph.vfs.VfsSpec;

/**
 * Tests {@link ClassGraph#setMaxEntryDecompressionSize(long)} and verifies that a single oversized deflated zip
 * entry (GHSA-vxq2-2gjm-4369 / #957) throws {@link IOException} instead of exhausting the JVM heap.
 */
public class EntryDecompressionLimitTest {
    /** Chunk size for writing large synthetic entries without holding them in memory. */
    private static final int CHUNK_SIZE = 64 * 1024;

    /**
     * Child process entry point that reproduces the GHSA-vxq2-2gjm-4369 PoC inside a constrained {@code -Xmx256m}
     * JVM and verifies every public {@link io.github.classgraph.Resource} read method throws {@link IOException}
     * rather than {@link OutOfMemoryError}.
     */
    static final class ConstrainedHeapChild {
        /**
         * Run the PoC against the jar path passed in {@code args[0]}.
         *
         * @param args
         *            command-line arguments ({@code args[0]} is the path to the bomb jar).
         * @throws Exception
         *             if an unexpected error occurs.
         */
        public static void main(final String[] args) throws Exception {
            try (var scanResult = new ClassGraph().enableClasspathEntries(args[0]).acceptPaths("/").scan()) {
                final var resources = scanResult.getAllResources();
                if (resources.size() != 1) {
                    throw new AssertionError("Expected 1 resource, found " + resources.size());
                }
                final var res = resources.get(0);

                // load()
                assertThrowsLimitIOException(res::load);
                // loadAsString()
                assertThrowsLimitIOException(res::loadAsString);
                // read()
                assertThrowsLimitIOException(() -> {
                    try (var buf = res.read()) {
                        buf.getByteBuffer();
                    }
                });
                // open()
                assertThrowsLimitIOException(() -> {
                    try (var in = res.open()) {
                        in.readAllBytes();
                    }
                });
            }
        }

        /** Action that may throw an {@link IOException}. */
        @FunctionalInterface
        private interface IOAction {
            /**
             * Execute the action.
             *
             * @throws IOException
             *             if the action fails.
             */
            void run() throws IOException;
        }

        /**
         * Assert that {@code action} throws an {@link IOException} naming {@code big.bin} and the default limit.
         *
         * @param action
         *            the action to run.
         */
        private static void assertThrowsLimitIOException(final IOAction action) {
            try {
                action.run();
            } catch (final IOException e) {
                final var msg = e.getMessage();
                if (msg == null || !msg.contains("big.bin")
                        || !msg.contains(Long.toString(VfsSpec.DEFAULT_MAX_ENTRY_DECOMPRESSION_SIZE))) {
                    throw new AssertionError("Unexpected IOException message: " + msg, e);
                }
                return;
            }
            throw new AssertionError("Expected IOException, but action succeeded");
        }
    }

    /**
     * Write a jarfile containing one deflated entry filled with {@code numBytes} zero bytes.
     *
     * @param jarFile
     *            the jarfile to write.
     * @param entryName
     *            the zip entry name.
     * @param numBytes
     *            the uncompressed entry size in bytes.
     * @throws IOException
     *             if the jarfile could not be written.
     */
    private static void writeZeroDeflatedJar(final Path jarFile, final String entryName, final long numBytes)
            throws IOException {
        final var chunk = new byte[CHUNK_SIZE];
        try (var zipOut = new ZipOutputStream(Files.newOutputStream(jarFile))) {
            zipOut.setLevel(Deflater.BEST_SPEED);
            zipOut.putNextEntry(new ZipEntry(entryName));
            var remaining = numBytes;
            while (remaining > 0L) {
                final var toWrite = (int) Math.min(remaining, chunk.length);
                zipOut.write(chunk, 0, toWrite);
                remaining -= toWrite;
            }
            zipOut.closeEntry();
        }
    }

    /**
     * Reproduces the GHSA-vxq2-2gjm-4369 PoC (512 MiB deflated entry) in a child JVM capped at {@code -Xmx256m} and
     * verifies {@code Resource.load()}, {@code loadAsString()}, {@code read()}, and {@code open()} all throw
     * {@link IOException} cleanly rather than {@link OutOfMemoryError}.
     *
     * @param tempDir
     *            a temporary directory.
     * @throws Exception
     *             if launching or running the child JVM fails.
     */
    @Test
    public void zipBombDoesNotExhaustConstrainedHeap(@TempDir final Path tempDir) throws Exception {
        final var bombJar = tempDir.resolve("bomb.jar");
        writeZeroDeflatedJar(bombJar, "big.bin", 512L * 1024 * 1024);
        assertThat(Files.size(bombJar)).isLessThan(4L * 1024 * 1024);

        final var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Xmx256m", "--enable-native-access=ALL-UNNAMED", "-cp", System.getProperty("java.class.path"),
                ConstrainedHeapChild.class.getName(), bombJar.toString()).redirectErrorStream(true).start();
        final var output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertThat(process.waitFor()).as("Child JVM output:%n%s", output).isZero();
    }

    /**
     * {@link ClassGraph#setMaxEntryDecompressionSize(long)} enforces a custom limit on {@code Resource} reads,
     * rejects non-positive limits, and allows raising the limit to read larger entries.
     *
     * @param tempDir
     *            a temporary directory.
     * @throws IOException
     *             if creating the jar or reading resources fails.
     */
    @Test
    public void classGraphSetMaxEntryDecompressionSizeIsConfigurable(@TempDir final Path tempDir)
            throws IOException {
        assertThatThrownBy(() -> new ClassGraph().setMaxEntryDecompressionSize(0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ClassGraph().setMaxEntryDecompressionSize(-10L))
                .isInstanceOf(IllegalArgumentException.class);

        final var jarFile = tempDir.resolve("entries.jar");
        final var payload = "hello-world-".repeat(10_000).getBytes(StandardCharsets.UTF_8); // 120 KB
        try (var zipOut = new ZipOutputStream(Files.newOutputStream(jarFile))) {
            zipOut.putNextEntry(new ZipEntry("data/payload.txt"));
            zipOut.write(payload);
            zipOut.closeEntry();
        }

        // Below the payload size -> throws IOException
        try (var scanResult = new ClassGraph().enableClasspathEntries(jarFile.toString())
                .setMaxEntryDecompressionSize(payload.length - 1L).scan()) {
            final var res = scanResult.getResourcesWithPath("data/payload.txt").get(0);
            assertThatThrownBy(res::load).isInstanceOf(IOException.class).hasMessageContaining("data/payload.txt");
            try (var in = res.open()) {
                assertThatThrownBy(in::readAllBytes).isInstanceOf(IOException.class)
                        .hasMessageContaining("data/payload.txt");
            }
        }

        // At the payload size -> succeeds
        try (var scanResult = new ClassGraph().enableClasspathEntries(jarFile.toString())
                .setMaxEntryDecompressionSize(payload.length).scan()) {
            final var res = scanResult.getResourcesWithPath("data/payload.txt").get(0);
            assertThat(res.load()).isEqualTo(payload);
        }

        // Disabled via Long.MAX_VALUE -> succeeds
        try (var scanResult = new ClassGraph().enableClasspathEntries(jarFile.toString())
                .setMaxEntryDecompressionSize(Long.MAX_VALUE).scan()) {
            final var res = scanResult.getResourcesWithPath("data/payload.txt").get(0);
            assertThat(res.load()).isEqualTo(payload);
        }
    }
}
