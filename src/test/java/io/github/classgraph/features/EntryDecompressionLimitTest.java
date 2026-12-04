package io.github.classgraph.features;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.classgraph.ClassGraph;
import io.github.classgraph.Resource;
import io.github.classgraph.ResourceList;
import io.github.classgraph.ScanResult;
import nonapi.io.github.classgraph.fastzipfilereader.NestedJarHandler;

/**
 * Tests {@link ClassGraph#setMaxEntryDecompressionSize(long)} and verifies that a single oversized deflated zip
 * entry (GHSA-vxq2-2gjm-4369 / #957) throws {@link IOException} instead of exhausting the JVM heap.
 */
public class EntryDecompressionLimitTest {
    /** Chunk size for writing large synthetic entries without holding them in memory. */
    private static final int CHUNK_SIZE = 64 * 1024;

    /**
     * Child process entry point that reproduces the GHSA-vxq2-2gjm-4369 PoC inside a constrained {@code -Xmx256m}
     * JVM and verifies every public {@link Resource} read method throws {@link IOException} rather than
     * {@link OutOfMemoryError}.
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
            try (ScanResult scanResult = new ClassGraph().overrideClasspath(args[0]).acceptPaths("/").scan()) {
                final ResourceList resources = scanResult.getAllResources();
                if (resources.size() != 1) {
                    throw new AssertionError("Expected 1 resource, found " + resources.size());
                }
                final Resource res = resources.get(0);

                // load()
                assertThrowsLimitIOException(new IOAction() {
                    @Override
                    public void run() throws IOException {
                        res.load();
                    }
                });
                // getContentAsString()
                assertThrowsLimitIOException(new IOAction() {
                    @Override
                    public void run() throws IOException {
                        res.getContentAsString();
                    }
                });
                // read()
                assertThrowsLimitIOException(new IOAction() {
                    @Override
                    public void run() throws IOException {
                        try {
                            res.read();
                        } finally {
                            res.close();
                        }
                    }
                });
                // open()
                assertThrowsLimitIOException(new IOAction() {
                    @Override
                    public void run() throws IOException {
                        try (InputStream in = res.open()) {
                            final byte[] buf = new byte[8192];
                            while (in.read(buf) != -1) {
                                // drain stream
                            }
                        }
                    }
                });
            }
        }

        /** Action that may throw an {@link IOException}. */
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
                final String msg = e.getMessage();
                if (msg == null || !msg.contains("big.bin") || !msg
                        .contains(Long.toString(NestedJarHandler.DEFAULT_MAX_ENTRY_DECOMPRESSION_SIZE))) {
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
    private static void writeZeroDeflatedJar(final File jarFile, final String entryName, final long numBytes)
            throws IOException {
        final byte[] chunk = new byte[CHUNK_SIZE];
        try (ZipOutputStream zipOut = new ZipOutputStream(new FileOutputStream(jarFile))) {
            zipOut.setLevel(Deflater.BEST_SPEED);
            zipOut.putNextEntry(new ZipEntry(entryName));
            long remaining = numBytes;
            while (remaining > 0L) {
                final int toWrite = (int) Math.min(remaining, chunk.length);
                zipOut.write(chunk, 0, toWrite);
                remaining -= toWrite;
            }
            zipOut.closeEntry();
        }
    }

    /**
     * Read all bytes from an {@link InputStream} into a UTF-8 string (Java 8 compatible).
     *
     * @param in
     *            the input stream to read.
     * @return the UTF-8 contents of {@code in}.
     * @throws IOException
     *             if reading fails.
     */
    private static String readUtf8(final InputStream in) throws IOException {
        final ByteArrayOutputStream out = new ByteArrayOutputStream();
        final byte[] buf = new byte[4096];
        for (int n; (n = in.read(buf)) != -1;) {
            out.write(buf, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /**
     * Reproduces the GHSA-vxq2-2gjm-4369 PoC (512 MiB deflated entry) in a child JVM capped at {@code -Xmx256m} and
     * verifies {@code Resource.load()}, {@code getContentAsString()}, {@code read()}, and {@code open()} all throw
     * {@link IOException} cleanly rather than {@link OutOfMemoryError}.
     *
     * @param tempDir
     *            a temporary directory.
     * @throws Exception
     *             if launching or running the child JVM fails.
     */
    @Test
    public void zipBombDoesNotExhaustConstrainedHeap(@TempDir final Path tempDir) throws Exception {
        final File bombJar = tempDir.resolve("bomb.jar").toFile();
        writeZeroDeflatedJar(bombJar, "big.bin", 512L * 1024 * 1024);
        assertThat(bombJar.length()).isLessThan(4L * 1024 * 1024);

        final String javaExe = new File(new File(System.getProperty("java.home"), "bin"), "java").getPath();
        final Process process = new ProcessBuilder(javaExe, "-Xmx256m", "-cp", System.getProperty("java.class.path"),
                ConstrainedHeapChild.class.getName(), bombJar.getAbsolutePath()).redirectErrorStream(true).start();
        final String output;
        try (InputStream in = process.getInputStream()) {
            output = readUtf8(in);
        }
        assertThat(process.waitFor()).as("Child JVM output:%n%s", output).isZero();
    }

    /**
     * {@link ClassGraph#setMaxEntryDecompressionSize(long)} enforces a custom limit on deflated entries, leaves
     * stored entries unaffected, rejects non-positive limits, allows raising or disabling the limit, and keeps
     * nested jar opening and normal manifest parsing independent of a small per-entry limit.
     *
     * @param tempDir
     *            a temporary directory.
     * @throws IOException
     *             if creating the test jars or reading resources fails.
     */
    @Test
    public void maxEntryDecompressionSizeIsConfigurableAndScopedCorrectly(@TempDir final Path tempDir)
            throws IOException {
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() {
                new ClassGraph().setMaxEntryDecompressionSize(0L);
            }
        }).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(new ThrowingCallable() {
            @Override
            public void call() {
                new ClassGraph().setMaxEntryDecompressionSize(-10L);
            }
        }).isInstanceOf(IllegalArgumentException.class);

        final StringBuilder sb = new StringBuilder(120_000);
        for (int i = 0; i < 10_000; i++) {
            sb.append("hello-world-");
        }
        final byte[] payload = sb.toString().getBytes(StandardCharsets.UTF_8); // 120 KB

        // Build an outer jar with a deflated manifest (larger than a tiny limit), a deflated entry, a stored entry,
        // and a deflated nested jar larger than the custom per-entry limit
        final File jarFile = tempDir.resolve("entries.jar").toFile();
        final byte[] manifestBytes = ("Manifest-Version: 1.0\nCreated-By: EntryDecompressionLimitTest\n"
                + "X-Pad: " + sb.substring(0, 2000) + "\n\n").getBytes(StandardCharsets.UTF_8);

        final ByteArrayOutputStream nestedJarBytes = new ByteArrayOutputStream();
        try (ZipOutputStream nestedOut = new ZipOutputStream(nestedJarBytes)) {
            nestedOut.putNextEntry(new ZipEntry("nested/small.txt"));
            nestedOut.write("tiny".getBytes(StandardCharsets.UTF_8));
            nestedOut.closeEntry();
            nestedOut.putNextEntry(new ZipEntry("nested/big.txt"));
            nestedOut.write(payload);
            nestedOut.closeEntry();
        }
        final byte[] nestedJar = nestedJarBytes.toByteArray();

        final CRC32 storedCrc = new CRC32();
        storedCrc.update(payload);
        try (ZipOutputStream zipOut = new ZipOutputStream(new FileOutputStream(jarFile))) {
            zipOut.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
            zipOut.write(manifestBytes);
            zipOut.closeEntry();

            zipOut.putNextEntry(new ZipEntry("data/deflated.txt"));
            zipOut.write(payload);
            zipOut.closeEntry();

            final ZipEntry storedEntry = new ZipEntry("data/stored.txt");
            storedEntry.setMethod(ZipEntry.STORED);
            storedEntry.setSize(payload.length);
            storedEntry.setCompressedSize(payload.length);
            storedEntry.setCrc(storedCrc.getValue());
            zipOut.putNextEntry(storedEntry);
            zipOut.write(payload);
            zipOut.closeEntry();

            zipOut.putNextEntry(new ZipEntry("BOOT-INF/lib/inner.jar"));
            zipOut.write(nestedJar);
            zipOut.closeEntry();
        }

        // Custom limit smaller than both the payload and the manifest: jar opens, stored entry and tiny nested
        // entry load, oversized deflated entries (outer and nested) throw IOException
        final long smallLimit = 512L;
        assertThat(manifestBytes.length).isGreaterThan((int) smallLimit);
        try (ScanResult scanResult = new ClassGraph().overrideClasspath(jarFile.getAbsolutePath())
                .setMaxEntryDecompressionSize(smallLimit).scan()) {
            // Stored entry is unaffected
            final Resource stored = scanResult.getResourcesWithPath("data/stored.txt").get(0);
            assertThat(stored.load()).isEqualTo(payload);

            // Deflated outer entry exceeds limit
            final Resource deflated = scanResult.getResourcesWithPath("data/deflated.txt").get(0);
            assertThatThrownBy(new ThrowingCallable() {
                @Override
                public void call() throws Throwable {
                    deflated.load();
                }
            }).isInstanceOf(IOException.class).hasMessageContaining("data/deflated.txt");
            try (InputStream in = deflated.open()) {
                assertThatThrownBy(new ThrowingCallable() {
                    @Override
                    public void call() throws Throwable {
                        readUtf8(in);
                    }
                }).isInstanceOf(IOException.class).hasMessageContaining("data/deflated.txt");
            }

            // Nested jar opened despite its size; tiny entry inside succeeds, oversized entry throws
            final Resource nestedSmall = scanResult.getResourcesWithPath("nested/small.txt").get(0);
            assertThat(nestedSmall.getContentAsString()).isEqualTo("tiny");
            final Resource nestedBig = scanResult.getResourcesWithPath("nested/big.txt").get(0);
            assertThatThrownBy(new ThrowingCallable() {
                @Override
                public void call() throws Throwable {
                    nestedBig.load();
                }
            }).isInstanceOf(IOException.class).hasMessageContaining("nested/big.txt");
        }

        // Exact limit -> deflated entry succeeds
        try (ScanResult scanResult = new ClassGraph().overrideClasspath(jarFile.getAbsolutePath())
                .setMaxEntryDecompressionSize(payload.length).scan()) {
            assertThat(scanResult.getResourcesWithPath("data/deflated.txt").get(0).load()).isEqualTo(payload);
            assertThat(scanResult.getResourcesWithPath("nested/big.txt").get(0).load()).isEqualTo(payload);
        }

        // Limit just below payload -> throws IOException
        try (ScanResult scanResult = new ClassGraph().overrideClasspath(jarFile.getAbsolutePath())
                .setMaxEntryDecompressionSize(payload.length - 1L).scan()) {
            final Resource deflated = scanResult.getResourcesWithPath("data/deflated.txt").get(0);
            assertThatThrownBy(new ThrowingCallable() {
                @Override
                public void call() throws Throwable {
                    deflated.load();
                }
            }).isInstanceOf(IOException.class).hasMessageContaining("data/deflated.txt");
        }

        // Disabled via Long.MAX_VALUE -> succeeds
        try (ScanResult scanResult = new ClassGraph().overrideClasspath(jarFile.getAbsolutePath())
                .setMaxEntryDecompressionSize(Long.MAX_VALUE).scan()) {
            assertThat(scanResult.getResourcesWithPath("data/deflated.txt").get(0).load()).isEqualTo(payload);
        }

        // Verify an oversized deflated MANIFEST.MF bomb does not exhaust memory when opening a jar
        final File manifestBombJar = tempDir.resolve("manifest-bomb.jar").toFile();
        writeZeroDeflatedJar(manifestBombJar, "META-INF/MANIFEST.MF", 70L * 1024 * 1024);
        assertThat(Files.size(manifestBombJar.toPath())).isLessThan(1024 * 1024);
        try (ScanResult scanResult = new ClassGraph().overrideClasspath(manifestBombJar.getAbsolutePath()).scan()) {
            // The jar fails to open cleanly rather than throwing OutOfMemoryError
            assertThat(scanResult.getAllResources()).isEmpty();
        }
    }
}
