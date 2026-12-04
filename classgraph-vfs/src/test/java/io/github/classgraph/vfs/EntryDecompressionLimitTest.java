package io.github.classgraph.vfs;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.zip.CRC32;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.github.classgraph.vfs.reader.RandomAccessOrSequentialReader;

/**
 * Tests {@link VfsSpec#setMaxEntryDecompressionSize(long)} across all entry reading paths (streaming, loading into
 * a byte array, reading into a {@link CloseableByteBuffer}, {@link RandomAccessOrSequentialReader}, and
 * {@link VfsFileSystem} / {@link FileChannel}).
 */
public class EntryDecompressionLimitTest {
    /** Chunk size for writing large synthetic entries without holding them in memory. */
    private static final int CHUNK_SIZE = 64 * 1024;

    /** Central directory file header signature. */
    private static final int CEN_SIGNATURE = 0x02014b50;

    /**
     * Write a jarfile containing a single deflated entry filled with {@code numBytes} zero bytes.
     *
     * @param jarFile
     *            the jarfile to write.
     * @param entryName
     *            the zip entry name.
     * @param numBytes
     *            the number of uncompressed zero bytes to write.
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
     * Overwrite the uncompressed size recorded in the central directory for {@code entryName}.
     *
     * @param jarFile
     *            the jarfile to patch in place.
     * @param entryName
     *            the zip entry name.
     * @param declaredUncompressedSize
     *            the 32-bit uncompressed size to write into the central directory.
     * @throws IOException
     *             if the jarfile could not be read or written.
     */
    private static void patchCentralDirectoryUncompressedSize(final Path jarFile, final String entryName,
            final int declaredUncompressedSize) throws IOException {
        final var bytes = Files.readAllBytes(jarFile);
        final var buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN);
        final var nameBytes = entryName.getBytes(StandardCharsets.UTF_8);
        for (var i = 0; i + 46 + nameBytes.length <= bytes.length; i++) {
            if (buf.getInt(i) == CEN_SIGNATURE && buf.getShort(i + 28) == nameBytes.length
                    && ByteBuffer.wrap(bytes, i + 46, nameBytes.length).equals(ByteBuffer.wrap(nameBytes))) {
                buf.putInt(i + 24, declaredUncompressedSize);
                Files.write(jarFile, bytes);
                return;
            }
        }
        throw new AssertionError("No central directory entry for " + entryName);
    }

    /**
     * A deflated entry that decompresses to exactly the configured limit succeeds across all read paths, while one
     * byte more throws {@link IOException} across every read path.
     *
     * @param tempDir
     *            a temporary directory.
     * @throws IOException
     *             if creating the test jar or reading within the limit fails.
     */
    @Test
    public void exactLimitAndOneByteOverAreEnforcedAcrossAllReadPaths(@TempDir final Path tempDir)
            throws IOException {
        final var limit = 128 * 1024L;
        final var jarFile = tempDir.resolve("boundary.jar");
        final var exactContent = "0123456789abcdef".repeat((int) (limit / 16)).getBytes(StandardCharsets.UTF_8);
        final var overContent = new byte[exactContent.length + 1];
        System.arraycopy(exactContent, 0, overContent, 0, exactContent.length);
        overContent[exactContent.length] = 'X';

        try (var zipOut = new ZipOutputStream(Files.newOutputStream(jarFile))) {
            zipOut.putNextEntry(new ZipEntry("exact.bin"));
            zipOut.write(exactContent);
            zipOut.closeEntry();

            zipOut.putNextEntry(new ZipEntry("over.bin"));
            zipOut.write(overContent);
            zipOut.closeEntry();
        }

        try (var vfs = new Vfs(new VfsSpec().setMaxEntryDecompressionSize(limit))) {
            final var root = vfs.open(jarFile);
            final var exact = root.getEntry("exact.bin");
            final var over = root.getEntry("over.bin");

            // Exact limit succeeds via every read path
            assertThat(exact.load()).isEqualTo(exactContent);
            assertThat(root.load("exact.bin")).isEqualTo(exactContent);
            try (var buf = exact.read()) {
                final var bytes = new byte[buf.getByteBuffer().remaining()];
                buf.getByteBuffer().get(bytes);
                assertThat(bytes).isEqualTo(exactContent);
            }
            try (var in = exact.open()) {
                assertThat(in.readAllBytes()).isEqualTo(exactContent);
            }
            assertThat(Files.readAllBytes(exact.asPath())).isEqualTo(exactContent);

            // One byte over the limit throws IOException via every read path
            assertThatThrownBy(over::load).isInstanceOf(IOException.class).hasMessageContaining("over.bin")
                    .hasMessageContaining(Long.toString(limit));
            assertThatThrownBy(() -> root.load("over.bin")).isInstanceOf(IOException.class)
                    .hasMessageContaining("over.bin");
            assertThatThrownBy(over::read).isInstanceOf(IOException.class).hasMessageContaining("over.bin");
            assertThatThrownBy(over::loadAsString).isInstanceOf(IOException.class).hasMessageContaining("over.bin");
            try (var in = over.open()) {
                assertThatThrownBy(in::readAllBytes).isInstanceOf(IOException.class)
                        .hasMessageContaining("over.bin");
            }
            try (var ch = over.openChannel()) {
                assertThatThrownBy(() -> Channels.newInputStream(ch).readAllBytes()).isInstanceOf(IOException.class)
                        .hasMessageContaining("over.bin");
            }
            assertThatThrownBy(() -> Files.readAllBytes(over.asPath())).isInstanceOf(IOException.class)
                    .hasMessageContaining("over.bin");
            try (var in = Files.newInputStream(over.asPath())) {
                assertThatThrownBy(in::readAllBytes).isInstanceOf(IOException.class)
                        .hasMessageContaining("over.bin");
            }
            try (var ch = FileChannel.open(over.asPath(), StandardOpenOption.READ)) {
                final var sink = Channels.newChannel(new ByteArrayOutputStream());
                assertThatThrownBy(() -> ch.transferTo(0L, overContent.length, sink))
                        .isInstanceOf(IOException.class).hasMessageContaining("over.bin");
            }
            try (var reader = new RandomAccessOrSequentialReader(over)) {
                assertThatThrownBy(reader::length).isInstanceOf(IOException.class).hasMessageContaining("over.bin");
            }
            assertThatThrownBy(() -> Files.copy(over.asPath(), tempDir.resolve("copied.bin")))
                    .isInstanceOf(IOException.class).hasMessageContaining("over.bin");
        }
    }

    /**
     * An entry whose central directory understates its uncompressed size is still rejected when its actual
     * decompressed bytes exceed the limit, and an entry whose central directory overstates its uncompressed size is
     * still loaded when its actual decompressed bytes fit within the limit.
     *
     * @param tempDir
     *            a temporary directory.
     * @throws IOException
     *             if creating the test jars or reading the valid entry fails.
     */
    @Test
    public void actualDecompressedBytesGovernNotCentralDirectoryHeader(@TempDir final Path tempDir)
            throws IOException {
        final var limit = 64 * 1024L;

        // Understated header (claims 32 bytes, actually inflates to 128 KiB) must still be rejected
        final var understatedJar = tempDir.resolve("understated.jar");
        writeZeroDeflatedJar(understatedJar, "sneaky.bin", limit * 2);
        patchCentralDirectoryUncompressedSize(understatedJar, "sneaky.bin", 32);

        try (var vfs = new Vfs(new VfsSpec().setMaxEntryDecompressionSize(limit))) {
            final var entry = vfs.open(understatedJar).getEntry("sneaky.bin");
            assertThatThrownBy(entry::load).isInstanceOf(IOException.class).hasMessageContaining("sneaky.bin")
                    .hasMessageContaining(Long.toString(limit));
        }

        // Overstated header (claims 128 MiB, actually inflates to 5 bytes) must still load cleanly
        final var overstatedJar = tempDir.resolve("overstated.jar");
        final var smallBytes = "hello".getBytes(StandardCharsets.UTF_8);
        try (var zipOut = new ZipOutputStream(Files.newOutputStream(overstatedJar))) {
            zipOut.putNextEntry(new ZipEntry("tiny.txt"));
            zipOut.write(smallBytes);
            zipOut.closeEntry();
        }
        patchCentralDirectoryUncompressedSize(overstatedJar, "tiny.txt", 128 * 1024 * 1024);

        try (var vfs = new Vfs(new VfsSpec().setMaxEntryDecompressionSize(limit))) {
            final var entry = vfs.open(overstatedJar).getEntry("tiny.txt");
            assertThat(entry.load()).isEqualTo(smallBytes);
        }
    }

    /**
     * Uncompressed (stored) entries are not subject to the decompression limit, and raising or disabling the limit
     * allows reading larger compressed entries.
     *
     * @param tempDir
     *            a temporary directory.
     * @throws IOException
     *             if creating the test jar or reading the entries fails.
     */
    @Test
    public void storedEntriesAreUnaffectedAndRaisingLimitAllowsLargerDeflatedEntries(@TempDir final Path tempDir)
            throws IOException {
        final var content = "A".repeat(128 * 1024).getBytes(StandardCharsets.UTF_8);
        final var jarFile = tempDir.resolve("stored-and-deflated.jar");
        try (var zipOut = new ZipOutputStream(Files.newOutputStream(jarFile))) {
            final var stored = new ZipEntry("stored.bin");
            stored.setMethod(ZipEntry.STORED);
            stored.setSize(content.length);
            stored.setCompressedSize(content.length);
            final var crc = new CRC32();
            crc.update(content);
            stored.setCrc(crc.getValue());
            zipOut.putNextEntry(stored);
            zipOut.write(content);
            zipOut.closeEntry();

            zipOut.putNextEntry(new ZipEntry("deflated.bin"));
            zipOut.write(content);
            zipOut.closeEntry();
        }

        // With a 32 KiB limit, stored.bin still loads while deflated.bin is rejected
        try (var vfs = new Vfs(new VfsSpec().setMaxEntryDecompressionSize(32 * 1024L))) {
            final var root = vfs.open(jarFile);
            assertThat(root.getEntry("stored.bin").load()).isEqualTo(content);
            assertThatThrownBy(() -> root.getEntry("deflated.bin").load()).isInstanceOf(IOException.class)
                    .hasMessageContaining("deflated.bin");
        }

        // Raising the limit or passing Long.MAX_VALUE allows loading deflated.bin
        for (final var limit : new long[] { content.length, Long.MAX_VALUE }) {
            try (var vfs = new Vfs(new VfsSpec().setMaxEntryDecompressionSize(limit))) {
                assertThat(vfs.open(jarFile).getEntry("deflated.bin").load()).isEqualTo(content);
            }
        }
    }

    /**
     * Opening a deflated nested jarfile as an archive still uses {@code NestedJarInflationAllowance} rather than
     * the per-entry limit, while reading compressed entries inside the nested jarfile still enforces the per-entry
     * limit. Similarly, opening a jarfile whose manifest exceeds a small per-entry limit still parses the manifest.
     *
     * @param tempDir
     *            a temporary directory.
     * @throws IOException
     *             if creating the test jars or reading valid entries fails.
     */
    @Test
    public void nestedJarOpenAndManifestParseUseTheirOwnBudgetsWhileNestedEntriesEnforceLimit(
            @TempDir final Path tempDir) throws IOException {
        final var innerJar = tempDir.resolve("inner.jar");
        final var smallBytes = "ok".getBytes(StandardCharsets.UTF_8);
        final var largeBytes = "Z".repeat(64 * 1024).getBytes(StandardCharsets.UTF_8);
        final var manifestBytes = ("Manifest-Version: 1.0\r\nAutomatic-Module-Name: test.mod\r\n" + "X-Padding: "
                + "p".repeat(128) + "\r\n\r\n").getBytes(StandardCharsets.UTF_8);

        try (var zipOut = new ZipOutputStream(Files.newOutputStream(innerJar))) {
            zipOut.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
            zipOut.write(manifestBytes);
            zipOut.closeEntry();
            zipOut.putNextEntry(new ZipEntry("ok.txt"));
            zipOut.write(smallBytes);
            zipOut.closeEntry();
            zipOut.putNextEntry(new ZipEntry("big.bin"));
            zipOut.write(largeBytes);
            zipOut.closeEntry();
        }

        final var outerJar = tempDir.resolve("outer.jar");
        try (var zipOut = new ZipOutputStream(Files.newOutputStream(outerJar))) {
            zipOut.putNextEntry(new ZipEntry("META-INF/MANIFEST.MF"));
            zipOut.write(manifestBytes);
            zipOut.closeEntry();
            zipOut.putNextEntry(new ZipEntry("lib/inner.jar"));
            Files.copy(innerJar, zipOut);
            zipOut.closeEntry();
        }

        // Limit is smaller than both inner.jar and MANIFEST.MF, but large enough for ok.txt
        try (var vfs = new Vfs(new VfsSpec().setMaxEntryDecompressionSize(32L))) {
            final var outerRoot = vfs.open(outerJar);
            assertThat(outerRoot.getModuleName()).isEqualTo("test.mod");

            // Opening lib/inner.jar as a nested archive still succeeds
            final var innerRoot = vfs.open(outerJar + "!/lib/inner.jar");
            assertThat(innerRoot.getModuleName()).isEqualTo("test.mod");
            assertThat(innerRoot.getEntry("ok.txt").load()).isEqualTo(smallBytes);
            // Reading big.bin inside the nested archive enforces the 32-byte limit
            assertThatThrownBy(() -> innerRoot.getEntry("big.bin").load()).isInstanceOf(IOException.class)
                    .hasMessageContaining("big.bin");
            // Reading MANIFEST.MF directly as an entry also enforces the 32-byte limit
            assertThatThrownBy(() -> innerRoot.getEntry("META-INF/MANIFEST.MF").load())
                    .isInstanceOf(IOException.class).hasMessageContaining("META-INF/MANIFEST.MF");
        }
    }

    /**
     * With default settings (64 MiB limit), a 512 MiB zip bomb is refused with {@link IOException} rather than
     * exhausting memory.
     *
     * @param tempDir
     *            a temporary directory.
     * @throws IOException
     *             if creating the zip bomb fails.
     */
    @Test
    public void defaultLimitRefusesZipBomb(@TempDir final Path tempDir) throws IOException {
        final var bombJar = tempDir.resolve("bomb.jar");
        writeZeroDeflatedJar(bombJar, "big.bin", 512L * 1024 * 1024);

        try (var vfs = new Vfs()) {
            final var entry = vfs.open(bombJar).getEntry("big.bin");
            assertThatThrownBy(entry::load).isInstanceOf(IOException.class).hasMessageContaining("big.bin")
                    .hasMessageContaining(Long.toString(VfsSpec.DEFAULT_MAX_ENTRY_DECOMPRESSION_SIZE));
            try (var in = entry.open()) {
                assertThatThrownBy(in::readAllBytes).isInstanceOf(IOException.class)
                        .hasMessageContaining("big.bin");
            }
        }
    }
}
